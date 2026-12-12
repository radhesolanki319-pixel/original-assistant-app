package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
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
 *   message agent ko jata hai, jawab wapas. \"stream\": true par SSE tukde.
 * - GET/POST /whatsapp/webhook -> WhatsApp Cloud webhook
 *   (verify token + signature + malik number; tunnel lagega).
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
                    // Ek saath seema-band connection — koi local
                    // app hazaaron thread khade karke server (ya
                    // phone) nahi phasa sakti.
                    if (!connectionSlots.tryAcquire()) {
                        try { client.close() } catch (ignored: Throwable) {}
                        continue
                    }
                    Thread {
                        try {
                            handle(appContext, client)
                        } finally {
                            connectionSlots.release()
                        }
                    }.apply {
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
            // Kachche byte padho: Content-Length byte me hota hai,
            // Hindi (UTF-8) body akshar gin kar padhne se atakti thi.
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLineBytes(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            val query = parts[1].substringAfter("?", "")

            var contentLength = 0
            var authorization = ""
            var signature = ""
            var headerLines = 0
            while (true) {
                val line = readLineBytes(input) ?: break
                if (line.isEmpty()) break
                // Header ginati seema-band: bina seema ke dheere-
                // dheere header bhejna thread ko hamesha phasa
                // sakta tha.
                if (++headerLines > MAX_HEADER_LINES) return
                val lower = line.lowercase()
                when {
                    lower.startsWith("content-length:") ->
                        contentLength =
                            line.substringAfter(":").trim().toIntOrNull() ?: 0
                    lower.startsWith("authorization:") ->
                        authorization = line.substringAfter(":").trim()
                    lower.startsWith("x-hub-signature-256:") ->
                        signature = line.substringAfter(":").trim()
                }
            }
            val bodyBytes = if (contentLength > 0) {
                val wanted = contentLength.coerceAtMost(MAX_BODY_CHARS)
                val buffer = ByteArray(wanted)
                var read = 0
                while (read < wanted) {
                    val n = input.read(buffer, read, wanted - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            } else {
                ByteArray(0)
            }
            val body = String(bodyBytes, StandardCharsets.UTF_8)

            when {
                method == "GET" && path == "/health" ->
                    respond(client, 200, "{\"status\":\"ok\",\"port\":$PORT}")
                method == "POST" && path == "/v1/chat/completions" ->
                    chat(context, client, authorization, body)
                method == "POST" && path == "/acp" ->
                    acp(context, client, authorization, body)
                method == "POST" && path == "/mcp" ->
                    mcp(context, client, authorization, body)
                method == "GET" && path == "/whatsapp/webhook" -> {
                    val challenge =
                        WhatsAppGateway.verifyChallenge(context, query)
                    if (challenge == null) {
                        respond(client, 403, errorJson("Verify token galat hai."))
                    } else {
                        respond(client, 200, challenge)
                    }
                }
                method == "POST" && path == "/whatsapp/webhook" -> {
                    val accepted =
                        WhatsAppGateway.onWebhook(context, body, signature)
                    if (accepted) {
                        respond(client, 200, "{\"status\":\"ok\"}")
                    } else {
                        respond(client, 403, errorJson("Signature galat hai."))
                    }
                }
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

    /** Ek line kachche byte se (CRLF tak), seema ke saath. */
    private fun readLineBytes(input: BufferedInputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < MAX_LINE_BYTES) {
            val b = input.read()
            if (b < 0) {
                return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) bytes.write(b)
        }
        return bytes.toString("UTF-8")
    }

    private fun chat(
        context: Context,
        client: Socket,
        authorization: String,
        body: String
    ) {
        val app = AssistantApp.from(context)
        if (!tokenMatches(authorization, app.settings.gatewayToken())) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        val stream = try {
            JSONObject(body).optBoolean("stream", false)
        } catch (ignored: Throwable) {
            false
        }
        val userText = try {
            val messages = JSONObject(body).optJSONArray("messages") ?: JSONArray()
            var last = ""
            for (i in 0 until minOf(messages.length(), 100)) {
                val message = messages.optJSONObject(i) ?: continue
                if (message.optString("role") == "user") {
                    last = message.optString("content")
                }
            }
            last.trim().take(MAX_USER_CHARS)
        } catch (ignored: Throwable) {
            ""
        }
        if (userText.isBlank()) {
            respond(client, 400, errorJson("User message khaali hai."))
            return
        }
        if (stream) {
            chatStreaming(context, client, userText)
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

    /**
     * SSE streaming jawab (OpenAI aakar): "stream": true par
     * jawab tukdo me aata hai — data: {...delta...} phir
     * finish chunk, phir data: [DONE]. Client beech me kat
     * jaye toh likhai chup-chaap ruk jati hai, app nahi girti.
     * Galti/timeout par error event jaakar stream band hota hai.
     */
    private fun chatStreaming(context: Context, client: Socket, userText: String) {
        val app = AssistantApp.from(context)
        val out = try {
            client.getOutputStream()
        } catch (ignored: Throwable) {
            return
        }
        val lock = Any()
        var broken = false
        fun send(payload: String) {
            synchronized(lock) {
                if (broken) return
                try {
                    out.write(payload.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                } catch (ignored: Throwable) {
                    broken = true
                }
            }
        }
        fun chunk(delta: JSONObject, finish: String?): String {
            val choice = JSONObject()
                .put("index", 0)
                .put("delta", delta)
            if (finish != null) choice.put("finish_reason", finish)
            else choice.put("finish_reason", JSONObject.NULL)
            val payload = JSONObject()
                .put("id", "chatcmpl-local")
                .put("object", "chat.completion.chunk")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", app.settings.model)
                .put("choices", JSONArray().put(choice))
            return "data: $payload\n\n"
        }
        send(
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        )
        send(chunk(JSONObject().put("role", "assistant"), null))
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    app.agent.reply(userText, onStatus = {}) { piece ->
                        if (piece.isNotEmpty()) {
                            send(
                                chunk(
                                    JSONObject().put("content", piece), null
                                )
                            )
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "GatewayServer.chatStreaming", error)
            null
        }
        if (answer == null) {
            send("data: " + errorJson("Jawab samay par nahi aaya.") + "\n\n")
        } else {
            send(chunk(JSONObject(), "stop"))
        }
        send("data: [DONE]\n\n")
    }

    /** ACP bridge (JSON-RPC) — token wahi jo chat darwaze ka hai. */
    private fun acp(
        context: Context,
        client: Socket,
        authorization: String,
        body: String
    ) {
        if (!tokenMatches(
                authorization,
                AssistantApp.from(context).settings.gatewayToken()
            )
        ) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        respond(client, 200, AcpBridge.handle(context, body))
    }

    /** MCP server darwaza (JSON-RPC) — token wahi jo chat ka hai. */
    private fun mcp(
        context: Context,
        client: Socket,
        authorization: String,
        body: String
    ) {
        if (!tokenMatches(
                authorization,
                AssistantApp.from(context).settings.gatewayToken()
            )
        ) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        val reply = com.radhe.assistant.mcp.McpServerEndpoint
            .handle(context, body)
        // Notification par khaali jawab (202 jaisa vyavhaar).
        respond(client, if (reply.isEmpty()) 202 else 200, reply)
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

    /** Token tulna samay se rahasya na khule (constant-time). */
    private fun tokenMatches(authorization: String, token: String): Boolean {
        if (token.isEmpty()) return false
        return java.security.MessageDigest.isEqual(
            authorization.toByteArray(StandardCharsets.UTF_8),
            ("Bearer " + token).toByteArray(StandardCharsets.UTF_8)
        )
    }

    private const val MAX_BODY_CHARS = 200_000
    private const val MAX_USER_CHARS = 32_000
    private const val MAX_LINE_BYTES = 8192
    private const val MAX_HEADER_LINES = 64
    private const val MAX_CONNECTIONS = 16

    private val connectionSlots =
        java.util.concurrent.Semaphore(MAX_CONNECTIONS)
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
