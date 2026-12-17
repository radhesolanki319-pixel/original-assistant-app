package com.radhe.assistant.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.service.ShizukuControl
import com.radhe.assistant.tools.DeviceInfoTool
import com.radhe.assistant.tools.MusicControlTool
import com.radhe.assistant.tools.OpenAppTool
import com.radhe.assistant.tools.ScreenGlobalTool
import com.radhe.assistant.tools.ScreenReadTool
import com.radhe.assistant.tools.ScreenScrollTool
import com.radhe.assistant.tools.ScreenTapTool
import com.radhe.assistant.tools.ScreenTypeTool
import com.radhe.assistant.tools.Tool
import com.radhe.assistant.voice.VoiceEngine
import org.json.JSONObject
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Muse darwaza (v182, user order 2026-12-17): Jenna ke
 * andar hamesha-chalu private darwaza, Termux par
 * nirbhar nahi. GatewayServer (port 8643) ke andar hi
 * /door/ wale raaste hain, par shartein sakht hain:
 *
 * - Sirf Tailscale private pate (100.64.0.0/10 ya
 *   fd7a:115c:a1e0::/48) ya phone ke andar (loopback)
 *   se aayi maang maani jati hai. Ghar ke Wi-Fi/LAN ya
 *   bahar ke pate par connection bina jawab band.
 *   Purane darwaze (/v1/chat, /acp, /mcp, WhatsApp
 *   webhook) ab bhi sirf loopback par hain — Tailscale
 *   se sirf /door/ wale khulta hai.
 * - Pairing bina koi command nahi chalta. Pairing par
 *   phone par khabar aati hai (code ke saath); user
 *   "Haan, jodo" dabaye tabhi token banta hai aur usi
 *   intezaar karti maang ko Tailscale ke private
 *   raaste se wapas jata hai. Token chat me kabhi nahi
 *   jata, phone par sirf uska hash rehta hai.
 * - Command allowlist bandhi hai (neeche execute()).
 *   Arbitrary shell jaan-bujh kar nahi diya: shell
 *   matlab poora phone ek token ke peeche, aur jo
 *   taakat chahiye (gaana, app, screen, bolna, chat)
 *   woh allowlist me pehle se hai. Koi API key/login
 *   token is darwaze se bahar nahi jata — status me
 *   bhi nahi.
 * - Settings > Advanced se darwaza band karna aur
 *   pairing hatana (revoke) user ke haath me hai.
 */
object Door {

    private const val PREFS = "jenna_door"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TOKEN_HASH = "token_hash"
    private const val KEY_PAIRED_NAME = "paired_name"
    private const val KEY_PAIRED_AT = "paired_at"
    private const val KEY_LAST_SEEN = "last_seen"

    const val ACTION_PAIR_DECIDE =
        "com.radhe.assistant.DOOR_PAIR_DECIDE"
    private const val CHANNEL_ID = "jenna_door"
    private const val NOTIFICATION_ID = 1007
    private const val PAIR_WAIT_SECONDS = 110L
    private const val PAIR_COOLDOWN_MS = 30_000L

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) cancelPending("Darwaza band kar diya gaya.")
    }

    fun isPaired(context: Context): Boolean =
        !prefs(context).getString(KEY_TOKEN_HASH, "")
            .isNullOrBlank()

    fun pairedName(context: Context): String =
        prefs(context).getString(KEY_PAIRED_NAME, "") ?: ""

    /** Pairing hatao: purana token turant bekaar. */
    fun revoke(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN_HASH)
            .remove(KEY_PAIRED_NAME)
            .remove(KEY_PAIRED_AT)
            .apply()
        cancelPending("Pairing hata di gayi.")
    }

    fun statusLine(context: Context): String {
        val state = GatewayServer.statusWord()
        return when {
            !isEnabled(context) ->
                "Muse darwaza: band (Settings > Advanced " +
                    "se chalu hoga)"
            isPaired(context) ->
                "Muse darwaza: $state, " +
                    "${pairedName(context).ifBlank { "Muse" }} " +
                    "judi hai (port ${GatewayServer.PORT}, " +
                    "sirf Tailscale)"
            else ->
                "Muse darwaza: $state, pairing baki hai " +
                    "(port ${GatewayServer.PORT}, " +
                    "sirf Tailscale)"
        }
    }

    /** Tailscale private pata hai kya (100.64.0.0/10
     *  ya fd7a:115c:a1e0::/48). */
    fun isTailscaleAddress(address: InetAddress?): Boolean {
        val bytes = address?.address ?: return false
        if (bytes.size == 4) {
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            return first == 100 && second in 64..127
        }
        if (bytes.size == 16) {
            // fd7a:115c:a1e0::/48
            val head = intArrayOf(0xFD, 0x7A, 0x11, 0x5C, 0xA1, 0xE0)
            for (i in head.indices) {
                if ((bytes[i].toInt() and 0xFF) != head[i]) {
                    return false
                }
            }
            return true
        }
        return false
    }

    fun isLoopback(address: InetAddress?): Boolean =
        address?.isLoopbackAddress == true

    /** Darwaze tak pahunchne layak pata: Tailscale ya
     *  phone ke andar. Baaki sab bahar. */
    fun isDoorAddress(address: InetAddress?): Boolean =
        isLoopback(address) || isTailscaleAddress(address)

    private fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Bearer token sahi hai kya (constant-time). */
    fun tokenOk(context: Context, authorization: String): Boolean {
        val stored = prefs(context)
            .getString(KEY_TOKEN_HASH, "") ?: ""
        if (stored.isBlank() || !isEnabled(context)) return false
        val split = authorization.indexOf(' ')
        if (split <= 0) return false
        if (!authorization.substring(0, split)
                .equals("Bearer", ignoreCase = true)
        ) {
            return false
        }
        val given = authorization.substring(split + 1).trim()
        if (given.isEmpty()) return false
        val ok = MessageDigest.isEqual(
            hash(given).toByteArray(StandardCharsets.UTF_8),
            stored.toByteArray(StandardCharsets.UTF_8)
        )
        if (ok) {
            prefs(context).edit()
                .putLong(KEY_LAST_SEEN, System.currentTimeMillis())
                .apply()
        }
        return ok
    }

    // ---- Pairing ----

    private class PairRequest(
        val id: String,
        val name: String,
        val code: String,
        val latch: CountDownLatch = CountDownLatch(1)
    ) {
        @Volatile var token: String? = null
        @Volatile var reason: String = "Pairing ka samay khatam."
    }

    @Volatile
    private var pending: PairRequest? = null

    @Volatile
    private var lastPairAtMs = 0L

    /**
     * Pairing maang: phone par khabar jayegi, user ke
     * haan dabane ka intezaar hoga. Natija: token (sirf
     * haan par) ya wajah. Ek samay par ek hi maang;
     * baar-baar maang par thanda intezaar (khabar ka
     * dher nahi lagega).
     */
    fun requestPair(
        context: Context,
        rawName: String,
        rawCode: String
    ): Pair<String?, String> {
        if (!isEnabled(context)) {
            return null to "Darwaza band hai. Settings > " +
                "Advanced se chalu karo."
        }
        val name = PromptFence.strip(rawName)
            .take(40).ifBlank { "Muse" }
        val code = rawCode.filter { it.isDigit() }.take(6)
        if (code.length != 6) {
            return null to "Pairing code 6 ank ka hona chahiye."
        }
        val request: PairRequest
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (pending != null) {
                return null to "Ek pairing maang pehle se " +
                    "intezaar me hai."
            }
            if (now - lastPairAtMs < PAIR_COOLDOWN_MS) {
                return null to "Thodi der ruko, phir pairing " +
                    "maango."
            }
            lastPairAtMs = now
            request = PairRequest(
                id = java.util.UUID.randomUUID().toString(),
                name = name,
                code = code
            )
            pending = request
        }
        try {
            notifyPairRequest(context, request)
            val answered = request.latch.await(
                PAIR_WAIT_SECONDS, TimeUnit.SECONDS
            )
            if (!answered) {
                return null to "Phone par haan nahi mili, " +
                    "pairing nahi hui."
            }
            val token = request.token
            return if (token != null) {
                token to "Pairing ho gayi."
            } else {
                null to request.reason
            }
        } catch (ignored: Throwable) {
            return null to "Pairing beech me ruk gayi."
        } finally {
            synchronized(this) {
                if (pending === request) pending = null
            }
            dismissPairNotification(context)
        }
    }

    /** Khabar ke Haan/Na button se aaya faisla. */
    fun decide(context: Context, id: String, approve: Boolean) {
        val request = pending ?: return
        if (request.id != id) return
        if (approve) {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val token = bytes.joinToString("") {
                "%02x".format(it)
            }
            prefs(context).edit()
                .putString(KEY_TOKEN_HASH, hash(token))
                .putString(KEY_PAIRED_NAME, request.name)
                .putLong(
                    KEY_PAIRED_AT, System.currentTimeMillis()
                )
                .apply()
            request.token = token
        } else {
            request.reason = "Phone par na kar diya gaya, " +
                "pairing nahi hui."
        }
        request.latch.countDown()
    }

    private fun cancelPending(reason: String) {
        val request = pending ?: return
        request.reason = reason
        request.latch.countDown()
    }

    private fun notifyPairRequest(
        context: Context,
        request: PairRequest
    ) {
        try {
            val ctx = context.applicationContext
            val manager = ctx.getSystemService(
                NotificationManager::class.java
            ) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Jenna darwaza",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            fun decideIntent(approve: Boolean): PendingIntent {
                val intent = Intent(ctx, DoorPairReceiver::class.java)
                    .setAction(ACTION_PAIR_DECIDE)
                    .putExtra("pair_id", request.id)
                    .putExtra("approve", approve)
                return PendingIntent.getBroadcast(
                    ctx,
                    if (approve) 11 else 12,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
            }
            val builder =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(ctx, CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(ctx)
                }
            val text = "${request.name} Tailscale se Jenna " +
                "se judna chahti hai. Code: ${request.code} — " +
                "code milta ho tabhi haan dabao."
            manager.notify(
                NOTIFICATION_ID,
                builder
                    .setContentTitle("Jenna se judne ki maang")
                    .setContentText(text)
                    .setStyle(
                        Notification.BigTextStyle().bigText(text)
                    )
                    .setSmallIcon(
                        android.R.drawable.ic_dialog_info
                    )
                    .setAutoCancel(true)
                    .addAction(
                        Notification.Action.Builder(
                            null, "Haan, jodo", decideIntent(true)
                        ).build()
                    )
                    .addAction(
                        Notification.Action.Builder(
                            null, "Na", decideIntent(false)
                        ).build()
                    )
                    .build()
            )
        } catch (ignored: Throwable) {
        }
    }

    private fun dismissPairNotification(context: Context) {
        try {
            context.applicationContext
                .getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID)
        } catch (ignored: Throwable) {
        }
    }

    // ---- Command allowlist ----

    val COMMANDS = listOf(
        "ping", "status", "device_info", "music",
        "open_app", "speak", "screen_read", "screen_tap",
        "screen_type", "screen_scroll", "screen_global",
        "shizuku_status", "chat"
    )

    /**
     * Allowlist wala command chalao. Natija saaf text.
     * Tala laga ho toh sirf ping/status/device_info —
     * baaki kaam tala khulne ke baad hi.
     */
    suspend fun execute(
        context: Context,
        command: String,
        args: JSONObject
    ): String {
        val ctx = context.applicationContext
        val cmd = command.trim().lowercase()
        if (cmd !in COMMANDS) {
            return "Yeh command darwaze par nahi hai: " +
                PromptFence.strip(cmd).take(40) +
                ". Chal sakte hain: " +
                COMMANDS.joinToString(", ")
        }
        if (cmd !in listOf("ping", "status", "device_info") &&
            AppLock.isLocked(ctx)
        ) {
            return "Jenna par tala laga hai. Pehle tala " +
                "kholo, phir yeh kaam hoga."
        }
        return try {
            when (cmd) {
                "ping" -> "pong — Jenna darwaza zinda hai, " +
                    "version ${appVersion(ctx)}"
                "status" -> statusText(ctx)
                "device_info" ->
                    DeviceInfoTool(ctx).run("{}")
                "music" -> music(ctx, args)
                "open_app" -> runTool(
                    OpenAppTool(ctx),
                    JSONObject().put(
                        "name",
                        args.optString("name").take(80)
                    ).toString()
                )
                "speak" -> VoiceEngine.speak(
                    ctx, args.optString("text").take(500)
                )
                "screen_read" ->
                    runTool(ScreenReadTool(), "{}")
                "screen_tap" -> runTool(
                    ScreenTapTool(), args.toString()
                )
                "screen_type" -> runTool(
                    ScreenTypeTool(), args.toString()
                )
                "screen_scroll" -> runTool(
                    ScreenScrollTool(), args.toString()
                )
                "screen_global" -> runTool(
                    ScreenGlobalTool(), args.toString()
                )
                "shizuku_status" -> ShizukuControl.info(ctx)
                "chat" -> chat(ctx, args)
                else -> "Command samajh nahi aaya."
            }
        } catch (error: Throwable) {
            "Kaam nahi hua: " +
                PromptFence.strip(
                    error.message ?: error.javaClass.simpleName
                ).take(200)
        }
    }

    /**
     * Tool uski taiyaari-bandhan ke saath chalao (screen
     * wale tool dabbe bina seedha run() mana karte hain;
     * pairing hi yaha user ki haan hai, isliye dabba
     * nahi khulega par app-bandhan jaanch waisi hi
     * chalegi — screen badal gayi ho toh kaam rukega).
     */
    private suspend fun runTool(tool: Tool, argsJson: String): String {
        val prepared = tool.prepareApproval(argsJson)
        if (prepared.abortResult != null) {
            return prepared.abortResult
        }
        return try {
            tool.runPrepared(argsJson, prepared)
        } finally {
            try {
                tool.discardPrepared(prepared)
            } catch (ignored: Throwable) {
            }
        }
    }

    private suspend fun music(
        context: Context,
        args: JSONObject
    ): String {
        val action = args.optString("action")
            .trim().lowercase()
        val allowed = listOf(
            "now_playing", "play", "pause", "toggle",
            "next", "previous", "open_lark"
        )
        if (action !in allowed) {
            return "Music ka yeh kaam darwaze par nahi hai: " +
                PromptFence.strip(action).take(40)
        }
        return MusicControlTool(context).run(
            JSONObject().put("action", action).toString()
        )
    }

    private suspend fun chat(
        context: Context,
        args: JSONObject
    ): String {
        val text = args.optString("text").trim().take(4000)
        if (text.isBlank()) return "Message khaali hai."
        // background=true: khatarnak tool anumati handler
        // na hone par apne aap mana — bina dekhe khatarnak
        // kaam darwaze se bhi nahi hoga.
        return AssistantApp.from(context)
            .agent.reply(text, background = true) { }
    }

    private suspend fun statusText(context: Context): String {
        val storage = try {
            val stat = android.os.StatFs(
                context.filesDir.absolutePath
            )
            val freeGb = stat.availableBytes / (1024L * 1024 * 1024)
            "${freeGb} GB khaali"
        } catch (ignored: Throwable) {
            "pata nahi"
        }
        return buildString {
            append("Jenna version: ").append(appVersion(context))
            append("\n").append(DeviceInfoTool(context).run("{}"))
            append("\nStorage: ").append(storage)
            append("\nScreen control: ").append(
                if (ScreenControlService.isRunning) {
                    "CHALU"
                } else {
                    "band"
                }
            )
            append("\n").append(statusLine(context))
        }
    }

    fun appVersion(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName ?: "?"
    } catch (ignored: Throwable) {
        "?"
    }
}

/** Pairing khabar ke Haan/Na button yaha aate hain.
 *  exported=false — bahar ki app yeh faisla nahi bhej
 *  sakti, sirf apni khabar ke button. */
class DoorPairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        try {
            if (intent?.action != Door.ACTION_PAIR_DECIDE) return
            val ctx = context?.applicationContext ?: return
            val id = intent.getStringExtra("pair_id") ?: return
            val approve = intent.getBooleanExtra("approve", false)
            Door.decide(ctx, id, approve)
        } catch (ignored: Throwable) {
        }
    }
}
