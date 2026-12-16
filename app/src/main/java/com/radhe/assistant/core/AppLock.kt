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

    // Is process me PIN khul chuka hai ya nahi. Process
    // naya = tala band (PIN set ho toh).
    @Volatile private var unlockedInProcess = false

    // App peeche gaya kab (elapsedRealtime — ghadi badalne
    // se chhoot nahi badhti).
    @Volatile private var backgroundAtElapsed = 0L

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = try {
        prefs(context).contains("pin_hash")
    } catch (ignored: Throwable) {
        false
    }

    /**
     * Tala laga hai ya nahi. Ek minute se zyada peeche
     * raha ho toh yahi jaanch tala phir laga deti hai —
     * koi screen purani "khula hai" haalat par nahi chalegi.
     */
    fun isLocked(context: Context): Boolean {
        if (!isEnabled(context)) return false
        if (!unlockedInProcess) return true
        val bg = backgroundAtElapsed
        if (bg > 0L &&
            SystemClock.elapsedRealtime() - bg > GRACE_MS
        ) {
            unlockedInProcess = false
            return true
        }
        return false
    }

    /** App peeche gaya (koi screen saamne nahi). */
    fun onAppBackground() {
        if (backgroundAtElapsed == 0L) {
            backgroundAtElapsed = SystemClock.elapsedRealtime()
        }
    }

    /** App saamne aaya — chhoot ke andar ho toh khula rahe. */
    fun onAppForeground(context: Context) {
        // isLocked chhoot beet chuki ho toh tala laga dega.
        isLocked(context)
        backgroundAtElapsed = 0L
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

    /** Naya PIN set karo (sirf jab lock band ho). */
    fun setPin(context: Context, pin: String?): Boolean = try {
        val clean = pin?.trim().orEmpty()
        if (!clean.matches(Regex("[0-9]{4}")) ||
            isEnabled(context)
        ) {
            false
        } else {
            val saltBytes = ByteArray(16)
            SecureRandom().nextBytes(saltBytes)
            val salt = saltBytes.joinToString("") {
                "%02x".format(it)
            }
            val saved = prefs(context).edit()
                .putString("pin_salt", salt)
                .putString("pin_hash", pbkdf2(salt, clean))
                .putString("pin_algo", "pbkdf2")
                .remove("fail_count")
                .remove("wait_until")
                .commit()
            if (saved) unlockedInProcess = true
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
    fun verify(context: Context, pin: String?): Boolean = try {
        val clean = pin?.trim().orEmpty()
        val prefs = prefs(context)
        val salt = prefs.getString("pin_salt", null)
        val hash = prefs.getString("pin_hash", null)
        if (salt == null || hash == null ||
            !clean.matches(Regex("[0-9]{4}"))
        ) {
            false
        } else if (System.currentTimeMillis() <
            prefs.getLong("wait_until", 0L)
        ) {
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
                if (algo != "pbkdf2") {
                    edit.putString("pin_hash", pbkdf2(salt, clean))
                        .putString("pin_algo", "pbkdf2")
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
                        30_000L shl minOf(over, 5), 600_000L
                    )
                    edit.putLong(
                        "wait_until",
                        System.currentTimeMillis() + waitMs
                    )
                }
                edit.commit()
                false
            }
        }
    } catch (ignored: Throwable) {
        false
    }

    /** Sahi PIN par hi lock band hoga. */
    fun disable(context: Context, pin: String?): Boolean = try {
        if (!verify(context, pin)) {
            false
        } else {
            val cleared = prefs(context).edit().clear().commit()
            if (cleared) unlockedInProcess = false
            cleared
        }
    } catch (ignored: Throwable) {
        false
    }
}
