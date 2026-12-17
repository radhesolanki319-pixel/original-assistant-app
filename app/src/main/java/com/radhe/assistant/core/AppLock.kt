package com.radhe.assistant.core

import android.content.Context
import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * App lock ki asal haalat — sirf HTML parda nahi.
 *
 * Pehle tala sirf Jenna page ke DOM overlay me tha: widget
 * se Settings, wake/mic, dusri screens aur anumati dabbe
 * bina PIN khul jate the. Ab haalat yaha (native) rehti
 * hai — har screen/raasta yahi jaanchta hai. PIN kabhi
 * rakha nahi jata: namak ke saath PBKDF2 hash hi prefs
 * me hai (purana SHA-256 hash sahi PIN par apne aap
 * PBKDF2 me badal jata hai). Galat koshishon par rukawat
 * bhi yahi hai — page band karke phir kholne se nahi
 * hatti, aur app_lock.xml backup se bahar hai.
 */
object AppLock {

    private const val PREFS = "app_lock"
    private const val GRACE_MS = 60_000L
    private const val PBKDF2_ITERATIONS = 120_000
    private const val MAX_FAILS_BEFORE_WAIT = 5
    private const val MAX_WAIT_MS = 600_000L

    // verify/setPin/disable ek saath: do raaste ek hi
    // samay fail_count/hash na kuchlein.
    private val LOCK = Any()

    // Is process me PIN khul chuka hai ya nahi. Process
    // naya = tala band (PIN set ho toh).
    @Volatile private var unlockedInProcess = false

    // App peeche gaya kab (elapsedRealtime — ghadi badalne
    // se chhoot nahi badhti).
    @Volatile private var backgroundAtElapsed = 0L

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // Prefs padhna fail = tala laga maano (fail-closed):
    // pehle galti par "lock hai hi nahi" ban jata tha aur
    // har screen khul jati thi.
    fun isEnabled(context: Context): Boolean = try {
        prefs(context).contains("pin_hash")
    } catch (ignored: Throwable) {
        true
    }

    /**
     * Tala laga hai ya nahi. Ek minute se zyada peeche
     * raha ho toh yahi jaanch tala phir laga deti hai —
     * koi screen purani "khula hai" haalat par nahi chalegi.
     */
    fun isLocked(context: Context): Boolean {
        val enabled = try {
            prefs(context).contains("pin_hash")
        } catch (ignored: Throwable) {
            // Padh nahi paye toh khula kabhi nahi.
            return true
        }
        if (!enabled) return false
        if (!unlockedInProcess) return true
        val bg = backgroundAtElapsed
        if (bg > 0L &&
            SystemClock.elapsedRealtime() - bg > GRACE_MS
        ) {
            // Taale me dobara jaanch: beech me sahi PIN
            // se tala khul chuka ho (verify bg saaf kar
            // deta hai) toh purani jaanch use phir band
            // nahi karegi.
            synchronized(LOCK) {
                val freshBg = backgroundAtElapsed
                if (unlockedInProcess && freshBg > 0L &&
                    SystemClock.elapsedRealtime() - freshBg >
                    GRACE_MS
                ) {
                    unlockedInProcess = false
                    return true
                }
                return !unlockedInProcess
            }
        }
        return false
    }

    /** App peeche gaya (koi screen saamne nahi). */
    fun onAppBackground() {
        synchronized(LOCK) {
            if (backgroundAtElapsed == 0L) {
                backgroundAtElapsed =
                    SystemClock.elapsedRealtime()
            }
        }
    }

    /** App saamne aaya — chhoot ke andar ho toh khula rahe. */
    fun onAppForeground(context: Context) {
        // isLocked chhoot beet chuki ho toh tala laga dega.
        isLocked(context)
        synchronized(LOCK) { backgroundAtElapsed = 0L }
    }

    private fun pbkdf2(saltHex: String, pin: String): String {
        val salt = saltHex.chunked(2)
            .map { it.toInt(16).toByte() }.toByteArray()
        val spec = PBEKeySpec(
            pin.toCharArray(), salt, PBKDF2_ITERATIONS, 256
        )
        val hash = SecretKeyFactory
            .getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun legacySha256(salt: String, pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((salt + ":" + pin).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Taaza 16-byte namak, chhote hex aksharon me. */
    private fun newSaltHex(): String {
        val saltBytes = ByteArray(16)
        SecureRandom().nextBytes(saltBytes)
        return saltBytes.joinToString("") { "%02x".format(it) }
    }

    /** Naya PIN set karo (sirf jab lock band ho). */
    fun setPin(context: Context, pin: String?): Boolean =
        synchronized(LOCK) { setPinLocked(context, pin) }

    private fun setPinLocked(
        context: Context, pin: String?
    ): Boolean = try {
        val clean = pin?.trim().orEmpty()
        // Hash hai ya nahi, yahi safal padh kar pakka karo:
        // padhna fail ho toh purana hash overwrite kabhi
        // nahi (isEnabled fail-closed hai, par yaha asal
        // "hash nahi hai" ka saboot chahiye).
        val existing = prefs(context)
            .getString("pin_hash", null)
        if (!clean.matches(Regex("[0-9]{4}")) ||
            existing != null ||
            prefs(context).contains("pin_hash")
        ) {
            false
        } else {
            val salt = newSaltHex()
            val saved = prefs(context).edit()
                .putString("pin_salt", salt)
                .putString("pin_hash", pbkdf2(salt, clean))
                .putString("pin_algo", "pbkdf2")
                .remove("fail_count")
                .remove("wait_until")
                .remove("wait_until_elapsed")
                .commit()
            if (saved) {
                unlockedInProcess = true
                // Purana peeche-samay bacha ho toh naya
                // tala turant phir band ho jata tha
                // (verify wala hi saaf yaha bhi).
                backgroundAtElapsed = 0L
            }
            saved
        }
    } catch (ignored: Throwable) {
        false
    }

    /**
     * PIN jaancho. Lagatar galat koshishon par intezaar
     * lagta hai (5 galat = 30 second, phir dugna, zyada
     * se zyada 10 minute) — intezaar prefs me hai, app
     * band karke kholne se nahi hatta. Sahi PIN par
     * tala khulta hai aur purana hash PBKDF2 ban jata hai.
     */
    fun verify(context: Context, pin: String?): Boolean =
        synchronized(LOCK) { verifyLocked(context, pin) }

    private fun verifyLocked(
        context: Context, pin: String?
    ): Boolean = try {
        val clean = pin?.trim().orEmpty()
        val prefs = prefs(context)
        val salt = prefs.getString("pin_salt", null)
        val hash = prefs.getString("pin_hash", null)
        if (salt == null || hash == null ||
            !clean.matches(Regex("[0-9]{4}"))
        ) {
            false
        } else if (waitRemainingMs(prefs) > 0L) {
            false
        } else {
            val algo = prefs.getString("pin_algo", null)
            val candidate = if (algo == "pbkdf2") {
                pbkdf2(salt, clean)
            } else {
                legacySha256(salt, clean)
            }
            val ok = MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                hash.toByteArray(Charsets.UTF_8)
            )
            if (ok) {
                val edit = prefs.edit()
                    .remove("fail_count").remove("wait_until")
                    .remove("wait_until_elapsed")
                if (algo != "pbkdf2") {
                    // Purana hash sahi PIN par PBKDF2 banta
                    // hai, par taaze namak ke saath: purana
                    // namak yaha hex maan kar khola jata tha,
                    // isliye hex na hone par (dusre build ka
                    // namak) sahi PIN par bhi tala band reh
                    // jata tha. Legacy jaanch upar namak ko
                    // jaisa hai waisa hi istemal karti hai —
                    // uska roop andaaz se nahi badla gaya.
                    // Badlav ki koi galti sahi PIN ko nahi
                    // rokegi; purana hash waisa hi rahega
                    // aur agli sahi koshish par phir koshish
                    // hogi.
                    try {
                        val freshSalt = newSaltHex()
                        val freshHash = pbkdf2(freshSalt, clean)
                        edit.putString("pin_salt", freshSalt)
                            .putString("pin_hash", freshHash)
                            .putString("pin_algo", "pbkdf2")
                    } catch (ignored: Throwable) {
                    }
                }
                edit.commit()
                unlockedInProcess = true
                backgroundAtElapsed = 0L
                true
            } else {
                val fails = prefs.getInt("fail_count", 0) + 1
                val edit = prefs.edit().putInt("fail_count", fails)
                if (fails >= MAX_FAILS_BEFORE_WAIT) {
                    val over = fails - MAX_FAILS_BEFORE_WAIT
                    val waitMs = minOf(
                        30_000L shl minOf(over, 5), MAX_WAIT_MS
                    )
                    // Intezaar elapsedRealtime par bandha:
                    // ghadi peeche karne se nahi katega,
                    // process marne par bhi bacha rahega.
                    // Seema imaandari se: phone reboot ho
                    // toh elapsedRealtime shuru se chalta
                    // hai, isliye wall-clock wala purana
                    // nishan bhi saath rakha hai aur reboot
                    // jaisi haalat me wahi (seema-band)
                    // maana jata hai.
                    edit.putLong(
                        "wait_until",
                        System.currentTimeMillis() + waitMs
                    ).putLong(
                        "wait_until_elapsed",
                        SystemClock.elapsedRealtime() + waitMs
                    )
                }
                edit.commit()
                false
            }
        }
    } catch (ignored: Throwable) {
        false
    }

    /**
     * Intezaar kitna bacha. Elapsed wala nishan mukhya hai
     * (ghadi badalna bekaar); woh reboot ke baad ka lage
     * (bacha samay seema se zyada) toh wall-clock wala
     * seema-band maana jata hai. Purana sirf-wall wala
     * nishan pehli baar elapsed me badal jata hai, zyada
     * se zyada [MAX_WAIT_MS] — purana intezaar tootta nahi,
     * ghadi peeche karke badhaya bhi nahi ja sakta.
     */
    private fun waitRemainingMs(
        prefs: android.content.SharedPreferences
    ): Long {
        val elapsedUntil = prefs.getLong(
            "wait_until_elapsed", 0L
        )
        var elapsedStale = false
        if (elapsedUntil > 0L) {
            val remaining = elapsedUntil -
                SystemClock.elapsedRealtime()
            if (remaining in 1..MAX_WAIT_MS) return remaining
            if (remaining <= 0L) return 0L
            // remaining seema se zyada: reboot (elapsed
            // reset) ya chhed-chhad — wall par giro.
            elapsedStale = true
        }
        val wallRemaining = prefs.getLong("wait_until", 0L) -
            System.currentTimeMillis()
        if (wallRemaining <= 0L) return 0L
        val capped = minOf(wallRemaining, MAX_WAIT_MS)
        if (elapsedUntil <= 0L || elapsedStale) {
            // Purana/reboot wala nishan elapsed me badlo
            // taaki aage ghadi badalna kaam na kare —
            // pehle reboot wale haal me har jaanch wall
            // se gin ti thi aur ghadi peeche rakhne par
            // intezaar kabhi khatm hi nahi hota tha.
            try {
                prefs.edit().putLong(
                    "wait_until_elapsed",
                    SystemClock.elapsedRealtime() + capped
                ).commit()
            } catch (ignored: Throwable) {
            }
        }
        return capped
    }

    /** Sahi PIN par hi lock band hoga. */
    fun disable(context: Context, pin: String?): Boolean =
        synchronized(LOCK) { disableLocked(context, pin) }

    private fun disableLocked(
        context: Context, pin: String?
    ): Boolean = try {
        if (!verify(context, pin)) {
            false
        } else {
            val cleared = prefs(context).edit().clear().commit()
            // Mitaana fail ho toh bhi process khula nahi
            // rahega: prefs me tala bacha hai, haalat bhi
            // band wali hi sach hai (fail-closed).
            unlockedInProcess = false
            cleared
        }
    } catch (ignored: Throwable) {
        unlockedInProcess = false
        false
    }
}
