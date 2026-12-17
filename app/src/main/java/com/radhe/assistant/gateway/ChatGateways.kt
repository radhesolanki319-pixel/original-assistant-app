package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discord + Slack darwaze (Phase 6 ke bache hisse).
 *
 * Dono REST polling se chalte hain — phone par koi public server
 * ya webhook nahi chahiye. Ek chuna hua channel hi padha jata
 * hai. Suraksha Telegram wali hi hai:
 * - Bot token Keystore tijori me, kabhi log nahi hota.
 * - Pehle pairing: Settings ka 6-ank code us channel me
 *   "/pair CODE" bhejne wala malik banta hai, code badal jata hai.
 * - Malik ke alawa har kisi ko chup-chaap ignore.
 * - Khatarnak tool peeche anumati handler na hone se apne aap
 *   mana — bina dekhe khatarnak kaam kabhi nahi.
 * - Pehli baar chalne par purane message nahi padhe jate (sirf
 *   nishan lag jata hai) — purani baat par dohra jawab nahi.
 * - Har kadam Throwable jaal me; thread app kabhi nahi girayega.
 *
 * Discord note: bot ke liye Developer Portal me "Message Content
 * Intent" chalu karna padega, warna message ka text khaali
 * aayega. Slack note: bot ko channel me bulana padega aur
 * channels:history + chat:write anumati chahiye.
 */

private val JSON_MEDIA = "application/json".toMediaType()
private const val TURN_TIMEOUT_MS = 10 * 60_000L

/**
 * Message ki pehchan asal aakar ki hai kya. Kharab jawab
 * (proxy/tunnel ki gadbad, aadha JSON) me id khaali ya
 * ank-na-ho toh woh cursor me likh jata tha: Discord par
 * after=abc har agla fetch 400 par gira kar darwaza hamesha
 * ke liye band kar deta tha, Slack par oldest=abc wahi
 * karta tha. Khaali id wala message cursor aage badhata hi
 * nahi tha, isliye wahi message har chakkar (6 second)
 * dohra turn chalata rehta tha. Aisa message chhod do —
 * turn bhi nahi, cursor bhi nahi.
 */
private fun validDiscordId(id: String): Boolean =
    (id.toLongOrNull() ?: 0L) > 0L

private fun validSlackTs(ts: String): Boolean =
    ts.matches(Regex("[0-9]{1,20}(\\.[0-9]{1,20})?"))

private fun newHttp(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    // Kul seema: slow-drip server har tukde par
    // readTimeout taaza karke call phansa nahi sakta.
    .callTimeout(45, TimeUnit.SECONDS)
    // Redirect band: Discord/Slack bot token ghuma kar
    // dusre host par nahi jayega.
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/** Agent se jawab — Telegram darwaze wala hi tareeka. */
private fun agentAnswer(context: Context, source: String, text: String): String =
    try {
        runBlocking {
            withTimeoutOrNull(TURN_TIMEOUT_MS) {
                AssistantApp.from(context).agent.reply(
                    "[$source se] $text\n" +
                        "(Jawab saaf, chhota rakho. Khatarnak tool " +
                        "peeche nahi chalega.)",
                    background = true,
                    storedLabel = "📩 $source se: " +
                        text.replace(
                            Regex("\\s+"), " "
                        ).trim().let {
                            BoundedRead.takeSafe(it, 80)
                        }
                ) { }
            }
        } ?: "Jawab me der ho gayi (10 minute seema). Phir koshish karo."
    } catch (error: CancellationException) {
        // Chat turn ne peeche wala turn roka (chal raha
        // ho ya kataar me) — yeh crash nahi hai, crash
        // record me nahi jayega; imaandar wajah jayegi.
        "Main abhi chat me busy hu — thodi der me phir bolo."
    } catch (error: Throwable) {
        CrashRecorder.record(context, "$source.reply", error)
        com.radhe.assistant.agent.JennaPersona
            .errorLine(error.message)
    }

object DiscordGateway {

    private val running = AtomicBoolean(false)
    @Volatile private var lastError: String = ""
    @Volatile private var lastFailKind: FailKind = FailKind.TRANSIENT
    @Volatile private var botUserId: String = ""
    private val failWatch = GatewayFailWatch("Discord")
    @Volatile private var lastSendFailKind: FailKind =
        FailKind.TRANSIENT

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            settings.discordBotToken.isBlank() ||
                !settings.discordChannelId
                    .matches(Regex("[0-9]{5,25}")) ->
                "Discord: band (Settings me token + channel id dalo)"
            failWatch.isFailing() ->
                "Discord: atka hai ($lastError)"
            failWatch.isSendFailing() ->
                "Discord: jawab bhejna atka hai"
            settings.discordOwnerId.isBlank() ->
                "Discord: token hai, pairing baki hai"
            running.get() -> {
                val pending = ReplyOutbox.pendingCount(context, "discord")
                if (pending > 0) {
                    "Discord: chalu, $pending jawab bhejna baki hai"
                } else {
                    "Discord: chalu, malik juda hai"
                }
            }
            lastError.isNotBlank() -> "Discord: atka hai ($lastError)"
            else -> "Discord: shuru ho raha hai"
        }
    } catch (ignored: Throwable) {
        "Discord: haal maloom nahi"
    }

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        try {
            Thread {
                try {
                    pollLoop(appContext)
                } catch (error: Throwable) {
                    CrashRecorder.record(appContext, "DiscordGateway", error)
                } finally {
                    running.set(false)
                }
            }.apply { isDaemon = true; name = "discord-gateway"; start() }
        } catch (ignored: Throwable) {
            // Thread na uthe toh daawa kholo — warna running
            // hamesha true rehta aur rakhwala darwaza kabhi
            // dobara utha hi nahi pata tha.
            running.set(false)
        }
    }

    private fun pollLoop(context: Context) {
        val settings = AssistantApp.from(context).settings
        val http = newHttp()
        var backoffMs = 2_000L
        while (true) {
            try {
                val token = settings.discordBotToken
                val channel = settings.discordChannelId
                // Channel id pate me seedha judta hai —
                // "../" ya "#" wala id bot token ko dusre
                // Discord raaste par le ja sakta tha
                // (WhatsApp phone id wala hi jaal). Sirf
                // ank wala snowflake chalega.
                if (token.isBlank() ||
                    !channel.matches(Regex("[0-9]{5,25}"))
                ) {
                    failWatch.onSuccess()
                    failWatch.onSendReset()
                    lastError = ""
                    Thread.sleep(15_000L)
                    continue
                }
                if (failWatch.onConfig(token + "|" + channel)) {
                    backoffMs = 2_000L
                    botUserId = ""
                }
                if (botUserId.isBlank()) {
                    val me = get(http, token, "users/@me")
                    botUserId = me?.optString("id", "") ?: ""
                }
                flushOutbox(context, http, token, channel)
                lastFailKind = FailKind.TRANSIENT
                val last = settings.discordLastMessageId
                // Khaali channel par pehli jaanch ke baad
                // cursor khaali rehta hai par jaanch ho chuki
                // hoti hai — uske baad aaya har message naya
                // hai, "purani baat" nahi.
                val baselineDone = settings.discordBaselineDone
                // limit=20 par 20-se-zyada naye message kho jate
                // the (cursor naye par kud jata, beech wale gayab).
                // Ab 100 ke panne before= se peeche tak jodte hain
                // jab tak purana nishan na mil jaye (adhiktam
                // 10 panne = 1000 message; usse bada backlog ho
                // toh beech ka hissa chhoot sakta hai).
                val collected = mutableListOf<JSONObject>()
                var beforeId: String? = null
                var fetchFailed = false
                var pages = 0
                while (pages < 10) {
                    // Discord me after/before ek saath mana hai
                    // (mutually exclusive) — pehla panna after=
                    // se, uske baad ke sirf before= se. Dono
                    // saath bhejne par dusra panna invalid tha
                    // aur 100+ backlog par darwaza atak jata tha.
                    val path = "channels/$channel/messages?limit=100" +
                        when {
                            beforeId != null -> "&before=$beforeId"
                            last.isNotBlank() -> "&after=$last"
                            else -> ""
                        }
                    val raw = getRaw(http, token, path)
                    if (raw == null) {
                        fetchFailed = true
                        break
                    }
                    val batch = JSONArray(raw)
                    val batchList = (0 until batch.length())
                        .mapNotNull { batch.optJSONObject(it) }
                    if (batchList.isEmpty()) break
                    // before= wala panna purane nishan se peeche
                    // ke message bhi la sakta hai — woh dohra
                    // turn nahi chalenge, yahi chhod do. Poora
                    // panna purana ho toh aage panne bekaar hain.
                    val lastId = last.toLongOrNull() ?: 0L
                    val freshBatch = if (last.isBlank()) batchList
                    else batchList.filter {
                        (it.optString("id", "0").toLongOrNull() ?: 0L) > lastId
                    }
                    if (freshBatch.isEmpty()) break
                    collected.addAll(freshBatch)
                    pages++
                    // Jaanch se pehle sirf taaza panna kaafi
                    // hai (purani baat chhodni hai); jaanch
                    // ke baad khaali cursor par bhi panne
                    // jodo, warna 100 se zyada naye message
                    // me sabse purane kho jayenge.
                    if (batchList.size < 100 ||
                        (last.isBlank() && !baselineDone)
                    ) break
                    val oldest = batchList.minOfOrNull {
                        it.optString("id", "0").toLongOrNull() ?: 0L
                    } ?: 0L
                    if (oldest <= (last.toLongOrNull() ?: 0L)) break
                    beforeId = oldest.toString()
                }
                if (fetchFailed) {
                    // Beech ka panna fail: aadha backlog chalaya
                    // toh cursor kud kar bache message kho dega —
                    // poora dobara laao, backoff ke saath.
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    failWatch.onFailure(context, lastFailKind)
                    try {
                        Thread.sleep(backoffMs)
                    } catch (ignored: Throwable) {
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                backoffMs = 2_000L
                lastError = ""
                failWatch.onSuccess()
                run {
                    // Discord naye-se-purana deta hai; purane se
                    // naye ki taraf chalo taaki kram sahi rahe.
                    val sorted = collected
                        .distinctBy { it.optString("id", "") }
                        .sortedBy { it.optString("id", "0").toLongOrNull() ?: 0L }
                    if (last.isBlank() && !baselineDone) {
                        // Pehli baar: purani baat par jawab nahi,
                        // sirf aakhri nishan laga do. Channel
                        // khaali ho toh cursor khaali rahega,
                        // par jaanch ka nishan lag jayega —
                        // warna malik ka pehla message ("/pair
                        // CODE") bhi purani baat samajh kar
                        // chhod diya jata tha.
                        // Nishan sirf asal id par: aakhri
                        // message ki id kharab ho toh peeche
                        // ki asal id hi nishan hai, warna
                        // cursor zehreela ho jata tha.
                        val baselineId =
                            sorted.lastOrNull {
                                validDiscordId(
                                    it.optString("id", "")
                                )
                            }?.optString("id", "") ?: ""
                        // Fetch chalte token/channel badla
                        // ho toh Settings ka reset (cursor
                        // khaali + jaanch saaf) purane
                        // channel ke nishan se nahi kuchlega.
                        val configCurrent =
                            settings.discordBotToken == token &&
                                settings.discordChannelId == channel
                        if (configCurrent &&
                            baselineId.isNotBlank()) {
                            settings.discordLastMessageId =
                                baselineId
                        }
                        // Jaanch ka nishan hamesha: asal id
                        // wala nishan upar lag chuka hai, aur
                        // kharab-id wale message agle chakkar
                        // me bhi bina turn chhod diye jate
                        // hain — purani baat dohra nahi
                        // chalegi. Pehle aakhri id khaali ho
                        // toh nishan lagta hi nahi tha aur
                        // asal message bhi baseline me atke
                        // rehte the.
                        if (configCurrent) {
                            settings.discordBaselineDone = true
                        }
                    } else {
                        for (message in sorted) {
                            // Kharab id: turn bhi nahi, cursor
                            // bhi nahi (upar validDiscordId
                            // wali wajah). Baad ke asal
                            // message cursor ko iske paar le
                            // jayenge.
                            if (!validDiscordId(
                                    message.optString("id", "")
                                )
                            ) {
                                continue
                            }
                            var consumed = true
                            try {
                                consumed = handle(
                                    context, http, token, channel, message
                                )
                            } catch (error: Throwable) {
                                CrashRecorder.record(
                                    context, "DiscordGateway.handle", error
                                )
                            }
                            // Cursor handle ke baad (Telegram
                            // wala niyam): beech me app mare
                            // toh message dobara aayega,
                            // khoyega nahi. Jawab bhejna aur
                            // outbox me rakhna dono fail ho toh
                            // cursor rukta hai, batch bhi.
                            if (consumed) {
                                // Khaali id cursor ko khaali
                                // karke poora batch dohra
                                // chala deta tha — sirf asal
                                // id par hi aage badho.
                                val mid =
                                    message.optString("id", "")
                                // Turn chalte token/channel
                                // badla ho toh purana cursor
                                // Settings ke reset ko nahi
                                // kuchlega — warna naye
                                // channel ke message chhoot
                                // jate the.
                                if (mid.isNotBlank() &&
                                    settings.discordBotToken ==
                                        token &&
                                    settings.discordChannelId ==
                                        channel
                                ) {
                                    settings.discordLastMessageId =
                                        mid
                                }
                            } else {
                                lastError = "jawab bhejna/rakhna fail"
                                break
                            }
                        }
                    }
                }
                Thread.sleep(6_000L)
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                if (error !is InterruptedException) {
                    failWatch.onFailure(context, FailKind.TRANSIENT)
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (ignored: Throwable) {
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    /** true = khatam (cursor aage); false = jawab bhejna
     *  aur outbox me rakhna dono fail, cursor ruke. */
    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject
    ): Boolean {
        val author = message.optJSONObject("author") ?: return true
        val authorId = author.optString("id", "")
        if (authorId.isBlank() || authorId == botUserId) return true
        if (author.optBoolean("bot", false)) return true
        val text = message.optString("content", "").trim()
            .let {
                BoundedRead.takeSafe(
                    it, BoundedRead.MAX_GATEWAY_IN_CHARS
                )
            }
        if (text.isBlank()) return true

        val settings = AssistantApp.from(context).settings
        // Batch chalte token/channel badal gaya ho toh
        // purane channel ka message turn bhi nahi chalega
        // (jawab pehle se rukta tha, turn ke asar nahi);
        // pairing ki galat koshish naye config ki rok me
        // bhi nahi ginegi.
        if (settings.discordBotToken != token ||
            settings.discordChannelId != channel
        ) {
            return true
        }
        val owner = settings.discordOwnerId
        if (owner.isBlank()) {
            // Rok per-sender hai (PairingGuard, Telegram
            // wala hi niyam): ajnabi ki galat koshishon se
            // malik ka darwaza band nahi hoga. Purani
            // global rok sirf saaf karne ke liye best-
            // effort, uska natija sahi code nahi rokega.
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                PairingGuard.tryPair(
                    context, "discord", authorId,
                    code, settings.discordPairCode()
                ) &&
                // Beech me token/channel/code badla ho toh
                // purani pairing naye par nahi chadhegi.
                settings.discordBotToken == token &&
                settings.discordChannelId == channel &&
                settings.discordPairCode() == code
            ) {
                try {
                    settings.tryDiscordPair(code)
                } catch (ignored: Throwable) {
                }
                settings.discordOwnerId = authorId
                settings.rotateDiscordPairCode()
                send(context, http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.")
            }
            return true
        }
        if (authorId != owner) return true // ajnabi: chup
        if (text == "/start" || text == "/help") {
            send(context, http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.")
            return true
        }
        return send(
            context, http, token, channel,
            agentAnswer(context, "Discord", text)
        )
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail.
     * Discord seema 2000 akshar — lambe jawab tukdo me,
     * pehla fail ruk jata hai (kram nahi tootega).
     */
    private fun send(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        text: String
    ): Boolean {
        // Turn chalte token/channel badal gaya ho toh
        // jawab purane channel me nahi jayega (waha ke
        // baaki sadasya padh sakte the) — khatam maano,
        // jawab chat me hai hi.
        val settings = AssistantApp.from(context).settings
        if (settings.discordBotToken != token ||
            settings.discordChannelId != channel
        ) {
            return true
        }
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        val remaining = sendChunks(context, http, token, channel, clean)
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, lastSendFailKind)
        lastError = "jawab bhejna fail, dobara koshish hogi"
        return ReplyOutbox.enqueue(
            context, "discord", channel,
            ReplyOutbox.guardOf(token, channel), remaining
        )
    }

    /** null = sab gaya, warna bacha hua text. Har tukde
     *  se pehle config jaanch: tukdo ke beech token/
     *  channel badle toh bache tukde purane channel me
     *  nahi jayenge (send() ki shuru wali jaanch akele
     *  kaafi nahi thi). */
    private fun sendChunks(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        clean: String
    ): String? {
        val settings = AssistantApp.from(context).settings
        var start = 0
        while (start < clean.length) {
            if (settings.discordBotToken != token ||
                settings.discordChannelId != channel
            ) {
                lastSendFailKind = FailKind.TRANSIENT
                return clean.substring(start)
            }
            val end = BoundedRead.chunkEnd(clean, start, 1900)
            val body = JSONObject()
                .put("content", clean.substring(start, end))
            val request = Request.Builder()
                .url("https://discord.com/api/v10/channels/$channel/messages")
                .header("Authorization", "Bot $token")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
            val ok = try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastError = if (response.code == 429) {
                            "rate limit"
                        } else {
                            "HTTP ${response.code}"
                        }
                        // Likhna band (403) / channel gaya
                        // (404) padhne ke safal hone par bhi
                        // pakki galti hai.
                        lastSendFailKind = if (
                            response.code == 401 ||
                            response.code == 403 ||
                            response.code == 404
                        ) {
                            FailKind.AUTH
                        } else {
                            FailKind.TRANSIENT
                        }
                    }
                    response.isSuccessful
                }
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                lastSendFailKind = FailKind.TRANSIENT
                false
            }
            if (!ok) return clean.substring(start)
            start = end
        }
        return null
    }

    /** Outbox ke bache jawab phir bhejo (ek chakkar me 3). */
    private fun flushOutbox(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String
    ) {
        try {
            val guard = ReplyOutbox.guardOf(token, channel)
            var anySent = false
            var anyFailed = false
            val settings = AssistantApp.from(context).settings
            for (entry in ReplyOutbox.due(context, "discord", guard).take(3)) {
                if (settings.discordBotToken != token ||
                    settings.discordChannelId != channel
                ) {
                    break
                }
                val remaining =
                    sendChunks(context, http, token, channel, entry.text)
                if (remaining == null) {
                    anySent = true
                    ReplyOutbox.remove(context, entry.id)
                } else {
                    anyFailed = true
                    ReplyOutbox.defer(context, entry.id, remaining)
                }
            }
            if (anySent) failWatch.onSendSuccess(context)
            else if (anyFailed) {
                failWatch.onSendFailure(context, lastSendFailKind)
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun get(http: OkHttpClient, token: String, path: String): JSONObject? {
        val raw = getRaw(http, token, path) ?: return null
        return try {
            JSONObject(raw)
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun getRaw(http: OkHttpClient, token: String, path: String): String? {
        val request = Request.Builder()
            .url("https://discord.com/api/v10/$path")
            .header("Authorization", "Bot $token")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 429) {
                // Rate limit: Discord jitna kahe utna ruko.
                val retry = try {
                    JSONObject(BoundedRead.text(response.body, 65_536))
                        .optDouble("retry_after", 5.0)
                } catch (ignored: Throwable) {
                    5.0
                }
                lastError = "rate limit"
                lastFailKind = FailKind.TRANSIENT
                Thread.sleep((retry * 1000).toLong().coerceIn(1_000L, 60_000L))
                return null
            }
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                // 401 token galat, 403 pahunch nahi,
                // 404 channel galat — khud theek nahi honge.
                lastFailKind = if (response.code == 401 ||
                    response.code == 403 || response.code == 404
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            return BoundedRead.text(response.body, 4_000_000)
        }
    }
}

object SlackGateway {

    private val running = AtomicBoolean(false)
    @Volatile private var lastError: String = ""
    @Volatile private var lastFailKind: FailKind = FailKind.TRANSIENT
    @Volatile private var botUserId: String = ""
    private val failWatch = GatewayFailWatch("Slack")
    @Volatile private var lastSendFailKind: FailKind =
        FailKind.TRANSIENT

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            settings.slackBotToken.isBlank() ||
                settings.slackChannelId.isBlank() ->
                "Slack: band (Settings me token + channel id dalo)"
            failWatch.isFailing() ->
                "Slack: atka hai ($lastError)"
            failWatch.isSendFailing() ->
                "Slack: jawab bhejna atka hai"
            settings.slackOwnerId.isBlank() ->
                "Slack: token hai, pairing baki hai"
            running.get() -> {
                val pending = ReplyOutbox.pendingCount(context, "slack")
                if (pending > 0) {
                    "Slack: chalu, $pending jawab bhejna baki hai"
                } else {
                    "Slack: chalu, malik juda hai"
                }
            }
            lastError.isNotBlank() -> "Slack: atka hai ($lastError)"
            else -> "Slack: shuru ho raha hai"
        }
    } catch (ignored: Throwable) {
        "Slack: haal maloom nahi"
    }

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        try {
            Thread {
                try {
                    pollLoop(appContext)
                } catch (error: Throwable) {
                    CrashRecorder.record(appContext, "SlackGateway", error)
                } finally {
                    running.set(false)
                }
            }.apply { isDaemon = true; name = "slack-gateway"; start() }
        } catch (ignored: Throwable) {
            // Thread na uthe toh daawa kholo — warna running
            // hamesha true rehta aur rakhwala darwaza kabhi
            // dobara utha hi nahi pata tha.
            running.set(false)
        }
    }

    private fun pollLoop(context: Context) {
        val settings = AssistantApp.from(context).settings
        val http = newHttp()
        var backoffMs = 2_000L
        while (true) {
            try {
                val token = settings.slackBotToken
                val channel = settings.slackChannelId
                if (token.isBlank() || channel.isBlank()) {
                    failWatch.onSuccess()
                    failWatch.onSendReset()
                    lastError = ""
                    Thread.sleep(15_000L)
                    continue
                }
                if (failWatch.onConfig(token + "|" + channel)) {
                    backoffMs = 2_000L
                    botUserId = ""
                }
                if (botUserId.isBlank()) {
                    val me = call(http, token, "auth.test", JSONObject())
                    botUserId = me?.optString("user_id", "") ?: ""
                }
                flushOutbox(context, http, token, channel)
                lastFailKind = FailKind.TRANSIENT
                val last = settings.slackLastTs
                // Discord wala hi niyam: khaali channel ki
                // pehli jaanch ke baad aaya message naya hai.
                val baselineDone = settings.slackBaselineDone
                // limit=20 par 20-se-zyada naye message kho jate
                // the. Ab 100 ke panne next_cursor se peeche tak
                // (adhiktam 10 panne = 1000; usse bada backlog ho
                // toh beech ka hissa chhoot sakta hai).
                val collected = mutableListOf<JSONObject>()
                var cursor: String? = null
                var fetchFailed = false
                var pages = 0
                while (pages < 10) {
                    val params = JSONObject()
                        .put("channel", channel)
                        .put("limit", 100)
                    if (last.isNotBlank()) {
                        params.put("oldest", last).put("inclusive", false)
                    }
                    if (cursor != null) params.put("cursor", cursor)
                    val result = call(http, token, "conversations.history", params)
                    if (result == null) {
                        fetchFailed = true
                        break
                    }
                    val batch = result.optJSONArray("messages")
                    if (batch != null) {
                        for (i in 0 until batch.length()) {
                            batch.optJSONObject(i)?.let { collected.add(it) }
                        }
                    }
                    pages++
                    if ((last.isBlank() && !baselineDone) ||
                        !result.optBoolean("has_more", false)
                    ) {
                        break
                    }
                    cursor = result.optJSONObject("response_metadata")
                        ?.optString("next_cursor", "")
                        ?.takeIf { it.isNotBlank() } ?: break
                }
                if (fetchFailed) {
                    // Aadha backlog nahi chalega — cursor kud kar
                    // bache message kho dega. Poora dobara, backoff.
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    failWatch.onFailure(context, lastFailKind)
                    try {
                        Thread.sleep(backoffMs)
                    } catch (ignored: Throwable) {
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                backoffMs = 2_000L
                lastError = ""
                failWatch.onSuccess()
                val sorted = collected
                    .distinctBy { it.optString("ts", "") }
                    .sortedBy { it.optString("ts", "").toDoubleOrNull() ?: 0.0 }
                if (last.isBlank() && !baselineDone) {
                    // Pehli baar purani baat chhodo, sirf
                    // nishan lagao; channel khaali ho toh
                    // jaanch ka nishan hi kaafi hai taaki
                    // pehla "/pair CODE" gayab na ho.
                    // Discord wala hi niyam: nishan sirf
                    // asal ts par, warna cursor zehreela.
                    val baselineTs =
                        sorted.lastOrNull {
                            validSlackTs(it.optString("ts", ""))
                        }?.optString("ts", "") ?: ""
                    // Discord wala hi niyam: fetch chalte
                    // token/channel badla ho toh purana
                    // nishan Settings ke reset ko nahi
                    // kuchlega.
                    val configCurrent =
                        settings.slackBotToken == token &&
                            settings.slackChannelId == channel
                    if (configCurrent &&
                        baselineTs.isNotBlank()) {
                        settings.slackLastTs = baselineTs
                    }
                    // Discord wala hi niyam: kharab-ts
                    // wale message bina turn chhutte hain,
                    // isliye jaanch ka nishan hamesha
                    // lagega, purani baat dohra nahi
                    // chalegi.
                    if (configCurrent) {
                        settings.slackBaselineDone = true
                    }
                } else {
                    for (message in sorted) {
                        // Kharab ts: turn bhi nahi, cursor
                        // bhi nahi (validSlackTs wali wajah).
                        if (!validSlackTs(
                                message.optString("ts", "")
                            )
                        ) {
                            continue
                        }
                        var consumed = true
                        try {
                            consumed = handle(
                                context, http, token, channel, message
                            )
                        } catch (error: Throwable) {
                            CrashRecorder.record(
                                context, "SlackGateway.handle", error
                            )
                        }
                        // Cursor handle ke baad (Telegram
                        // wala niyam). Jawab bhejna aur outbox
                        // me rakhna dono fail ho toh cursor
                        // rukta hai, batch bhi.
                        if (consumed) {
                            val mts = message.optString("ts", "")
                            if (mts.isNotBlank() &&
                                settings.slackBotToken == token &&
                                settings.slackChannelId == channel
                            ) {
                                settings.slackLastTs = mts
                            }
                        } else {
                            lastError = "jawab bhejna/rakhna fail"
                            break
                        }
                    }
                }
                Thread.sleep(6_000L)
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                if (error !is InterruptedException) {
                    failWatch.onFailure(context, FailKind.TRANSIENT)
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (ignored: Throwable) {
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    /** true = khatam (cursor aage); false = jawab bhejna
     *  aur outbox me rakhna dono fail, cursor ruke. */
    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject
    ): Boolean {
        // Bot ke apne aur system message chhodo.
        if (message.has("bot_id")) return true
        if (message.optString("subtype", "").isNotBlank()) return true
        val userId = message.optString("user", "")
        if (userId.isBlank() || userId == botUserId) return true
        val text = message.optString("text", "").trim()
            .let {
                BoundedRead.takeSafe(
                    it, BoundedRead.MAX_GATEWAY_IN_CHARS
                )
            }
        if (text.isBlank()) return true

        val settings = AssistantApp.from(context).settings
        // Discord wala hi niyam: config badla ho toh
        // purane channel ka turn/pairing-koshish nahi.
        if (settings.slackBotToken != token ||
            settings.slackChannelId != channel
        ) {
            return true
        }
        val owner = settings.slackOwnerId
        if (owner.isBlank()) {
            // Rok per-sender hai (PairingGuard, Telegram
            // wala hi niyam): ajnabi ki galat koshishon se
            // malik ka darwaza band nahi hoga. Purani
            // global rok sirf saaf karne ke liye best-
            // effort, uska natija sahi code nahi rokega.
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                PairingGuard.tryPair(
                    context, "slack", userId,
                    code, settings.slackPairCode()
                ) &&
                settings.slackBotToken == token &&
                settings.slackChannelId == channel &&
                settings.slackPairCode() == code
            ) {
                try {
                    settings.trySlackPair(code)
                } catch (ignored: Throwable) {
                }
                settings.slackOwnerId = userId
                settings.rotateSlackPairCode()
                send(context, http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.")
            }
            return true
        }
        if (userId != owner) return true // ajnabi: chup
        if (text == "/start" || text == "/help") {
            send(context, http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.")
            return true
        }
        return send(
            context, http, token, channel,
            agentAnswer(context, "Slack", text)
        )
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail.
     * Tukde kram se, pehla fail ruk jata hai.
     */
    private fun send(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        text: String
    ): Boolean {
        // Discord wala hi niyam: turn chalte token/
        // channel badla ho toh jawab purane channel
        // me nahi jayega — khatam maano.
        val settings = AssistantApp.from(context).settings
        if (settings.slackBotToken != token ||
            settings.slackChannelId != channel
        ) {
            return true
        }
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        val remaining = sendChunks(context, http, token, channel, clean)
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, lastSendFailKind)
        lastError = "jawab bhejna fail, dobara koshish hogi"
        return ReplyOutbox.enqueue(
            context, "slack", channel,
            ReplyOutbox.guardOf(token, channel), remaining
        )
    }

    /** null = sab gaya, warna bacha hua text. Har tukde
     *  se pehle config jaanch (Discord wala hi niyam). */
    private fun sendChunks(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        clean: String
    ): String? {
        val settings = AssistantApp.from(context).settings
        var start = 0
        while (start < clean.length) {
            if (settings.slackBotToken != token ||
                settings.slackChannelId != channel
            ) {
                lastSendFailKind = FailKind.TRANSIENT
                return clean.substring(start)
            }
            val end = BoundedRead.chunkEnd(clean, start, 3500)
            val ok = try {
                val sent = call(
                    http, token, "chat.postMessage",
                    JSONObject()
                        .put("channel", channel)
                        .put("text", clean.substring(start, end))
                ) != null
                // call() ne galti ki kism pehchan li hai
                // (not_in_channel aadi = pakki) — fetch ki
                // safalta use mitane se pehle yahi pakdo.
                if (!sent) lastSendFailKind = lastFailKind
                sent
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                lastSendFailKind = FailKind.TRANSIENT
                false
            }
            if (!ok) return clean.substring(start)
            start = end
        }
        return null
    }

    /** Outbox ke bache jawab phir bhejo (ek chakkar me 3). */
    private fun flushOutbox(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String
    ) {
        try {
            val guard = ReplyOutbox.guardOf(token, channel)
            var anySent = false
            var anyFailed = false
            val settings = AssistantApp.from(context).settings
            for (entry in ReplyOutbox.due(context, "slack", guard).take(3)) {
                if (settings.slackBotToken != token ||
                    settings.slackChannelId != channel
                ) {
                    break
                }
                val remaining =
                    sendChunks(context, http, token, channel, entry.text)
                if (remaining == null) {
                    anySent = true
                    ReplyOutbox.remove(context, entry.id)
                } else {
                    anyFailed = true
                    ReplyOutbox.defer(context, entry.id, remaining)
                }
            }
            if (anySent) failWatch.onSendSuccess(context)
            else if (anyFailed) {
                failWatch.onSendFailure(context, lastSendFailKind)
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Slack Web API — token sirf header me, URL me kabhi nahi. */
    private fun call(
        http: OkHttpClient, token: String, method: String, body: JSONObject
    ): JSONObject? {
        val request = Request.Builder()
            .url("https://slack.com/api/$method")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                lastFailKind = if (response.code == 401 ||
                    response.code == 403
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            val parsed = try {
                JSONObject(BoundedRead.text(response.body, 4_000_000))
            } catch (ignored: Throwable) {
                return null
            }
            if (!parsed.optBoolean("ok", false)) {
                // Server ki di galti status line me dikhti
                // hai — seema-band rakho, poora jawab waha
                // kabhi nahi aayega.
                lastError = parsed.optString("error", "API mana")
                    .take(64)
                // Token/channel wali galti khud theek nahi
                // hogi; ratelimited aadi pal-bhar ki hai.
                lastFailKind = if (lastError in setOf(
                        "invalid_auth", "not_authed",
                        "token_revoked", "account_inactive",
                        "channel_not_found", "not_in_channel",
                        "missing_scope", "is_archived"
                    )
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                return null
            }
            return parsed
        }
    }
}
