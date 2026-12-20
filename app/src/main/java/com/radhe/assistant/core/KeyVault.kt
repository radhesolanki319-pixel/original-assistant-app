package com.radhe.assistant.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API key ki tijori — Android Keystore se band (AES-GCM encrypt).
 *
 * Key kabhi saaf text me disk par nahi rehti. Encrypt ki hui value
 * aur IV private SharedPreferences me rehte hain; asal chaabi
 * Keystore ke andar hai, app ke bahar nahi nikalti.
 *
 * Har galti par imaandar khaali jawab — tijori kabhi app nahi girayegi.
 * Agar Keystore ki chaabi kabhi invalid ho jaye (lock screen badalna
 * aadi), purani value padhi nahi jayegi aur user ko key dobara
 * dalni hogi; app phir bhi chalegi.
 */
class KeyVault(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Key rakho (encrypt karke). Khaali value purani key nahi
     * mitati. Natija sach: likha aur wapas padhkar milan ho
     * tabhi true — pehle galti chup-chaap nigal jati thi aur
     * bulane wala jhootha "rakha gaya" bol deta tha.
     */
    fun put(secret: String, slot: String = SLOT_MAIN): Boolean {
        if (secret.isBlank()) return false
        // Hadd se bada rahasya (galti se chipkaya poora page)
        // tijori/prefs nahi phulayega; asal key/token isse
        // kahin chhote hote hain. Kata hua rahasya rakhna
        // galat hota, isliye pura mana.
        if (secret.trim().length > MAX_SECRET_CHARS) return false
        // Ek saajha taala: alag-alag KeyVault instance ek saath
        // pehli chaabi banayein toh dusri pehli ko badal kar
        // pehle slot ka rahasya hamesha ke liye band kar deti
        // thi; clear ke baad put rahasya zinda bhi kar sakta tha.
        return synchronized(LOCK) {
            try {
                putLocked(secret.trim(), slot)
            } catch (failure: Throwable) {
                // Sirf pakki mari chaabi ka ilaaj hai (neeche).
                // Baaki har galti — UserNotAuthenticated samet,
                // jo asthaayi hai aur pramanikaran ke baad wahi
                // chaabi phir chal sakti hai — par alias ko
                // haath nahi lagta, imaandar false lautta hai.
                if (isPermanentlyInvalidated(failure)) {
                    recoverInvalidatedKey(secret.trim(), slot)
                } else {
                    false
                }
            }
        }
    }

    /**
     * §457: commit() fail ho toh bhi SharedPreferences ka
     * memory-wala naksha badal chuka hota hai — put() false
     * bolta tha par get() naya rahasya deta tha, aur restart
     * par disk wala purana chup-chaap wapas zinda ho jata
     * tha (ghumaya token bhi aise hi palat sakta tha).
     * Isliye badlav se pehle purani cipher/IV value (aur
     * maujoodgi) pakdo, commit fail par memory bhi wapas
     * karo — SettingsStore.restorePrefs wala hi jaal;
     * dusra commit disk par fail ho tab bhi memory sudhar
     * jati hai, kyunki memory pehle badalti hai.
     */
    private fun snapshotVault(
        keys: List<String>
    ): Map<String, Any?> {
        val all = prefs.all
        val snap = HashMap<String, Any?>()
        for (key in keys) {
            if (all.containsKey(key)) snap[key] = all[key]
        }
        return snap
    }

    private fun restoreVault(
        keys: List<String>,
        snap: Map<String, Any?>
    ) {
        try {
            val editor = prefs.edit()
            for (key in keys) {
                if (snap.containsKey(key)) {
                    when (val value = snap[key]) {
                        is String ->
                            editor.putString(key, value)
                        is Boolean ->
                            editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float ->
                            editor.putFloat(key, value)
                        is Set<*> -> editor.putStringSet(
                            key,
                            value.filterIsInstance<String>()
                                .toSet()
                        )
                        else -> editor.remove(key)
                    }
                } else {
                    editor.remove(key)
                }
            }
            editor.commit()
        } catch (ignored: Throwable) {
        }
    }

    /** Encrypt karke rakho aur wapas padhkar milan karo. */
    private fun putLocked(clean: String, slot: String): Boolean {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        val keys = listOf(cipherKey(slot), ivKey(slot))
        val snap = snapshotVault(keys)
        val committed = try {
            prefs.edit()
                .putString(cipherKey(slot), Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(ivKey(slot), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .commit()
        } catch (failure: Throwable) {
            // §457: commit beech me phenke toh bhi memory
            // badal chuki ho sakti hai — pehle wapas karo,
            // phir galti upar (mari chaabi wala ilaaj
            // put() me waisa hi chalega).
            restoreVault(keys, snap)
            throw failure
        }
        if (!committed) {
            // §457: disk par purana hi hai, memory bhi
            // purani haalat par — get() ab jhootha naya
            // rahasya nahi dega.
            restoreVault(keys, snap)
            return false
        }
        return getLocked(slot) == clean
    }

    /**
     * Galti asal me KeyPermanentlyInvalidatedException hai ya
     * nahi — cause chain samet, par sirf yahi pakki mari
     * haalat. Aam InvalidKeyException / UserNotAuthenticated
     * isme nahi aate: woh asthaayi ho sakte hain aur unpar
     * chaabi mitana bacha hua data hamesha ke liye maar deta.
     */
    private fun isPermanentlyInvalidated(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 8) {
            if (current is KeyPermanentlyInvalidatedException) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * Mari chaabi ka ilaaj (§293 bacha point): pehle alias wahi
     * mita hua milta tha, isliye put() hamesha fail hota tha —
     * user nayi key daale toh bhi kabhi save nahi hoti thi.
     * Ab sirf is pakki haalat me, aur sirf put() par (user khud
     * naya rahasya de raha hai; get() kabhi kuch nahi mitata):
     * 1. Koi bhi slot asal me padha ja raha ho toh chaabi mari
     *    nahi hai — virodh me alias ko haath nahi lagta.
     * 2. Saare sloton ka encrypted data pehle kinare wali
     *    kunji (quarantine) me copy hokar commit hota hai —
     *    maujooda data chup-chaap nahi mitta, aur asal slot
     *    bhi waisi ki waisi rehti hain (sirf put wala slot
     *    naye rahasya se badalta hai, woh bhi user ke kehne par).
     * 3. Tab purana alias hat-ta hai, nayi chaabi banti hai aur
     *    ek hi retry hoti hai. Kuch bhi fail ho toh false —
     *    chakkar nahi, jhootha save nahi.
     * Dhyaan: quarantine copy purani chaabi ke bina padhi nahi
     * ja sakti — woh data mitane se bachane ka saboot hai,
     * wapas laane ka raasta nahi. Mari chaabi ke sloton ko
     * user ko dobara dalna hoga, jaise pehle bhi padta tha.
     */
    private fun recoverInvalidatedKey(clean: String, slot: String): Boolean {
        return try {
            val all = prefs.all
            for (key in all.keys) {
                val existingSlot = when {
                    key == KEY_CIPHER_TEXT -> SLOT_MAIN
                    key.startsWith(CIPHER_PREFIX) ->
                        key.removePrefix(CIPHER_PREFIX)
                    else -> null
                }
                if (!existingSlot.isNullOrBlank() &&
                    getLocked(existingSlot).isNotBlank()
                ) {
                    return false
                }
            }
            val editor = prefs.edit()
            var copied = 0
            for ((key, value) in all) {
                val isVaultData = key == KEY_CIPHER_TEXT ||
                    key == KEY_IV ||
                    key.startsWith(CIPHER_PREFIX) ||
                    key.startsWith(IV_PREFIX)
                if (isVaultData && value is String &&
                    value.isNotEmpty()
                ) {
                    editor.putString(QUARANTINE_PREFIX + key, value)
                    copied++
                }
            }
            if (copied > 0 && !editor.commit()) return false
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
                .apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
            putLocked(clean, slot)
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Key padho (decrypt karke). Na mile ya galti ho toh khaali. */
    fun get(slot: String = SLOT_MAIN): String =
        synchronized(LOCK) { getLocked(slot) }

    private fun getLocked(slot: String): String {
        return try {
            val cipherText = prefs.getString(cipherKey(slot), null) ?: return ""
            val iv = prefs.getString(ivKey(slot), null) ?: return ""
            // Restore/chhed-chhad se aayi hadd-badi value
            // Base64 kholkar memory nahi phulayegi.
            if (cipherText.length > MAX_CIPHER_CHARS ||
                iv.length > MAX_IV_CHARS
            ) {
                return ""
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP))
            )
            val plain = cipher.doFinal(Base64.decode(cipherText, Base64.NO_WRAP))
            String(plain, Charsets.UTF_8)
        } catch (ignored: Throwable) {
            ""
        }
    }

    /**
     * Ek slot ka rahasya asal me mitao. put("") se yeh nahi
     * hota — khaali value purani key bachane ke liye jaan-bujh
     * kar chhod di jati hai (MCP server hatane par token isi
     * wajah se tijori me bacha reh jata tha). Natija sach:
     * mita toh true.
     */
    fun clear(slot: String): Boolean = synchronized(LOCK) { try {
        // §457: putLocked wala ulta jaal — commit fail
        // par memory se rahasya mita dikhta tha par disk
        // par woh bacha rehta tha, restart par "mitaya
        // hua" rahasya wapas zinda ho jata tha. Fail par
        // memory purani haalat par wapas, imaandar false.
        val keys = listOf(
            cipherKey(slot),
            ivKey(slot),
            QUARANTINE_PREFIX + cipherKey(slot),
            QUARANTINE_PREFIX + ivKey(slot)
        )
        val snap = snapshotVault(keys)
        val committed = try {
            prefs.edit()
                .remove(cipherKey(slot))
                .remove(ivKey(slot))
                // Mari chaabi wali kinare copy bhi saath mite:
                // "asal me mitao" ke baad usi slot ka encrypted
                // roop tijori me bacha nahi rehna chahiye.
                .remove(QUARANTINE_PREFIX + cipherKey(slot))
                .remove(QUARANTINE_PREFIX + ivKey(slot))
                .commit()
        } catch (ignored: Throwable) {
            restoreVault(keys, snap)
            false
        }
        if (!committed) {
            restoreVault(keys, snap)
            false
        } else {
            prefs.getString(cipherKey(slot), null)
                .isNullOrEmpty()
        }
    } catch (ignored: Throwable) {
        false
    } }

    /**
     * Rahasya asal me padha ja sakta hai ya nahi — cipher
     * aur IV dono chahiye. Pehle sirf cipher dekha jata
     * tha: IV kho jaye (restore/chhed) toh "key hai" bolta
     * tha par get() hamesha khaali deta tha, aur seed bhi
     * isi jhooth par ruk jata tha — key hamesha ke liye
     * atki rehti thi.
     */
    fun hasSecret(slot: String = SLOT_MAIN): Boolean =
        synchronized(LOCK) {
            // Restore/chhed se prefs me galat type pada
            // ho toh getString phenkta tha — yeh ek
            // raasta jaal ke bahar tha, tijori app gira
            // sakti thi. Galti par imaandar false.
            try {
                !prefs.getString(cipherKey(slot), null)
                    .isNullOrEmpty() &&
                    !prefs.getString(ivKey(slot), null)
                        .isNullOrEmpty()
            } catch (ignored: Throwable) {
                false
            }
        }

    // Main slot purani keys par hi hai — purani key kabhi nahi khoyegi.
    private fun cipherKey(slot: String): String =
        if (slot == SLOT_MAIN) KEY_CIPHER_TEXT else CIPHER_PREFIX + slot

    private fun ivKey(slot: String): String =
        if (slot == SLOT_MAIN) KEY_IV else IV_PREFIX + slot

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private val LOCK = Any()
        const val SLOT_MAIN = "main"
        const val SLOT_BACKUP = "backup"
        const val SLOT_TELEGRAM = "telegram"
        const val SLOT_DISCORD = "discord"
        const val SLOT_SLACK = "slack"
        const val SLOT_WHATSAPP = "whatsapp"
        const val SLOT_BRIDGE_TOKEN = "bridge_token"
        const val SLOT_BRIDGE_SECRET = "bridge_secret"
        const val SLOT_WHATSAPP_SECRET = "whatsapp_secret"
        const val SLOT_GATEWAY = "gateway_token"
        const val SLOT_MCP = "mcp_token"
        const val SLOT_MUSE_DOOR = "muse_door_token"
        const val SLOT_WHATSAPP_VERIFY = "whatsapp_verify"
        const val SLOT_TELEGRAM_PAIR = "telegram_pair"
        const val SLOT_DISCORD_PAIR = "discord_pair"
        const val SLOT_SLACK_PAIR = "slack_pair"
        const val SLOT_GOOGLE_LOGIN = "google_login"
        const val SLOT_CHATGPT_LOGIN = "chatgpt_login"
        private const val PREFS_NAME = "assistant_vault"
        private const val KEY_CIPHER_TEXT = "api_key_cipher"
        private const val KEY_IV = "api_key_iv"
        private const val CIPHER_PREFIX = "api_key_cipher_"
        private const val IV_PREFIX = "api_key_iv_"
        // Mari chaabi ke samay ka encrypted data kinare —
        // ek hi peedhi, har ilaaj par taaza copy se badalti hai.
        private const val QUARANTINE_PREFIX = "invalidated_backup_"
        private const val KEY_ALIAS = "assistant_api_key"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val MAX_SECRET_CHARS = 16_384
        // Cipher seema asal secret se mel khaye:
        // 16_384 akshar UTF-8 me 65_536 byte tak ja
        // sakte hain, Base64 ~87_404 akshar. Pehle
        // seema 32_768 thi — bada (khaas kar gair-
        // ASCII) rahasya put() me likh jata tha par
        // get() use hamesha khaali bolta tha, key
        // atki rehti thi. Ab put jo le, get wahi de.
        private const val MAX_CIPHER_CHARS = 90_000
        private const val MAX_IV_CHARS = 256
    }
}
