package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ACP bridge — Agent Client Protocol (JSON-RPC 2.0) ka darwaza.
 *
 * Editor/IDE jaise ACP client phone ke andar ke agent se baat
 * kar sakte hain: gateway server ke POST /acp par, wahi token
 * lazmi jo baaki gateway par hai, sirf 127.0.0.1.
 *
 * Tareeke (methods):
 * - initialize      -> protocolVersion + agent ki pehchan/kshamata
 * - session/new     -> naya sessionId
 * - session/prompt  -> prompt chalao; jawab result me
 *                      (stopReason + content; HTTP par beech ke
 *                      session/update notification nahi bhej sakte,
 *                      isliye poora jawab ek saath — imaandar seema)
 * - session/cancel  -> chal raha turn roko
 * - ping            -> {}
 *
 * Khatarnak tool yahan bhi anumati gate se guzarte hain; chat
 * screen khuli na ho toh anumati apne aap mana — bahari client
 * bina user ke dekhe khatarnak kaam nahi karwa sakta.
 */
object AcpBridge {

    private val sessions = ConcurrentHashMap.newKeySet<String>()

    /** JSON-RPC request ka jawab JSON text me. Kabhi exception nahi. */
    fun handle(context: Context, body: String): String {
        val request = try {
            JSONObject(body)
        } catch (ignored: Throwable) {
            return error(null, -32700, "JSON samajh nahi aaya.")
        }
        val id: Any? = if (request.has("id") && !request.isNull("id")) {
            request.opt("id")
        } else {
            null
        }
        val method = request.optString("method")
        val params = request.optJSONObject("params") ?: JSONObject()
        return try {
            when (method) {
                "initialize" -> result(id, initializeResult())
                "session/new" -> result(id, newSession())
                "session/prompt" -> prompt(context, id, params)
                "session/cancel" -> {
                    try {
                        AssistantApp.from(context).agent.cancelCurrent()
                    } catch (ignored: Throwable) {
                    }
                    result(id, JSONObject())
                }
                "ping" -> result(id, JSONObject())
                else -> error(id, -32601, "Tareeka nahi mila: $method")
            }
        } catch (error: Throwable) {
            CrashRecorder.record(context, "AcpBridge.handle", error)
            error(id, -32603, "Andar galti: ${error.message ?: "anjaan"}")
        }
    }

    private fun initializeResult(): JSONObject = JSONObject()
        .put("protocolVersion", 1)
        .put(
            "agentCapabilities", JSONObject()
                .put("loadSession", false)
                .put(
                    "promptCapabilities", JSONObject()
                        .put("image", false)
                        .put("audio", false)
                        .put("embeddedContext", false)
                )
        )
        .put(
            "agentInfo", JSONObject()
                .put("name", "assistant")
                .put("title", "Assistant (original native agent)")
                .put("version", "0.14.0")
        )
        .put("authMethods", JSONArray())

    private fun newSession(): JSONObject {
        if (sessions.size >= MAX_SESSIONS) sessions.clear()
        val sessionId = UUID.randomUUID().toString()
        sessions.add(sessionId)
        return JSONObject().put("sessionId", sessionId)
    }

    private fun prompt(
        context: Context,
        id: Any?,
        params: JSONObject
    ): String {
        val sessionId = params.optString("sessionId")
        if (sessionId.isNotBlank() && sessionId !in sessions) {
            return error(
                id, -32602,
                "Session nahi mila — pehle session/new karo."
            )
        }
        val text = promptText(params).trim()
        if (text.isBlank()) {
            return error(id, -32602, "Prompt khaali hai.")
        }
        val app = AssistantApp.from(context)
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    app.agent.reply(text) { }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "AcpBridge.prompt", error)
            null
        } ?: return error(id, -32603, "Jawab samay par nahi aaya.")
        return result(
            id,
            JSONObject()
                .put("stopReason", "end_turn")
                .put("content", answer)
        )
    }

    /** ACP prompt tukdo ki suchi hoti hai; saada string bhi chalega. */
    private fun promptText(params: JSONObject): String {
        val asString = params.optString("prompt")
        if (asString.isNotBlank()) return asString.take(MAX_PROMPT_CHARS)
        val blocks = params.optJSONArray("prompt") ?: return ""
        val parts = mutableListOf<String>()
        for (i in 0 until minOf(blocks.length(), 100)) {
            val block = blocks.optJSONObject(i) ?: continue
            if (block.optString("type") == "text") {
                val text = block.optString("text")
                if (text.isNotBlank()) parts.add(text)
            }
        }
        return parts.joinToString("\n").take(MAX_PROMPT_CHARS)
    }

    private fun result(id: Any?, value: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("result", value)
            .toString()

    private fun error(id: Any?, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put(
                "error", JSONObject()
                    .put("code", code)
                    .put("message", message)
            )
            .toString()

    private const val MAX_SESSIONS = 64
    private const val MAX_PROMPT_CHARS = 32_000
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
