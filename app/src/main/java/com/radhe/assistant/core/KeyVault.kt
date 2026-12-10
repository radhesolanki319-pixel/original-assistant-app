package com.radhe.assistant.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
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

    /** Key rakho (encrypt karke). Khaali value purani key nahi mitati. */
    fun put(secret: String) {
        if (secret.isBlank()) return
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(secret.trim().toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(KEY_CIPHER_TEXT, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .apply()
        } catch (ignored: Throwable) {
            // Tijori band na ho toh bhi app chalti rahegi; key save
            // nahi hogi aur Settings me khaali dikhegi — imaandar halat.
        }
    }

    /** Key padho (decrypt karke). Na mile ya galti ho toh khaali. */
    fun get(): String {
        return try {
            val cipherText = prefs.getString(KEY_CIPHER_TEXT, null) ?: return ""
            val iv = prefs.getString(KEY_IV, null) ?: return ""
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

    fun hasSecret(): Boolean =
        !prefs.getString(KEY_CIPHER_TEXT, null).isNullOrEmpty()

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
        private const val PREFS_NAME = "assistant_vault"
        private const val KEY_CIPHER_TEXT = "api_key_cipher"
        private const val KEY_IV = "api_key_iv"
        private const val KEY_ALIAS = "assistant_api_key"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}
