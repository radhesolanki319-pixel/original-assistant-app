package com.radhe.assistant.gateway

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.RateBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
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

    // LinkedHashSet: eviction ke liye asal purana-pahla
    // kram chahiye — ConcurrentHashMap keySet ka kram
    // manmana tha, "sabse purana" bol kar koi bhi (chalta
    // session bhi) ud sakta tha. Saare badlav newSession
    // ke taale me hote hain.
    private val sessions: MutableSet<String> =
        Collections.synchronizedSet(LinkedHashSet())

    /** Sirf ACP se chale turn, session ke saath bandhe —
     *  cancel sirf usi session ke turn rokega, user ki
     *  chat/cron ya dusre ACP session ka turn kabhi nahi
     *  (pehle sessionId dekha hi nahi jata tha, ek client
     *  ka cancel sab ACP turn maar deta tha). */
    private val activeJobs = ConcurrentHashMap<Job, String>()

    // Ek session me ek hi turn (§411): pehle ek hi
    // sessionId par parallel prompt chal sakte the.
    private val inFlightSessions: MutableSet<String> =
        Collections.synchronizedSet(mutableSetOf())

    /**
     * JSON-RPC request ka jawab JSON text me. Kabhi exception nahi.
     * onTurnJob: session/prompt ka turn shuru hote hi uska job
     * milta hai, khatm hote hi null — gateway ka kataav
     * rakhwala client katne par sirf usi turn ko rokta hai.
     */
    fun handle(
        context: Context,
        body: String,
        onTurnJob: ((Job?) -> Unit)? = null
    ): String {
        if (jsonTooDeep(body)) {
            return error(null, -32700, "JSON samajh nahi aaya.")
        }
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
                "initialize" -> result(id, initializeResult(context))
                "session/new" -> result(id, newSession())
                "session/prompt" -> prompt(context, id, params, onTurnJob)
                "session/cancel" -> {
                    // Sirf usi session ke turn rukein —
                    // chat/cron ya dusre session ka chalta
                    // turn isse kabhi nahi marega. sessionId
                    // na aaye toh kuch nahi rukega: pehle
                    // bina-id cancel saare ACP turn maar
                    // deta tha (dusre client ka chalta kaam
                    // bhi). Prompt ki tarah session lazmi.
                    val cancelSession = params.optString("sessionId")
                    if (cancelSession.isBlank()) {
                        return error(
                            id, -32602,
                            "Session nahi mila — pehle session/new karo."
                        )
                    }
                    for ((job, jobSession) in activeJobs) {
                        if (jobSession != cancelSession) {
                            continue
                        }
                        try {
                            job.cancel()
                        } catch (ignored: Throwable) {
                        }
                    }
                    result(id, JSONObject())
                }
                "ping" -> result(id, JSONObject())
                else -> error(
                    id, -32601,
                    // Client ka diya tareeka-naam kachcha
                    // echo tha — model tak jaye toh nakli
                    // bandhi hidayat ban sakti thi (§275).
                    "Tareeka nahi mila: ${PromptFence.strip(method)}"
                )
            }
        } catch (error: Throwable) {
            CrashRecorder.record(context, "AcpBridge.handle", error)
            error(
                id, -32603,
                // cleanMessage rahasya saaf karta hai,
                // bandhi-nishan nahi — strip upar (§275).
                "Andar galti: " + PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan" }
            )
        }
    }

    private fun initializeResult(context: Context): JSONObject = JSONObject()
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
                .put("name", "jenna")
                .put("title", "Jenna (original native agent)")
                // Asal version — pehle purana "0.14.0" atka tha.
                .put(
                    "version",
                    try {
                        context.packageManager
                            .getPackageInfo(context.packageName, 0)
                            .versionName ?: "anjaan"
                    } catch (ignored: Throwable) {
                        "anjaan"
                    }
                )
        )
        .put("authMethods", JSONArray())

    private fun newSession(): JSONObject {
        val sessionId = UUID.randomUUID().toString()
        // Taale ke andar seema + jod: bina taale do ek-saath
        // session/new seema paar kar sakte the. Seema par
        // sabse purana hate, par chalta turn wala session
        // sabse aakhir me — pehle clear() chalte clients ke
        // session bhi tod deta tha.
        synchronized(sessions) {
            while (sessions.size >= MAX_SESSIONS) {
                val active = activeJobs.values.toSet()
                val victim = sessions.firstOrNull {
                    it !in active
                } ?: sessions.firstOrNull() ?: break
                sessions.remove(victim)
            }
            sessions.add(sessionId)
        }
        return JSONObject().put("sessionId", sessionId)
    }

    private fun prompt(
        context: Context,
        id: Any?,
        params: JSONObject,
        onTurnJob: ((Job?) -> Unit)? = null
    ): String {
        val sessionId = params.optString("sessionId")
        // Session lazmi hai — khaali sessionId pehle bina
        // session/new ke bhi turn chala deta tha.
        if (sessionId.isBlank() || sessionId !in sessions) {
            return error(
                id, -32602,
                "Session nahi mila — pehle session/new karo."
            )
        }
        val text = promptText(params).trim()
        if (text.isBlank()) {
            return error(id, -32602, "Prompt khaali hai.")
        }
        // Lamba prompt kata hua nahi chalega (§397).
        if (text.length > MAX_PROMPT_CHARS) {
            return error(id, -32602,
                "Prompt bahut lamba hai " +
                    "($MAX_PROMPT_CHARS akshar seema).")
        }
        // §433: pehle session claim, phir budget —
        // pehle ulta tha, busy session par dohre
        // prompt bina turn chalaye din ka 200 wala
        // budget kha jate the.
        synchronized(inFlightSessions) {
            if (!inFlightSessions.add(sessionId)) {
                return error(
                    id, -32000,
                    "Is session me ek turn pehle se " +
                        "chal raha hai."
                )
            }
        }
        // Rate budget (§411): token wala local
        // client loop me prompt chala kar din bhar
        // ka model kharcha kar sakta tha — minute
        // aur din dono seemayein, maujooda error
        // aakar me hi mana.
        if (!RateBudget.tryConsume(
                context, "acp_prompt",
                perMinute = 6, perDay = 200
            )
        ) {
            synchronized(inFlightSessions) {
                inFlightSessions.remove(sessionId)
            }
            return error(
                id, -32000,
                "Rate seema poori ho gayi — thodi " +
                    "der baad koshish karo."
            )
        }
        val answer = try {
            val app = AssistantApp.from(context)
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    // Apna job darj karo taaki session/cancel
                    // sirf isi turn ko roke.
                    val job = currentCoroutineContext()[Job]
                    if (job != null) activeJobs[job] = sessionId
                    try {
                        onTurnJob?.invoke(job)
                    } catch (ignored: Throwable) {
                    }
                    try {
                        // Client pehle hi kat chuka ho toh
                        // bandhte hi job cancel ho jata hai,
                        // aur session/cancel bhi yahi pal
                        // aa sakta hai — kata turn phir bhi
                        // reply() me ghus jata tha (taala
                        // khaali ho toh kata job bhi turn
                        // chala sakta hai). Gateway chat
                        // wala hi jaal: kata hai toh shuru
                        // hi mat karo.
                        if (job?.isCancelled == true) {
                            throw CancellationException(
                                "ACP turn pehle hi kata hai."
                            )
                        }
                        app.agent.reply(
                            text, origin = com.radhe.assistant.agent.TurnOrigin.ISOLATED_API,
                            storedLabel = "🔌 ACP se: " +
                                text.take(80)
                        ) { }
                    } finally {
                        try {
                            onTurnJob?.invoke(null)
                        } catch (ignored: Throwable) {
                        }
                        if (job != null) activeJobs.remove(job)
                    }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "AcpBridge.prompt", error)
            null
        }
        inFlightSessions.remove(sessionId)
        if (answer == null) {
            return error(id, -32603, "Jawab samay par nahi aaya.")
        }
        return result(
            id,
            JSONObject()
                .put("stopReason", "end_turn")
                .put("content", answer)
        )
    }

    /** ACP prompt tukdo ki suchi hoti hai; saada string bhi chalega. */
    private fun promptText(params: JSONObject): String {
        // optString() JSONArray ko bhi uske JSON text me badal
        // deta hai — pehle tukdo wali prompt model ko kachcha
        // JSON bankar jati thi. Kism pehle jaancho.
        val raw = params.opt("prompt")
        if (raw is String && raw.isNotBlank()) {
            return raw
        }
        val blocks = raw as? JSONArray ?: return ""
        val parts = mutableListOf<String>()
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            if (block.optString("type") == "text") {
                val text = block.opt("text") as? String ?: continue
                if (text.isNotBlank()) parts.add(text)
            }
        }
        return parts.joinToString("\n")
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
