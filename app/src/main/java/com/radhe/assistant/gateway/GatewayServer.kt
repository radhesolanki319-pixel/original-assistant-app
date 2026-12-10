package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Gateway API server — Phase 4 ki neev.
 *
 * Phone ke andar hi chhota HTTP server (port 8643), sirf
 * 127.0.0.1 par bandha — bahar ke network se koi nahi aa sakta.
 * Phir bhi har request par token chahiye (Jobs screen me dikhta
 * hai), taaki phone ki dusri apps bina ijazat agent na chala dein.
 *
 * Darwaze:
 * - GET  /health              -> {"status":"ok"} (token bina, sirf zinda jaanch)
 * - POST /v1/chat/completions -> OpenAI jaisa aakar, aakhri user
 *   message agent ko jata hai, jawab wapas. Streaming abhi nahi.
 *
 * Koi bhaari library nahi — ServerSocket seedha. Har connection
 * apne thread par, Throwable jaal me; server gire toh app nahi
 * giregi. Agent pehli request par lazy banta hai.
 */
object GatewayServer {

    const val PORT = 8643

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var running: Boolean = false
        private set

    @Synchronized
    fun start(context: Context) {
        if (running) return
        val appContext = context.applicationContext
        Thread {
            try {
                val socket = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                serverSocket = socket
                running = true
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (ignored: Throwable) {
                        break
                    }
                    Thread { handle(appContext, client) }.apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (error: Throwable) {
                CrashRecorder.record(appContext, "GatewayServer.start", error)
            } finally {
                running = false
            }
        }.apply {
            isDaemon = true
            name = "gateway-server"
            start()
        }
    }

    private fun handle(context: Context, client: Socket) {
        try {
            client.soTimeout = 30_000
            val reader = BufferedReader(
                InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)
            )
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            var authorization = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                } else if (lower.startsWith("authorization:")) {
                    authorization = line.substringAfter(":").trim()
                }
            }
            val body = if (contentLength > 0) {
                val buffer = CharArray(contentLength.coerceAtMost(MAX_BODY_CHARS))
                var read = 0
                while (read < buffer.size) {
                    val n = reader.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                String(buffer, 0, read)
            } else {
                ""
            }

            when {
                method == "GET" && path == "/health" ->
                    respond(client, 200, "{\"status\":\"ok\",\"port\":$PORT}")
                method == "POST" && path == "/v1/chat/completions" ->
                    chat(context, client, authorization, body)
                method == "POST" && path == "/acp" ->
                    acp(context, client, authorization, body)
                else ->
                    respond(client, 404, errorJson("Darwaza nahi mila: $method $path"))
            }
        } catch (ignored: Throwable) {
            // Ek kharab connection server ko nahi girayega.
        } finally {
            try {
                client.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun chat(
        context: Context,
        client: Socket,
        authorization: String,
        body: String
    ) {
        val app = AssistantApp.from(context)
        val expected = "Bearer " + app.settings.gatewayToken()
        if (authorization != expected) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        val userText = try {
            val messages = JSONObject(body).optJSONArray("messages") ?: JSONArray()
            var last = ""
            for (i in 0 until messages.length()) {
                val message = messages.optJSONObject(i) ?: continue
                if (message.optString("role") == "user") {
                    last = message.optString("content")
                }
            }
            last.trim()
        } catch (ignored: Throwable) {
            ""
        }
        if (userText.isBlank()) {
            respond(client, 400, errorJson("User message khaali hai."))
            return
        }
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    app.agent.reply(userText) { }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "GatewayServer.chat", error)
            null
        }
        if (answer == null) {
            respond(client, 504, errorJson("Jawab samay par nahi aaya."))
            return
        }
        val payload = JSONObject()
            .put("id", "chatcmpl-local")
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", app.settings.model)
            .put(
                "choices", JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put(
                            "message", JSONObject()
                                .put("role", "assistant")
                                .put("content", answer)
                        )
                        .put("finish_reason", "stop")
                )
            )
        respond(client, 200, payload.toString())
    }

    /** ACP bridge (JSON-RPC) — token wahi jo chat darwaze ka hai. */
    private fun acp(
        context: Context,
        client: Socket,
        authorization: String,
        body: String
    ) {
        val expected = "Bearer " + AssistantApp.from(context)
            .settings.gatewayToken()
        if (authorization != expected) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        respond(client, 200, AcpBridge.handle(context, body))
    }

    private fun errorJson(message: String): String =
        JSONObject().put(
            "error", JSONObject().put("message", message)
        ).toString()

    private fun respond(client: Socket, code: Int, json: String) {
        try {
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            val head = "HTTP/1.1 $code OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = client.getOutputStream()
            out.write(head.toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (ignored: Throwable) {
        }
    }

    private const val MAX_BODY_CHARS = 200_000
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
