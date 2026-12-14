package com.radhe.assistant.providers

import com.radhe.assistant.core.SettingsStore

/**
 * Malik ki personal build seed — user ke pakke order par.
 *
 * Fresh install par, jab kuch bhi stored na ho, tabhi provider URL,
 * model aur key seed hote hain taaki pehla chat bina setup chale.
 * Ek bhi cheez pehle se stored ho toh bilkul haath nahi lagta —
 * stored choice kabhi override ya reset nahi hoti. Settings me
 * badla gaya model ya key hamesha waisa hi rahega.
 *
 * Key yaha saaf text me nahi hai; XOR se uljhi hui hex me hai.
 * Yeh sirf casual scraping rokta hai, asal suraksha nahi hai —
 * code padhne wala use nikaal sakta hai. Khatra user ko bataya
 * gaya tha aur usne phir bhi yahi manga.
 */
object OwnerSeed {

    private const val SEED_URL = "https://freellmapi-backup.onrender.com/v1"
    private const val SEED_MODEL = "claude-sonnet-5.5"

    private const val PAD = "radhe-assistant-owner-seed-v1"
    private const val SEED_KEY_HEX = "1413010d09410c1203005e17560c121e56410806141d405054004f14504b54505e5c1e52124b514b45515b404e59455900444b445d5d5318440144"

    /** Sirf fresh install par seed karo. Har galti chup-chaap niglo. */
    fun seedIfFresh(settings: SettingsStore) {
        try {
            if (settings.hasAnyStored()) {
                // Marammat: backup restore par URL/model wapas aa
                // jate hain par Keystore ki chaabi nahi aati, isliye
                // key khaali padhi rehti hai aur seed kabhi dobara
                // nahi lagta tha. URL+model seed wale hi hon aur key
                // hai hi nahi, toh sirf key dobara rakho — stored
                // choice ko haath nahi lagta.
                // Pata aakhir me "/" ke saath ya bade aksharon me
                // stored ho toh bhi wahi seed pata hai — pehle
                // seedha milan fail hota tha aur marammat kabhi
                // lagti hi nahi thi, chat key bina atki rehti thi.
                if (settings.providerUrl.trim().trimEnd('/')
                        .equals(SEED_URL, ignoreCase = true) &&
                    settings.model == SEED_MODEL &&
                    settings.apiKey.isBlank()
                ) {
                    settings.apiKey = decodeKey()
                }
                return
            }
            settings.providerUrl = SEED_URL
            settings.model = SEED_MODEL
            settings.apiKey = decodeKey()
        } catch (ignored: Throwable) {
            // Seed atke toh bhi app chalegi; user Settings se bhar sakta hai.
        }
    }

    private fun decodeKey(): String {
        val pad = PAD.toByteArray(Charsets.UTF_8)
        val bytes = ByteArray(SEED_KEY_HEX.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(SEED_KEY_HEX[i * 2], 16)
            val lo = Character.digit(SEED_KEY_HEX[i * 2 + 1], 16)
            bytes[i] = (((hi shl 4) or lo) xor (pad[i % pad.size].toInt() and 0xFF)).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }
}
