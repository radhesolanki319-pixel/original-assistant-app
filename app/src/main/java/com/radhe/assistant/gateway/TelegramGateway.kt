package com.radhe.assistant.gateway

import com.radhe.assistant.core.BoundedRead
import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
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

    private val running = AtomicBoolean(false)
    @Volatile private var lastError: String = ""

    fun statusLine(context: Context): String {
        return try {
            val settings = AssistantApp.from(context).settings
            when {
                settings.telegramBotToken.isBlank() ->
                    "Telegram: band (Settings me bot token dalo)"
                settings.telegramAllowedChatId == 0L ->
                    "Telegram: token hai, pairing baki hai"
                running.get() -> "Telegram: chalu, malik juda hai"
                lastError.isNotBlank() -> "Telegram: atka hai ($lastError)"
                else -> "Telegram: shuru ho raha hai"
            }
        } catch (ignored: Throwable) {
            "Telegram: haal maloom nahi"
        }
    }

    /** Idempotent — service har baar bulaye, thread ek hi chalega. */
    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            try {
                pollLoop(appContext)
            } catch (error: Throwable) {
                CrashRecorder.record(appContext, "TelegramGateway", error)
            } finally {
                running.set(false)
            }
        }.apply { isDaemon = true; name = "telegram-gateway"; start() }
    }

    private fun pollLoop(context: Context) {
        val settings = AssistantApp.from(context).settings
        val http = OkHttpClient.Builder()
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
        while (true) {
            try {
                val token = settings.telegramBotToken
                if (token.isBlank()) {
                    // Token aane ka intezaar — thread zinda, CPU khaali.
                    Thread.sleep(15_000L)
                    continue
                }
                val offset = settings.telegramOffset
                val updates = callApi(
                    http, token, "getUpdates",
                    JSONObject()
                        .put("offset", offset)
                        .put("timeout", 25)
                        .put("allowed_updates", JSONArray().put("message"))
                )
                if (updates == null) {
                    // callApi fail (401 token band / 409 dusra
                    // poller / 429 bheed): pehle backoff bina
                    // jaanche reset ho jata tha aur loop bina
                    // ruke Telegram ko thokta rehta tha, haal
                    // phir bhi "chalu" bolta tha.
                    if (lastError.isBlank()) lastError = "jawab nahi aaya"
                    try {
                        Thread.sleep(backoffMs)
                    } catch (ignored: Throwable) {
                    }
                    backoffMs = minOf(backoffMs * 2, 60_000L)
                    continue
                }
                backoffMs = 2_000L
                lastError = ""
                for (i in 0 until minOf(updates.length(), 20)) {
                    val update = updates.optJSONObject(i) ?: continue
                    val updateId = update.optLong("update_id", -1L)
                    try {
                        handleUpdate(context, http, token, update)
                    } catch (error: Throwable) {
                        CrashRecorder.record(
                            context, "TelegramGateway.handle", error
                        )
                    } finally {
                        // Cursor handle ke BAAD: pehle lagane par
                        // beech me app mar jaye toh message hamesha
                        // ke liye kho jata tha. Ab marne par wahi
                        // update dobara aayega (dohra jawab mumkin,
                        // khoya message nahi). Aam galti par bhi
                        // cursor aage badhta hai — zehreela update
                        // loop nahi banega.
                        if (updateId >= 0L) {
                            settings.telegramOffset = updateId + 1L
                        }
                    }
                }
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
                try {
                    Thread.sleep(backoffMs)
                } catch (ignored: Throwable) {
                }
                backoffMs = minOf(backoffMs * 2, 60_000L)
            }
        }
    }

    private fun handleUpdate(
        context: Context,
        http: OkHttpClient,
        token: String,
        update: JSONObject
    ) {
        val message = update.optJSONObject("message") ?: return
        val chat = message.optJSONObject("chat")
        val chatId = chat?.optLong("id", 0L) ?: 0L
        // Sirf private chat: group me pairing ho jaye toh poora
        // group malik ban jata tha (har sadasya agent chala
        // sakta tha). Group/channel se kuch nahi chalega.
        if (chat?.optString("type", "") != "private") return
        val text = message.optString("text", "").trim()
            .take(BoundedRead.MAX_GATEWAY_IN_CHARS)
        if (chatId == 0L || text.isBlank()) return

        val settings = AssistantApp.from(context).settings
        // Purani group-pairing (negative id) khud saaf — warna
        // private me dobara pair hi nahi hoga.
        if (settings.telegramAllowedChatId < 0L) {
            settings.telegramAllowedChatId = 0L
        }
        val allowed = settings.telegramAllowedChatId

        if (allowed == 0L) {
            // Pairing: sirf sahi code par malik banta hai.
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                settings.tryTelegramPair(code)
            ) {
                settings.telegramAllowedChatId = chatId
                settings.rotateTelegramPairCode()
                send(http, token, chatId,
                    "Jud gaya. Ab yaha se baat kar sakte ho.")
            }
            return
        }
        if (chatId != allowed) return // ajnabi: chup

        if (text == "/start" || text == "/help") {
            send(http, token, chatId,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.")
            return
        }

        callApi(http, token, "sendChatAction",
            JSONObject().put("chat_id", chatId).put("action", "typing"))

        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    AssistantApp.from(context).agent.reply(
                        "[Telegram se] $text\n" +
                            "(Jawab saaf, chhota rakho. Khatarnak tool " +
                            "peeche nahi chalega.)"
                    ) { }
                }
            } ?: "Jawab me der ho gayi (10 minute seema). Phir koshish karo."
        } catch (error: Throwable) {
            CrashRecorder.record(context, "TelegramGateway.reply", error)
            "Galti hui: ${error.message ?: error.javaClass.simpleName}"
        }
        send(http, token, chatId, answer)
    }

    /** Telegram seema 4096 akshar — lambe jawab tukdo me. */
    private fun send(http: OkHttpClient, token: String, chatId: Long, text: String) {
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        var start = 0
        while (start < clean.length) {
            val end = minOf(start + 4000, clean.length)
            callApi(http, token, "sendMessage",
                JSONObject().put("chat_id", chatId)
                    .put("text", clean.substring(start, end)))
            start = end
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
        body: JSONObject
    ): JSONArray? {
        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/$method")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(request).execute().use { response ->
            val raw = BoundedRead.text(response.body, 4_000_000)
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                return null
            }
            val parsed = JSONObject(raw)
            if (!parsed.optBoolean("ok", false)) {
                lastError = "API mana"
                return null
            }
            return parsed.optJSONArray("result")
        }
    }

    private val JSON_MEDIA = "application/json".toMediaType()
    private const val TURN_TIMEOUT_MS = 10 * 60_000L
}
