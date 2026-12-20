package com.radhe.assistant.gateway

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.providers.jsonTooDeep
import android.content.Context
import com.radhe.assistant.AssistantApp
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

/**
 * Telegram darwaza (Phase 6) — long polling, koi server nahi chahiye.
 *
 * Suraksha niyam:
 * - Bot token Keystore tijori me (SettingsStore), kabhi log nahi hota.
 * - Pehle pairing: Settings me dikha 6-ank code bot ko "/pair CODE"
 *   bhejne par wahi chat malik banta hai; code turant badal jata hai.
 * - Malik ke alawa har chat chup-chaap ignore (koi jawab nahi, taaki
 *   ajnabi ko pata bhi na chale bot zinda hai).
 * - Khatarnak tool peeche anumati handler na hone se apne aap mana —
 *   bina dekhe khatarnak kaam kabhi nahi (ApprovalGate ka niyam).
 * - Har kadam Throwable jaal me; polling thread kabhi app nahi girayega.
 */
object TelegramGateway {

    private val gate = GatewayPollGate()
    @Volatile private var lastError: String = ""
    @Volatile private var lastFailKind: FailKind = FailKind.TRANSIENT
    private val failWatch = GatewayFailWatch("Telegram")
    @Volatile private var lastSendFailKind: FailKind =
        FailKind.TRANSIENT

    fun statusLine(context: Context): String {
        return try {
            val settings = AssistantApp.from(context).settings
            // Asal haalat ek pal me pakdo: daawa (running)
            // akela "chalu" nahi hai — permit purane turn
            // ke paas ho toh polling ruki hai, status wahi
            // bolega.
            val state = gate.state()
            when {
                settings.telegramBotToken.isBlank() ->
                    "Telegram: band (Settings me bot token dalo)"
                state == GatewayPollState.WAITING_OLD -> {
                    val pending = ReplyOutbox.pendingCount(context, "telegram")
                    "Telegram: intezaar me hai — purana kaam " +
                        "khatam hote hi shuru hoga" +
                        if (pending > 0) {
                            ", $pending jawab bhejna baki hai"
                        } else {
                            ""
                        }
                }
                state == GatewayPollState.FINISHING ->
                    "Telegram: band hai — purana kaam khatam " +
                        "ho raha hai, naya message nahi uthega"
                failWatch.isFailing() ->
                    "Telegram: atka hai ($lastError)"
                failWatch.isSendFailing() ->
                    "Telegram: jawab bhejna atka hai"
                settings.telegramAllowedChatId == 0L ->
                    "Telegram: token hai, pairing baki hai"
                state == GatewayPollState.POLLING -> {
                    val pending = ReplyOutbox.pendingCount(context, "telegram")
                    if (pending > 0) {
                        "Telegram: chalu, $pending jawab bhejna baki hai"
                    } else {
                        "Telegram: chalu, malik juda hai"
                    }
                }
                state == GatewayPollState.STARTING ->
                    "Telegram: shuru ho raha hai"
                lastError.isNotBlank() ->
                    "Telegram: band hai ($lastError) — " +
                        "service phir uthayegi"
                else ->
                    "Telegram: band hai — service uthne par chalu hoga"
            }
        } catch (ignored: Throwable) {
            "Telegram: haal maloom nahi"
        }
    }

    /** Idempotent — service har baar bulaye, thread ek hi chalega. */
    fun start(context: Context) {
        val gen = gate.claim() ?: return
        val appContext = context.applicationContext
        try {
            Thread {
                var acquired = false
                try {
                    acquired = gate.acquire(gen)
                    if (acquired && gate.isCurrent(gen)) {
                        pollLoop(appContext, gen)
                    }
                } catch (error: Throwable) {
                    // Stop ke baad purane thread ki galti
                    // crash nahi hai.
                    if (gate.isCurrent(gen)) {
                        CrashRecorder.record(
                            appContext, "TelegramGateway", error
                        )
                    }
                } finally {
                    if (acquired) gate.release(gen)
                    gate.finish(gen)
                }
            }.apply { isDaemon = true; name = "telegram-gateway"; start() }
        } catch (ignored: Throwable) {
            // Thread na uthe toh daawa kholo — warna running
            // hamesha true rehta aur rakhwala darwaza kabhi
            // dobara utha hi nahi pata tha.
            gate.finish(gen)
        }
    }

    /**
     * Darwaza asal me band karo: naya chakkar/message
     * nahi uthega, atki 25-second long-poll cancel hogi,
     * neend jaldi tootegi. Chalta turn/jawab nahi
     * katega — woh khatm hokar cursor/outbox pakka karke
     * thread niklega. Stop ke baad start() phir chalega
     * (permit purane thread ke nikalne tak naye ko roke
     * rakhega, dohra turn nahi hoga).
     */
    fun stop() {
        try {
            gate.stop()
        } catch (ignored: Throwable) {
        }
    }

    private fun pollLoop(context: Context, gen: Long) {
        val settings = AssistantApp.from(context).settings
        val http = OkHttpClient.Builder()
            // §408: bhejna POST khud dobara nahi jayega
            // (dohra reply chunk); loop-level retry hai.
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            // Kul seema: slow-drip server har tukde par
            // readTimeout taaza karke call phansa nahi sakta.
            .callTimeout(55, TimeUnit.SECONDS)
            // Redirect band: bot token pate me hai, jawab
            // ghuma kar kahin aur nahi jayega.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var backoffMs = 2_000L
        while (gate.isCurrent(gen)) {
            try {
                val token = settings.telegramBotToken
                if (token.isBlank()) {
                    // Token aane ka intezaar — thread zinda, CPU khaali.
                    failWatch.onSuccess()
                    failWatch.onSendReset()
                    lastError = ""
                    if (!gate.sleepUnlessStopped(gen, 15_000L)) {
                        return
                    }
                    continue
                }
                if (failWatch.onConfig(token)) backoffMs = 2_000L
                flushOutbox(context, http, token, gen)
                if (!gate.isCurrent(gen)) return
                lastFailKind = FailKind.TRANSIENT
                val offset = settings.telegramOffset
                val updates = callApi(
                    http, token, "getUpdates",
                    JSONObject()
                        .put("offset", offset)
                        .put("timeout", 25)
                        .put("allowed_updates", JSONArray().put("message")),
                    gen
                )
                if (updates == null) {
                    // callApi fail (401 token band / 409 dusra
                    // poller / 429 bheed): pehle backoff bina
                    // jaanche reset ho jata tha aur loop bina
                    // ruke Telegram ko thokta rehta tha, haal
                    // phir bhi "chalu" bolta tha.
                    // Long-poll stop se cancel hui ho toh
                    // yeh fail nahi hai — nayi peedhi ki
                    // haalat purana thread nahi bigadega.
                    if (!gate.isCurrent(gen)) return
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    failWatch.onFailure(context, lastFailKind)
                    if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                        return
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                if (!gate.isCurrent(gen)) return
                backoffMs = 2_000L
                lastError = ""
                failWatch.onSuccess()
                for (i in 0 until minOf(updates.length(), 20)) {
                    // Stop ke baad naya message/turn nahi
                    // uthega; bache update cursor na badhne
                    // se restart par phir aayenge.
                    if (!gate.isCurrent(gen)) return
                    val update = updates.optJSONObject(i) ?: continue
                    val updateId = update.optLong("update_id", -1L)
                    // Id hi na ho (kharab jawab) toh turn
                    // mat chalao: cursor aage badhega hi
                    // nahi, isliye wahi update har chakkar
                    // dobara aakar dohra turn chalata
                    // rehta tha. Baad ke asal update offset
                    // ko iske paar le jayenge.
                    if (updateId < 0L) continue
                    var consumed = true
                    try {
                        consumed = handleUpdate(
                            context, http, token, update, gen
                        )
                    } catch (error: Throwable) {
                        CrashRecorder.record(
                            context, "TelegramGateway.handle", error
                        )
                    }
                    // Cursor handle ke BAAD: pehle lagane par
                    // beech me app mar jaye toh message hamesha
                    // ke liye kho jata tha. Ab marne par wahi
                    // update dobara aayega (dohra jawab mumkin,
                    // khoya message nahi). Aam galti par bhi
                    // cursor aage badhta hai — zehreela update
                    // loop nahi banega. Sirf ek haal me nahi:
                    // jawab bhejna bhi fail aur outbox me
                    // rakhna bhi fail — tab cursor wahi rukta
                    // hai aur batch ruk jati hai, taaki jawab
                    // khoye nahi (dobara turn mumkin hai, par
                    // yeh haal network+disk dono fail par hai).
                    if (consumed) {
                        // Turn chalte token badal gaya ho toh
                        // Settings ne offset 0 kiya hoga —
                        // purane bot ka offset wapas likhne
                        // se naye bot ke shuru ke message
                        // chup-chaap chhoot jate the.
                        if (updateId >= 0L) {
                            // §465: jaanch+likhai ek taale me.
                            settings.setTelegramOffsetIfToken(
                                token, updateId + 1L
                            )
                        }
                    } else {
                        lastError = "jawab bhejna/rakhna fail"
                        if (!gate.sleepUnlessStopped(gen, 30_000L)) {
                            return
                        }
                        break
                    }
                }
            } catch (error: Throwable) {
                // Stop se cancel hui long-poll yaha girti
                // hai — woh fail/crash nahi, chup-chaap niklo.
                if (!gate.isCurrent(gen)) return
                lastError = error.javaClass.simpleName
                if (error !is InterruptedException) {
                    failWatch.onFailure(context, FailKind.TRANSIENT)
                }
                if (!gate.sleepUnlessStopped(gen, backoffMs)) {
                    return
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    /** true = update khatam (cursor aage); false = jawab
     *  bhejna aur outbox me rakhna dono fail, cursor ruke. */
    private fun handleUpdate(
        context: Context,
        http: OkHttpClient,
        token: String,
        update: JSONObject,
        gen: Long
    ): Boolean {
        val message = update.optJSONObject("message") ?: return true
        val chat = message.optJSONObject("chat")
        val chatId = chat?.optLong("id", 0L) ?: 0L
        // Sirf private chat: group me pairing ho jaye toh poora
        // group malik ban jata tha (har sadasya agent chala
        // sakta tha). Group/channel se kuch nahi chalega.
        if (chat?.optString("type", "") != "private") return true
        // §445: kata hua nahi chalega — poora text
        // rakho, seema jaanch malik pakka hone ke
        // baad hai (ajnabi ko jawab nahi jata).
        val text = message.optString("text", "").trim()
        if (chatId == 0L || text.isBlank()) return true
        // §409: 24 ghante se purana backlog execute
        // nahi hoga (Discord/Slack wala hi jaal).
        val stampSec = message.optLong("date", 0L)
        if (stampSec > 0L &&
            System.currentTimeMillis() / 1000L -
            stampSec > 86_400L
        ) {
            return true
        }

        val settings = AssistantApp.from(context).settings
        // Batch chalte token badal gaya ho toh purane bot
        // ka message turn bhi nahi chalega — pehle jawab
        // rukta tha, par turn (model kharcha + bina-anumati
        // tool ke asar) phir bhi ho jata tha. Pairing ki
        // galat koshish bhi naye bot ki rok me nahi ginegi.
        if (settings.telegramBotToken != token) return true
        // Purani group-pairing (negative id) khud saaf — warna
        // private me dobara pair hi nahi hoga.
        if (settings.telegramAllowedChatId < 0L) {
            settings.telegramAllowedChatId = 0L
        }
        val allowed = settings.telegramAllowedChatId

        if (allowed == 0L) {
            // Pairing: sirf sahi code par malik banta hai.
            // Rok per-sender hai (PairingGuard): ajnabi ki
            // galat koshishon se malik ka darwaza band nahi hoga.
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                PairingGuard.tryPair(
                    context, "telegram", chatId.toString(),
                    code, settings.telegramPairCode()
                ) &&
                // Token/code/malik jaanch + likhai +
                // code badalna ek hi taale me: beech
                // me token/reset badla ho toh purane
                // bot ki pairing naye par nahi
                // chadhegi (Settings ka reset kuchla
                // jata tha).
                settings.pairTelegramIfCurrent(
                    token, code, chatId
                )
            ) {
                // Pairing ho chuki hai; yeh note kho bhi jaye
                // toh update dobara chalana galat hoga.
                send(context, http, token, chatId,
                    "Jud gaya. Ab yaha se baat kar sakte ho.", gen)
            }
            return true
        }
        if (chatId != allowed) return true // ajnabi: chup

        // §445: seema paar message kata hua turn
        // nahi chalega (§397 Chat/ACP wala niyam) —
        // imaandar chhota jawab, aur cursor phir
        // bhi aage (true): bhejna+outbox dono fail
        // ho toh bhi wahi message batch rok kar
        // loop nahi banega.
        if (text.length > BoundedRead.MAX_GATEWAY_IN_CHARS) {
            send(context, http, token, chatId,
                "Message bahut lamba hai " +
                    "(${BoundedRead.MAX_GATEWAY_IN_CHARS} " +
                    "akshar seema) — chhota karke " +
                    "bhejo, kata hua nahi chalaungi.", gen)
            return true
        }
        if (text == "/start" || text == "/help") {
            send(context, http, token, chatId,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.",
                gen)
            return true
        }

        // Typing nishan sirf dikhawa hai: iski network/
        // parse galti upar jaati thi, handleUpdate girta
        // tha aur cursor aage badh kar malik ka message
        // bina jawab kho jata tha. Galti yahi niglo.
        try {
            callApi(http, token, "sendChatAction",
                JSONObject().put("chat_id", chatId)
                    .put("action", "typing"))
        } catch (ignored: Throwable) {
        }

        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    AssistantApp.from(context).agent.reply(
                        "[Telegram se] $text\n" +
                            "(Jawab saaf, chhota rakho. Khatarnak tool " +
                            "peeche nahi chalega.)",
                        origin = com.radhe.assistant.agent.TurnOrigin.OWNER_GATEWAY,
                        storedLabel = "📩 Telegram se: " +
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
            CrashRecorder.record(context, "TelegramGateway.reply", error)
            com.radhe.assistant.agent.JennaPersona
                .errorLine(error.message)
        }
        return send(context, http, token, chatId, answer, gen)
    }

    /**
     * Jawab bhejo; fail ho toh bacha hissa outbox me pakka
     * rakho. true = gaya ya rakha gaya; false = dono fail.
     */
    private fun send(
        context: Context,
        http: OkHttpClient,
        token: String,
        chatId: Long,
        text: String,
        gen: Long
    ): Boolean {
        // Turn chalte token/malik badal gaya ho toh jawab
        // purane bot se purane malik ko nahi jayega —
        // khatam maano, cursor bhi wahi nahi badhega
        // (upar token jaanch hai), jawab chat me hai hi.
        val settings = AssistantApp.from(context).settings
        if (settings.telegramBotToken != token ||
            settings.telegramAllowedChatId != chatId
        ) {
            return true
        }
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        val remaining = sendChunks(
            context, http, token, chatId, clean, gen
        )
        if (remaining == null) {
            failWatch.onSendSuccess(context)
            return true
        }
        failWatch.onSendFailure(context, lastSendFailKind)
        lastError = "jawab bhejna fail, dobara koshish hogi"
        return ReplyOutbox.enqueue(
            context, "telegram", chatId.toString(),
            ReplyOutbox.guardOf(token, chatId.toString()), remaining
        )
    }

    /** Tukde kram se; pehla fail ruk jata hai (baad ke tukde
     *  pehle nahi jayenge). null = sab gaya, warna bacha text.
     *  Har tukde se pehle config jaanch: tukdo ke beech
     *  token/malik badle toh bache tukde purane bot se
     *  purane malik ko nahi jayenge (send() ki shuru wali
     *  jaanch akele kaafi nahi thi — tukde minute bhar
     *  chal sakte hain). */
    private fun sendChunks(
        context: Context,
        http: OkHttpClient,
        token: String,
        chatId: Long,
        clean: String,
        gen: Long
    ): String? {
        val settings = AssistantApp.from(context).settings
        var start = 0
        while (start < clean.length) {
            // Stop ho gaya ho toh bacha jawab outbox me
            // jayega (send() ka raasta), purane thread se
            // aage nahi bheja jayega.
            if (!gate.isCurrent(gen)) {
                return clean.substring(start)
            }
            if (settings.telegramBotToken != token ||
                settings.telegramAllowedChatId != chatId
            ) {
                lastSendFailKind = FailKind.TRANSIENT
                return clean.substring(start)
            }
            val end = BoundedRead.chunkEnd(clean, start, 4000)
            val ok = try {
                callApiOk(http, token, "sendMessage",
                    JSONObject().put("chat_id", chatId)
                        .put("text", clean.substring(start, end)))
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
        context: Context, http: OkHttpClient,
        token: String, gen: Long
    ) {
        try {
            val settings = AssistantApp.from(context).settings
            val chatId = settings.telegramAllowedChatId
            if (chatId <= 0L) return
            val guard = ReplyOutbox.guardOf(token, chatId.toString())
            var anySent = false
            var anyFailed = false
            val dueEntries =
                ReplyOutbox.due(context, "telegram", guard, 3)
            for ((idx, entry) in dueEntries.withIndex()) {
                if (!gate.isCurrent(gen)) {
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                // Beech me token/malik badla toh bachi
                // entry purane bot/malik ko nahi jayegi;
                // agla chakkar naye guard se saaf karega.
                if (settings.telegramBotToken != token ||
                    settings.telegramAllowedChatId != chatId
                ) {
                    dueEntries.drop(idx).forEach {
                        ReplyOutbox.release(
                            context, it.id, it.lease
                        )
                    }
                    break
                }
                val remaining = sendChunks(
                    context, http, token, chatId, entry.text, gen
                )
                if (remaining == null) {
                    anySent = true
                    ReplyOutbox.remove(
                        context, entry.id, entry.lease
                    )
                } else {
                    anyFailed = true
                    ReplyOutbox.defer(
                        context, entry.id, remaining,
                        entry.lease
                    )
                }
            }
            // Chakkar me ek ginti: ek gaya toh likhne ki
            // ijazat sabit, bachi entry zehreeli ho sakti.
            if (anySent) failWatch.onSendSuccess(context)
            else if (anyFailed) {
                failWatch.onSendFailure(context, lastSendFailKind)
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Bot API call. Token URL me Telegram ka apna tareeka hai —
     * isliye URL kabhi log/record nahi hota.
     */
    private fun callApi(
        http: OkHttpClient,
        token: String,
        method: String,
        body: JSONObject,
        pollGen: Long? = null
    ): JSONArray? = callApiRaw(http, token, method, body, pollGen)
        ?.optJSONArray("result")

    /** sendMessage jaisi call jiska result array nahi hota —
     *  safalta alag se jaancho, warna fail bhi safal lagta tha. */
    private fun callApiOk(
        http: OkHttpClient,
        token: String,
        method: String,
        body: JSONObject
    ): Boolean = callApiRaw(http, token, method, body) != null

    private fun callApiRaw(
        http: OkHttpClient,
        token: String,
        method: String,
        body: JSONObject,
        pollGen: Long? = null
    ): JSONObject? {
        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/$method")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = http.newCall(request)
        // Sirf getUpdates long-poll stop par cancel hogi;
        // sendMessage/sendChatAction kabhi nahi.
        if (pollGen != null) gate.register(call, pollGen)
        try {
        call.execute().use { response ->
            val raw = BoundedRead.text(response.body, 4_000_000)
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                // 401/404 = token galat/band, 403 = bot
                // block/kick — khud theek nahi honge;
                // 409/429/5xx pal-bhar ke.
                val kind = if (response.code == 401 ||
                    response.code == 403 ||
                    response.code == 404
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                lastFailKind = kind
                lastSendFailKind = kind
                return null
            }
            // §480: teh-jaanch parse se pehle (§479
            // wala hi jaal, yaha catch bhi nahi tha).
            if (jsonTooDeep(raw)) return null
            val parsed = JSONObject(raw)
            if (!parsed.optBoolean("ok", false)) {
                lastError = "API mana"
                val code = parsed.optInt("error_code", 0)
                // 400 chat-not-found bhi pakki galti hai;
                // baaki 400 (text aadi) pal-bhar/content ki.
                val desc = parsed.optString("description", "")
                    .lowercase()
                val kind = if (code == 401 || code == 403 ||
                    code == 404 ||
                    (code == 400 && ("chat not found" in desc ||
                        "bot was blocked" in desc ||
                        "user is deactivated" in desc))
                ) {
                    FailKind.AUTH
                } else {
                    FailKind.TRANSIENT
                }
                lastFailKind = kind
                lastSendFailKind = kind
                return null
            }
            return parsed
        }
        } finally {
            if (pollGen != null) gate.unregister(call)
        }
    }

    private val JSON_MEDIA = "application/json".toMediaType()
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
