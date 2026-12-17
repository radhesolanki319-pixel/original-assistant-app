package com.radhe.assistant.gateway

import android.content.Context
import com.radhe.assistant.core.NewsStore

/**
 * Chat darwaza lagatar fail ho toh bell khabar
 * (2026-12-16). Pehle token galat ho ya internet
 * lambe samay band rahe, darwaza chup-chaap backoff
 * me ghumta rehta tha aur haal phir bhi "chalu"
 * bolta tha — user ko pata hi nahi chalta tha ki
 * bahar se message aana band hai.
 *
 * Do tarah ki fail alag ginti me:
 * - AUTH: token/channel galat — khud theek nahi
 *   hoga, isliye jaldi khabar (4 fail + 60 second;
 *   pal-bhar ki proxy 401 par khabar nahi).
 * - TRANSIENT: network/5xx/rate — pal-bhar ki
 *   rukawat aam hai, isliye der se khabar
 *   (5 fail + 10 minute).
 * Ek band-streak me ek hi khabar (latch) — NewsStore
 * ka dohra rok sirf na-padhi khabar par hai, padhte
 * hi wahi khabar har poll par phir jud jati.
 * Safalta ya token/channel badlav par sab saaf.
 * Title/body pakke shabd, koi error-code/token nahi.
 *
 * Har darwaze ka apna instance, sirf usi ke poll
 * thread se badalta hai; status ke liye total
 * volatile hai.
 */
enum class FailKind { AUTH, TRANSIENT }

class GatewayFailWatch(private val name: String) {

    @Volatile private var total = 0
    private var auth = 0
    private var firstAt = 0L
    private var authFirstAt = 0L
    private var bellSent = false
    private var lastConfig: String? = null

    // Bhejne ki alag streak: fetch safal hona likhne ki
    // ijazat ka saboot nahi hai (bot block/kick, channel
    // par likhna band — padhna chalta rehta hai). Isliye
    // fetch ki safalta ise kabhi saaf nahi karti; sirf
    // asal jawab jaana ya config badlav saaf karta hai.
    @Volatile private var sendTotal = 0
    private var sendAuth = 0
    private var sendFirstAt = 0L
    private var sendAuthFirstAt = 0L
    private var sendBellSent = false

    /** Haal me lagatar fail chal rahi hai ya nahi —
     *  status line "chalu" ka jhooth na bole. */
    fun isFailing(): Boolean = total >= 2

    fun isSendFailing(): Boolean = sendTotal >= 2

    /** Token/channel badla toh purani streak naye
     *  config par nahi chadhegi. Badlav hua toh true. */
    @Synchronized
    fun onConfig(config: String): Boolean {
        // Config me bot token hota hai — asal value heap
        // me pakde mat rakho, sirf ungli-nishan (hash).
        val fingerprint = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(config.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (fingerprint == lastConfig) return false
        lastConfig = fingerprint
        reset()
        resetSend()
        return true
    }

    @Synchronized
    fun onSuccess() = reset()

    private fun reset() {
        total = 0
        auth = 0
        firstAt = 0L
        authFirstAt = 0L
        bellSent = false
    }

    private fun resetSend() {
        sendTotal = 0
        sendAuth = 0
        sendFirstAt = 0L
        sendAuthFirstAt = 0L
        sendBellSent = false
    }

    /** Darwaza band (token/channel khaali) — purani
     *  bhejna-streak band haalat par nahi chadhegi. */
    @Synchronized
    fun onSendReset() = resetSend()

    /** Asal jawab gaya — likhne ki ijazat sabit.
     *  Throttle bhi saaf, taaki phir bigde toh khabar
     *  24 ghante ki chuppi me na phanse. */
    @Synchronized
    fun onSendSuccess(context: Context) {
        val wasBell = sendBellSent
        resetSend()
        if (wasBell) {
            NewsStore.clearThrottle(
                context, "gateway_send_fail_$name"
            )
        }
    }

    /** Ek bhejna-koshish fail (jawab ya outbox chakkar,
     *  tukda-dar-tukda nahi). Wahi seema jo fetch ki:
     *  AUTH 4 + 60s, baaki 5 + 10 minute — outbox ki
     *  badhti deri par ek atka jawab bhi samay par
     *  khabar dega, pal-bhar ki rukawat nahi. */
    @Synchronized
    fun onSendFailure(context: Context, kind: FailKind) {
        try {
            val now = System.currentTimeMillis()
            // Ghadi peeche gayi ho toh bhavishya ka nishan
            // bell ko utne samay tak rok deta tha (NewsStore
            // wala hi jaal) — nishan haal par lao.
            if (sendFirstAt > now + 60_000L) sendFirstAt = now
            if (sendAuthFirstAt > now + 60_000L) {
                sendAuthFirstAt = now
            }
            if (sendTotal == 0) sendFirstAt = now
            sendTotal++
            if (kind == FailKind.AUTH) {
                if (sendAuth == 0) sendAuthFirstAt = now
                sendAuth++
            } else {
                sendAuth = 0
                sendAuthFirstAt = 0L
            }
            if (sendBellSent) return
            val authDue = sendAuth >= 4 &&
                now - sendAuthFirstAt >= 60_000L
            val downDue = sendTotal >= 5 &&
                now - sendFirstAt >= 600_000L
            if (!authDue && !downDue) return
            // Latch sirf khabar asal me judne par: bell
            // store kharab ho toh addThrottled false
            // deta tha par latch lag jata tha — poori
            // streak me khabar phir kabhi nahi aati thi,
            // store theek hone ke baad bhi nahi. Throttle
            // par false aaye toh agli fail par wahi jaanch
            // sasti hai, dohra khabar nahi banti.
            sendBellSent = NewsStore.addThrottled(
                context,
                "gateway_send_fail_$name",
                "🔔",
                "$name par jawab bhejna atka hai",
                if (authDue) {
                    "Bot ko waha likhne ki ijazat nahi " +
                        "mil rahi. Block/kick ya channel " +
                        "ki anumati jaanch lo."
                } else {
                    "Kaafi der se jawab nahi ja raha. " +
                        "Internet jaanch lo, phir bhi " +
                        "atke toh Settings dekho."
                }
            )
        } catch (ignored: Throwable) {
        }
    }

    @Synchronized
    fun onFailure(context: Context, kind: FailKind) {
        try {
            val now = System.currentTimeMillis()
            if (firstAt > now + 60_000L) firstAt = now
            if (authFirstAt > now + 60_000L) authFirstAt = now
            if (total == 0) firstAt = now
            total++
            if (kind == FailKind.AUTH) {
                if (auth == 0) authFirstAt = now
                auth++
            } else {
                auth = 0
                authFirstAt = 0L
            }
            if (bellSent) return
            val authDue = auth >= 4 && now - authFirstAt >= 60_000L
            val downDue = total >= 5 && now - firstAt >= 600_000L
            if (!authDue && !downDue) return
            // Bhejne wali streak wala hi niyam: khabar
            // judne par hi latch, warna agli fail par
            // phir koshish (dohra rok NewsStore me hai).
            bellSent = NewsStore.add(
                context,
                "🔔",
                "$name darwaza atka hai",
                if (authDue) {
                    "Bot token ya channel kaam nahi kar " +
                        "raha. Settings me jaanch lo."
                } else {
                    "Kaafi der se jud nahi pa raha. " +
                        "Internet jaanch lo, phir bhi " +
                        "atke toh Settings dekho."
                },
                "main"
            )
        } catch (ignored: Throwable) {
        }
    }
}
