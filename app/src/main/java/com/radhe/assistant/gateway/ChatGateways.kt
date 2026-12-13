package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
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
                        "peeche nahi chalega.)"
                ) { }
            }
        } ?: "Jawab me der ho gayi (10 minute seema). Phir koshish karo."
    } catch (error: Throwable) {
        CrashRecorder.record(context, "$source.reply", error)
        "Galti hui: ${error.message ?: error.javaClass.simpleName}"
    }

object DiscordGateway {

    private val running = AtomicBoolean(false)
    @Volatile private var lastError: String = ""
    @Volatile private var botUserId: String = ""

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            settings.discordBotToken.isBlank() ||
                settings.discordChannelId.isBlank() ->
                "Discord: band (Settings me token + channel id dalo)"
            settings.discordOwnerId.isBlank() ->
                "Discord: token hai, pairing baki hai"
            running.get() -> "Discord: chalu, malik juda hai"
            lastError.isNotBlank() -> "Discord: atka hai ($lastError)"
            else -> "Discord: shuru ho raha hai"
        }
    } catch (ignored: Throwable) {
        "Discord: haal maloom nahi"
    }

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            try {
                pollLoop(appContext)
            } catch (error: Throwable) {
                CrashRecorder.record(appContext, "DiscordGateway", error)
            } finally {
                running.set(false)
            }
        }.apply { isDaemon = true; name = "discord-gateway"; start() }
    }

    private fun pollLoop(context: Context) {
        val settings = AssistantApp.from(context).settings
        val http = newHttp()
        var backoffMs = 2_000L
        while (true) {
            try {
                val token = settings.discordBotToken
                val channel = settings.discordChannelId
                if (token.isBlank() || channel.isBlank()) {
                    Thread.sleep(15_000L)
                    continue
                }
                if (botUserId.isBlank()) {
                    val me = get(http, token, "users/@me")
                    botUserId = me?.optString("id", "") ?: ""
                }
                val last = settings.discordLastMessageId
                val path = "channels/$channel/messages?limit=20" +
                    if (last.isNotBlank()) "&after=$last" else ""
                val raw = getRaw(http, token, path)
                if (raw == null) {
                    // Fail (401/429/network): backoff reset nahi,
                    // haal me wajah dikhegi — Telegram wala niyam.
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
                run {
                    val messages = JSONArray(raw)
                    // Discord naye-se-purana deta hai; purane se
                    // naye ki taraf chalo taaki kram sahi rahe.
                    val sorted = (maxOf(0, messages.length() - 20) until messages.length())
                        .mapNotNull { messages.optJSONObject(it) }
                        .sortedBy { it.optString("id", "0").toLongOrNull() ?: 0L }
                    if (last.isBlank()) {
                        // Pehli baar: purani baat par jawab nahi,
                        // sirf aakhri nishan laga do.
                        sorted.lastOrNull()?.let {
                            settings.discordLastMessageId =
                                it.optString("id", "")
                        }
                    } else {
                        for (message in sorted) {
                            try {
                                handle(context, http, token, channel, message)
                            } catch (error: Throwable) {
                                CrashRecorder.record(
                                    context, "DiscordGateway.handle", error
                                )
                            } finally {
                                // Cursor handle ke baad (Telegram
                                // wala niyam): beech me app mare
                                // toh message dobara aayega,
                                // khoyega nahi.
                                settings.discordLastMessageId =
                                    message.optString("id", last)
                            }
                        }
                    }
                }
                Thread.sleep(6_000L)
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

    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject
    ) {
        val author = message.optJSONObject("author") ?: return
        val authorId = author.optString("id", "")
        if (authorId.isBlank() || authorId == botUserId) return
        if (author.optBoolean("bot", false)) return
        val text = message.optString("content", "").trim()
            .take(BoundedRead.MAX_GATEWAY_IN_CHARS)
        if (text.isBlank()) return

        val settings = AssistantApp.from(context).settings
        val owner = settings.discordOwnerId
        if (owner.isBlank()) {
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                settings.tryDiscordPair(code)
            ) {
                settings.discordOwnerId = authorId
                settings.rotateDiscordPairCode()
                send(http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.")
            }
            return
        }
        if (authorId != owner) return // ajnabi: chup
        if (text == "/start" || text == "/help") {
            send(http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.")
            return
        }
        send(http, token, channel, agentAnswer(context, "Discord", text))
    }

    /** Discord seema 2000 akshar — lambe jawab tukdo me. */
    private fun send(
        http: OkHttpClient, token: String, channel: String, text: String
    ) {
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        var start = 0
        while (start < clean.length) {
            val end = minOf(start + 1900, clean.length)
            val body = JSONObject()
                .put("content", clean.substring(start, end))
            val request = Request.Builder()
                .url("https://discord.com/api/v10/channels/$channel/messages")
                .header("Authorization", "Bot $token")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastError = "HTTP ${response.code}"
                    }
                }
            } catch (error: Throwable) {
                lastError = error.javaClass.simpleName
            }
            start = end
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
                Thread.sleep((retry * 1000).toLong().coerceIn(1_000L, 60_000L))
                return null
            }
            if (!response.isSuccessful) {
                lastError = "HTTP ${response.code}"
                return null
            }
            return BoundedRead.text(response.body, 4_000_000)
        }
    }
}

object SlackGateway {

    private val running = AtomicBoolean(false)
    @Volatile private var lastError: String = ""
    @Volatile private var botUserId: String = ""

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            settings.slackBotToken.isBlank() ||
                settings.slackChannelId.isBlank() ->
                "Slack: band (Settings me token + channel id dalo)"
            settings.slackOwnerId.isBlank() ->
                "Slack: token hai, pairing baki hai"
            running.get() -> "Slack: chalu, malik juda hai"
            lastError.isNotBlank() -> "Slack: atka hai ($lastError)"
            else -> "Slack: shuru ho raha hai"
        }
    } catch (ignored: Throwable) {
        "Slack: haal maloom nahi"
    }

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            try {
                pollLoop(appContext)
            } catch (error: Throwable) {
                CrashRecorder.record(appContext, "SlackGateway", error)
            } finally {
                running.set(false)
            }
        }.apply { isDaemon = true; name = "slack-gateway"; start() }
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
                    Thread.sleep(15_000L)
                    continue
                }
                if (botUserId.isBlank()) {
                    val me = call(http, token, "auth.test", JSONObject())
                    botUserId = me?.optString("user_id", "") ?: ""
                }
                val last = settings.slackLastTs
                val params = JSONObject()
                    .put("channel", channel)
                    .put("limit", 20)
                if (last.isNotBlank()) {
                    params.put("oldest", last).put("inclusive", false)
                }
                val result = call(http, token, "conversations.history", params)
                if (result == null) {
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
                val messages = result.optJSONArray("messages")
                if (messages != null) {
                    val sorted = (maxOf(0, messages.length() - 20) until messages.length())
                        .mapNotNull { messages.optJSONObject(it) }
                        .sortedBy { it.optString("ts", "") }
                    if (last.isBlank()) {
                        sorted.lastOrNull()?.let {
                            settings.slackLastTs = it.optString("ts", "")
                        }
                    } else {
                        for (message in sorted) {
                            try {
                                handle(context, http, token, channel, message)
                            } catch (error: Throwable) {
                                CrashRecorder.record(
                                    context, "SlackGateway.handle", error
                                )
                            } finally {
                                // Cursor handle ke baad (Telegram
                                // wala niyam).
                                settings.slackLastTs =
                                    message.optString("ts", last)
                            }
                        }
                    }
                }
                Thread.sleep(6_000L)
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

    private fun handle(
        context: Context,
        http: OkHttpClient,
        token: String,
        channel: String,
        message: JSONObject
    ) {
        // Bot ke apne aur system message chhodo.
        if (message.has("bot_id")) return
        if (message.optString("subtype", "").isNotBlank()) return
        val userId = message.optString("user", "")
        if (userId.isBlank() || userId == botUserId) return
        val text = message.optString("text", "").trim()
            .take(BoundedRead.MAX_GATEWAY_IN_CHARS)
        if (text.isBlank()) return

        val settings = AssistantApp.from(context).settings
        val owner = settings.slackOwnerId
        if (owner.isBlank()) {
            val code = text.removePrefix("/pair").trim()
            if (text.startsWith("/pair") && code.isNotBlank() &&
                settings.trySlackPair(code)
            ) {
                settings.slackOwnerId = userId
                settings.rotateSlackPairCode()
                send(http, token, channel,
                    "Jud gaya. Ab yaha se baat kar sakte ho.")
            }
            return
        }
        if (userId != owner) return // ajnabi: chup
        if (text == "/start" || text == "/help") {
            send(http, token, channel,
                "Main tumhara assistant hu. Seedha likho, main jawab dungi.")
            return
        }
        send(http, token, channel, agentAnswer(context, "Slack", text))
    }

    private fun send(
        http: OkHttpClient, token: String, channel: String, text: String
    ) {
        val clean = BoundedRead.gatewayText(text.ifBlank { "(khaali jawab)" })
        var start = 0
        while (start < clean.length) {
            val end = minOf(start + 3500, clean.length)
            call(
                http, token, "chat.postMessage",
                JSONObject()
                    .put("channel", channel)
                    .put("text", clean.substring(start, end))
            )
            start = end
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
                return null
            }
            val parsed = try {
                JSONObject(BoundedRead.text(response.body, 4_000_000))
            } catch (ignored: Throwable) {
                return null
            }
            if (!parsed.optBoolean("ok", false)) {
                lastError = parsed.optString("error", "API mana")
                return null
            }
            return parsed
        }
    }
}
