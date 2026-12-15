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

    /** Haal me lagatar fail chal rahi hai ya nahi —
     *  status line "chalu" ka jhooth na bole. */
    fun isFailing(): Boolean = total >= 2

    /** Token/channel badla toh purani streak naye
     *  config par nahi chadhegi. Badlav hua toh true. */
    fun onConfig(config: String): Boolean {
        if (config == lastConfig) return false
        lastConfig = config
        reset()
        return true
    }

    fun onSuccess() = reset()

    private fun reset() {
        total = 0
        auth = 0
        firstAt = 0L
        authFirstAt = 0L
        bellSent = false
    }

    fun onFailure(context: Context, kind: FailKind) {
        try {
            val now = System.currentTimeMillis()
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
            bellSent = true
            NewsStore.add(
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
