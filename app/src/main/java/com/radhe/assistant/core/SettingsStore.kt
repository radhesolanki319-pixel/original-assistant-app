package com.radhe.assistant.core

import android.content.Context

/**
 * User ki settings — provider, model, key.
 *
 * Pakke niyam:
 * - Stored provider/model/key kabhi reset ya override nahi hoga.
 * - Khaali save purani value nahi mitata.
 * - Key Android Keystore se band (encrypt) rehti hai — KeyVault dekho.
 *   Phase 0 ki saaf-text wali key mile toh use tijori me le jakar
 *   saaf wali mita dete hain (migration, ek baar).
 */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val vault = KeyVault(context)

    init {
        migratePlainKeyIfAny()
    }

    var providerUrl: String
        get() = prefs.getString(KEY_PROVIDER_URL, "") ?: ""
        set(value) {
            if (value.isNotBlank()) {
                prefs.edit().putString(KEY_PROVIDER_URL, value.trim()).apply()
            }
        }

    var model: String
        get() = prefs.getString(KEY_MODEL, "") ?: ""
        set(value) {
            if (value.isNotBlank()) {
                prefs.edit().putString(KEY_MODEL, value.trim()).apply()
            }
        }

    var apiKey: String
        get() = vault.get()
        set(value) {
            if (value.isNotBlank()) {
                vault.put(value.trim())
            }
        }

    /**
     * Gateway server ka token — pehli baar banta hai, phir wahi
     * rehta hai (Jobs screen me dikhta hai). Sirf phone ke andar
     * (127.0.0.1) kaam aata hai.
     */
    @Synchronized
    fun gatewayToken(): String {
        val existing = prefs.getString(KEY_GATEWAY_TOKEN, "") ?: ""
        if (existing.isNotBlank()) return existing
        val fresh = java.util.UUID.randomUUID().toString()
        prefs.edit().putString(KEY_GATEWAY_TOKEN, fresh).apply()
        return fresh
    }

    /** Agent chal sakta hai ya nahi — teeno cheezein maujood hon. */
    fun isConfigured(): Boolean =
        providerUrl.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()

    /**
     * Kuch bhi pehle se stored hai kya. Owner seed sirf tab lagega
     * jab yeh jhooth ho — ek bhi cheez stored ho toh haath nahi lagega.
     */
    fun hasAnyStored(): Boolean =
        providerUrl.isNotBlank() || model.isNotBlank() || vault.hasSecret()

    private fun migratePlainKeyIfAny() {
        try {
            val plain = prefs.getString(KEY_API_KEY_PLAIN_OLD, null)
            if (!plain.isNullOrBlank()) {
                if (!vault.hasSecret()) {
                    vault.put(plain)
                }
                prefs.edit().remove(KEY_API_KEY_PLAIN_OLD).apply()
            }
        } catch (ignored: Throwable) {
            // Migration atke toh bhi app chalegi; key Settings se
            // dobara dali ja sakti hai.
        }
    }

    companion object {
        private const val PREFS_NAME = "assistant_settings"
        private const val KEY_PROVIDER_URL = "provider_url"
        private const val KEY_MODEL = "model"
        private const val KEY_API_KEY_PLAIN_OLD = "api_key"
        private const val KEY_GATEWAY_TOKEN = "gateway_token"
    }
}
