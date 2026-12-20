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
 * Phir bhi har request par token chahiye (Jobs screen se
 * copy hota hai, dikhta nahi), taaki phone ki dusri apps
 * bina ijazat agent na chala dein. MCP ka token alag hai
 * aur woh darwaza pehle se band hai (§382).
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

    // Start ka daawa bind se pehle hota hai. Pehle running
    // sirf bind ke baad true hota tha — do start ek saath
    // aayein toh dusra thread bind par girta, jhoothi crash
    // report likhta aur finally me running=false karke
    // chalte server ko "band" dikha deta tha.
    private var startClaimed = false

    @Volatile
    private var startGeneration = 0L

    @Volatile
    private var serverThread: Thread? = null

    /**
     * Status ke liye asal haalat ek shabd me: bind pura
     * ho tabhi "chal raha hai", daawa ho par bind baki
     * ho toh "shuru ho raha hai", warna "band hai".
     * Sirf running dekhne se uth raha server "band"
     * dikhta tha, aur WhatsApp "taiyaar" bolta rehta tha
     * jabki webhook lene wala server band tha.
     */
    fun statusWord(): String = synchronized(this) {
        when {
            running -> "chal raha hai"
            startClaimed -> "shuru ho raha hai"
            else -> "band hai"
        }
    }

    fun start(context: Context) {
        val generation: Long
        synchronized(this) {
            if (running || startClaimed) return
            startClaimed = true
            generation = ++startGeneration
        }
        val appContext = context.applicationContext
        try {
        val thread = Thread {
            var ownSocket: ServerSocket? = null
            try {
                val socket = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                ownSocket = socket
                synchronized(this@GatewayServer) {
                    if (generation != startGeneration) {
                        try { socket.close() } catch (ignored: Throwable) {}
                        return@Thread
                    }
                    serverSocket = socket
                    running = true
                }
                var acceptFails = 0
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept().also { acceptFails = 0 }
                    } catch (ignored: Throwable) {
                        // Ek pal ki accept galti (client
                        // judte hi kata, FD dabav) par poora
                        // server mar jata tha aur rakhwale ke
                        // agle chakkar (1-10 minute) tak
                        // gateway band rehta tha. Seema-band
                        // dobara koshish; lagatar fail ho toh
                        // band karke rakhwale ko taaza start
                        // ka mauka do.
                        if (socket.isClosed ||
                            ++acceptFails > MAX_ACCEPT_FAILS
                        ) {
                            break
                        }
                        try {
                            Thread.sleep(250L)
                        } catch (ignored2: Throwable) {
                        }
                        continue
                    }
                    if (generation != startGeneration) {
                        try { client.close() } catch (ignored: Throwable) {}
                        break
                    }
                    // Ek saath seema-band connection — koi local
                    // app hazaaron thread khade karke server (ya
                    // phone) nahi phasa sakti.
                    if (!connectionSlots.tryAcquire()) {
                        try { client.close() } catch (ignored: Throwable) {}
                        continue
                    }
                    try {
                        Thread {
                            try {
                                handle(appContext, client, generation)
                            } finally {
                                connectionSlots.release()
                            }
                        }.apply {
                            isDaemon = true
                            start()
                        }
                    } catch (ignored: Throwable) {
                        // Thread na uthe (memory dabav) toh slot
                        // aur socket dono latke rehte the, aur
                        // galti accept loop ko maar kar server
                        // hamesha ke liye band kar deti thi.
                        connectionSlots.release()
                        try { client.close() } catch (ignored2: Throwable) {}
                    }
                }
            } catch (error: Throwable) {
                // Stop ke baad purana thread bind par gire
                // toh yeh ummeed wali bandi hai, crash nahi.
                if (generation == startGeneration) {
                    CrashRecorder.record(
                        appContext, "GatewayServer.start", error
                    )
                }
            } finally {
                // Sirf wahi thread haal saaf karega jisne
                // daawa kiya tha — purana thread naye server
                // ka running/daawa nahi chhuega. Bind fail
                // ho toh daawa khul jata hai, agli koshish
                // phir chal sakti hai.
                synchronized(this@GatewayServer) {
                    if (generation == startGeneration) {
                        running = false
                        startClaimed = false
                        serverSocket = null
                    }
                    if (serverThread === Thread.currentThread()) {
                        serverThread = null
                    }
                }
                // Apna socket hamesha band karo: pehle accept
                // loop marne par socket bandha rehta tha —
                // port ghira rehta, rakhwale ki har nayi
                // koshish bind par girti aur gateway process
                // marne tak mara rehta tha.
                try { ownSocket?.close() } catch (ignored: Throwable) {}
            }
        }
        thread.isDaemon = true
        thread.name = "gateway-server"
        // §385: saunpna + start ek hi taale me —
        // beech me stop() aaye toh thread shuru hi
        // nahi hoga (bind ki daud me purana thread
        // naye ka bind gira deta tha).
        synchronized(this) {
            if (generation == startGeneration) {
                serverThread = thread
                thread.start()
            }
        }
        } catch (ignored: Throwable) {
            // Thread hi na uthe toh daawa kholo — warna
            // startClaimed hamesha true rehta aur rakhwala
            // kabhi dobara koshish hi nahi kar pata.
            synchronized(this) {
                if (generation == startGeneration) {
                    startClaimed = false
                }
            }
        }
    }

    /**
     * Darwaza asal me band karo: peedhi badlo (purana
     * thread naye start ki haalat nahi chhuega), daawa
     * kholo aur ServerSocket band karo taaki accept loop
     * turant nikle aur port khule — stop ke baad start()
     * phir chalega. Pehle se chal raha connection/turn
     * nahi katega; sirf naya connection uthna band hoga
     * (accept ke baad aur dispatch se pehle peedhi
     * jaanch hai). Dohra stop surakshit hai.
     */
    fun stop() {
        val socket: ServerSocket?
        val thread: Thread?
        synchronized(this) {
            startGeneration++
            running = false
            startClaimed = false
            socket = serverSocket
            serverSocket = null
            thread = serverThread
            serverThread = null
        }
        try {
            socket?.close()
        } catch (ignored: Throwable) {
        }
        // Band socket par accept loop turant girta hai;
        // chhota intezaar isliye ki turant restart purane
        // thread ke bind se na takraye. Seema-band hai —
        // onTimeout ke kuch-second wale samay me atakta
        // nahi, aur chalte connection isse nahi rukte.
        try {
            if (thread != null &&
                thread !== Thread.currentThread()
            ) {
                thread.join(500L)
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun handle(
        context: Context,
        client: Socket,
        generation: Long
    ) {
        // Likhai par koi timeout nahi hota (soTimeout sirf
        // padhai ka hai): jawab na padhne wala client socket
        // buffer bhar kar likhai ko hamesha phasa sakta tha,
        // aur uske saath connection slot bhi — 16 aise
        // client poora gateway band kar dete the. Kul seema
        // (padhai 60s + turn 10 min + likhai ki chhoot) par
        // watchdog socket band kar deta hai; band socket par
        // atki likhai turant girti hai aur slot khulta hai.
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        var watchdog: Thread? = null
        try {
        watchdog = Thread {
            try {
                Thread.sleep(CONNECTION_DEADLINE_MS)
                if (!finished.get()) {
                    try { client.close() } catch (ignored: Throwable) {}
                }
            } catch (ignored: Throwable) {
                // Interrupt = kaam samay par khatm, kuch nahi.
            }
        }.apply {
            isDaemon = true
            name = "gateway-watchdog"
            start()
        }
        } catch (ignored: Throwable) {
            // Watchdog thread na uthe toh client socket yahi
            // band karo — pehle galti handle se bahar jaati
            // thi aur socket khula latka rehta tha.
            try { client.close() } catch (ignored2: Throwable) {}
            return
        }
        var headerSlotHeld = false
        try {
            // Header-phase seema 8/16: slow-header bheed
            // saare 16 connection slot/thread nahi
            // gheregi. Asal header pal bhar me aata hai,
            // isliye chhota intezaar (3s) — pal ki bheed
            // par asal client ko 503 nahi milega, latki
            // bheed par seema-band mana milega.
            headerSlotHeld = try {
                headerSlots.tryAcquire(
                    3L, java.util.concurrent.TimeUnit.SECONDS
                )
            } catch (ignored: Throwable) {
                false
            }
            if (!headerSlotHeld) {
                respond(
                    client, 503,
                    errorJson("Bahut maang ek saath hain, thodi der ruko.")
                )
                return
            }
            client.soTimeout = 30_000
            // Kul seema bhi: soTimeout har tukde par taaza ho
            // jata hai, isliye bina-token wala local app 16
            // connection par har ~29s me 1 byte bhej kar saare
            // slot hamesha phasa sakta tha (asal request band).
            // Request padhne ki kul seema 60s hai; jawab
            // (streaming samet) isse bahar hai.
            val readDeadlineMs = System.currentTimeMillis() +
                REQUEST_READ_DEADLINE_MS
            // Header ki seema alag, chhoti (15s): bina
            // token wala local app slow header/body se
            // 16 ke 16 slot 60s tak rok kar asal chat/
            // ACP/MCP/webhook band kar sakta tha, baar-
            // baar. Asal client header turant bhejta
            // hai (MuseDoor wala hi niyam).
            val headerDeadlineMs =
                System.currentTimeMillis() +
                    HEADER_READ_DEADLINE_MS
            // Kachche byte padho: Content-Length byte me hota hai,
            // Hindi (UTF-8) body akshar gin kar padhne se atakti thi.
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLineBytes(input, client, headerDeadlineMs) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            val query = parts[1].substringAfter("?", "")

            var contentLength: Long? = null
            var chunked = false
            var authorization = ""
            var signature = ""
            var authorizationSeen = false
            var signatureSeen = false
            var headerLines = 0
            while (true) {
                // Header khatm hue bina connection kat jaye toh
                // aadhi request par kaam nahi hoga.
                val line = readLineBytes(input, client, headerDeadlineMs)
                    ?: throw HttpBadRequest(400, "Header adhoora hai.")
                if (line.isEmpty()) break
                // Header ginati seema-band: bina seema ke dheere-
                // dheere header bhejna thread ko hamesha phasa
                // sakta tha.
                if (++headerLines > MAX_HEADER_LINES) {
                    throw HttpBadRequest(400, "Header bahut zyada hain.")
                }
                val lower = line.lowercase()
                when {
                    lower.startsWith("content-length:") -> {
                        val value = line.substringAfter(":").trim()
                            .toLongOrNull()
                        // Galat/negative lambai chup-chaap 0 nahi
                        // banti; do alag lambaiyan smuggling jaal
                        // hain — dono par saaf mana.
                        if (value == null || value < 0) {
                            throw HttpBadRequest(
                                400, "Content-Length galat hai."
                            )
                        }
                        if (contentLength != null &&
                            contentLength != value
                        ) {
                            throw HttpBadRequest(
                                400, "Content-Length do baar alag hai."
                            )
                        }
                        contentLength = value
                    }
                    lower.startsWith("transfer-encoding:") -> {
                        val value = line.substringAfter(":").trim()
                            .lowercase()
                        if (value == "chunked") {
                            chunked = true
                        } else {
                            throw HttpBadRequest(
                                400, "Transfer-Encoding samajh nahi aaya."
                            )
                        }
                    }
                    lower.startsWith("authorization:") -> {
                        // Do Authorization header: dusra pehle ko
                        // chup-chaap badal deta tha (tunnel/proxy
                        // ke peeche smuggling jaal) — mana.
                        if (authorizationSeen) {
                            throw HttpBadRequest(
                                400, "Authorization do baar aaya."
                            )
                        }
                        authorizationSeen = true
                        authorization = line.substringAfter(":").trim()
                    }
                    lower.startsWith("x-hub-signature-256:") -> {
                        if (signatureSeen) {
                            throw HttpBadRequest(
                                400, "Signature do baar aaya."
                            )
                        }
                        signatureSeen = true
                        signature = line.substringAfter(":").trim()
                    }
                }
            }
            // Chunked + Content-Length ek saath = framing uljhan
            // (tunnel/proxy ke peeche smuggling) — mana.
            if (chunked && contentLength != null) {
                throw HttpBadRequest(
                    400, "Chunked aur Content-Length dono aaye."
                )
            }
            // Header pura — header slot chhodo, aage ka
            // kaam (body/turn) is seema me nahi ginta.
            headerSlotHeld = false
            headerSlots.release()
            // Token jaanch body padhne se PEHLE (chat/
            // ACP/MCP): galat-token wali slow body slot
            // nahi rokegi. WhatsApp signature ko body
            // chahiye, woh raasta waisa hi hai. Handler
            // apni jaanch phir karta hai — body padhte
            // rotate ho toh purana token aage nahi
            // badhega.
            val settings = AssistantApp.from(context).settings
            val authFail: Pair<Int, String>? = when {
                method == "POST" &&
                    (path == "/v1/chat/completions" ||
                        path == "/acp") ->
                    if (tokenMatches(
                            authorization,
                            settings.gatewayToken()
                        )
                    ) {
                        null
                    } else {
                        401 to errorJson(
                            "Token galat ya gayab hai."
                        )
                    }
                method == "POST" && path == "/mcp" -> when {
                    !settings.mcpEnabled -> 403 to errorJson(
                        "MCP band hai — Jobs screen se chalu " +
                            "karke naya MCP token dalo."
                    )
                    !tokenMatches(
                        authorization,
                        settings.mcpTokenOrBlank()
                    ) -> 401 to errorJson(
                        "Token galat ya gayab hai."
                    )
                    else -> null
                }
                else -> null
            }
            if (authFail != null) {
                respond(client, authFail.first, authFail.second)
                return
            }
            // Body sirf un raaston par padho jinhe
            // chahiye: health/verify/anjaan raaste par
            // slow body slot nahi rokegi.
            val needsBody = method == "POST" && path in setOf(
                "/v1/chat/completions", "/acp", "/mcp",
                "/whatsapp/webhook"
            )
            val isWhatsAppWebhook = method == "POST" &&
                path == "/whatsapp/webhook"
            // Signature header hi gayab/aakar-galat ho
            // toh body padhne se pehle mana (secret dala
            // ho tab): nakli slow-body slot hi nahi
            // rokegi. Asal signature jaanch body ke
            // baad WhatsAppGateway phir karta hai.
            if (isWhatsAppWebhook &&
                settings.whatsappAppSecret.isNotBlank() &&
                !whatsAppSignatureFormat.matches(
                    signature.trim()
                )
            ) {
                respond(
                    client, 403,
                    errorJson("Signature galat hai.")
                )
                return
            }
            // WhatsApp body bina-jaanch padhti hai
            // (signature ko body chahiye) — ek saath
            // sirf 3 slow-body, baaki slot asal chat/
            // ACP/MCP ke liye bache rahenge. Zyada aaye
            // toh 503, Meta dobara bhejega.
            var whatsAppSlotHeld = false
            if (isWhatsAppWebhook) {
                if (!whatsAppBodySlots.tryAcquire()) {
                    respond(
                        client, 503,
                        errorJson("Abhi nahi — dobara bhejo.")
                    )
                    return
                }
                whatsAppSlotHeld = true
            }
            // WhatsApp body ki seema 5s (Meta turant
            // bhejta hai) — 60s wali kul seema sirf
            // token-jaanche raaston ke liye hai.
            val bodyDeadlineMs = if (isWhatsAppWebhook) {
                minOf(
                    readDeadlineMs,
                    System.currentTimeMillis() + 5_000L
                )
            } else {
                readDeadlineMs
            }
            val bodyBytes = try {
                when {
                !needsBody -> ByteArray(0)
                chunked -> readChunkedBody(input, client, bodyDeadlineMs)
                contentLength == null || contentLength == 0L ->
                    ByteArray(0)
                contentLength > MAX_BODY_BYTES ->
                    // Badi body chup-chaap kaatna JSON aur
                    // WhatsApp signature dono bigadta tha.
                    throw HttpBadRequest(413, "Body bahut badi hai.")
                else -> {
                    val wanted = contentLength.toInt()
                    val buffer = ByteArray(wanted)
                    var read = 0
                    while (read < wanted) {
                        armReadTimeout(client, bodyDeadlineMs)
                        val n = input.read(buffer, read, wanted - read)
                        if (n < 0) {
                            throw HttpBadRequest(
                                400, "Body adhoori aayi."
                            )
                        }
                        read += n
                    }
                    buffer
                }
                }
            } finally {
                if (whatsAppSlotHeld) whatsAppBodySlots.release()
            }
            val body = String(bodyBytes, StandardCharsets.UTF_8)

            // Request padhte-padhte darwaza band ho gaya
            // ho toh naya turn/webhook kaam nahi uthega.
            // Jo turn pehle se chal raha hai woh is jaanch
            // ke paar hai, woh nahi katega.
            if (generation != startGeneration) {
                respond(
                    client, 503,
                    errorJson("Darwaza band ho raha hai.")
                )
                return
            }
            when {
                method == "GET" && path == "/health" ->
                    respond(client, 200, "{\"status\":\"ok\",\"port\":$PORT}")
                method == "POST" && path == "/v1/chat/completions" ->
                    chat(context, client, input, authorization, body)
                method == "POST" && path == "/acp" ->
                    acp(context, client, input, authorization, body)
                method == "POST" && path == "/mcp" ->
                    mcp(context, client, input, authorization, body)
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
                    // 200 = mil gaya, 403 = signature galat,
                    // 503 = setting adhoori/scan seema — Meta
                    // dobara bheje, message khoye nahi.
                    when (val code = WhatsAppGateway.onWebhook(
                        context, body, signature
                    )) {
                        200 -> respond(
                            client, 200, "{\"status\":\"ok\"}"
                        )
                        403 -> respond(
                            client, 403,
                            errorJson("Signature galat hai.")
                        )
                        else -> respond(
                            client, code,
                            errorJson("Abhi nahi — dobara bhejo.")
                        )
                    }
                }
                else ->
                    respond(
                        client, 404,
                        // Request line ke method/path kachche
                        // echo the — model tak jayein toh
                        // nakli bandhi hidayat (§275 andaaz).
                        errorJson(
                            "Darwaza nahi mila: " +
                                "${PromptFence.strip(method)} " +
                                PromptFence.strip(path)
                        )
                    )
            }
        } catch (bad: HttpBadRequest) {
            respond(client, bad.code, errorJson(bad.message ?: "Request galat hai."))
        } catch (ignored: Throwable) {
            // Ek kharab connection server ko nahi girayega.
        } finally {
            if (headerSlotHeld) headerSlots.release()
            finished.set(true)
            try { watchdog?.interrupt() } catch (ignored: Throwable) {}
            try {
                client.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Galat framing wali request — jawab code ke saath mana. */
    private class HttpBadRequest(val code: Int, message: String) :
        Exception(message)

    /**
     * Ek line kachche byte se (CRLF tak), seema ke saath.
     * null = line shuru hue bina saaf EOF. Seema se lambi line
     * ya beech me kata EOF framing bigad deta hai (bache byte
     * agla header/body ban jate) — isliye mana, kata jawab nahi.
     */
    /** Bachi kul seema ke hisaab se soTimeout ghatao; seema
     *  nikal gayi ho toh request mana (slow-drip jaal). */
    private fun armReadTimeout(client: Socket, deadlineMs: Long) {
        val left = deadlineMs - System.currentTimeMillis()
        if (left <= 0L) {
            throw HttpBadRequest(408, "Request bahut dheere aayi.")
        }
        client.soTimeout = left.coerceAtMost(30_000L).toInt()
            .coerceAtLeast(1)
    }

    private fun readLineBytes(
        input: BufferedInputStream,
        client: Socket,
        deadlineMs: Long
    ): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            armReadTimeout(client, deadlineMs)
            val b = input.read()
            if (b < 0) {
                if (bytes.size() == 0) return null
                throw HttpBadRequest(400, "Request beech me kat gayi.")
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                bytes.write(b)
                if (bytes.size() > MAX_LINE_BYTES) {
                    throw HttpBadRequest(400, "Ek line bahut lambi hai.")
                }
            }
        }
        return bytes.toString("UTF-8")
    }

    /**
     * Chunked body (kuch client/tunnel aise bhejte hain) —
     * kul seema wahi jo Content-Length wali body ki hai.
     * Har tukde ka aakar hex me, phir utne byte, phir CRLF;
     * 0 wale tukde ke baad trailer header seema-band.
     */
    private fun readChunkedBody(
        input: BufferedInputStream,
        client: Socket,
        deadlineMs: Long
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineBytes(input, client, deadlineMs)
                ?: throw HttpBadRequest(400, "Chunked body adhoori hai.")
            val size = sizeLine.substringBefore(";").trim()
                .toLongOrNull(16)
            if (size == null || size < 0) {
                throw HttpBadRequest(400, "Chunk ka aakar galat hai.")
            }
            if (size == 0L) {
                var trailers = 0
                while (true) {
                    val trailer =
                        readLineBytes(input, client, deadlineMs)
                        ?: throw HttpBadRequest(
                            400, "Chunked body adhoori hai."
                        )
                    if (trailer.isEmpty()) break
                    if (++trailers > MAX_HEADER_LINES) {
                        throw HttpBadRequest(
                            400, "Trailer header bahut zyada hain."
                        )
                    }
                }
                return out.toByteArray()
            }
            if (size > MAX_BODY_BYTES - out.size()) {
                throw HttpBadRequest(413, "Body bahut badi hai.")
            }
            var left = size.toInt()
            val buffer = ByteArray(minOf(left, 8192))
            while (left > 0) {
                armReadTimeout(client, deadlineMs)
                val n = input.read(buffer, 0, minOf(left, buffer.size))
                if (n < 0) {
                    throw HttpBadRequest(400, "Chunked body adhoori hai.")
                }
                out.write(buffer, 0, n)
                left -= n
            }
            // Tukde ke baad CRLF lazmi hai.
            armReadTimeout(client, deadlineMs)
            val cr = input.read()
            armReadTimeout(client, deadlineMs)
            val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) {
                throw HttpBadRequest(400, "Chunk ke baad CRLF nahi aaya.")
            }
        }
    }

    private fun chat(
        context: Context,
        client: Socket,
        input: BufferedInputStream,
        authorization: String,
        body: String
    ) {
        val app = AssistantApp.from(context)
        // Peedhi token jaanch se PEHLE pakdo: jaanch ke
        // beech rotate ho toh purana token nayi peedhi
        // ke saath aage nahi badhega.
        val epoch = com.radhe.assistant.core.SettingsStore
            .gatewayTokenEpoch
        if (!tokenMatches(authorization, app.settings.gatewayToken())) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        // §484: gehri teh wala body parse par
        // StackOverflow de sakta tha (token ke
        // baad bhi) — pehle teh jaancho.
        if (jsonTooDeep(body)) {
            respond(client, 400, errorJson("JSON galat hai."))
            return
        }
        val request = try {
            JSONObject(body)
        } catch (ignored: Throwable) {
            respond(client, 400, errorJson("JSON galat hai."))
            return
        }
        val stream = request.optBoolean("stream", false)
        val userText = try {
            val messages = request.optJSONArray("messages") ?: JSONArray()
            var last = ""
            // Aakhri 100 message scan karo — pehle 100 scan
            // karne se lambi baatcheet me purana user message
            // dohra chal jata tha, taaza wala chhoot jata tha.
            val start = maxOf(0, messages.length() - 100)
            for (i in start until messages.length()) {
                val message = messages.optJSONObject(i) ?: continue
                if (message.optString("role") == "user") {
                    last = messageText(message)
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
        // Lamba prompt chup-chaap kaat kar aadhi
        // hidayat par kaam nahi hoga — saaf mana (§397).
        if (userText.length > MAX_USER_CHARS) {
            respond(client, 413, errorJson(
                "User message bahut lamba hai " +
                    "($MAX_USER_CHARS akshar seema)."))
            return
        }
        // §415: rate budget yaha bhi, ACP ke saath
        // saajha bucket — token ek hi hai, pehle
        // ACP ki 6/min, 200/din seema is darwaze
        // se loop chala kar bypass ho jati thi.
        // Stream branch se pehle, ek hi jagah.
        if (!RateBudget.tryConsume(
                context, "acp_prompt",
                perMinute = 6, perDay = 200
            )
        ) {
            respond(client, 429, errorJson(
                "Rate seema poori ho gayi — thodi " +
                    "der baad koshish karo."))
            return
        }
        if (stream) {
            chatStreaming(context, client, input, userText, epoch)
            return
        }
        // Client beech me kat jaye toh turn rok do: pehle
        // koi likhai hoti hi nahi thi jawab tak, isliye kata
        // client ka turn poora (10 min tak) chalta, bill
        // lagta aur kataar dusre peeche wale kaamon ke liye
        // atki rehti thi. Rakhwala sirf isi request ke job
        // ko rokta hai — chat/cron ka turn kabhi nahi.
        val watch = DisconnectWatch(client, input) {
            com.radhe.assistant.core.SettingsStore
                .gatewayTokenEpoch == epoch
        }
        watch.start()
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    watch.bind(currentCoroutineContext()[Job])
                    try {
                        if (watch.disconnected.get()) {
                            throw CancellationException(
                                "Gateway client kat gaya."
                            )
                        }
                        app.agent.reply(
                            userText, origin = com.radhe.assistant.agent.TurnOrigin.ISOLATED_API,
                            storedLabel = "🔌 Gateway se: " +
                                userText.take(80)
                        ) { }
                    } finally {
                        watch.unbind()
                    }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "GatewayServer.chat", error)
            null
        } finally {
            watch.stop()
        }
        if (answer == null) {
            respond(client, 504, errorJson("Jawab samay par nahi aaya."))
            return
        }
        // Turn chalte token rotate hua ho toh jawab purane
        // token wale ko nahi jayega.
        if (com.radhe.assistant.core.SettingsStore
                .gatewayTokenEpoch != epoch
        ) {
            respond(client, 401, errorJson("Token badal gaya hai."))
            return
        }
        val payload = JSONObject()
            .put("id", "chatcmpl-local")
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", PromptFence.strip(app.settings.model))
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
     * jaye toh sirf likhai nahi rukti, turn bhi rukta hai
     * (DisconnectWatch) — pehle kata client ka turn poora
     * chalta tha, bill lagta tha aur kataar atki rehti thi.
     * Galti/timeout par error event jaakar stream band hota hai.
     */
    private fun chatStreaming(
        context: Context,
        client: Socket,
        input: BufferedInputStream,
        userText: String,
        epoch: Long
    ) {
        val app = AssistantApp.from(context)
        val out = try {
            client.getOutputStream()
        } catch (ignored: Throwable) {
            return
        }
        val watch = DisconnectWatch(client, input) {
            com.radhe.assistant.core.SettingsStore
                .gatewayTokenEpoch == epoch
        }
        val lock = Any()
        var broken = false
        fun send(payload: String) {
            synchronized(lock) {
                if (broken) return
                // Token rotate = stream yahi band, turn bhi
                // rukega (clientGone) — purana token jawab
                // ke tukde leta nahi rahega.
                if (com.radhe.assistant.core.SettingsStore
                        .gatewayTokenEpoch != epoch
                ) {
                    broken = true
                    watch.clientGone()
                    return
                }
                try {
                    out.write(payload.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                } catch (ignored: Throwable) {
                    broken = true
                    // Likhai giri matlab client gaya — turn
                    // yahi rok do, agle tukde ka intezaar nahi.
                    watch.clientGone()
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
                .put("model", PromptFence.strip(app.settings.model))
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
        // Header bhejte hi client gaya ho toh turn shuru hi
        // mat karo — pehle phir bhi poora turn chalta tha.
        if (watch.disconnected.get()) {
            return
        }
        // Tool/model ki khaamoshi me likhai hoti nahi, isliye
        // kataav sirf likhai girne se pakda nahi jata tha;
        // rakhwala padhai taraf se EOF dekh kar turn rokta hai.
        watch.start()
        // Bheje hue tukdo ka nishan (seema-band): aakhri
        // jawab me aisi line bhi ho sakti hai jo tukdo me
        // kabhi aayi hi nahi — khaali-jawab wali fallback
        // line, ya tool-seema wali note jo jawab ke aakhir
        // me judti hai. Pehle aakhri jawab yaha phenk diya
        // jata tha, isliye khaali-jawab par stream client ko
        // bilkul khaali content milta tha aur tool-seema
        // wali note gayab ho jati thi.
        val streamedText = StringBuilder()
        var streamedTotal = 0L
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    watch.bind(currentCoroutineContext()[Job])
                    try {
                        if (watch.disconnected.get()) {
                            throw CancellationException(
                                "Gateway client kat gaya."
                            )
                        }
                        app.agent.reply(
                            userText, onStatus = {}, origin = com.radhe.assistant.agent.TurnOrigin.ISOLATED_API,
                            storedLabel = "🔌 Gateway se: " +
                                userText.take(80)
                        ) { piece ->
                            if (piece.isNotEmpty()) {
                                synchronized(lock) {
                                    streamedTotal += piece.length
                                    if (streamedText.length <
                                        MAX_STREAM_TRACK_CHARS
                                    ) {
                                        streamedText.append(
                                            piece.take(
                                                MAX_STREAM_TRACK_CHARS -
                                                    streamedText.length
                                            )
                                        )
                                    }
                                }
                                send(
                                    chunk(
                                        JSONObject()
                                            .put("content", piece), null
                                    )
                                )
                            }
                        }
                    } finally {
                        watch.unbind()
                    }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "GatewayServer.chatStreaming", error)
            null
        } finally {
            watch.stop()
        }
        if (answer == null) {
            send("data: " + errorJson("Jawab samay par nahi aaya.") + "\n\n")
        } else {
            // Aakhri jawab ka woh hissa jo tukdo me gaya hi
            // nahi, ab bhej do: kuch gaya hi na ho toh poora
            // jawab, bheja hissa aakhri jawab ki shuruaat ho
            // toh sirf bacha hissa. Bheja hissa aakhri jawab
            // se alag ho (safai me kata jawab) toh wapas
            // lena mumkin nahi — waisa hi chhodo, dohra
            // hissa mat bhejo. Seema se lamba bheja hissa
            // jaanch me nahi aata (nishan seema-band hai).
            val sentPrefix: String
            val sentTotal: Long
            synchronized(lock) {
                sentPrefix = streamedText.toString()
                sentTotal = streamedTotal
            }
            val missing = when {
                sentTotal == 0L -> answer
                sentTotal <= MAX_STREAM_TRACK_CHARS &&
                    answer.length > sentPrefix.length &&
                    answer.startsWith(sentPrefix) ->
                    answer.substring(sentPrefix.length)
                else -> ""
            }
            if (missing.isNotEmpty()) {
                send(
                    chunk(
                        JSONObject().put("content", missing), null
                    )
                )
            }
            send(chunk(JSONObject(), "stop"))
        }
        send("data: [DONE]\n\n")
    }

    /** ACP bridge (JSON-RPC) — token wahi jo chat darwaze ka hai. */
    private fun acp(
        context: Context,
        client: Socket,
        input: BufferedInputStream,
        authorization: String,
        body: String
    ) {
        val epoch = com.radhe.assistant.core.SettingsStore
            .gatewayTokenEpoch
        if (!tokenMatches(
                authorization,
                AssistantApp.from(context).settings.gatewayToken()
            )
        ) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        // session/prompt ka turn bhi client katne par ruke —
        // AcpBridge turn ka job yaha deta hai, rakhwala sirf
        // usi ko rokta hai. Chhote tareeke (ping/initialize)
        // par job bandhta hi nahi, koi asar nahi.
        val watch = DisconnectWatch(client, input) {
            com.radhe.assistant.core.SettingsStore
                .gatewayTokenEpoch == epoch
        }
        watch.start()
        val reply = try {
            AcpBridge.handle(context, body) { job ->
                if (job == null) watch.unbind() else watch.bind(job)
            }
        } finally {
            watch.stop()
        }
        if (com.radhe.assistant.core.SettingsStore
                .gatewayTokenEpoch != epoch
        ) {
            respond(client, 401, errorJson("Token badal gaya hai."))
            return
        }
        respond(client, 200, reply)
    }

    /** MCP server darwaza (JSON-RPC) — §382: alag token,
     *  pehle se band. Chat/ACP wala gateway token yaha
     *  nahi chalega, MCP token waha nahi chalega. */
    private fun mcp(
        context: Context,
        client: Socket,
        input: BufferedInputStream,
        authorization: String,
        body: String
    ) {
        val settings = AssistantApp.from(context).settings
        // Band haalat me har token par ek hi jawab —
        // token-oracle nahi banta, aur purane client ko
        // wajah saaf dikhti hai ki chalu kahan se hoga.
        if (!settings.mcpEnabled) {
            respond(
                client, 403,
                errorJson(
                    "MCP band hai — Jobs screen se chalu " +
                        "karke naya MCP token dalo."
                )
            )
            return
        }
        val epoch = com.radhe.assistant.core.SettingsStore
            .mcpTokenEpoch
        if (!tokenMatches(
                authorization,
                settings.mcpTokenOrBlank()
            )
        ) {
            respond(client, 401, errorJson("Token galat ya gayab hai."))
            return
        }
        // tools/call bhi client katne par ruke — endpoint
        // call ka job yaha deta hai, rakhwala sirf usi ko
        // rokta hai (anumati intezaar samet). Pehle kata
        // client ka tool poora chalta tha, anumati dabba
        // gayab client ke liye khula rehta tha aur
        // connection jagah atki rehti thi. Chhote tareeke
        // (ping/initialize/tools/list) par job bandhta hi
        // nahi, koi asar nahi.
        val watch = DisconnectWatch(client, input) {
            settings.mcpEnabled &&
                com.radhe.assistant.core.SettingsStore
                    .mcpTokenEpoch == epoch
        }
        watch.start()
        val reply = try {
            com.radhe.assistant.mcp.McpServerEndpoint
                .handle(
                    context, body,
                    stillValid = {
                        settings.mcpEnabled &&
                            com.radhe.assistant.core
                                .SettingsStore
                                .mcpTokenEpoch == epoch
                    }
                ) { job ->
                    if (job == null) watch.unbind() else watch.bind(job)
                }
        } finally {
            watch.stop()
        }
        if (!settings.mcpEnabled ||
            com.radhe.assistant.core.SettingsStore
                .mcpTokenEpoch != epoch
        ) {
            respond(client, 401, errorJson("Token badal gaya hai."))
            return
        }
        // Notification par khaali jawab (202 jaisa vyavhaar).
        respond(client, if (reply.isEmpty()) 202 else 200, reply)
    }

    /**
     * Ek message ka text: content saada string bhi ho sakta
     * hai aur OpenAI aakar ke tukdo ki suchi bhi
     * ([{"type":"text","text":"..."}]). Suchi ko kachcha JSON
     * bankar agent tak jana galat tha; null content "null"
     * shabd bhi nahi banna chahiye. Tasveer wale tukde yaha
     * nahi padhe jate (gateway text darwaza hai).
     */
    internal fun messageText(message: JSONObject): String {
        val content = message.opt("content") ?: return ""
        if (content is String) return content
        if (content !is JSONArray) return ""
        val out = StringBuilder()
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            val type = part.optString("type")
            if (type == "text" || type == "input_text") {
                if (out.isNotEmpty()) out.append("\n")
                out.append(part.optString("text"))
                if (out.length > MAX_USER_CHARS) break
            }
        }
        return out.toString()
    }

    private fun errorJson(message: String): String =
        JSONObject().put(
            "error", JSONObject().put("message", message)
        ).toString()

    private fun respond(client: Socket, code: Int, json: String) {
        try {
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            val reason = when (code) {
                200 -> "OK"
                202 -> "Accepted"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                408 -> "Request Timeout"
                413 -> "Payload Too Large"
                503 -> "Service Unavailable"
                504 -> "Gateway Timeout"
                else -> "OK"
            }
            val head = "HTTP/1.1 $code $reason\r\n" +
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

    /**
     * Client kataav rakhwala: request poori padh lene ke baad
     * client ko kuch bhejna nahi hota (Connection: close, ek
     * request ek connection), isliye padhai taraf EOF/reset
     * matlab client gaya. Us pal sirf isi request ka turn
     * job rukta hai — saamne wala chat, cron ya dusra gateway
     * turn kabhi nahi. Kataav turn shuru hone se pehle ho
     * jaye toh bind() par hi cancel lag jata hai, turn kataar
     * me ghusta hi nahi. Kataar me intezaar karta turn bhi
     * yahi se rukta hai, taala/kataar dusro ke liye khulta hai.
     *
     * Imaandar seema: aadha-band (shutdownOutput karke jawab
     * padhne wala) client bhi EOF deta hai aur kata mana
     * jayega — Content-Length wali framing me aadha-band
     * karne ki zaroorat nahi padti aur aam HTTP client
     * (curl/OpenAI SDK/ACP editor) aisa karte nahi.
     */
    private class DisconnectWatch(
        private val client: Socket,
        private val input: BufferedInputStream,
        // Token peedhi jaanch: rotate/revoke par
        // chalta turn turant ruke — pehle sirf jawab
        // rukta tha, turn/tool 10 minute tak chalta
        // rehta tha (kharcha + asar). MuseDoor
        // epoch-poll wala hi niyam.
        private val stillValid: () -> Boolean = { true }
    ) {
        val disconnected =
            java.util.concurrent.atomic.AtomicBoolean(false)

        private val turnJob =
            java.util.concurrent.atomic.AtomicReference<Job?>(null)

        @Volatile
        private var stopped = false

        fun start() {
            try {
                Thread {
                    var extra = 0
                    while (!stopped) {
                        if (!stillValid()) {
                            clientGone()
                            return@Thread
                        }
                        try {
                            client.soTimeout = WATCH_POLL_MS
                            val buf = ByteArray(8192)
                            val n = input.read(buf)
                            if (n < 0) {
                                clientGone()
                                return@Thread
                            }
                            // Request ke baad aaya kachra
                            // seema tak phenko. Seema paar
                            // ho toh rakhwala marne ke
                            // bajaye turn hi rukega —
                            // pehle 64KB junk ke baad token
                            // rotate/disconnect turn ko
                            // rok hi nahi pata tha (§397).
                            extra += n
                            if (extra > MAX_EXTRA_BYTES) {
                                clientGone()
                                return@Thread
                            }
                        } catch (timeout: java.net.SocketTimeoutException) {
                            // Client zinda hai, phir jaancho.
                            // Token rotate bhi yahi pakda
                            // jayega (1s ke andar).
                            if (!stillValid()) {
                                clientGone()
                                return@Thread
                            }
                        } catch (ignored: Throwable) {
                            // Reset = client gaya. Apna band
                            // kiya socket ho toh stopped pehle
                            // se true hoga, chup raho.
                            if (!stopped) clientGone()
                            return@Thread
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "gateway-disconnect-watch"
                    start()
                }
            } catch (ignored: Throwable) {
                // Rakhwala thread na uthe (memory dabav) toh
                // turn purane bartav par chalega — likhai
                // girne par streaming phir bhi rukegi, aur
                // connection watchdog seema waisi hi hai.
            }
        }

        /** Chal raha turn job bandho; client pehle hi gaya
         *  ho toh yahi cancel kar do. */
        fun bind(job: Job?) {
            turnJob.set(job)
            if (!stillValid()) clientGone()
            if (disconnected.get()) {
                try {
                    job?.cancel()
                } catch (ignored: Throwable) {
                }
            }
        }

        fun unbind() {
            turnJob.set(null)
        }

        /** Client gaya: nishan lagao, bandha turn roko. */
        fun clientGone() {
            if (disconnected.compareAndSet(false, true)) {
                try {
                    turnJob.get()?.cancel()
                } catch (ignored: Throwable) {
                }
            }
        }

        fun stop() {
            // Thread padhai me atka ho toh soTimeout (1s) par
            // jaag kar stopped dekh lega, ya handle() ke
            // socket band karne par gir kar chup rahega.
            stopped = true
        }

        private companion object {
            const val WATCH_POLL_MS = 1_000
            const val MAX_EXTRA_BYTES = 65_536
        }
    }

    /** Token tulna samay se rahasya na khule (constant-time). */
    private fun tokenMatches(authorization: String, token: String): Boolean {
        if (token.isEmpty()) return false
        // Auth scheme ka naam case-insensitive hota hai
        // (RFC 7235) — "bearer <token>" bhejne wala sahi
        // client pehle 401 khata tha. Token ki tulna phir
        // bhi constant-time hi hai.
        val split = authorization.indexOf(' ')
        if (split <= 0) return false
        if (!authorization.substring(0, split)
                .equals("Bearer", ignoreCase = true)
        ) {
            return false
        }
        val given = authorization.substring(split + 1).trim()
        return java.security.MessageDigest.isEqual(
            given.toByteArray(StandardCharsets.UTF_8),
            token.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private const val MAX_BODY_BYTES = 200_000
    private const val MAX_USER_CHARS = 32_000
    // Streaming me bheje tukdo ka nishan itna hi rakho —
    // aakhri jawab se milan ke liye kaafi hai, lamba jawab
    // memory me dohra nahi rakha jayega.
    private const val MAX_STREAM_TRACK_CHARS = 64_000
    private const val MAX_LINE_BYTES = 8192
    private const val MAX_HEADER_LINES = 64
    private const val MAX_CONNECTIONS = 16
    private const val MAX_ACCEPT_FAILS = 20
    private const val REQUEST_READ_DEADLINE_MS = 60_000L
    private const val HEADER_READ_DEADLINE_MS = 15_000L
    // Padhai (60s) + sabse lamba turn (10 min) + likhai
    // ki chhoot — isse aage connection watchdog band karega.
    private const val CONNECTION_DEADLINE_MS = 12 * 60_000L

    private val connectionSlots =
        java.util.concurrent.Semaphore(MAX_CONNECTIONS)
    // Header-phase ek saath 8 se zyada nahi (kul 16 me
    // se) — slow-header bheed seema-band rahegi.
    private val headerSlots =
        java.util.concurrent.Semaphore(8)
    // Bina-jaanch WhatsApp body ek saath sirf 5 (§399: 3 slow-body asal webhook ko 503 me atka dete the).
    private val whatsAppBodySlots =
        java.util.concurrent.Semaphore(5)
    // Meta ka signature aakar: sha256=<64 hex>.
    private val whatsAppSignatureFormat =
        Regex("sha256=[0-9a-fA-F]{64}")
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
