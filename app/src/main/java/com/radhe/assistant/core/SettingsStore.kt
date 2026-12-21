package com.radhe.assistant.core

import android.content.Context
import com.radhe.assistant.providers.ProviderKind
import org.json.JSONArray
import org.json.JSONObject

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
/**
 * Ek turn ke liye provider ki ek-saath li gayi tasveer.
 * Turn chalte samay user Settings badal de toh backup key
 * naye provider ki purane host par nahi jayegi, aur client
 * prakar bhi usi pate ka rahega jis par key ja rahi hai.
 */
data class ProviderSnapshot(
    val url: String,
    val model: String,
    val apiKey: String,
    val kind: ProviderKind,
    val backupKeys: List<String>,
    val auxModel: String,
    val moaModels: List<String>,
    val imageModel: String,
    val transcriptionModel: String,
    val videoModel: String,
    /**
     * Teen dimag ki kataar, sirf is turn ke fallback
     * ke liye (user order 2026-12-17): pehla dimag
     * yeh tasveer khud hai (user ka chuna hua), uske
     * peeche bache hue jude dimag pakke kram me —
     * Antigravity/Google-login, ChatGPT login, Gemini
     * key. Quota/key/login par ek raasta atke aur
     * jawab ka ek akshar bhi na aaya ho toh agla
     * apne aap aazmaya jata hai, har dimag ek turn me
     * ek hi baar. Stored chunav isse kabhi nahi
     * badalta — fallback sirf turn ka hai. Kataar
     * wale snapshot ke andar kataar khaali rehti hai,
     * chakkar nahi banta.
     */
    val fallbacks: List<ProviderSnapshot> = emptyList(),
    /** ChatGPT login ki app-pehchan (rahasya nahi) —
     *  refresh token apiKey khane me aata hai. */
    val chatGptClientId: String = "",
    /** ChatGPT account pehchan (subject, rahasya nahi)
     *  — refresh ke saath ID token aaye toh milan isi
     *  se hota hai. Pehle yeh tasveer me aata hi nahi
     *  tha, isliye jaanch hamesha khaali naam par ruk
     *  jati thi aur dusre account ki pehchan bhi paar
     *  ho sakti thi. */
    val chatGptSubject: String = "",
    /**
     * ChatGPT refresh token ghume (server naya de) toh
     * tijori me pakka karne ka raasta: (purana, naya).
     * Logout ke baad purana token zinda nahi hoga —
     * SettingsStore jaanch karke hi likhta hai.
     * Natija (pakka hua ya nahi) wapas jata hai taaki
     * likhai fail ho toh bulane wala phir koshish kare
     * — pehle safalta dikhti hi nahi thi aur mara
     * purana token tijori me pada reh jata tha.
     */
    val onChatGptRefreshRotated:
        ((String, String) -> Boolean)? = null,
    /** Login raaste par: tijori me abhi stored
     *  refresh token ka SHA-256 hash (khaali = login
     *  nahi). Tasveer purani pad jaye (logout/
     *  account badal jaye) toh purana token POST/
     *  cache/jawab me wapas nahi jayega — jaanch
     *  GoogleLogin/ChatGptLogin me hai. Key wale
     *  raaste par null. */
    val storedLoginHash: (() -> String)? = null
)

class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val vault = KeyVault(context)

    /**
     * commit() fail ho toh bhi SharedPreferences ka
     * memory-wala naksha badal chuka hota hai — sirf
     * tijori wapas karne se nayi host + purani key
     * ki jodi memory me reh jati thi aur agla turn
     * purani key naye host ko bhej sakta tha. Isliye
     * badlav se pehle purani value/ maujoodgi pakdo,
     * fail par memory bhi wapas karo (dusra commit
     * disk par fail ho tab bhi memory sudhar jati
     * hai, kyunki memory pehle badalti hai).
     */
    private fun snapshotPrefs(
        keys: List<String>
    ): Map<String, Any?> {
        val all = prefs.all
        val snap = HashMap<String, Any?>()
        for (key in keys) {
            if (all.containsKey(key)) snap[key] = all[key]
        }
        return snap
    }

    private fun restorePrefs(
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

    /**
     * Samvedansheel toggle (darwaza/mic/approval) pakki
     * likhai se: commit() ka natija jaancho, fail ho toh
     * memory purani haalat par wapas (commit fail par
     * bhi memory badal chuki hoti hai — warna band
     * kiya darwaza is process me band dikhta aur
     * restart par phir chalu milta, ya ulta). Epoch
     * jaisi peedhi sirf safal commit par badlegi.
     * Natija sach = disk par pakka lag gaya; UI fail
     * par imaandar khabar degi, jhoothi haalat nahi.
     */
    private fun commitSensitiveBoolean(
        key: String,
        value: Boolean,
        onCommitted: () -> Unit = {}
    ): Boolean = synchronized(SHARED_LOCK) {
        val snap = snapshotPrefs(listOf(key))
        val ok = try {
            prefs.edit().putBoolean(key, value).commit()
        } catch (ignored: Throwable) {
            false
        }
        if (!ok) {
            restorePrefs(listOf(key), snap)
            false
        } else {
            onCommitted()
            true
        }
    }

    /** Malik-pehchan pakki likhai se (pairing/reset):
     *  commit fail ho toh memory purani haalat par
     *  wapas, warna aadhi pairing restart par
     *  ulta-pad sakti thi. SHARED_LOCK ke andar
     *  bulaya jata hai, taala reentrant hai. */
    private fun commitOwnerLong(
        key: String, value: Long
    ): Boolean = synchronized(SHARED_LOCK) {
        val snap = snapshotPrefs(listOf(key))
        val ok = try {
            prefs.edit().putLong(key, value).commit()
        } catch (ignored: Throwable) {
            false
        }
        if (!ok) restorePrefs(listOf(key), snap)
        ok
    }

    private fun commitOwnerString(
        key: String, value: String
    ): Boolean = synchronized(SHARED_LOCK) {
        val snap = snapshotPrefs(listOf(key))
        val ok = try {
            prefs.edit().putString(key, value).commit()
        } catch (ignored: Throwable) {
            false
        }
        if (!ok) restorePrefs(listOf(key), snap)
        ok
    }

    /** Chunav wali Float setting (awaaz raftaar)
     *  pakki likhai se — wahi niyam jo upar hai:
     *  commit fail par memory purani haalat par,
     *  warna readback safal bolta aur restart par
     *  purana chunav chup-chaap wapas aata tha. */
    private fun commitChoiceFloat(
        key: String, value: Float
    ): Boolean = synchronized(SHARED_LOCK) {
        val snap = snapshotPrefs(listOf(key))
        val ok = try {
            prefs.edit().putFloat(key, value).commit()
        } catch (ignored: Throwable) {
            false
        }
        if (!ok) restorePrefs(listOf(key), snap)
        ok
    }

    // Lambe token yaad me bhi — har gateway request par tijori
    // kholna mehnga hai, aur tijori fail ho toh bhi ek hi token
    // is process me chale (Jobs me dikha = gateway wala).

    // Pairing code yaad me bhi: tijori likhai fail ho toh bhi
    // Settings me dikha code wahi rahe jo darwaza jaanchta hai
    // (pehle har baar naya code ban sakta tha).

    init {
        migratePlainKeyIfAny()
    }


    /**
     * Rahasya token tijori me rakho. Purani saadi-prefs value mile
     * toh wahi tijori me le jakar saadi wali mita do (token badlega
     * nahi — Meta/Jobs me dala hua chalta rahega). Tijori fail ho
     * toh bhi naya token lautega; cache use process bhar pakdega.
     */
    private fun vaultToken(slot: String, plainKey: String, make: () -> String): String {
        val inVault = vault.get(slot)
        if (inVault.isNotBlank()) {
            // Saadi copy bachi ho (purani migration ki
            // apply() process marne par disk tak na
            // pahunchi ho) toh woh hamesha ke liye prefs
            // me padi rehti thi — tijori wala token hi
            // asal hai, saadi copy yahi saaf karo.
            try {
                if (!prefs.getString(plainKey, "").isNullOrBlank()) {
                    prefs.edit().remove(plainKey).commit()
                }
            } catch (ignored: Throwable) {
            }
            return inVault
        }
        val plain = prefs.getString(plainKey, "") ?: ""
        if (plain.isNotBlank()) {
            // §457: put() ka natija hi pakka saboot hai —
            // sirf wapas-padhai memory se bhi mil sakti
            // thi (commit fail par bhi), aur saadi copy
            // mit jati thi jabki disk par token tha hi
            // nahi; restart par token kho jata tha.
            if (vault.put(plain, slot)) {
                prefs.edit().remove(plainKey).commit()
            }
            return plain
        }
        val fresh = make()
        // §386/§457: likhai pakki na ho toh fresh mat
        // lautaao — cache use pakad lega aur restart
        // par token chup-chaap badal jayega. Khaali
        // milega, bulane wala phir koshish karega.
        // Faisla put() ke natije par, wapas-padhai par
        // nahi — woh memory se jhooth bol sakti thi.
        return if (vault.put(fresh, slot)) fresh else ""
    }

    private fun rotateVaultToken(slot: String, plainKey: String, make: () -> String): String {
        val fresh = make()
        val putOk = vault.put(fresh, slot)
        // Commit: apply kho jaye toh purana saadi token
        // prefs me hamesha bacha rehta tha.
        prefs.edit().remove(plainKey).commit()
        // §386/§457: likhai fail ho toh purana hi
        // lautaao — fresh cache me chala jata aur
        // restart par purana (leak/istamal-shuda) wapas
        // zinda hota. Faisla put() ke natije par;
        // wapas-padhai commit-fail wali memory se bhi
        // fresh dikha sakti thi.
        return if (putOk) fresh else vault.get(slot)
    }

    /** Pairing code surakshit andaz se (SecureRandom), aam random nahi. */
    private fun newPairCode(): String =
        (100000 + java.security.SecureRandom().nextInt(900000)).toString()

    // Pairing code ki umar seema (§371): pehle code
    // kabhi expire nahi hota tha — unpaired haalat me
    // leak hua code (screenshot aadi) mahino baad bhi
    // chal jata tha. Ab 30 minute baad purana code
    // bekaar, naya banta hai; Settings kholne par
    // taaza code dikhega. Purane stored code jinke
    // paas samay-nishan nahi hai, ek baar turant
    // badal jayenge.
    private fun pairCode(slot: String, plainKey: String): String =
        synchronized(SHARED_LOCK) {
            val madeAt = try {
                prefs.getLong(plainKey + "_at", 0L)
            } catch (ignored: Throwable) {
                0L
            }
            val now = System.currentTimeMillis()
            if (madeAt <= 0L || now < madeAt ||
                now - madeAt >= PAIR_CODE_TTL_MS
            ) {
                return@synchronized rotatePairCode(
                    slot, plainKey
                )
            }
            cachedPairCodes[slot]
                ?.takeIf { it.isNotBlank() }
                ?.let { return@synchronized it }
            val code = vaultToken(slot, plainKey) { newPairCode() }
            if (code.isNotBlank()) {
                cachedPairCodes[slot] = code
            }
            code
        }

    private fun rotatePairCode(slot: String, plainKey: String): String =
        synchronized(SHARED_LOCK) {
            val oldCode = cachedPairCodes[slot]
                ?: vault.get(slot)
            val code = rotateVaultToken(slot, plainKey) { newPairCode() }
            // §386: badlav pakka na ho (wahi purana
            // code) toh timestamp taaza mat karo —
            // leak hue code ko poori umar phir mil
            // jati thi. Khaali = imaandar fail.
            if (code.isBlank() || code == oldCode) {
                return@synchronized ""
            }
            cachedPairCodes[slot] = code
            try {
                prefs.edit()
                    .putLong(
                        plainKey + "_at",
                        System.currentTimeMillis()
                    )
                    .commit()
            } catch (ignored: Throwable) {
            }
            code
        }

    /**
     * Purani global pairing-rok ki bachi hui kunji saaf
     * karo. Asal rok ab PairingGuard me hai (per-sender
     * saza + unchi global seema, §311) — yaha ki purani
     * ginati/rok koi padhta hi nahi, isliye pairing todne
     * ya code badalne par yeh kunji bas mita di jati hain
     * taaki update se pehle lagi rok ka kachra prefs me
     * hamesha na pade. Stored pairing code/settings ko
     * yeh kabhi nahi chhuta.
     */
    private fun clearPairLock(slot: String) {
        synchronized(SHARED_LOCK) {
            try {
                prefs.edit()
                    .remove(KEY_PAIR_LOCK_PREFIX + slot)
                    .remove(KEY_PAIR_LOCK_ELAPSED_PREFIX + slot)
                    .remove(KEY_PAIR_LOCK_BOOT_PREFIX + slot)
                    .remove(KEY_PAIR_LOCK_REMAIN_PREFIX + slot)
                    .remove(KEY_PAIR_FAIL_PREFIX + slot)
                    .commit()
            } catch (ignored: Throwable) {
            }
        }
    }

    var providerUrl: String
        get() = prefs.getString(KEY_PROVIDER_URL, "") ?: ""
        set(value) {
            // §439: lamba pata kaat kar dusra endpoint
            // nahi banega — seema paar ho toh purana
            // waisa hi (kata save jhoothi safalta thi).
            val clean = value.trim()
            if (clean.isNotBlank() &&
                clean.length <= 2048
            ) synchronized(SHARED_LOCK) {
                prefs.edit().putString(KEY_PROVIDER_URL, clean).apply()
            }
        }

    var model: String
        get() = prefs.getString(KEY_MODEL, "") ?: ""
        set(value) {
            // Chipke quote/backtick saaf karke rakho —
            // warna har jawab model-not-found par atakta
            // tha. Saaf chuna naam waisa hi rehta hai.
            val clean = com.radhe.assistant.providers
                .cleanModelName(value)
            if (clean.isNotBlank() &&
                clean.length <= 256
            ) synchronized(SHARED_LOCK) {
                prefs.edit().putString(KEY_MODEL, clean).apply()
            }
        }

    var apiKey: String
        get() = vault.get()
        set(value) {
            saveApiKey(value)
        }

    /**
     * Key saaf karke tijori me rakho; natija sach — wapas
     * padhkar wahi key mile tabhi true. Pehle save fail
     * hone par bhi bulane wala "save ho gayi" bol deta tha
     * (purani key bachi rehti thi, isliye nayi key daalne
     * par bhi koi fark nahi padta tha).
     */
    fun saveApiKey(value: String): Boolean {
        val clean = SecretClean.clean(value)
        if (clean.isBlank()) return false
        return synchronized(SHARED_LOCK) {
            vault.put(clean) && vault.get() == clean
        }
    }

    /**
     * Provider profile (pata/model/prakar/key) ek hi
     * taale me ek saath badlo — sirf user ke Save dabane
     * par. Pehle key tijori me pehle pakki hoti thi aur
     * pata/model alag-alag setter se baad me badalte the:
     * beech me peeche chalta turn snapshot le toh nayi
     * key purane host par ja sakti thi, aur process mar
     * jaye toh aadhi nayi aadhi purani haalat bachti thi.
     * Ab snapshot wala hi taala poori badlav ko gher ta
     * hai, aur prefs commit() se disk par pakki hoti hai.
     *
     * Niyam wahi purane: null matlab us hisse ko haath
     * mat lagao; khaali pata/model/key purani value
     * rakhta hai; prakar khaali matlab Auto (user ka
     * chunav hai, isliye woh lagta hai). Nayi key tijori
     * me pakki na ho toh kuch bhi nahi badalta. Natija
     * sach: sab lag gaya tabhi true.
     */
    fun saveProviderProfile(
        url: String?,
        modelName: String?,
        kindId: String?,
        key: String?
    ): Boolean = synchronized(SHARED_LOCK) {
        val prefKeys = listOf(
            KEY_PROVIDER_URL, KEY_MODEL, KEY_PROVIDER_KIND
        )
        val prefSnap = snapshotPrefs(prefKeys)
        var vaultOldKey: String? = null
        var vaultChanged = false
        try {
            // §439: lambai jaanch vault chhune se
            // pehle — kata pata/model chup-chaap save
            // hokar "Saved" bolta tha, key kate
            // endpoint par ja sakti thi. Seema paar
            // = kuch nahi badla, false.
            if ((!url.isNullOrBlank() &&
                    url.trim().length > 2048) ||
                (!modelName.isNullOrBlank() &&
                    com.radhe.assistant.providers
                        .cleanModelName(modelName)
                        .length > 256) ||
                (kindId != null &&
                    kindId.trim().length > 32)
            ) {
                return@synchronized false
            }
            val cleanKey = key?.let { SecretClean.clean(it) }
                .orEmpty()
            val oldKey = vault.get()
            val keyChanged =
                cleanKey.isNotBlank() && cleanKey != oldKey
            vaultOldKey = oldKey
            vaultChanged = keyChanged
            if (keyChanged &&
                !(vault.put(cleanKey) && vault.get() == cleanKey)
            ) {
                // §434: put commit ho kar read-back fail
                // ho toh nayi key tijori me reh jati thi
                // aur purane host ki jodi ban jati thi.
                // Purani key wapas (na ho toh saaf).
                if (oldKey.isNotBlank()) {
                    vault.put(oldKey)
                } else {
                    vault.clear(KeyVault.SLOT_MAIN)
                }
                return@synchronized false
            }
            val editor = prefs.edit()
            if (!url.isNullOrBlank()) {
                editor.putString(
                    KEY_PROVIDER_URL, url.trim()
                )
            }
            if (!modelName.isNullOrBlank()) {
                val cleanModel = com.radhe.assistant.providers
                    .cleanModelName(modelName)
                if (cleanModel.isNotBlank()) {
                    editor.putString(
                        KEY_MODEL, cleanModel
                    )
                }
            }
            if (kindId != null) {
                editor.putString(
                    KEY_PROVIDER_KIND, kindId.trim()
                )
            }
            if (editor.commit()) {
                true
            } else {
                // Prefs disk par pakki nahi hui aur key
                // badal chuki hai — purani key wapas rakho
                // taaki nayi key purane host ki jodi na
                // bane. Purani key thi hi nahi toh nayi
                // mita do. Yeh bhi fail ho toh natija
                // jhootha "save ho gaya" kabhi nahi.
                // Memory-wala naksha bhi wapas: warna
                // naya host + purani key chalti rehti.
                restorePrefs(prefKeys, prefSnap)
                if (keyChanged) {
                    if (oldKey.isNotBlank()) {
                        vault.put(oldKey)
                    } else {
                        vault.clear(KeyVault.SLOT_MAIN)
                    }
                }
                false
            }
        } catch (ignored: Throwable) {
            // Beech me galti par bhi aadhi jodi nahi:
            // memory + tijori dono purane.
            restorePrefs(prefKeys, prefSnap)
            if (vaultChanged) {
                try {
                    val old = vaultOldKey.orEmpty()
                    if (old.isNotBlank()) {
                        vault.put(old)
                    } else {
                        vault.clear(KeyVault.SLOT_MAIN)
                    }
                } catch (ignored2: Throwable) {
                }
            }
            false
        }
    }

    /**
     * Gemini model naam ka saaf roop — GeminiClient wali
     * safai ka aaina: chipke quote/backtick, aage ka
     * "models/" ya "google/" jaisa hissa, peeche ka
     * ":free" jaisa hissa aur beech ke space kate hue.
     * Pehle yaha sirf "models/" aur ":suffix" kat-ta tha,
     * toh "google/gemini-…" asal call me sahi model
     * chalta tha par quota-fallback use pehchan nahi
     * pata tha aur chup-chaap chhote model par gir jata
     * tha. Stored naam ko haath nahi lagta, yeh sirf
     * pehchan/fallback ke liye saaf roop hai.
     */
    private fun cleanGeminiModelName(raw: String): String {
        var result = raw.trim()
        while (result.length >= 2 &&
            ((result.first() == '"' && result.last() == '"') ||
                (result.first() == '\'' && result.last() == '\'') ||
                (result.first() == '`' && result.last() == '`'))
        ) {
            result = result.substring(1, result.length - 1).trim()
        }
        return result.removePrefix("models/")
            .substringAfterLast('/')
            .substringBefore(':')
            .filterNot { it.isWhitespace() }
    }

    /** Naam asal me Gemini model ka hai ya nahi —
     *  jaanch saaf roop par hi hoti hai. */
    private fun isGeminiModelName(raw: String): Boolean =
        cleanGeminiModelName(raw)
            .startsWith("gemini", ignoreCase = true)

    /**
     * Provider ki saari cheezein ek taale me ek saath —
     * aadhi purani aadhi nayi haalat kabhi nahi milegi.
     * Likhne wale setter bhi wahi taala lete hain.
     */
    fun providerSnapshot(): ProviderSnapshot = synchronized(SHARED_LOCK) {
        val kind = providerKind()
        val mainModel = model
        val aux = auxModelOrMain()
        // Ek hi tasveer ke liye credential ek-ek baar:
        // asal key, backup pool, dono login token.
        val storedKey = apiKey
        val storedBackupKeys = backupApiKeys()
        val googleToken = googleRefreshToken()
        val chatGptToken = chatGptRefreshToken()
        val chatGptClient = chatGptClientId()
        val chatGptSubjectValue = chatGptSubject()
        // Teen dimag sirf tab kataar me aate hain jab
        // pehla dimag unhi teen me se ek ho. Dusra
        // provider (OpenAI-compatible/Anthropic) user ka
        // apna chunav hai — uski key Gemini key hai ya
        // nahi, yeh andaaze se maan kar use Google par
        // bhejna galat pate par key bhejna hoga, aur
        // ChatGPT/Google login bhi chup-chaap beech me
        // nahi ghusega.
        val threeBrains = kind == ProviderKind.GEMINI ||
            kind == ProviderKind.GOOGLE_LOGIN ||
            kind == ProviderKind.CHATGPT_LOGIN
        // Model Gemini wala hi chalega Gemini raaston
        // par — dusra naam ho toh taiyaar Gemini model,
        // stored model ko haath nahi.
        fun geminiModelOrDefault(raw: String): String =
            if (isGeminiModelName(raw)) {
                cleanGeminiModelName(raw)
            } else {
                "gemini-2.5-flash"
            }
        // ChatGPT model: login ke samay account ki suchi
        // se chuna naam stored hai; pehla dimag ChatGPT
        // ho aur stored model wahi ho toh wahi, warna
        // stored ChatGPT model, woh bhi na ho toh
        // taiyaar naam.
        fun chatGptModelOrDefault(): String {
            val stored = chatGptModel()
            return when {
                kind == ProviderKind.CHATGPT_LOGIN &&
                    mainModel.isNotBlank() &&
                    !isGeminiModelName(mainModel) ->
                    com.radhe.assistant.providers.cleanModelName(mainModel)
                stored.isNotBlank() -> stored
                else -> "gpt-5.5"
            }
        }
        // Har dimag ka raasta, sirf tab jab woh asal me
        // setup ho. Pate seedhe likhe hain taaki core ka
        // provider clienton se chakkar na bane.
        fun googleRoute(): ProviderSnapshot? =
            if (!threeBrains || googleToken.isBlank()) {
                null
            } else {
                ProviderSnapshot(
                    url = "https://daily-cloudcode-pa" +
                        ".googleapis.com",
                    model = geminiModelOrDefault(mainModel),
                    apiKey = googleToken,
                    kind = ProviderKind.GOOGLE_LOGIN,
                    backupKeys = emptyList(),
                    auxModel = geminiModelOrDefault(aux),
                    moaModels = emptyList(),
                    imageModel = "",
                    transcriptionModel = "",
                    videoModel = "",
                    storedLoginHash = {
                        loginTokenHash(googleRefreshToken())
                    }
                )
            }
        fun chatGptRoute(): ProviderSnapshot? =
            if (!threeBrains || chatGptToken.isBlank() ||
                chatGptClient.isBlank()
            ) {
                null
            } else {
                ProviderSnapshot(
                    url = "https://api.openai.com/v1",
                    model = chatGptModelOrDefault(),
                    apiKey = chatGptToken,
                    kind = ProviderKind.CHATGPT_LOGIN,
                    backupKeys = emptyList(),
                    auxModel = chatGptModelOrDefault(),
                    moaModels = emptyList(),
                    imageModel = "",
                    transcriptionModel = "",
                    videoModel = "",
                    chatGptClientId = chatGptClient,
                    chatGptSubject = chatGptSubjectValue,
                    onChatGptRefreshRotated =
                        { expected, fresh ->
                            updateChatGptRefreshToken(
                                expected, fresh
                            )
                        },
                    storedLoginHash = {
                        loginTokenHash(
                            chatGptRefreshToken()
                        )
                    }
                )
            }
        fun geminiKeyRoute(): ProviderSnapshot? {
            if (!threeBrains) return null
            // Key wala raasta asal key se, woh khaali ho
            // toh pehli backup key se banta hai, baaki
            // backup pool me rehti hain — pehle sirf
            // backup rakhi ho toh dusra raasta banta hi
            // nahi tha. Sirf is tasveer ka hai, stored
            // asal/backup key ko haath nahi lagta.
            // Pehla dimag login wala ho toh stored key
            // kisi aur provider ki ho sakti hai (pehle
            // Anthropic/OpenAI chala ho, fir Google/
            // ChatGPT login) — woh key Google ko bhejna
            // galat pate par rahasya bhejna hai aur
            // teesra dimag waise bhi fail hoga. Isliye
            // login-pehle haalat me sirf Gemini-aakar
            // (AIza…/AQ.…) wali key hi is raaste par
            // jayegi. Pehla dimag khud Gemini ho toh
            // key-khana usi ka hai, aakar jo bhi ho.
            val keyRouteKeys = (listOf(storedKey) +
                storedBackupKeys)
                .filter { it.isNotBlank() }
                .filter {
                    kind == ProviderKind.GEMINI ||
                        it.startsWith("AIza") ||
                        it.startsWith("AQ.")
                }
                .distinct()
            if (keyRouteKeys.isEmpty()) return null
            return ProviderSnapshot(
                url = "https://generativelanguage" +
                    ".googleapis.com/v1beta",
                model = geminiModelOrDefault(mainModel),
                apiKey = keyRouteKeys.first(),
                kind = ProviderKind.GEMINI,
                backupKeys = keyRouteKeys.drop(1),
                auxModel = geminiModelOrDefault(aux),
                moaModels = emptyList(),
                imageModel = "",
                transcriptionModel = "",
                videoModel = ""
            )
        }
        // §502: FreeLLMAPI kataar ka chautha raasta —
        // sirf tab jab user ne khud Settings me
        // FreeLLMAPI ka pata aur key rakhi ho (key
        // app me bake nahi hoti). Teen-dimag kataar
        // ke peeche aata hai; pehla dimag khud
        // FreeLLMAPI ho toh primary wahi hai, yeh
        // dohra raasta kind-milan se kat jata hai.
        fun freeLlmRoute(): ProviderSnapshot? {
            val host = providerUrl.trim().lowercase()
                .substringAfter("://")
                .substringBefore('/').substringBefore(':')
            if (host != "freellmapi-backup.onrender.com") {
                return null
            }
            val keys = (listOf(storedKey) + storedBackupKeys)
                .filter { it.isNotBlank() }.distinct()
            if (keys.isEmpty()) return null
            return ProviderSnapshot(
                url = "https://freellmapi-backup" +
                    ".onrender.com/v1",
                model = mainModel.ifBlank {
                    "claude-sonnet-5.5"
                },
                apiKey = keys.first(),
                kind = ProviderKind.OPENAI_COMPAT,
                backupKeys = keys.drop(1),
                auxModel = aux.ifBlank {
                    mainModel.ifBlank { "claude-sonnet-5.5" }
                },
                moaModels = emptyList(),
                imageModel = "",
                transcriptionModel = "",
                videoModel = ""
            )
        }
        // Kataar ka pakka kram: pehla user ka chuna
        // dimag (neeche primary), phir bache hue jude
        // dimag Antigravity-login, ChatGPT, Gemini key
        // ke kram me, aakhir me FreeLLMAPI (§502).
        // Har dimag ek hi baar.
        val routesByKind = listOfNotNull(
            googleRoute(), chatGptRoute(), geminiKeyRoute(),
            freeLlmRoute()
        )
        val fallbacks = routesByKind.filter { it.kind != kind }
        // Asal key khaali ho par backup key rakhi ho toh
        // pehli backup key is tasveer me asal ban kar
        // chalegi, baaki pool me rahengi — login setup
        // ho toh bhi backup key us turn me ghumegi, aur
        // login na ho toh khaali asal key par turn bina
        // koshish nahi rukega. Login kataar me bacha
        // rehta hai: backup key quota par atke toh agla
        // dimag apne aap aazmaya jayega. Yeh sirf is
        // tasveer ka hai — stored asal/backup key,
        // provider aur model achhute rehte hain.
        // Login raaston par yeh nahi lagta: waha backup
        // key Gemini-key wale raaste ki hai, kataar me
        // ja chuki hai, login par bhejna galat hoga.
        val primaryKey: String
        val primaryBackupKeys: List<String>
        when {
            kind == ProviderKind.GOOGLE_LOGIN -> {
                primaryKey = googleToken
                primaryBackupKeys = emptyList()
            }
            kind == ProviderKind.CHATGPT_LOGIN -> {
                primaryKey = chatGptToken
                primaryBackupKeys = emptyList()
            }
            storedKey.isNotBlank() -> {
                primaryKey = storedKey
                primaryBackupKeys = storedBackupKeys
            }
            storedBackupKeys.isNotEmpty() -> {
                primaryKey = storedBackupKeys.first()
                primaryBackupKeys = storedBackupKeys.drop(1)
            }
            else -> {
                primaryKey = storedKey
                primaryBackupKeys = storedBackupKeys
            }
        }
        // Teen-dimag raaston par pata ya model khaali ho
        // toh wahi taiyaar default is tasveer me bharo
        // jo kataar wala raasta istemal karta hai —
        // warna khaali asal par neeche wala jaal agle
        // dimag ko hi asal bana deta aur asal raasta
        // (backup key samet) us turn me kho jata. Sirf
        // khaali khana bharta hai — bhara pata/model
        // user ka chunav hai, use haath nahi lagta, aur
        // kuch save bhi nahi hota. Gemini-jodi par pata
        // khaali + model Gemini wala na ho toh default
        // pata nahi bharte: woh naam Google par chalega
        // hi nahi, waha neeche wala jaal kataar ke pehle
        // dimag ko asal banayega. Dusre prakar par koi
        // default nahi.
        val storedUrl = providerUrl
        // Login token sirf apne pakke host ko jayega:
        // stored URL kabhi badal/import ho jaye toh
        // refresh-token wala raasta ajnabi host par
        // token bhej sakta tha (fallback raaste pakke
        // host par the, primary nahi). Stored chunav
        // prefs me achhuta hai, sirf is tasveer me
        // login kind ka pata pakka host hai.
        val primaryUrl = when {
            kind == ProviderKind.GOOGLE_LOGIN ->
                "https://daily-cloudcode-pa" +
                    ".googleapis.com"
            kind == ProviderKind.CHATGPT_LOGIN ->
                "https://api.openai.com/v1"
            storedUrl.isNotBlank() -> storedUrl
            kind == ProviderKind.GEMINI &&
                (mainModel.isBlank() ||
                    isGeminiModelName(mainModel)) ->
                "https://generativelanguage" +
                    ".googleapis.com/v1beta"
            kind == ProviderKind.GOOGLE_LOGIN &&
                (mainModel.isBlank() ||
                    isGeminiModelName(mainModel)) ->
                "https://daily-cloudcode-pa" +
                    ".googleapis.com"
            kind == ProviderKind.CHATGPT_LOGIN ->
                "https://api.openai.com/v1"
            // §502 fresh default: kuch bhi stored nahi
            // (pata/model/kind sab khaali) toh tasveer
            // me FreeLLMAPI ka pata bharo — user ko
            // sirf key daalni padegi. Stored chunav
            // ho toh yeh kabhi nahi lagta, kuch save
            // bhi nahi hota.
            storedUrl.isBlank() && mainModel.isBlank() &&
                providerKindId.isBlank() ->
                "https://freellmapi-backup.onrender.com/v1"
            else -> storedUrl
        }
        // Login pehla dimag ho toh model bhi wahi
        // safai lega jo kataar wala raasta leta hai
        // (§432): Settings me baad me galat-family
        // naam likh jaye toh woh pakke login host par
        // model-not-found deta tha, aur login akela
        // dimag ho toh jawab hi nahi aata tha. Stored
        // model achhuta hai, sirf tasveer saaf hai.
        // GEMINI kind ko haath nahi — waha pata user
        // ka apna proxy ho sakta hai.
        val primaryModel = when {
            kind == ProviderKind.GOOGLE_LOGIN ->
                geminiModelOrDefault(mainModel)
            kind == ProviderKind.CHATGPT_LOGIN ->
                chatGptModelOrDefault()
            mainModel.isNotBlank() -> mainModel
            kind == ProviderKind.GEMINI ->
                geminiModelOrDefault(mainModel)
            // §502 fresh default model (upar wale pate
            // ke saath ki jodi, sirf kuch stored na ho).
            storedUrl.isBlank() && providerKindId.isBlank() ->
                "claude-sonnet-5.5"
            else -> mainModel
        }
        // Model khaali ho toh chhota (aux) naam bhi
        // khaali rehta tha — peeche wali call khaali
        // naam par jaakar fail hoti thi. Waha bhi
        // tasveer wala asal model hi jayega. ChatGPT
        // par aux bhi ChatGPT model hi hoga, Gemini
        // naam wahan nahi chalega. Google login par
        // bhi wahi safai (§432), khaali aux par
        // tasveer wala asal model.
        val primaryAux = when {
            kind == ProviderKind.CHATGPT_LOGIN ->
                chatGptModelOrDefault()
            kind == ProviderKind.GOOGLE_LOGIN &&
                aux.isNotBlank() ->
                geminiModelOrDefault(aux)
            aux.isNotBlank() -> aux
            threeBrains -> primaryModel
            else -> aux
        }
        val primary = ProviderSnapshot(
            url = primaryUrl,
            model = primaryModel,
            apiKey = primaryKey,
            kind = kind,
            backupKeys = primaryBackupKeys,
            auxModel = primaryAux,
            moaModels = moaModelList(),
            imageModel = imageModel.trim(),
            transcriptionModel = transcriptionModel.trim(),
            videoModel = videoModel.trim(),
            fallbacks = fallbacks,
            chatGptClientId = if (
                kind == ProviderKind.CHATGPT_LOGIN
            ) {
                chatGptClient
            } else {
                ""
            },
            chatGptSubject = if (
                kind == ProviderKind.CHATGPT_LOGIN
            ) {
                chatGptSubjectValue
            } else {
                ""
            },
            onChatGptRefreshRotated = if (
                kind == ProviderKind.CHATGPT_LOGIN
            ) {
                { expected, fresh ->
                    updateChatGptRefreshToken(expected, fresh)
                }
            } else {
                null
            },
            storedLoginHash = when (kind) {
                ProviderKind.GOOGLE_LOGIN -> {
                    { loginTokenHash(googleRefreshToken()) }
                }
                ProviderKind.CHATGPT_LOGIN -> {
                    {
                        loginTokenHash(
                            chatGptRefreshToken()
                        )
                    }
                }
                else -> null
            }
        )
        // Asal raasta khaali ho (key nahi / login nahi /
        // pata-model nahi) par kataar me koi dimag asal
        // me setup ho toh tasveer me kataar ka pehla
        // dimag hi asal ban kar jayega, baaki kataar me
        // bache rahenge — pehle har guard (chat/
        // subagent/MoA) khaali asal par ruk jata tha,
        // setup wala dusra raasta aazmaya hi nahi jata
        // tha. Yeh sirf is tasveer ka hai: stored
        // provider/model/key achhuta rehta hai, logout
        // par login wapas nahi hota. MoA/tasveer wale
        // naam asal tasveer se saath jate hain taaki
        // woh kaam khaali na marein. Backup key asal
        // bani ho toh apiKey khaali nahi rehti, isliye
        // yeh jaal login ko asal nahi banata — login
        // kataar me bacha rehta hai.
        if (fallbacks.isNotEmpty() &&
            (primary.url.isBlank() ||
                primary.model.isBlank() ||
                primary.apiKey.isBlank() ||
                (kind == ProviderKind.CHATGPT_LOGIN &&
                    chatGptClient.isBlank()))
        ) {
            fallbacks.first().copy(
                moaModels = primary.moaModels,
                imageModel = primary.imageModel,
                transcriptionModel =
                    primary.transcriptionModel,
                videoModel = primary.videoModel,
                fallbacks = fallbacks.drop(1)
            )
        } else {
            primary
        }
    }

    /**
     * Gateway server ka token — pehli baar banta hai, phir wahi
     * rehta hai (Jobs screen par dikhta nahi, sirf copy hota
     * hai — screenshot leak band). Sirf phone ke andar
     * (127.0.0.1) kaam aata hai.
     */
    fun gatewayToken(): String = synchronized(SHARED_LOCK) {
        if (cachedGatewayToken.isNotBlank()) return@synchronized cachedGatewayToken
        val token = vaultToken(KeyVault.SLOT_GATEWAY, KEY_GATEWAY_TOKEN) {
            java.util.UUID.randomUUID().toString()
        }
        cachedGatewayToken = token
        token
    }

    /**
     * §382: MCP server darwaza — pehle se BAND, gateway
     * token se alag token. Pehle ek hi token chat/ACP/
     * MCP teeno kholta tha: chat ke liye diya token
     * leak ho toh auzaar bhi khul jate the, aur ek ko
     * marne par teeno client toot-te the. Ab MCP user
     * Jobs se khud chalu kare tabhi chalega; purana
     * bahari MCP client gateway token se band milega
     * (403, wajah ke saath) — naya token dalna hoga.
     * Chat/ACP achhute hain.
     */
    var mcpEnabled: Boolean
        get() = prefs.getBoolean(KEY_MCP_ENABLED, false)
        set(value) {
            setMcpEnabled(value)
        }

    /** MCP darwaza pakka badlo; fail par purani
     *  haalat wapas aur natija jhooth. Peedhi sirf
     *  safal commit par: intezaar me atki call
     *  purani haalat ke bharose aage na badhe. */
    fun setMcpEnabled(value: Boolean): Boolean =
        commitSensitiveBoolean(KEY_MCP_ENABLED, value) {
            mcpTokenEpoch++
        }

    /** MCP token — sirf user ke chalu/copy/rotate
     *  dabane par banta hai, tijori me rehta hai. */
    fun mcpToken(): String = synchronized(SHARED_LOCK) {
        if (cachedMcpToken.isNotBlank()) {
            return@synchronized cachedMcpToken
        }
        var token = vaultToken(
            KeyVault.SLOT_MCP, KEY_MCP_TOKEN_PLAIN
        ) {
            java.util.UUID.randomUUID().toString() +
                java.util.UUID.randomUUID().toString()
        }
        // Scope ka daawa pakka: MCP token gateway
        // token ke barabar kabhi nahi (vyavhar me
        // hoga hi nahi, par jaanch sasti hai).
        if (token == vault.get(KeyVault.SLOT_GATEWAY)) {
            token = rotateVaultToken(
                KeyVault.SLOT_MCP, KEY_MCP_TOKEN_PLAIN
            ) {
                java.util.UUID.randomUUID().toString() +
                    java.util.UUID.randomUUID().toString()
            }
        }
        cachedMcpToken = token
        token
    }

    /** MCP token bina banaye padho — gateway auth
     *  raasta yahi use karega, warna band haalat me
     *  bhi har request token mint kar deti. Khaali =
     *  kabhi chalu hi nahi hua / tijori khaali. */
    fun mcpTokenOrBlank(): String =
        synchronized(SHARED_LOCK) {
            if (cachedMcpToken.isNotBlank()) {
                cachedMcpToken
            } else {
                val inVault = vault.get(KeyVault.SLOT_MCP)
                if (inVault.isNotBlank()) {
                    cachedMcpToken = inVault
                }
                inVault
            }
        }

    /** MCP token naya banao (purana turant bekaar).
     *  Tijori me pakka na ho toh purana hi chalega.
     *  Khaali = fail. */
    fun rotateMcpToken(): String =
        synchronized(SHARED_LOCK) {
            var fresh = rotateVaultToken(
                KeyVault.SLOT_MCP, KEY_MCP_TOKEN_PLAIN
            ) {
                java.util.UUID.randomUUID().toString() +
                    java.util.UUID.randomUUID().toString()
            }
            if (fresh == vault.get(KeyVault.SLOT_GATEWAY)) {
                fresh = rotateVaultToken(
                    KeyVault.SLOT_MCP, KEY_MCP_TOKEN_PLAIN
                ) {
                    java.util.UUID.randomUUID().toString() +
                        java.util.UUID.randomUUID().toString()
                }
            }
            if (vault.get(KeyVault.SLOT_MCP) != fresh) {
                ""
            } else {
                cachedMcpToken = fresh
                mcpTokenEpoch++
                fresh
            }
        }

    /**
     * Muse Connection darwaza chalu hai ya nahi — pehle
     * se BAND. User Settings se khud chalu kare tabhi
     * MuseDoorServer sunta hai (Tailscale/LAN + chaabi).
     */
    var museDoorEnabled: Boolean
        get() = prefs.getBoolean(KEY_MUSE_DOOR, false)
        set(value) {
            setMuseDoorEnabled(value)
        }

    /** Muse darwaza pakka badlo; fail par purani
     *  haalat wapas aur natija jhooth. */
    fun setMuseDoorEnabled(value: Boolean): Boolean =
        commitSensitiveBoolean(KEY_MUSE_DOOR, value)

    /**
     * Muse darwaze ki chaabi — gateway token se alag,
     * tijori me. Settings ke Muse Connection dabbe me
     * dikhti hai, user Muse ko deta hai. Chat/log me
     * kabhi nahi likhi jati.
     */
    fun museToken(): String = synchronized(SHARED_LOCK) {
        if (cachedMuseToken.isNotBlank()) return@synchronized cachedMuseToken
        val token = vaultToken(KeyVault.SLOT_MUSE_DOOR, KEY_MUSE_DOOR_TOKEN) {
            java.util.UUID.randomUUID().toString() +
                java.util.UUID.randomUUID().toString()
        }
        cachedMuseToken = token
        token
    }

    /**
     * Relay ka pata — bina Tailscale app ke Muse tak
     * pahunchne ka raasta (user order 2026-12-17:
     * "Tailscale app kyun install karun"). Jenna khud
     * relay se judi rehti hai, Muse wahan maang bhejti
     * hai. Pehle se user ke Render wala pata; badalna ho
     * toh yahi badlega, stored pata apne aap reset nahi.
     */
    var museRelayUrl: String
        // Seema paar stored pata (purana bina-seema
        // save) kata/ajnabi endpoint bankar relay
        // client tak nahi jayega — asal pata chalega.
        get() = prefs.getString(KEY_MUSE_RELAY_URL, null)
            ?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotBlank() && it.length <= 2048 }
            ?: "https://jenna-relay.onrender.com"
        set(value) {
            // Baaki URL setteron wali hi seema (2048):
            // pehle yahi ek bina-seema tha — hadd-bada
            // pata prefs phula deta tha aur har relay
            // koshish usi ajnabi pate par jaati thi.
            // Seema paar par purana pata waisa hi.
            val clean = value.trim()
            if (clean.length <= 2048) {
                synchronized(SHARED_LOCK) {
                    prefs.edit()
                        .putString(KEY_MUSE_RELAY_URL, clean)
                        .commit()
                }
            }
        }

    /** Muse chaabi nayi banao (purani turant bekaar). */
    fun rotateMuseToken(): String = synchronized(SHARED_LOCK) {
        val fresh = rotateVaultToken(
            KeyVault.SLOT_MUSE_DOOR, KEY_MUSE_DOOR_TOKEN
        ) {
            java.util.UUID.randomUUID().toString() +
                java.util.UUID.randomUUID().toString()
        }
        if (vault.get(KeyVault.SLOT_MUSE_DOOR) != fresh) {
            ""
        } else {
            cachedMuseToken = fresh
            fresh
        }
    }

    /**
     * Provider prakar — khaali matlab Auto (URL se pehchan).
     * Sirf user ke chunne par badlega; stored chunav kabhi
     * apne aap reset nahi hoga.
     */
    var providerKindId: String
        get() = prefs.getString(KEY_PROVIDER_KIND, "") ?: ""
        set(value) {
            // §440: kata prakar ajnabi id bankar
            // chup-chaap Auto par gir jata tha —
            // user ka chunav seema paar par waisa hi.
            val clean = value.trim()
            if (clean.length <= 32) synchronized(SHARED_LOCK) {
                prefs.edit().putString(KEY_PROVIDER_KIND, clean).apply()
            }
        }

    /** Asal prakar: user chunav jeetega, warna URL se pehchan. */
    fun providerKind(): ProviderKind =
        ProviderKind.fromId(providerKindId) ?: ProviderKind.detect(providerUrl)

    /**
     * Backup key (credential pool): asal key 401/403/429 par
     * atke aur jawab shuru na hua ho toh ek baar is se koshish.
     * Tijori me hi rehti hai, khaali save purani nahi mitata.
     */
    var backupApiKey: String
        get() = vault.get(KeyVault.SLOT_BACKUP)
        set(value) {
            val clean = SecretClean.cleanPool(value)
            // §441: 5 se zyada key par reader chup-chaap
            // 6vi+ gira deta tha — user ko lagta sab
            // bachi hain. Seema paar par purana pool
            // waisa hi; Settings wapas padhkar na-bacha
            // bol deta hai (cleanPool != stored jaanch).
            val count = if (clean.isBlank()) 0 else
                clean.split(',').size
            if (clean.isNotBlank() && count <= 5)
                synchronized(SHARED_LOCK) {
                    vault.put(clean, KeyVault.SLOT_BACKUP)
                }
        }

    /**
     * Backup key pool (credential rotation): ek hi slot me kai
     * key comma ya nayi line se alag karke rakhi ja sakti hain.
     * Asal key atke toh agent ek-ek karke inhe aazmata hai.
     * Seema 5 — usse zyada par kharcha/samajh dono bigadte hain.
     */
    fun backupApiKeys(): List<String> = try {
        backupApiKey.split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(5)
    } catch (ignored: Throwable) {
        emptyList()
    }


    /**
     * Telegram bot token — tijori me, khaali save purana nahi
     * mitata. Token BADLE (naya bot) toh purani pairing aur
     * offset naye bot par nahi chalenge: malik bina pair kiye
     * naya bot nahi chala payega, aur purana offset naye bot
     * ke shuru ke message chup-chaap chhod sakta tha. Wahi
     * token dobara save karne par kuch nahi badalta.
     */
    var telegramBotToken: String
        get() = vault.get(KeyVault.SLOT_TELEGRAM)
        set(value) {
            // Poora badlav ek hi SHARED_LOCK me:
            // pairIfCurrent ke beech token badal kar
            // purani pairing naye bot par nahi
            // chadhegi, aur reset aadha nahi hoga.
            synchronized(SHARED_LOCK) {
                val clean = value.trim()
                if (clean.isNotBlank()) {
                    val old = vault.get(KeyVault.SLOT_TELEGRAM)
                    // Pairing/cursor PEHLE saaf, token
                    // baad me: pehle token likhkar reset
                    // karte the — beech me process mare
                    // toh naya bot purane malik ke saath
                    // disk par bach jata tha. Purana token
                    // khaali ho par malik pada ho (aadha
                    // reset/clear) toh bhi reset lazmi hai,
                    // warna wahi malik naye bot par
                    // chadh jata. Wahi token dobara save
                    // par kuch nahi badalta.
                    val needsReset = old != clean &&
                        (old.isNotBlank() ||
                            telegramAllowedChatId != 0L)
                    if (!needsReset) {
                        vault.put(clean, KeyVault.SLOT_TELEGRAM)
                    } else {
                        val snapKeys = listOf(
                            KEY_TELEGRAM_CHAT,
                            KEY_TELEGRAM_OFFSET
                        )
                        val snap = snapshotPrefs(snapKeys)
                        val cursorOk = try {
                            prefs.edit()
                                .putLong(KEY_TELEGRAM_OFFSET, 0L)
                                .commit()
                        } catch (ignored: Throwable) {
                            false
                        }
                        if (!cursorOk) {
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        resetTelegramPairing()
                        if (telegramAllowedChatId != 0L) {
                            // Reset disk par pakka nahi
                            // hua — purana malik naye bot
                            // par le jaane se behtar token
                            // hi na badlo.
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        val saved = vault.put(
                            clean, KeyVault.SLOT_TELEGRAM
                        )
                        // Tijori likhai fail aur purana
                        // token waisa ka waisa bacha ho
                        // toh pairing/cursor wapas — malik
                        // bina wajah dobara pair na kare.
                        // (Pair code badal chuka hoga;
                        // malik pada hai, code ki zaroorat
                        // nahi.) Purana token khaali tha
                        // toh reset waisa hi rahega: pada
                        // malik kisi bot ka tha hi nahi.
                        if (!saved && old.isNotBlank() &&
                            vault.get(
                                KeyVault.SLOT_TELEGRAM
                            ) == old
                        ) {
                            restorePrefs(snapKeys, snap)
                        }
                    }
                }
            }
        }

    /** Malik ka Telegram chat id; 0 = pairing abhi baki. */
    var telegramAllowedChatId: Long
        get() = prefs.getLong(KEY_TELEGRAM_CHAT, 0L)
        set(value) {
            commitOwnerLong(KEY_TELEGRAM_CHAT, value)
        }

    /** Agla update kahan se padhna hai (dohra jawab na jaye). */
    var telegramOffset: Long
        get() = prefs.getLong(KEY_TELEGRAM_OFFSET, 0L)
        set(value) { prefs.edit().putLong(KEY_TELEGRAM_OFFSET, value).commit() }

    /**
     * §465: cursor jaanch+likhai ek hi SHARED_LOCK me.
     * Pehle poll thread token jaanchta, phir alag kadam
     * me offset likhta tha — beech me user naya bot
     * token save kare toh reset (offset 0) ke turant
     * baad purana offset wapas chadh jata tha aur naye
     * bot ke shuru ke message chup-chaap chhoot jate
     * the. Token badlav bhi isi taale me hai.
     */
    fun setTelegramOffsetIfToken(token: String, value: Long) {
        synchronized(SHARED_LOCK) {
            if (telegramBotToken == token) {
                prefs.edit()
                    .putLong(KEY_TELEGRAM_OFFSET, value)
                    .commit()
            }
        }
    }

    /** Pairing code — pehli baar banta hai, Settings me dikhta hai. */
    fun telegramPairCode(): String =
        pairCode(KeyVault.SLOT_TELEGRAM_PAIR, KEY_TELEGRAM_PAIR)

    /** Naya pairing code (pairing ke baad purana bekaar). */
    fun rotateTelegramPairCode(): String =
        synchronized(SHARED_LOCK) {
            clearPairLock(KeyVault.SLOT_TELEGRAM_PAIR)
            rotatePairCode(
                KeyVault.SLOT_TELEGRAM_PAIR, KEY_TELEGRAM_PAIR
            )
        }

    /** Pairing todo — malik hatao, naya code banao.
     *  Poora ek hi SHARED_LOCK me: beech me pair
     *  hota malik reset ko kuchal nahi payega, aur
     *  reset ke beech purana code chal nahi payega.
     *  (@Synchronized instance-taala hata diya —
     *  SHARED_LOCK se ulta kram deadlock banata.) */
    /** Natija sach me: malik saaf + naya code pakka
     *  hua tabhi true. Commit fail par malik purani
     *  haalat par wapas aata hai (commitOwnerLong),
     *  aur code na badle toh purana code chal sakta
     *  hai — dono me bulane wala safalta na kahe. */
    fun resetTelegramPairing(): Boolean =
        synchronized(SHARED_LOCK) {
            telegramAllowedChatId = 0L
            clearPairLock(KeyVault.SLOT_TELEGRAM_PAIR)
            val rotated = rotatePairCode(
                KeyVault.SLOT_TELEGRAM_PAIR, KEY_TELEGRAM_PAIR
            )
            telegramAllowedChatId == 0L &&
                rotated.isNotBlank()
        }

    /**
     * Pairing ek hi SHARED_LOCK me pakki: token ab
     * bhi wahi, malik abhi khaali, code ab bhi wahi
     * — teeno jaanch, malik likhai aur code badalna
     * ek saath. Pehle jaanch aur likhai alag-alag
     * thi: beech me token/reset badal jaye toh
     * purane bot ki pairing naye par chadh jati
     * thi, aur do pair-koshish dono malik ban
     * sakti thi. Likhai fail = pairing nahi,
     * purani haalat wapas.
     */
    fun pairTelegramIfCurrent(
        token: String, code: String, ownerChatId: Long
    ): Boolean = synchronized(SHARED_LOCK) {
        try {
            when {
                token.isBlank() || code.isBlank() ||
                    ownerChatId == 0L -> false
                vault.get(KeyVault.SLOT_TELEGRAM) !=
                    token -> false
                telegramAllowedChatId != 0L -> false
                pairCode(
                    KeyVault.SLOT_TELEGRAM_PAIR,
                    KEY_TELEGRAM_PAIR
                ) != code -> false
                !commitOwnerLong(
                    KEY_TELEGRAM_CHAT, ownerChatId
                ) -> false
                else -> {
                    rotatePairCode(
                        KeyVault.SLOT_TELEGRAM_PAIR,
                        KEY_TELEGRAM_PAIR
                    )
                    true
                }
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    // ---- Discord darwaza (Phase 6 bacha hissa) ----
    // Token tijori me; channel id saadi setting hai (khaali save
    // se band ho sakta hai, aux model ki tarah). Malik pairing
    // code se banta hai, Telegram wala hi niyam.

    var discordBotToken: String
        get() = vault.get(KeyVault.SLOT_DISCORD)
        set(value) {
            // Telegram wala hi niyam: poora badlav
            // ek hi SHARED_LOCK me, pairIfCurrent
            // ke beech token badal kar purani
            // pairing naye bot par nahi chadhegi.
            synchronized(SHARED_LOCK) {
                val clean = value.trim()
                if (clean.isNotBlank()) {
                    val old = vault.get(KeyVault.SLOT_DISCORD)
                    // Telegram wala hi kram: pairing/
                    // cursor PEHLE saaf, token baad me —
                    // beech me process mare toh naya bot
                    // purane malik ke saath nahi bachega.
                    // Purana token khaali par malik pada
                    // ho toh bhi reset lazmi hai.
                    val needsReset = old != clean &&
                        (old.isNotBlank() ||
                            discordOwnerId.isNotBlank())
                    if (!needsReset) {
                        vault.put(clean, KeyVault.SLOT_DISCORD)
                    } else {
                        val snapKeys = listOf(
                            KEY_DISCORD_OWNER,
                            KEY_DISCORD_LAST,
                            KEY_DISCORD_BASELINE
                        )
                        val snap = snapshotPrefs(snapKeys)
                        val cursorOk = try {
                            prefs.edit()
                                .putString(KEY_DISCORD_LAST, "")
                                .putBoolean(
                                    KEY_DISCORD_BASELINE, false
                                )
                                .commit()
                        } catch (ignored: Throwable) {
                            false
                        }
                        if (!cursorOk) {
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        resetDiscordPairing()
                        if (discordOwnerId.isNotBlank()) {
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        val saved = vault.put(
                            clean, KeyVault.SLOT_DISCORD
                        )
                        // Likhai fail + purana token waisa
                        // ka waisa = pairing/cursor wapas
                        // (pair code badal chuka hoga).
                        if (!saved && old.isNotBlank() &&
                            vault.get(
                                KeyVault.SLOT_DISCORD
                            ) == old
                        ) {
                            restorePrefs(snapKeys, snap)
                        }
                    }
                }
            }
        }

    var discordChannelId: String
        get() = prefs.getString(KEY_DISCORD_CHANNEL, "") ?: ""
        set(value) {
            // Channel badlav + code badalna ek hi
            // SHARED_LOCK me: pairIfCurrent ke beech
            // channel badal kar purane channel ki
            // pairing naye par nahi chadhegi.
            synchronized(SHARED_LOCK) {
                // §441: kata channel id galat channel
                // ban sakta tha — seema paar purana waisa.
                val clean = value.trim()
                if (clean.length > 64) return@synchronized
                val old = discordChannelId
                // §445: pakki likhai — apply() kho jaye
                // toh restart par purana channel, par
                // cursor/code badal chuka hota tha.
                // Commit fail = kuch bhi nahi badlega.
                val savedChannel =
                    commitOwnerString(KEY_DISCORD_CHANNEL, clean)
                // Channel badla toh purane channel ka
                // cursor naye channel ke purane-id
                // wale message chhod deta.
                if (savedChannel && old.isNotBlank() && old != clean) {
                    discordLastMessageId = ""
                    discordBaselineDone = false
                    // Purane channel me dikha pair code
                    // naye channel me nahi chalega.
                    rotateDiscordPairCode()
                }
            }
        }

    /** Malik ka Discord user id; khaali = pairing baki. */
    var discordOwnerId: String
        get() = prefs.getString(KEY_DISCORD_OWNER, "") ?: ""
        set(value) {
            // Kata malik-id kisi aur ka ban sakta tha
            // (§441 channel wala niyam) — seema paar
            // purana malik waisa hi, kata save nahi.
            val clean = value.trim()
            if (clean.length <= 128) {
                commitOwnerString(KEY_DISCORD_OWNER, clean)
            }
        }

    /** Aakhri padha message id — dohra jawab na jaye. */
    var discordLastMessageId: String
        get() = prefs.getString(KEY_DISCORD_LAST, "") ?: ""
        set(value) {
            // commit, apply nahi: cursor turn se pehle
            // started-nishan hai; process mare toh bhi
            // wahi message dohra turn nahi chalega.
            // Kata cursor galat message ka nishan hai —
            // seema paar purana cursor waisa hi.
            val clean = value.trim()
            if (clean.length <= 128) {
                prefs.edit()
                    .putString(KEY_DISCORD_LAST, clean)
                    .commit()
            }
        }

    /** §465: Telegram wala hi niyam — token+channel
     *  jaanch aur cursor likhai ek hi taale me, warna
     *  beech me badla token/channel reset kuchal jata. */
    fun setDiscordCursorIfCurrent(
        token: String, channel: String, value: String
    ) {
        synchronized(SHARED_LOCK) {
            if (discordBotToken == token &&
                discordChannelId == channel
            ) {
                discordLastMessageId = value
            }
        }
    }

    /**
     * Pehli jaanch ho chuki hai ya nahi. Khaali channel par
     * pehli jaanch me koi message nahi milta, isliye cursor
     * khaali rehta tha — phir malik ka pehla message (aksar
     * "/pair CODE") bhi "purani baat" samajh kar chhod diya
     * jata tha aur pairing kabhi hoti hi nahi thi. Yeh
     * nishan cursor se alag hai: jaanch ho gayi, ab jo aaye
     * woh naya hai. Bot/channel badle toh nishan saaf.
     */
    var discordBaselineDone: Boolean
        get() = prefs.getBoolean(KEY_DISCORD_BASELINE, false)
        set(value) {
            // commit: baseline khoye toh pehla /pair
            // phir "purani baat" ban kar chhoot jayega.
            prefs.edit().putBoolean(KEY_DISCORD_BASELINE, value).commit()
        }

    fun discordPairCode(): String =
        pairCode(KeyVault.SLOT_DISCORD_PAIR, KEY_DISCORD_PAIR)

    fun rotateDiscordPairCode(): String =
        synchronized(SHARED_LOCK) {
            clearPairLock(KeyVault.SLOT_DISCORD_PAIR)
            rotatePairCode(
                KeyVault.SLOT_DISCORD_PAIR, KEY_DISCORD_PAIR
            )
        }

    /** Pairing todo — poora ek hi SHARED_LOCK me
     *  (Telegram wala hi niyam, instance-taala
     *  ulta kram deadlock banata tha). */
    /** Telegram wala hi niyam: malik saaf + naya
     *  code pakka hua tabhi true. */
    fun resetDiscordPairing(): Boolean =
        synchronized(SHARED_LOCK) {
            discordOwnerId = ""
            clearPairLock(KeyVault.SLOT_DISCORD_PAIR)
            val rotated = rotatePairCode(
                KeyVault.SLOT_DISCORD_PAIR, KEY_DISCORD_PAIR
            )
            discordOwnerId.isBlank() &&
                rotated.isNotBlank()
        }

    /**
     * Pairing ek hi SHARED_LOCK me pakki: token +
     * channel ab bhi wahi, malik abhi khaali, code
     * ab bhi wahi — jaanch, malik likhai aur code
     * badalna ek saath (Telegram wala hi jaal).
     * Likhai fail = pairing nahi, purani haalat
     * wapas.
     */
    fun pairDiscordIfCurrent(
        token: String, channel: String,
        code: String, ownerId: String
    ): Boolean = synchronized(SHARED_LOCK) {
        try {
            val cleanOwner = ownerId.trim()
            when {
                token.isBlank() || code.isBlank() ||
                    cleanOwner.isBlank() ||
                    cleanOwner.length > 128 -> false
                vault.get(KeyVault.SLOT_DISCORD) !=
                    token -> false
                discordChannelId != channel -> false
                discordOwnerId.isNotBlank() -> false
                pairCode(
                    KeyVault.SLOT_DISCORD_PAIR, KEY_DISCORD_PAIR
                ) != code -> false
                !commitOwnerString(
                    KEY_DISCORD_OWNER, cleanOwner
                ) -> false
                else -> {
                    rotatePairCode(
                        KeyVault.SLOT_DISCORD_PAIR, KEY_DISCORD_PAIR
                    )
                    true
                }
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    // ---- Slack darwaza (Phase 6 bacha hissa) ----

    var slackBotToken: String
        get() = vault.get(KeyVault.SLOT_SLACK)
        set(value) {
            // Telegram wala hi niyam: poora badlav
            // ek hi SHARED_LOCK me, pairIfCurrent
            // ke beech token badal kar purani
            // pairing naye bot par nahi chadhegi.
            synchronized(SHARED_LOCK) {
                val clean = value.trim()
                if (clean.isNotBlank()) {
                    val old = vault.get(KeyVault.SLOT_SLACK)
                    // Telegram wala hi kram: pairing/
                    // cursor PEHLE saaf, token baad me —
                    // beech me process mare toh naya bot
                    // purane malik ke saath nahi bachega.
                    // Purana token khaali par malik pada
                    // ho toh bhi reset lazmi hai.
                    val needsReset = old != clean &&
                        (old.isNotBlank() ||
                            slackOwnerId.isNotBlank())
                    if (!needsReset) {
                        vault.put(clean, KeyVault.SLOT_SLACK)
                    } else {
                        val snapKeys = listOf(
                            KEY_SLACK_OWNER,
                            KEY_SLACK_LAST,
                            KEY_SLACK_BASELINE
                        )
                        val snap = snapshotPrefs(snapKeys)
                        val cursorOk = try {
                            prefs.edit()
                                .putString(KEY_SLACK_LAST, "")
                                .putBoolean(
                                    KEY_SLACK_BASELINE, false
                                )
                                .commit()
                        } catch (ignored: Throwable) {
                            false
                        }
                        if (!cursorOk) {
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        resetSlackPairing()
                        if (slackOwnerId.isNotBlank()) {
                            restorePrefs(snapKeys, snap)
                            return@synchronized
                        }
                        val saved = vault.put(
                            clean, KeyVault.SLOT_SLACK
                        )
                        // Likhai fail + purana token waisa
                        // ka waisa = pairing/cursor wapas
                        // (pair code badal chuka hoga).
                        if (!saved && old.isNotBlank() &&
                            vault.get(
                                KeyVault.SLOT_SLACK
                            ) == old
                        ) {
                            restorePrefs(snapKeys, snap)
                        }
                    }
                }
            }
        }

    var slackChannelId: String
        get() = prefs.getString(KEY_SLACK_CHANNEL, "") ?: ""
        set(value) {
            // Channel badlav + code badalna ek hi
            // SHARED_LOCK me: pairIfCurrent ke beech
            // channel badal kar purane channel ki
            // pairing naye par nahi chadhegi.
            synchronized(SHARED_LOCK) {
                // §441: Discord wala hi niyam.
                val clean = value.trim()
                if (clean.length > 64) return@synchronized
                val old = slackChannelId
                // §445: Discord wala hi niyam — commit
                // fail par cursor/code nahi badlega.
                val savedChannel =
                    commitOwnerString(KEY_SLACK_CHANNEL, clean)
                // Channel badla toh purana ts naye
                // channel ke message chhod deta.
                if (savedChannel && old.isNotBlank() && old != clean) {
                    slackLastTs = ""
                    slackBaselineDone = false
                    // Purane channel me dikha pair code
                    // naye channel me nahi chalega.
                    rotateSlackPairCode()
                }
            }
        }

    /** Malik ka Slack user id; khaali = pairing baki. */
    var slackOwnerId: String
        get() = prefs.getString(KEY_SLACK_OWNER, "") ?: ""
        set(value) {
            // Discord wala hi niyam: kata malik-id
            // save nahi, seema paar purana waisa hi.
            val clean = value.trim()
            if (clean.length <= 128) {
                commitOwnerString(KEY_SLACK_OWNER, clean)
            }
        }

    /** Aakhri padhe message ka ts — dohra jawab na jaye. */
    var slackLastTs: String
        get() = prefs.getString(KEY_SLACK_LAST, "") ?: ""
        set(value) {
            // Discord wala hi niyam: commit, apply nahi;
            // kata ts save nahi, purana cursor waisa hi.
            val clean = value.trim()
            if (clean.length <= 128) {
                prefs.edit()
                    .putString(KEY_SLACK_LAST, clean)
                    .commit()
            }
        }

    /** §465: Discord wala hi niyam. */
    fun setSlackCursorIfCurrent(
        token: String, channel: String, value: String
    ) {
        synchronized(SHARED_LOCK) {
            if (slackBotToken == token &&
                slackChannelId == channel
            ) {
                slackLastTs = value
            }
        }
    }

    /** Discord wala hi nishan — khaali channel ka pehla
     *  message ("/pair CODE") gayab na ho. */
    var slackBaselineDone: Boolean
        get() = prefs.getBoolean(KEY_SLACK_BASELINE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SLACK_BASELINE, value).commit()
        }

    fun slackPairCode(): String =
        pairCode(KeyVault.SLOT_SLACK_PAIR, KEY_SLACK_PAIR)

    fun rotateSlackPairCode(): String =
        synchronized(SHARED_LOCK) {
            clearPairLock(KeyVault.SLOT_SLACK_PAIR)
            rotatePairCode(
                KeyVault.SLOT_SLACK_PAIR, KEY_SLACK_PAIR
            )
        }

    /** Pairing todo — poora ek hi SHARED_LOCK me
     *  (Telegram wala hi niyam, instance-taala
     *  ulta kram deadlock banata tha). */
    /** Telegram wala hi niyam: malik saaf + naya
     *  code pakka hua tabhi true. */
    fun resetSlackPairing(): Boolean =
        synchronized(SHARED_LOCK) {
            slackOwnerId = ""
            clearPairLock(KeyVault.SLOT_SLACK_PAIR)
            val rotated = rotatePairCode(
                KeyVault.SLOT_SLACK_PAIR, KEY_SLACK_PAIR
            )
            slackOwnerId.isBlank() &&
                rotated.isNotBlank()
        }

    /**
     * Pairing ek hi SHARED_LOCK me pakki: token +
     * channel ab bhi wahi, malik abhi khaali, code
     * ab bhi wahi — jaanch, malik likhai aur code
     * badalna ek saath (Telegram wala hi jaal).
     * Likhai fail = pairing nahi, purani haalat
     * wapas.
     */
    fun pairSlackIfCurrent(
        token: String, channel: String,
        code: String, ownerId: String
    ): Boolean = synchronized(SHARED_LOCK) {
        try {
            val cleanOwner = ownerId.trim()
            when {
                token.isBlank() || code.isBlank() ||
                    cleanOwner.isBlank() ||
                    cleanOwner.length > 128 -> false
                vault.get(KeyVault.SLOT_SLACK) !=
                    token -> false
                slackChannelId != channel -> false
                slackOwnerId.isNotBlank() -> false
                pairCode(
                    KeyVault.SLOT_SLACK_PAIR, KEY_SLACK_PAIR
                ) != code -> false
                !commitOwnerString(
                    KEY_SLACK_OWNER, cleanOwner
                ) -> false
                else -> {
                    rotatePairCode(
                        KeyVault.SLOT_SLACK_PAIR, KEY_SLACK_PAIR
                    )
                    true
                }
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Chhota (auxiliary) model — saar aur session-naam jaise
     * peeche ke kaam ke liye, usi provider/key par. Khaali ho
     * toh asal model hi woh kaam karega. Yeh ek hi setting hai
     * jise khaali save karke band kiya ja sakta hai (asal
     * provider/model/key par khaali save kabhi asar nahi karta).
     */
    var auxModel: String
        get() = prefs.getString(KEY_AUX_MODEL, "") ?: ""
        set(value) {
            // §440: seema paar kaat kar galat naam/
            // pata nahi banega — purana waisa hi
            // (providerUrl/model wala §439 niyam).
            val clean = value.trim()
            if (clean.length <= 256) synchronized(SHARED_LOCK) {
                commitOwnerString(KEY_AUX_MODEL, clean)
            }
        }

    /** Peeche ke kaam ka model: chhota chuna ho toh woh, warna asal. */
    fun auxModelOrMain(): String = auxModel.ifBlank { model }

    /** Jawab awaaz me bhi sunao (Phase 9). Default band. */
    var voiceReply: Boolean
        get() = prefs.getBoolean(KEY_VOICE_REPLY, false)
        set(value) {
            // Pakki likhai: apply() par process turant
            // mare toh badlav disk tak nahi pahunchta
            // tha, par screen/Save safal bol chuka
            // hota tha (avatar/power wala hi niyam).
            commitSensitiveBoolean(KEY_VOICE_REPLY, value)
        }

    /**
     * Jenna ki awaaz ka andaaz (Voice page): warm/bright/calm.
     * Pehle tick sirf screen par badalta tha, peeche kuch save
     * hi nahi hota tha — chuna andaaz restart par bhool jata
     * tha aur awaaz bhi kabhi nahi badalti thi. Ajnabi naam
     * warm par girta hai; stored chunav kabhi reset nahi.
     */
    var voiceStyle: String
        get() = prefs.getString(KEY_VOICE_STYLE, "warm")
            ?.takeIf { it in VOICE_STYLES } ?: "warm"
        set(value) {
            val clean = value.trim().lowercase()
            if (clean in VOICE_STYLES) {
                // Pakki likhai — readback (page tick)
                // apply() ki memory par safal bolta tha,
                // restart par purana andaaz wapas.
                commitOwnerString(KEY_VOICE_STYLE, clean)
            }
        }

    /** Avatar look (Voice page): classic/pink/cool/warm.
     * Pehle sirf screen class badalti thi, restart par
     * Classic wapas — jabki awaaz andaaz save hota tha. */
    var avatarLook: String
        get() = prefs.getString(KEY_AVATAR_LOOK, "classic")
            ?.takeIf { it in AVATAR_LOOKS } ?: "classic"
        set(value) {
            setAvatarLook(value)
        }

    /** Disk par pakka likha tabhi true — commit fail
     *  ho toh yaad-mein wala mulya jhootha saboot nahi. */
    fun setAvatarLook(value: String): Boolean {
        val clean = value.trim().lowercase()
        if (clean !in AVATAR_LOOKS) return false
        return try {
            prefs.edit()
                .putString(KEY_AVATAR_LOOK, clean).commit()
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Feed me user ki apni pasand ke vishay (comma se
     * alag, zyada se zyada 2). Pehle Feed ka sawal-dabba
     * dead tha — jawab dene ka raasta hi nahi tha aur
     * vishay code me pakke the. Khaali = sirf pakke vishay.
     */
    var feedTopics: String
        get() = prefs.getString(KEY_FEED_TOPICS, "") ?: ""
        set(value) {
            // §441: kata vishay aadha naam bankar
            // khabar lata tha — seema paar purana waisa.
            val clean = value.trim()
            if (clean.length <= 160) {
                commitOwnerString(KEY_FEED_TOPICS, clean)
            }
        }

    /** Feed sawal-dabba band kiya gaya — restart par wapas nahi. */
    var feedAskDismissed: Boolean
        get() = prefs.getBoolean(KEY_FEED_ASK_DISMISSED, false)
        set(value) {
            prefs.edit()
                .putBoolean(KEY_FEED_ASK_DISMISSED, value)
                .apply()
        }

    /**
     * Dabba kab band kiya gaya (0 = kabhi nahi / purana
     * record). Pehle × dabate hi vishay badalne ka raasta
     * hamesha ke liye band ho jata tha — daale hue vishay
     * hataye bhi nahi ja sakte the. Ab dabba 7 din baad
     * ek baar phir dikhta hai; purana record (samay 0)
     * ek baar wapas aayega taaki vishay badla ja sake.
     */
    var feedAskDismissedAt: Long
        get() = prefs.getLong(KEY_FEED_ASK_DISMISSED_AT, 0L)
        set(value) {
            prefs.edit()
                .putLong(KEY_FEED_ASK_DISMISSED_AT, value)
                .apply()
        }

    /**
     * Surprise lifafa kab khula (0 = kabhi nahi). Pehle
     * khula lifafa restart par phir band ho jata tha aur
     * card har roz "now" bolta tha.
     */
    var surpriseOpenedAt: Long
        get() = prefs.getLong(KEY_SURPRISE_OPENED_AT, 0L)
        set(value) {
            prefs.edit()
                .putLong(KEY_SURPRISE_OPENED_AT, value)
                .apply()
        }

    /**
     * Feed card par dil (like) ki asal haalat. Pehle dil
     * sirf dikhawa tha — dabane par kuch hota hi nahi tha,
     * peeche koi store bhi nahi tha. Kunji card ki pehchan
     * hai (brief:<tareekh> / surprise / khabar ka pata);
     * zyada se zyada 200, purani pehle girti hai. Likhna
     * commit se pakka — fail ho toh purani haalat lautegi,
     * jhootha bhara dil nahi dikhega.
     */
    /**
     * Prefs me rakhi JSON suchi; null = hai par kharab.
     * Pehle kharab suchi khaali mani jati thi aur pehla
     * badlav purani suchi bina khabar kuchal deta tha
     * (goals/cron wala hi jaal, §270-271). Ab kharab
     * suchi par bell khabar (throttled) aur badlav se
     * pehle kachcha text alag kunji me kinare rakha
     * jata hai; kinare na rakhe toh badlav mana.
     */
    private fun jsonArrayOrNull(key: String): JSONArray? = try {
        val raw = prefs.getString(key, "[]") ?: "[]"
        if (raw.isBlank()) JSONArray() else JSONArray(raw)
    } catch (ignored: Throwable) {
        null
    }

    private fun corruptBell(
        throttleKey: String,
        title: String,
        body: String
    ) {
        try {
            NewsStore.addThrottled(
                appContext, throttleKey, "🔔", title, body
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Kharab suchi ka kachcha text kinare rakho. */
    private fun quarantinePrefsJson(
        key: String,
        corruptKey: String
    ): Boolean = try {
        if (jsonArrayOrNull(key) != null) {
            true
        } else {
            val raw = prefs.all[key]?.toString()
            raw == null || prefs.edit()
                .putString(corruptKey, raw.take(1_000_000))
                .commit()
        }
    } catch (ignored: Throwable) {
        false
    }

    private fun feedLikesOrNull(): List<String>? = try {
        jsonArrayOrNull(KEY_FEED_LIKES)?.let { arr ->
            // Restore wali hadd-badi suchi bhi seema me
            // (likhai wali hi 200, taaza aakhir me hain).
            // Peeche se gino: pehle poori suchi memory me
            // banti thi aur har kunji bina-seema thi —
            // ek bada element likhai ko bhi phula deta tha.
            val kept = ArrayDeque<String>()
            var i = arr.length() - 1
            while (i >= 0 && kept.size < 200) {
                // Kata kunji dusre card se takra sakti
                // thi (sajha aage-ka hissa) — seema paar
                // wali kunji padho hi mat, kaato mat.
                val item = arr.optString(i).trim()
                if (item.isNotBlank() &&
                    item.length <= 600
                ) {
                    kept.addFirst(item)
                }
                i--
            }
            kept.toList()
        }
    } catch (ignored: Throwable) {
        null
    }

    fun feedLikes(): List<String> =
        feedLikesOrNull() ?: run {
            corruptBell(
                "feed_likes_quarantined",
                "Feed ke dilon ki suchi kharab thi",
                "Purane dil ab Feed me nahi dikhenge. " +
                    "Card par dobara dil lagao."
            )
            emptyList()
        }

    /** Dil badlo; natija taaza suchi, fail par null.
     *  Padh-badal-likh ek hi taale me — do dabav ek saath
     *  aayein toh ek ka dil dusre ko na kuchle. */
    fun toggleFeedLike(key: String): List<String>? =
        synchronized(SHARED_LOCK) { toggleFeedLikeLocked(key) }

    private fun toggleFeedLikeLocked(
        key: String
    ): List<String>? {
        return try {
        val clean = key.trim()
        if (clean.isBlank() || clean.length > 600 ||
            SecretGuard.looksSecret(clean)
        ) {
            null
        } else {
            val loaded = feedLikesOrNull()
            if (loaded == null &&
                !quarantinePrefsJson(
                    KEY_FEED_LIKES, KEY_FEED_LIKES_CORRUPT
                )
            ) {
                return null
            }
            if (loaded == null) {
                corruptBell(
                    "feed_likes_quarantined",
                    "Feed ke dilon ki suchi kharab thi",
                    "Purani suchi kinare rakh di hai, " +
                        "isliye purane dil ab Feed me nahi " +
                        "dikhenge. Card par dobara dil lagao."
                )
            }
            val now = (loaded ?: emptyList()).toMutableList()
            if (!now.remove(clean)) now.add(clean)
            val kept = now.takeLast(200)
            val arr = JSONArray()
            kept.forEach { arr.put(it) }
            if (prefs.edit()
                    .putString(KEY_FEED_LIKES, arr.toString())
                    .commit()
            ) {
                kept
            } else {
                null
            }
        }
        } catch (ignored: Throwable) {
            null
        }
    }

    /**
     * Library Spaces asal store (naam + rang). Pehle
     * Space sirf page ke DOM me banta tha — restart par
     * gayab, aur teen namuna Space asal app me hamesha
     * dikhte the. Likhna commit se pakka; fail par card
     * bhi nahi banega (jhootha "keep it here" nahi).
     */
    private fun librarySpacesOrNull():
        List<Pair<String, String>>? = try {
        jsonArrayOrNull(KEY_LIBRARY_SPACES)?.let { arr ->
            // Seema pehle se: hadd-badi suchi ke saare
            // element padhne ki zaroorat nahi, aur naam/
            // rang likhai wali seema me hi rahenge.
            (0 until minOf(arr.length(), 500)).mapNotNull { i ->
                val obj = arr.optJSONObject(i)
                    ?: return@mapNotNull null
                // Kata naam dusre Space se takra sakta
                // tha — seema paar wala Space padho hi
                // mat. Ajnabi/kata rang bhi page tak
                // nahi jayega, khaali rang chalega.
                val name = obj.optString("name").trim()
                val colour = obj.optString("colour")
                    .trim().takeIf { it in SPACE_COLOURS }
                    .orEmpty()
                if (name.isBlank() || name.length > 40) {
                    null
                } else {
                    name to colour
                }
            }.take(50)
        }
    } catch (ignored: Throwable) {
        null
    }

    fun librarySpaces(): List<Pair<String, String>> =
        librarySpacesOrNull() ?: run {
            corruptBell(
                "library_spaces_quarantined",
                "Library Spaces ki suchi kharab thi",
                "Purane Space ab Library me nahi " +
                    "dikhenge. Space dobara banao."
            )
            emptyList()
        }

    /** Naya Space; dohra naam / kharab naam par false.
     *  Padh-badal-likh ek hi taale me. */
    fun addLibrarySpace(name: String, colour: String): Boolean =
        synchronized(SHARED_LOCK) {
            addLibrarySpaceLocked(name, colour)
        }

    private fun addLibrarySpaceLocked(
        name: String, colour: String
    ): Boolean {
        return try {
            val clean = name.replace(Regex("\\s+"), " ")
                .trim()
            val cleanColour = colour.trim()
            val loaded = librarySpacesOrNull()
            if (loaded == null &&
                !quarantinePrefsJson(
                    KEY_LIBRARY_SPACES,
                    KEY_LIBRARY_SPACES_CORRUPT
                )
            ) {
                return false
            }
            if (loaded == null) {
                corruptBell(
                    "library_spaces_quarantined",
                    "Library Spaces ki suchi kharab thi",
                    "Purani suchi kinare rakh di hai, " +
                        "isliye purane Space ab Library me " +
                        "nahi dikhenge. Space dobara banao."
                )
            }
            val existing = loaded ?: emptyList()
            if (clean.isBlank() || clean.length > 40 ||
                cleanColour !in SPACE_COLOURS ||
                SecretGuard.looksSecret(clean) ||
                existing.any {
                    it.first.equals(clean, ignoreCase = true)
                } ||
                existing.size >= 50
            ) {
                false
            } else {
                val arr = JSONArray()
                for ((n, c) in existing) {
                    arr.put(
                        JSONObject().put("name", n)
                            .put("colour", c)
                    )
                }
                arr.put(
                    JSONObject().put("name", clean)
                        .put("colour", cleanColour)
                )
                prefs.edit()
                    .putString(KEY_LIBRARY_SPACES, arr.toString())
                    .commit()
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Bolne ki raftaar (Voice page slider, 0.5x-1.5x). */
    var voiceSpeed: Float
        get() {
            val stored = prefs.getFloat(KEY_VOICE_SPEED, 1.0f)
            // NaN/Infinity kabhi raftaar nahi banege —
            // coerceIn NaN ko waisa hi chhod deta hai.
            return if (stored.isNaN() || stored.isInfinite()) {
                1.0f
            } else {
                stored.coerceIn(0.5f, 1.5f)
            }
        }
        set(value) {
            if (value.isNaN() || value.isInfinite()) return
            commitChoiceFloat(
                KEY_VOICE_SPEED, value.coerceIn(0.5f, 1.5f)
            )
        }

    /**
     * Jenna chehre ka theme ("theme|base", jaise "saada|d5").
     * Pehle theme sirf page ki class me rehta tha — app band
     * karte hi Gehra Neela wapas. Khaali = abhi chuna nahi.
     * Purani native screen wala skinId isse alag hai, use
     * haath nahi lagta.
     */
    var jennaTheme: String
        // Seema paar stored mulya (purana kata save /
        // restore) kata theme bankar page tak nahi
        // jayega — khaali matlab asal theme.
        get() = (prefs.getString(KEY_JENNA_THEME, "") ?: "")
            .takeIf { it.length <= 32 } ?: ""
        set(value) {
            // Kata theme ajnabi mulya bankar purana
            // chunav mita deta tha — seema paar par
            // purana theme waisa hi (§439 niyam).
            val clean = value.trim()
            if (clean.length <= 32) {
                commitOwnerString(KEY_JENNA_THEME, clean)
            }
        }

    /** Battery saver (app ki chamak kam); stored chunav bacha rehta hai. */
    var batterySaver: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_SAVER, false)
        set(value) {
            commitSensitiveBoolean(KEY_BATTERY_SAVER, value)
        }

    /**
     * Background review: har jawab ke baad peeche chhota model
     * pakki baat/seekh nikal kar yaad me rakhe. Default chalu;
     * band karna user ke haath me, stored chunav kabhi reset
     * nahi hota. Rahasya (key/password/OTP) kabhi nahi rakha
     * jata — niyam agent me pakka hai.
     */
    /**
     * Permission mode: band (default) = har khatarnak tool par
     * har baar poochho. Chalu = is app-session me ek tool ko
     * ek baar haan mili toh dobara nahi poochha jayega — par
     * sirf jab screen saamne ho; peeche (cron/Telegram) bina
     * dekhe khatarnak kaam phir bhi kabhi nahi. Stored chunav
     * kabhi apne aap reset nahi hota.
     */
    var approvalOncePerSession: Boolean
        get() = prefs.getBoolean(KEY_APPROVAL_ONCE, false)
        set(value) {
            setApprovalOncePerSession(value)
        }

    /** Approval mode pakka badlo; fail par purani
     *  haalat wapas aur natija jhooth — apply kho
     *  jaye toh restart par purana (zyada dheela)
     *  mode chup-chaap wapas aa jata tha. */
    fun setApprovalOncePerSession(value: Boolean): Boolean =
        commitSensitiveBoolean(KEY_APPROVAL_ONCE, value)

    var backgroundReview: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_REVIEW, true)
        set(value) {
            commitSensitiveBoolean(KEY_BACKGROUND_REVIEW, value)
        }

    /**
     * MoA model suchi — comma se alag model naam, usi
     * provider/key par. Khaali ho toh asal + chhota model
     * hi jodi bante hain. Aux ki tarah khaali save se band
     * ho sakti hai; asal provider/model/key par asar nahi.
     */
    var moaModels: String
        get() = prefs.getString(KEY_MOA_MODELS, "") ?: ""
        set(value) {
            // §440: seema paar kaat kar galat naam/
            // pata nahi banega — purana waisa hi
            // (providerUrl/model wala §439 niyam).
            val clean = value.trim()
            // §441: 4 se zyada model par moaModelList
            // chup-chaap 5va+ gira deta tha — seema
            // paar par purani suchi waisi hi.
            val count = clean.split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct().size
            if (clean.length <= 1024 && count <= 4)
                synchronized(SHARED_LOCK) {
                    commitOwnerString(KEY_MOA_MODELS, clean)
                }
        }

    /**
     * Tasveer wala model — usi provider/key par image_generate
     * ke liye. Khaali ho toh tasveer nahi banti (chat model se
     * andaza nahi). Aux ki tarah khaali save se band ho sakta
     * hai; asal provider/model/key par asar nahi.
     */
    var imageModel: String
        get() = prefs.getString(KEY_IMAGE_MODEL, "") ?: ""
        set(value) {
            // §440: seema paar kaat kar galat naam/
            // pata nahi banega — purana waisa hi
            // (providerUrl/model wala §439 niyam).
            val clean = value.trim()
            if (clean.length <= 256) synchronized(SHARED_LOCK) {
                commitOwnerString(KEY_IMAGE_MODEL, clean)
            }
        }

    /**
     * Awaaz-likhai (transcription) model — usi provider/key par
     * transcribe_file ke liye. Khaali ho toh likhai nahi hoti
     * (chat model se andaza nahi). Aux ki tarah khaali save se
     * band ho sakta hai; asal provider/model/key par asar nahi.
     */
    var transcriptionModel: String
        get() = prefs.getString(KEY_TRANSCRIPTION_MODEL, "") ?: ""
        set(value) {
            // §440: seema paar kaat kar galat naam/
            // pata nahi banega — purana waisa hi
            // (providerUrl/model wala §439 niyam).
            val clean = value.trim()
            if (clean.length <= 256) synchronized(SHARED_LOCK) {
                commitOwnerString(KEY_TRANSCRIPTION_MODEL, clean)
            }
        }

    /**
     * Video wala model — usi provider/key par video_generate
     * ke liye. Khaali ho toh video nahi banta (chat model se
     * andaza nahi). Aux ki tarah khaali save se band ho sakta
     * hai; asal provider/model/key par asar nahi.
     */
    var videoModel: String
        get() = prefs.getString(KEY_VIDEO_MODEL, "") ?: ""
        set(value) {
            // §440: seema paar kaat kar galat naam/
            // pata nahi banega — purana waisa hi
            // (providerUrl/model wala §439 niyam).
            val clean = value.trim()
            if (clean.length <= 256) synchronized(SHARED_LOCK) {
                commitOwnerString(KEY_VIDEO_MODEL, clean)
            }
        }

    /** MoA ke liye model suchi: di gayi, warna asal+chhota. */
    fun moaModelList(): List<String> {
        val listed = moaModels.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(4)
        if (listed.size >= 2) return listed
        return listOf(model, auxModel)
            .filter { it.isNotBlank() }
            .distinct()
            .take(4)
    }

    // ---- Wake word (Phase 9 bacha hissa) ----
    // Default BAND. Chalu sirf user karega, mic anumati ke saath.
    // Stored chunav kabhi reset nahi hota.

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_ENABLED, false)
        set(value) {
            setWakeWordEnabled(value)
        }

    /** Wake word (mic) pakka badlo; fail par purani
     *  haalat wapas aur natija jhooth — band kiya
     *  mic restart par chup-chaap chalu na mile. */
    fun setWakeWordEnabled(value: Boolean): Boolean =
        commitSensitiveBoolean(KEY_WAKE_ENABLED, value)

    /** Jagane wala shabd; khaali ho toh asal "hey kiwi". */
    var wakePhrase: String
        get() = prefs.getString(KEY_WAKE_PHRASE, "") ?: ""
        set(value) {
            // §441: kata shabd kabhi bola hi nahi
            // jata — wake chup-chaap band jaisa.
            // Seema paar par purana shabd waisa hi.
            val clean = value.trim()
            if (clean.length <= 64) {
                commitOwnerString(KEY_WAKE_PHRASE, clean)
            }
        }

    fun wakePhraseOrDefault(): String =
        wakePhrase.ifBlank { "hey kiwi" }

    // ---- WhatsApp darwaza (Phase 6 bacha hissa) ----
    // Cloud API webhook localhost gateway par aata hai; Meta seedha
    // phone tak nahi pahunch sakta — beech me HTTPS tunnel/relay
    // lagega jo 127.0.0.1:8643/whatsapp/webhook par bheje.
    // Token + app secret tijori me; khaali save purana nahi mitata.

    var whatsappToken: String
        get() = vault.get(KeyVault.SLOT_WHATSAPP)
        set(value) {
            if (value.isNotBlank()) {
                vault.put(value.trim(), KeyVault.SLOT_WHATSAPP)
            }
        }

    /** App secret — ho toh webhook signature jaanch lazmi hoti hai. */
    var whatsappAppSecret: String
        get() = vault.get(KeyVault.SLOT_WHATSAPP_SECRET)
        set(value) {
            if (value.isNotBlank()) {
                vault.put(value.trim(), KeyVault.SLOT_WHATSAPP_SECRET)
            }
        }

    var whatsappPhoneNumberId: String
        get() = prefs.getString(KEY_WHATSAPP_PHONE_ID, "") ?: ""
        set(value) {
            // §441: kata id galat number ki pehchan
            // ban sakta tha — seema paar purana waisa.
            val clean = value.trim()
            if (clean.length <= 64) {
                commitOwnerString(KEY_WHATSAPP_PHONE_ID, clean)
            }
        }

    /** Malik ka number (sirf ank, desh code ke saath); khaali = sab ignore. */
    var whatsappOwnerNumber: String
        get() = prefs.getString(KEY_WHATSAPP_OWNER, "") ?: ""
        set(value) {
            // §441: kate ank kisi aur ka number ban
            // sakte the (malik pehchan!) — seema paar
            // par purana number waisa hi.
            val digits = value.filter { it.isDigit() }
            if (digits.length <= 20) {
                commitOwnerString(KEY_WHATSAPP_OWNER, digits)
            }
        }

    /**
     * Pura hue WhatsApp message ke nishan (line-dar-line,
     * aakhri 500 ke hash) — Meta dohra bheje ya purana
     * signed webhook dobara chalaya jaye toh dohra jawab
     * na jaye. Seema paar ho toh sabse purani linein
     * kat ti hain, taaza kabhi nahi (pehle take() taaza
     * hisse ko hi kaat deta tha). Purani asal-id wali
     * value bhi waisi hi padhi jati hai.
     */
    var whatsappLastMessageId: String
        get() = prefs.getString(KEY_WHATSAPP_LAST, "") ?: ""
        set(value) {
            val trimmed = value.trim()
            // Ek hi kataav: pehle line-dar-line substring
            // badi value par chaukor (O(n^2)) copy karta tha.
            // Aakhri hissa rakho, aadhi line shuru me ho
            // toh woh chhodo (taaza linein poori bachein).
            val kept = if (trimmed.length <= 16_384) {
                trimmed
            } else {
                val tail = trimmed.takeLast(16_384)
                if (trimmed[trimmed.length - 16_385] == '\n') {
                    tail
                } else {
                    tail.substringAfter('\n', tail)
                }
            }
            // commit: dedupe nishan khoye toh Meta ka
            // dohra webhook dohra jawab chala dega.
            prefs.edit()
                .putString(KEY_WHATSAPP_LAST, kept)
                .commit()
        }

    /** Webhook verify token — pehli baar banta hai, Meta dashboard me dalna hai. */
    fun whatsappVerifyToken(): String = synchronized(SHARED_LOCK) {
        if (cachedWhatsappVerify.isNotBlank()) return@synchronized cachedWhatsappVerify
        val token = vaultToken(KeyVault.SLOT_WHATSAPP_VERIFY, KEY_WHATSAPP_VERIFY) {
            java.util.UUID.randomUUID().toString()
        }
        cachedWhatsappVerify = token
        token
    }

    /**
     * Persona hidayat — user apne shabdon me bataye assistant
     * kaisa bole/kaise jawab de. Har turn system prompt me
     * seema-band (2000 akshar) judti hai. Aux model ki tarah
     * khaali save se band ho sakti hai; asal provider/model/key
     * par kabhi asar nahi. Suraksha niyam (anumati gate, saaf
     * chat) isse kabhi nahi badalte — woh prompt me pakke hain.
     */
    var personaInstruction: String
        get() = prefs.getString(KEY_PERSONA, "") ?: ""
        set(value) {
            // §441: kati hidayat aadhi baat sikha
            // deti thi aur user ko pata bhi nahi —
            // seema paar par purani hidayat waisi hi.
            val clean = value.trim()
            if (clean.length <= 2000) {
                commitOwnerString(KEY_PERSONA, clean)
            }
        }

    // ---- Jenna (saari Jenna repos ka sangam) ----
    // Mood baatcheet ke rang se badalta hai aur yahi bacha
    // rehta hai; bridge mailbox (jenna-bridge repo) aur cloud
    // worker ke pate Settings se aate hain. Token/secret
    // tijori me; khaali save purana kabhi nahi mitata.

    /**
     * Powers screen ke switch (2026-12-11 design): band power ke
     * tools agent ko milte hi nahi (BuiltinToolRegistry jaanchta
     * hai). Default sab chalu — purana bartav waisa hi.
     */
    fun isPowerEnabled(powerId: String): Boolean = try {
        prefs.getBoolean(KEY_POWER_PREFIX + powerId, true)
    } catch (ignored: Throwable) {
        // Prefs me usi naam par dusri kism ki value ho
        // (purana version/restore) toh getBoolean
        // ClassCastException deta hai — pehle isse poori
        // tool suchi khaali ho jati thi, agent ke saare
        // auzaar chup-chaap gayab. Default chalu hai,
        // galti par bhi wahi.
        true
    }

    /** Sach = likh gaya. Switch jhootha ON/OFF na bole,
     *  isliye caller natija jaanch sakta hai. */
    fun setPowerEnabled(powerId: String, enabled: Boolean): Boolean =
        synchronized(SHARED_LOCK) {
            // Commit fail par bhi memory badal chuki
            // hoti hai — purani haalat wapas, warna
            // band ki power is process me band aur
            // restart par chalu (ya ulta) dikhti.
            val key = KEY_POWER_PREFIX + powerId
            val snap = snapshotPrefs(listOf(key))
            val ok = try {
                prefs.edit().putBoolean(key, enabled).commit()
            } catch (ignored: Throwable) {
                false
            }
            if (!ok) restorePrefs(listOf(key), snap)
            ok
        }

    /**
     * Jenna khud pehle message kare (subah/yaad/raat).
     * Default chalu (user order 2026-12-14); Settings se
     * band ho sakta hai, stored chunav kabhi reset nahi.
     */
    var proactiveMessagesEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROACTIVE_ENABLED, true)
        set(value) {
            // Band kiya pehle-message apply() kho jaye
            // toh restart par phir chalu milta tha —
            // pakki likhai, fail par purani haalat.
            commitSensitiveBoolean(KEY_PROACTIVE_ENABLED, value)
        }

    /** Aakhri baar user ne kab message bheja (pehle-message jaanch). */
    var lastUserChatAt: Long
        get() = prefs.getLong(KEY_LAST_USER_CHAT_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_USER_CHAT_AT, value).apply()
        }

    /** Pehle-message ki haalat: din, aaj ke tarah, aakhri samay. */
    var proactiveDay: Int
        get() = prefs.getInt(KEY_PROACTIVE_DAY, 0)
        set(value) {
            prefs.edit().putInt(KEY_PROACTIVE_DAY, value).apply()
        }

    var proactiveKindsToday: String
        get() = prefs.getString(KEY_PROACTIVE_KINDS, "") ?: ""
        set(value) {
            // Kata nishan ek tarah gira deta tha —
            // wahi pehle-message dohra ja sakta tha.
            // Seema paar purana nishan waisa hi.
            if (value.length <= 64) {
                prefs.edit().putString(
                    KEY_PROACTIVE_KINDS, value
                ).apply()
            }
        }

    var proactiveLastAt: Long
        get() = prefs.getLong(KEY_PROACTIVE_LAST_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PROACTIVE_LAST_AT, value).apply()
        }

    /**
     * Pehle-message ka dohra-rok nishan ek hi editor
     * commit me: pehle teen alag apply() the — process
     * beech me mare toh aadha nishan bachta aur wahi
     * message dohra ja sakta tha. Commit pakka hone ke
     * baad hi bulane wala notification bhejta hai.
     */
    fun markProactiveSent(
        day: Int, kinds: String, lastAt: Long
    ): Boolean = synchronized(SHARED_LOCK) {
        // Kata nishan safal bolkar ek tarah gira
        // deta tha (dohra pehle-message) — seema
        // paar aadha nishan hi nahi lagega.
        if (kinds.length > 64) {
            return@synchronized false
        }
        try {
            prefs.edit()
                .putInt(KEY_PROACTIVE_DAY, day)
                .putString(KEY_PROACTIVE_KINDS, kinds)
                .putLong(KEY_PROACTIVE_LAST_AT, lastAt)
                .commit()
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Subah-haal ki khabar (notification) kis din pakki
     * gayi — "subah gaya" nishan se alag. Haal chat me
     * save hokar nishan lag jaye par khabar fail ho jaye
     * (ya beech me process mare) toh sirf "subah gaya"
     * dekh kar retry khabar chhod deta tha aur khaali
     * haal ki khabar hamesha ke liye kho jati thi. Yeh
     * din sirf khabar pakki jaane ke baad likha jata
     * hai; na mile toh retry sirf khabar phir bhejta
     * hai, haal dohra save nahi hota.
     */
    val morningBriefNotifiedDay: Int
        get() = try {
            prefs.getInt(KEY_MORNING_BRIEF_NOTIFIED_DAY, 0)
        } catch (ignored: Throwable) {
            0
        }

    /** Sach = likh gaya; ek hi commit, aadha nishan nahi. */
    fun markMorningBriefNotified(day: Int): Boolean =
        synchronized(SHARED_LOCK) {
            try {
                prefs.edit()
                    .putInt(KEY_MORNING_BRIEF_NOTIFIED_DAY, day)
                    .commit()
            } catch (ignored: Throwable) {
                false
            }
        }

    /**
     * Pehle-message ki khabar (bell/shade) kis din kin
     * tarahon ki pakki gayi — "gaya" nishan se alag
     * (§462, subah-haal wala hi pattern). Message chat
     * me save + nishan lag jaye par khabar fail ho toh
     * sirf "gaya" dekh kar agla ghanta khabar chhod
     * deta tha aur woh hamesha ke liye kho jati thi.
     */
    val proactiveNotifiedDay: Int
        get() = try {
            prefs.getInt(KEY_PROACTIVE_NOTIFIED_DAY, 0)
        } catch (ignored: Throwable) {
            0
        }

    val proactiveNotifiedKinds: String
        get() = try {
            prefs.getString(KEY_PROACTIVE_NOTIFIED_KINDS, "")
                ?: ""
        } catch (ignored: Throwable) {
            ""
        }

    /** Sach = likh gaya; ek hi commit, aadha nishan nahi. */
    fun markProactiveNotified(
        day: Int, kinds: String
    ): Boolean = synchronized(SHARED_LOCK) {
        if (kinds.length > 64) {
            return@synchronized false
        }
        try {
            prefs.edit()
                .putInt(KEY_PROACTIVE_NOTIFIED_DAY, day)
                .putString(KEY_PROACTIVE_NOTIFIED_KINDS, kinds)
                .commit()
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Jenna ka abhi ka mood (khush/gussa/sharma/udaas/pyaar/normal). */
    var jennaMood: String
        // Seema paar stored mulya kata mood bankar
        // page/prompt tak nahi jayega — normal.
        get() = (prefs.getString(KEY_JENNA_MOOD, "normal")
            ?: "normal").takeIf { it.length <= 32 }
            ?: "normal"
        set(value) {
            // Kata mood ajnabi mulya bankar purana
            // mood mita deta tha — seema paar par
            // purana mood waisa hi (§439 niyam).
            val clean = value.trim()
            if (clean.length <= 32) {
                prefs.edit()
                    .putString(KEY_JENNA_MOOD, clean)
                    .apply()
            }
        }

    /** Bridge mailbox repo (owner/repo); khaali = asal jenna-bridge. */
    var bridgeRepo: String
        get() = prefs.getString(KEY_BRIDGE_REPO, "") ?: ""
        set(value) {
            // §440: kata repo galat jagah PAT
            // bhejta — seema paar par purana waisa hi.
            val clean = value.trim()
            if (clean.length <= 256) {
                commitOwnerString(KEY_BRIDGE_REPO, clean)
            }
        }

    fun bridgeRepoOrDefault(): String =
        bridgeRepo.ifBlank { "radhesolanki319-pixel/jenna-bridge" }

    /** Bridge repo ka fine-grained PAT (Contents RW), tijori me. */
    var bridgeToken: String
        get() = vault.get(KeyVault.SLOT_BRIDGE_TOKEN)
        set(value) {
            if (value.isNotBlank()) {
                vault.put(value.trim(), KeyVault.SLOT_BRIDGE_TOKEN)
            }
        }

    /** Bridge HMAC secret — command par dastakhat ke liye, tijori me. */
    var bridgeSecret: String
        get() = vault.get(KeyVault.SLOT_BRIDGE_SECRET)
        set(value) {
            if (value.isNotBlank()) {
                vault.put(value.trim(), KeyVault.SLOT_BRIDGE_SECRET)
            }
        }

    /** Jenna cloud worker ka pata (HF Space/Render URL); khaali = band. */
    var cloudWorkerUrl: String
        get() = prefs.getString(KEY_CLOUD_WORKER_URL, "") ?: ""
        set(value) {
            // §440: kata pata dusra endpoint hai —
            // seema paar par purana waisa hi.
            val clean = value.trim().trimEnd('/')
            if (clean.length <= 2048) {
                commitOwnerString(KEY_CLOUD_WORKER_URL, clean)
            }
        }

    /** Skin ka naam (Phase 9); khaali = asal dark. */
    var skinId: String
        // Seema paar stored mulya kata skin bankar
        // screen tak nahi jayega — khaali = asal dark.
        get() = (prefs.getString(KEY_SKIN, "") ?: "")
            .takeIf { it.length <= 64 } ?: ""
        set(value) {
            // Kata skin ajnabi mulya bankar purana
            // chunav mita deta tha — seema paar par
            // purani skin waisi hi (§439 niyam).
            val clean = value.trim()
            if (clean.length <= 64) {
                commitOwnerString(KEY_SKIN, clean)
            }
        }

    // ---- Rahasya mitana / badalna (sirf user ke dabane par) ----
    // Khaali save purana rakhta hai (pakka niyam) — isliye
    // mitane ka alag saaf raasta lazmi hai, warna chipka/
    // leak hua token app ke andar se band hi nahi hota tha
    // aur "(empty = off)" padhkar user samajhta tha band ho
    // gaya jabki bot chalta rehta tha. Yeh methods sirf
    // Settings ke Remove dabane par chalte hain; setter aur
    // khaali-save bartav bilkul nahi badla.

    private fun clearSecret(slot: String): Boolean =
        synchronized(SHARED_LOCK) {
            vault.clear(slot) && vault.get(slot).isBlank()
        }

    /** Asal API key mitao; purani saadi copy bhi, warna
     *  migration use wapas tijori me le aata. Provider/
     *  model waisi ki waisi rehti hain. */
    fun clearApiKey(): Boolean = synchronized(SHARED_LOCK) {
        val ok = vault.clear(KeyVault.SLOT_MAIN)
        prefs.edit().remove(KEY_API_KEY_PLAIN_OLD).commit()
        ok && vault.get().isBlank() &&
            prefs.getString(KEY_API_KEY_PLAIN_OLD, null)
                .isNullOrBlank()
    }

    fun clearBackupApiKey(): Boolean =
        clearSecret(KeyVault.SLOT_BACKUP)

    /** Bot token mitao = darwaza band. Pairing/cursor bhi
     *  saaf, warna dusra bot jodne par purana malik/cursor
     *  naye bot par chadh jata (token-badalne wala niyam). */
    // Teeno clear me kram ek hi: pairing/cursor PEHLE
    // saaf (commit se), token baad me. Pehle token
    // mitakar reset karte the — beech me process mare
    // toh khaali token ke saath purana malik pada
    // rehta aur agla bot use bina pair kiye le leta.
    // Mitana fail ho aur purana token waisa ka waisa
    // bacha ho toh pairing/cursor wapas (pair code
    // badal chuka hoga; malik pada hai toh code ki
    // zaroorat nahi).

    fun clearTelegramToken(): Boolean =
        synchronized(SHARED_LOCK) {
            val old = vault.get(KeyVault.SLOT_TELEGRAM)
            val snapKeys = listOf(
                KEY_TELEGRAM_CHAT, KEY_TELEGRAM_OFFSET
            )
            val snap = snapshotPrefs(snapKeys)
            val cursorOk = try {
                prefs.edit()
                    .putLong(KEY_TELEGRAM_OFFSET, 0L)
                    .commit()
            } catch (ignored: Throwable) {
                false
            }
            if (!cursorOk) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            resetTelegramPairing()
            if (telegramAllowedChatId != 0L) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            if (!clearSecret(KeyVault.SLOT_TELEGRAM)) {
                if (old.isNotBlank() &&
                    vault.get(KeyVault.SLOT_TELEGRAM) == old
                ) {
                    restorePrefs(snapKeys, snap)
                }
                false
            } else {
                telegramBotToken.isBlank()
            }
        }

    fun clearDiscordToken(): Boolean =
        synchronized(SHARED_LOCK) {
            val old = vault.get(KeyVault.SLOT_DISCORD)
            val snapKeys = listOf(
                KEY_DISCORD_OWNER,
                KEY_DISCORD_LAST,
                KEY_DISCORD_BASELINE
            )
            val snap = snapshotPrefs(snapKeys)
            val cursorOk = try {
                prefs.edit()
                    .putString(KEY_DISCORD_LAST, "")
                    .putBoolean(KEY_DISCORD_BASELINE, false)
                    .commit()
            } catch (ignored: Throwable) {
                false
            }
            if (!cursorOk) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            resetDiscordPairing()
            if (discordOwnerId.isNotBlank()) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            if (!clearSecret(KeyVault.SLOT_DISCORD)) {
                if (old.isNotBlank() &&
                    vault.get(KeyVault.SLOT_DISCORD) == old
                ) {
                    restorePrefs(snapKeys, snap)
                }
                false
            } else {
                discordBotToken.isBlank()
            }
        }

    fun clearSlackToken(): Boolean =
        synchronized(SHARED_LOCK) {
            val old = vault.get(KeyVault.SLOT_SLACK)
            val snapKeys = listOf(
                KEY_SLACK_OWNER,
                KEY_SLACK_LAST,
                KEY_SLACK_BASELINE
            )
            val snap = snapshotPrefs(snapKeys)
            val cursorOk = try {
                prefs.edit()
                    .putString(KEY_SLACK_LAST, "")
                    .putBoolean(KEY_SLACK_BASELINE, false)
                    .commit()
            } catch (ignored: Throwable) {
                false
            }
            if (!cursorOk) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            resetSlackPairing()
            if (slackOwnerId.isNotBlank()) {
                restorePrefs(snapKeys, snap)
                return@synchronized false
            }
            if (!clearSecret(KeyVault.SLOT_SLACK)) {
                if (old.isNotBlank() &&
                    vault.get(KeyVault.SLOT_SLACK) == old
                ) {
                    restorePrefs(snapKeys, snap)
                }
                false
            } else {
                slackBotToken.isBlank()
            }
        }

    fun clearWhatsappToken(): Boolean =
        clearSecret(KeyVault.SLOT_WHATSAPP)

    /** App secret mitao = signature jaanch band (pehle ek
     *  baar chalu ho toh band karne ka raasta hi nahi tha). */
    fun clearWhatsappAppSecret(): Boolean =
        clearSecret(KeyVault.SLOT_WHATSAPP_SECRET)

    fun clearBridgeToken(): Boolean =
        clearSecret(KeyVault.SLOT_BRIDGE_TOKEN)

    fun clearBridgeSecret(): Boolean =
        clearSecret(KeyVault.SLOT_BRIDGE_SECRET)

    /** Gateway token naya banao (purana turant bekaar).
     *  Mitana nahi — khaali slot par naya apne aap ban
     *  jata, isliye sahi raasta rotate hai. Tijori me
     *  pakka na ho toh purana hi chalta rahega, jhootha
     *  "badal gaya" nahi. Khaali = fail. */
    fun rotateGatewayToken(): String =
        synchronized(SHARED_LOCK) {
            val fresh = rotateVaultToken(
                KeyVault.SLOT_GATEWAY, KEY_GATEWAY_TOKEN
            ) { java.util.UUID.randomUUID().toString() }
            if (vault.get(KeyVault.SLOT_GATEWAY) != fresh) {
                ""
            } else {
                cachedGatewayToken = fresh
                gatewayTokenEpoch++
                fresh
            }
        }

    /** WhatsApp verify token naya banao; Meta dashboard
     *  me bhi naya dalna hoga. Khaali = fail. */
    fun rotateWhatsappVerifyToken(): String =
        synchronized(SHARED_LOCK) {
            val fresh = rotateVaultToken(
                KeyVault.SLOT_WHATSAPP_VERIFY,
                KEY_WHATSAPP_VERIFY
            ) { java.util.UUID.randomUUID().toString() }
            if (vault.get(KeyVault.SLOT_WHATSAPP_VERIFY) !=
                fresh
            ) {
                ""
            } else {
                cachedWhatsappVerify = fresh
                fresh
            }
        }

    /**
     * Agent chal sakta hai ya nahi — asal raasta taiyaar
     * ho, ya asal khaali ho par dusra Gemini raasta
     * (key<->Google login) setup ho; tasveer me wahi
     * asal ban kar jata hai (providerSnapshot dekho).
     * Asal key khaali par backup key rakhi ho toh bhi
     * taiyaar hai — tasveer me backup key asal ban
     * kar jati hai, login wale par woh key wale dusre
     * raaste se aati hai. Gemini-jodi par pata/model
     * khaali ho toh bhi taiyaar hai — tasveer me
     * taiyaar default bhar jata hai (providerSnapshot
     * dekho); pata khaali + model Gemini wala na ho
     * toh woh chhoot nahi, waha dusra raasta hi
     * taiyaari ginata hai.
     */
    fun isConfigured(): Boolean {
        val kind = providerKind()
        val keyReady = apiKey.isNotBlank() ||
            backupApiKeys().isNotEmpty()
        val geminiPair = kind == ProviderKind.GEMINI ||
            kind == ProviderKind.GOOGLE_LOGIN
        val threeBrains = geminiPair ||
            kind == ProviderKind.CHATGPT_LOGIN
        val urlReady = providerUrl.isNotBlank() ||
            (geminiPair &&
                (model.isBlank() || isGeminiModelName(model))) ||
            kind == ProviderKind.CHATGPT_LOGIN
        val modelReady = model.isNotBlank() || threeBrains
        val primaryReady = urlReady && modelReady &&
            when (kind) {
                ProviderKind.GOOGLE_LOGIN ->
                    googleRefreshToken().isNotBlank()
                ProviderKind.CHATGPT_LOGIN ->
                    isChatGptLoggedIn()
                else -> keyReady
            }
        // Asal raasta khaali ho par kataar ka koi dimag
        // setup ho toh bhi taiyaar hai — tasveer me
        // kataar ka pehla dimag asal ban kar jata hai.
        return primaryReady || (threeBrains &&
            (googleRefreshToken().isNotBlank() ||
                isChatGptLoggedIn() || keyReady))
    }

    /** Stored token ka hash — tasveer ki jaanch ke
     *  liye (ProviderSnapshot.storedLoginHash). */
    private fun loginTokenHash(token: String): String {
        val clean = token.trim()
        if (clean.isBlank()) return ""
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(clean.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") {
            "%02x".format(it)
        }
    }

    /** Google login ka refresh token — sirf tijori me. */
    fun googleRefreshToken(): String =
        vault.get(KeyVault.SLOT_GOOGLE_LOGIN)

    fun googleLoginEmail(): String =
        prefs.getString(KEY_GOOGLE_LOGIN_EMAIL, "") ?: ""

    fun isGoogleLoggedIn(): Boolean =
        googleRefreshToken().isNotBlank()

    /**
     * Google login pakka karo — sirf user ke login
     * pura karne par. Refresh token tijori me, provider
     * prakar google-login, pata Code Assist ka. Model:
     * user ka saaf chuna Gemini model waisa hi, warna
     * taiyaar model. Stored API key ko haath nahi lagta
     * — key wala raasta waisa ka waisa bacha rehta hai.
     * Token tijori me pakka na ho toh kuch nahi badalta.
     */
    fun saveGoogleLogin(
        refreshToken: String,
        email: String,
        baseUrl: String,
        defaultModel: String
    ): Boolean = synchronized(SHARED_LOCK) {
        val prefKeys = listOf(
            KEY_PROVIDER_URL, KEY_PROVIDER_KIND,
            KEY_GOOGLE_LOGIN_EMAIL, KEY_MODEL
        )
        val prefSnap = snapshotPrefs(prefKeys)
        var vaultOldToken: String? = null
        var vaultChanged = false
        try {
            val clean = refreshToken.trim()
            val cleanEmail = email.trim()
            val cleanBase = baseUrl.trim()
            val cleanDefault = defaultModel.trim()
            // Kata email galat account dikhata tha aur
            // seedha putString provider/model ki §439
            // seema bypass karta tha — seema paar poora
            // save ruke, purana login waisa hi.
            if (clean.isBlank() ||
                cleanEmail.length > 254 ||
                cleanBase.isBlank() ||
                cleanBase.length > 2048 ||
                cleanDefault.isBlank() ||
                cleanDefault.length > 256
            ) {
                return@synchronized false
            }
            val oldToken = vault.get(KeyVault.SLOT_GOOGLE_LOGIN)
            vaultOldToken = oldToken
            vaultChanged = true
            if (!(vault.put(clean, KeyVault.SLOT_GOOGLE_LOGIN) &&
                    vault.get(KeyVault.SLOT_GOOGLE_LOGIN) == clean)
            ) {
                // §434: aadha save nahi — purana token wapas.
                if (oldToken.isNotBlank()) {
                    vault.put(oldToken, KeyVault.SLOT_GOOGLE_LOGIN)
                } else {
                    vault.clear(KeyVault.SLOT_GOOGLE_LOGIN)
                }
                return@synchronized false
            }
            // Saaf roop wahi jo snapshot pehchan me leta
            // hai: "google/gemini-…" par pehle yaha naam
            // Gemini pehchana hi nahi jata tha aur login
            // par user ka chuna model taiyaar model se
            // badal jata tha.
            val currentModel = cleanGeminiModelName(model)
            val editor = prefs.edit()
                .putString(KEY_PROVIDER_URL, cleanBase)
                .putString(
                    KEY_PROVIDER_KIND,
                    ProviderKind.GOOGLE_LOGIN.id
                )
                .putString(
                    KEY_GOOGLE_LOGIN_EMAIL, cleanEmail
                )
            if (!currentModel.startsWith(
                    "gemini", ignoreCase = true
                ) || currentModel.any { it.isWhitespace() }
            ) {
                editor.putString(KEY_MODEL, cleanDefault)
            } else if (currentModel != model) {
                editor.putString(KEY_MODEL, currentModel)
            }
            if (editor.commit()) {
                true
            } else {
                // Prefs pakki nahi hui — purana token
                // wapas, aadhi haalat nahi bachegi.
                // Memory-wala naksha bhi wapas.
                restorePrefs(prefKeys, prefSnap)
                if (oldToken.isNotBlank()) {
                    vault.put(oldToken, KeyVault.SLOT_GOOGLE_LOGIN)
                } else {
                    vault.clear(KeyVault.SLOT_GOOGLE_LOGIN)
                }
                false
            }
        } catch (ignored: Throwable) {
            restorePrefs(prefKeys, prefSnap)
            if (vaultChanged) {
                try {
                    val old = vaultOldToken.orEmpty()
                    if (old.isNotBlank()) {
                        vault.put(
                            old, KeyVault.SLOT_GOOGLE_LOGIN
                        )
                    } else {
                        vault.clear(
                            KeyVault.SLOT_GOOGLE_LOGIN
                        )
                    }
                } catch (ignored2: Throwable) {
                }
            }
            false
        }
    }

    /**
     * Google logout — sirf user ke dabane par. Token
     * mitao; provider/model/key waisi ki waisi (stored
     * chunav apne aap nahi badalta). Login raasta chuna
     * raha toh Jenna phir login karne ko kahegi.
     */
    fun clearGoogleLogin(): Boolean =
        synchronized(SHARED_LOCK) {
            val ok = vault.clear(KeyVault.SLOT_GOOGLE_LOGIN)
            prefs.edit().remove(KEY_GOOGLE_LOGIN_EMAIL).commit()
            ok && vault.get(KeyVault.SLOT_GOOGLE_LOGIN).isBlank()
        }

    /** ChatGPT login ka refresh token — sirf tijori me.
     *  Backup/Drive me kabhi nahi jata: backup settings/
     *  tijori ko chhuta hi nahi (BackupTools dekho). */
    fun chatGptRefreshToken(): String =
        vault.get(KeyVault.SLOT_CHATGPT_LOGIN)

    /** ChatGPT app-pehchan (dynamic registration se mili
     *  client_id) — rahasya nahi, prefs me rehti hai taaki
     *  phir login/refresh usi pehchan se ho. */
    fun chatGptClientId(): String =
        prefs.getString(KEY_CHATGPT_CLIENT_ID, "") ?: ""

    /** Is phone ki stable pehchan ChatGPT registration
     *  ke liye (ext_agent_host_id) — ek baar banti hai,
     *  phir wahi rehti hai. */
    fun chatGptHostId(): String = synchronized(SHARED_LOCK) {
        val stored = prefs.getString(KEY_CHATGPT_HOST_ID, "")
            .orEmpty()
        if (stored.isNotBlank()) {
            stored
        } else {
            val fresh = "urn:uuid:" +
                java.util.UUID.randomUUID().toString()
            prefs.edit()
                .putString(KEY_CHATGPT_HOST_ID, fresh)
                .commit()
            fresh
        }
    }

    fun chatGptEmail(): String =
        prefs.getString(KEY_CHATGPT_EMAIL, "") ?: ""

    /** Login ke samay account ki suchi se chuna model. */
    fun chatGptModel(): String =
        prefs.getString(KEY_CHATGPT_MODEL, "") ?: ""

    /** Refresh par identity milan ke liye account pehchan. */
    fun chatGptSubject(): String =
        prefs.getString(KEY_CHATGPT_SUBJECT, "") ?: ""

    fun isChatGptLoggedIn(): Boolean =
        chatGptRefreshToken().isNotBlank() &&
            chatGptClientId().isNotBlank()

    /**
     * ChatGPT login pakka karo — sirf user ke login
     * pura karne par. Refresh token tijori me, baaki
     * pehchan prefs me. Stored provider/model/key ko
     * haath nahi lagta: ChatGPT kataar me jud jata hai,
     * pehla dimag wahi rehta hai jo user ne chuna tha.
     * Sirf jab pehle kuch stored hi na ho (nayi install)
     * toh ChatGPT pehla dimag ban jata hai, warna pehla
     * jawab hi bina dimag ke rukta. Token tijori me
     * pakka na ho toh kuch nahi badalta.
     */
    fun saveChatGptLogin(
        refreshToken: String,
        email: String,
        clientId: String,
        hostId: String,
        model: String,
        subject: String
    ): Boolean = synchronized(SHARED_LOCK) {
        val prefKeys = listOf(
            KEY_CHATGPT_CLIENT_ID, KEY_CHATGPT_HOST_ID,
            KEY_CHATGPT_EMAIL, KEY_CHATGPT_SUBJECT,
            KEY_CHATGPT_MODEL, KEY_PROVIDER_URL,
            KEY_PROVIDER_KIND, KEY_MODEL
        )
        val prefSnap = snapshotPrefs(prefKeys)
        var vaultOldToken: String? = null
        var vaultChanged = false
        try {
            val clean = refreshToken.trim()
            val cleanClient = clientId.trim()
            val cleanHost = hostId.trim()
            val cleanEmail = email.trim()
            val cleanSubject = subject.trim()
            val cleanModelEarly = com.radhe.assistant
                .providers.cleanModelName(model)
            // Kata client/host/subject/model pehchan
            // tod deta tha (refresh par account-milan
            // fail, ya galat model) aur kata email
            // galat account dikhata tha — seema paar
            // poora save ruke, purana login waisa hi.
            if (clean.isBlank() || cleanClient.isBlank() ||
                cleanClient.length > 256 ||
                cleanHost.length > 128 ||
                cleanEmail.length > 254 ||
                cleanSubject.length > 256 ||
                cleanModelEarly.length > 256
            ) {
                return@synchronized false
            }
            val nothingStored = providerUrl.isBlank() &&
                this.model.isBlank() && apiKey.isBlank() &&
                backupApiKeys().isEmpty() &&
                googleRefreshToken().isBlank() &&
                chatGptRefreshToken().isBlank()
            val oldToken = vault.get(KeyVault.SLOT_CHATGPT_LOGIN)
            vaultOldToken = oldToken
            vaultChanged = true
            if (!(vault.put(clean, KeyVault.SLOT_CHATGPT_LOGIN) &&
                    vault.get(KeyVault.SLOT_CHATGPT_LOGIN) == clean)
            ) {
                // §434: aadha save nahi — purana token wapas.
                if (oldToken.isNotBlank()) {
                    vault.put(oldToken, KeyVault.SLOT_CHATGPT_LOGIN)
                } else {
                    vault.clear(KeyVault.SLOT_CHATGPT_LOGIN)
                }
                return@synchronized false
            }
            val cleanModel = cleanModelEarly
            val editor = prefs.edit()
                .putString(
                    KEY_CHATGPT_CLIENT_ID, cleanClient
                )
                .putString(KEY_CHATGPT_HOST_ID, cleanHost)
                .putString(KEY_CHATGPT_EMAIL, cleanEmail)
                .putString(
                    KEY_CHATGPT_SUBJECT, cleanSubject
                )
            if (cleanModel.isNotBlank()) {
                editor.putString(
                    KEY_CHATGPT_MODEL, cleanModel
                )
            }
            if (nothingStored) {
                editor.putString(
                    KEY_PROVIDER_URL, "https://api.openai.com/v1"
                ).putString(
                    KEY_PROVIDER_KIND,
                    ProviderKind.CHATGPT_LOGIN.id
                )
                if (cleanModel.isNotBlank()) {
                    editor.putString(KEY_MODEL, cleanModel)
                }
            }
            if (editor.commit()) {
                true
            } else {
                // Prefs pakki nahi hui — purana token
                // wapas, aadhi haalat nahi bachegi.
                // Memory-wala naksha bhi wapas.
                restorePrefs(prefKeys, prefSnap)
                if (oldToken.isNotBlank()) {
                    vault.put(oldToken, KeyVault.SLOT_CHATGPT_LOGIN)
                } else {
                    vault.clear(KeyVault.SLOT_CHATGPT_LOGIN)
                }
                false
            }
        } catch (ignored: Throwable) {
            restorePrefs(prefKeys, prefSnap)
            if (vaultChanged) {
                try {
                    val old = vaultOldToken.orEmpty()
                    if (old.isNotBlank()) {
                        vault.put(
                            old, KeyVault.SLOT_CHATGPT_LOGIN
                        )
                    } else {
                        vault.clear(
                            KeyVault.SLOT_CHATGPT_LOGIN
                        )
                    }
                } catch (ignored2: Throwable) {
                }
            }
            false
        }
    }

    /**
     * ChatGPT refresh token ghuma toh tijori me pakka
     * karo — sirf tab jab tijori me wahi purana token
     * ho jiski jagah naya aaya hai. Logout ke baad
     * (khaali) ya dusre account ke login ke baad purani
     * ghumti call token zinda/badla nahi karegi.
     */
    fun updateChatGptRefreshToken(
        expected: String,
        fresh: String
    ): Boolean = synchronized(SHARED_LOCK) {
        try {
            val clean = fresh.trim()
            if (clean.isBlank() || expected.isBlank() ||
                vault.get(KeyVault.SLOT_CHATGPT_LOGIN) !=
                expected.trim()
            ) {
                false
            } else {
                vault.put(clean, KeyVault.SLOT_CHATGPT_LOGIN) &&
                    vault.get(KeyVault.SLOT_CHATGPT_LOGIN) ==
                    clean
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * ChatGPT ko pehla dimag banao — sirf user ke
     * dabane par. Provider/pata/model ChatGPT ke ho
     * jate hain; stored key aur Google login waisi ki
     * waisi kataar me bachi rehti hain. Login na ho
     * toh kuch nahi badalta.
     */
    fun useChatGptFirst(): Boolean = synchronized(SHARED_LOCK) {
        // Commit fail par bhi memory badal chuki hoti
        // hai — purana provider/pata/model wapas, warna
        // is process me ChatGPT pehla dimag dikhta aur
        // restart par purana (stored chunav aadha
        // badla hua).
        val snapKeys = listOf(
            KEY_PROVIDER_URL, KEY_PROVIDER_KIND, KEY_MODEL
        )
        var snap: Map<String, Any?>? = null
        try {
            if (!isChatGptLoggedIn()) {
                return@synchronized false
            }
            val chosen = chatGptModel().ifBlank { "gpt-5.5" }
            snap = snapshotPrefs(snapKeys)
            val ok = prefs.edit()
                .putString(
                    KEY_PROVIDER_URL, "https://api.openai.com/v1"
                )
                .putString(
                    KEY_PROVIDER_KIND,
                    ProviderKind.CHATGPT_LOGIN.id
                )
                .putString(KEY_MODEL, chosen)
                .commit()
            if (!ok) restorePrefs(snapKeys, snap)
            ok
        } catch (ignored: Throwable) {
            snap?.let { restorePrefs(snapKeys, it) }
            false
        }
    }

    /**
     * ChatGPT logout — sirf user ke dabane par. Token
     * aur account pehchan mitao; app-pehchan (client/
     * host) aur model bache rehte hain taaki phir login
     * usi registration se ho. Provider/model/key waisi
     * ki waisi (stored chunav apne aap nahi badalta).
     */
    fun clearChatGptLogin(): Boolean =
        synchronized(SHARED_LOCK) {
            val ok = vault.clear(KeyVault.SLOT_CHATGPT_LOGIN)
            prefs.edit()
                .remove(KEY_CHATGPT_EMAIL)
                .remove(KEY_CHATGPT_SUBJECT)
                .commit()
            ok && vault.get(KeyVault.SLOT_CHATGPT_LOGIN)
                .isBlank()
        }

    /**
     * Kuch bhi pehle se stored hai kya. Koi seed/default nahi hai —
     * provider/model/key sirf user Settings se chunta hai, aur
     * stored chunav kabhi apne aap nahi badalta.
     */
    fun hasAnyStored(): Boolean =
        providerUrl.isNotBlank() || model.isNotBlank() || vault.hasSecret()

    private fun migratePlainKeyIfAny() {
        // Wahi taala jo clearApiKey leta hai: beech me
        // naya instance bane aur user key mita de toh
        // migration mitayi key wapas tijori me na daale.
        synchronized(SHARED_LOCK) { migratePlainKeyLocked() }
    }

    private fun migratePlainKeyLocked() {
        try {
            val plain = prefs.getString(KEY_API_KEY_PLAIN_OLD, null)
            if (!plain.isNullOrBlank()) {
                // Sirf cipher pada ho par IV gayab/kharab ho toh
                // hasSecret sach bolta tha aur plain key kabhi
                // tijori me ja hi nahi pati thi (apiKey khaali,
                // saadi copy hamesha padi). Asal jaanch padhkar:
                // tijori se kuch na mile tabhi plain rakho — sahi
                // alag key ho toh use haath nahi lagta.
                if (vault.get().isBlank()) {
                    vault.put(plain)
                }
                // Tijori me koi bhi key pakki ho toh saadi
                // copy mitao: tijori wali hi asal hai.
                // Pehle sirf wahi key hone par mit-ti thi
                // — tijori me alag (nayi) key ho toh purani
                // saadi key prefs me hamesha padi rehti
                // thi. Sirf tijori ab bhi khaali ho
                // (likhai fail) tab saadi copy rakho,
                // agli baar migration phir koshish karega
                // aur key khoyegi nahi.
                if (vault.get().isNotBlank()) {
                    // Commit: apply kho jaye aur beech me
                    // nayi key lag jaye toh purani saadi
                    // key prefs me hamesha padi rehti thi
                    // (migration use phir chhuta bhi nahi,
                    // tijori wali alag hai).
                    prefs.edit().remove(KEY_API_KEY_PLAIN_OLD)
                        .commit()
                }
            }
        } catch (ignored: Throwable) {
            // Migration atke toh bhi app chalegi; key Settings se
            // dobara dali ja sakti hai.
        }
    }

    companion object {
        // Cache + taala process-bhar saajha: SettingsStore ke
        // ek se zyada instance bante hain, instance-cache par
        // tijori fail hone se har instance alag pairing code /
        // gateway token bana sakta tha — Settings me dikha
        // code darwaze wale se alag ho jata.
        private val SHARED_LOCK = Any()
        @Volatile private var cachedGatewayToken = ""
        // Token peedhi: rotate par badhti hai. Gateway
        // request shuru me peedhi pakadti hai; beech me
        // rotate ho toh chalta turn/tool/jawab purane
        // token par pura nahi hoga (revoke asal me lage).
        @Volatile var gatewayTokenEpoch = 0L
            private set
        @Volatile private var cachedMuseToken = ""
        @Volatile private var cachedMcpToken = ""
        // §382: MCP token ki alag peedhi — rotate ya
        // band karne par badhti hai, taaki anumati
        // intezaar me atki MCP call bhi ruk jaye.
        @Volatile var mcpTokenEpoch = 0L
            private set
        private const val KEY_MCP_ENABLED = "mcp_enabled"
        private const val KEY_MCP_TOKEN_PLAIN = "mcp_token_plain"
        private const val KEY_MUSE_DOOR = "muse_door_enabled"
        private const val KEY_MUSE_RELAY_URL = "muse_relay_url"
        private const val KEY_MUSE_DOOR_TOKEN = "muse_door_token_plain"
        @Volatile private var cachedWhatsappVerify = ""
        private val cachedPairCodes = mutableMapOf<String, String>()
        private const val PAIR_CODE_TTL_MS = 30L * 60L * 1000L
        private const val PREFS_NAME = "assistant_settings"
        private const val KEY_PROVIDER_URL = "provider_url"
        private const val KEY_MODEL = "model"
        private const val KEY_AUX_MODEL = "aux_model"
        private const val KEY_API_KEY_PLAIN_OLD = "api_key"
        private const val KEY_GATEWAY_TOKEN = "gateway_token"
        private const val KEY_PROVIDER_KIND = "provider_kind"
        private const val KEY_GOOGLE_LOGIN_EMAIL =
            "google_login_email"
        private const val KEY_CHATGPT_CLIENT_ID =
            "chatgpt_client_id"
        private const val KEY_CHATGPT_HOST_ID =
            "chatgpt_host_id"
        private const val KEY_CHATGPT_EMAIL = "chatgpt_email"
        private const val KEY_CHATGPT_MODEL = "chatgpt_model"
        private const val KEY_CHATGPT_SUBJECT =
            "chatgpt_subject"
        private const val KEY_TELEGRAM_CHAT = "telegram_chat_id"
        private const val KEY_TELEGRAM_OFFSET = "telegram_offset"
        private const val KEY_TELEGRAM_PAIR = "telegram_pair_code"
        private const val KEY_VOICE_REPLY = "voice_reply"
        private const val KEY_FEED_TOPICS = "feed_topics"
        private const val KEY_FEED_ASK_DISMISSED =
            "feed_ask_dismissed"
        private const val KEY_FEED_ASK_DISMISSED_AT =
            "feed_ask_dismissed_at"
        private const val KEY_SURPRISE_OPENED_AT =
            "surprise_opened_at"
        private const val KEY_FEED_LIKES = "feed_likes"
        private const val KEY_FEED_LIKES_CORRUPT =
            "feed_likes.corrupt"
        private const val KEY_LIBRARY_SPACES = "library_spaces"
        private const val KEY_LIBRARY_SPACES_CORRUPT =
            "library_spaces.corrupt"
        private val SPACE_COLOURS =
            setOf("pvblue", "pvgreen", "pvwarm", "pvpurple")
        private const val KEY_VOICE_STYLE = "voice_style"
        private const val KEY_AVATAR_LOOK = "avatar_look"
        private val AVATAR_LOOKS =
            setOf("classic", "pink", "cool", "warm")
        private const val KEY_VOICE_SPEED = "voice_speed"
        private val VOICE_STYLES = setOf("warm", "bright", "calm")
        private const val KEY_BATTERY_SAVER = "battery_saver"
        private const val KEY_JENNA_THEME = "jenna_theme"
        private const val KEY_SKIN = "skin_id"
        private const val KEY_PERSONA = "persona_instruction"
        private const val KEY_BACKGROUND_REVIEW = "background_review"
        private const val KEY_APPROVAL_ONCE = "approval_once_per_session"
        private const val KEY_MOA_MODELS = "moa_models"
        private const val KEY_IMAGE_MODEL = "image_model"
        private const val KEY_TRANSCRIPTION_MODEL = "transcription_model"
        private const val KEY_VIDEO_MODEL = "video_model"
        private const val KEY_DISCORD_CHANNEL = "discord_channel_id"
        private const val KEY_DISCORD_OWNER = "discord_owner_id"
        private const val KEY_DISCORD_LAST = "discord_last_message_id"
        private const val KEY_DISCORD_BASELINE = "discord_baseline_done"
        private const val KEY_DISCORD_PAIR = "discord_pair_code"
        private const val KEY_SLACK_CHANNEL = "slack_channel_id"
        private const val KEY_SLACK_OWNER = "slack_owner_id"
        private const val KEY_SLACK_LAST = "slack_last_ts"
        private const val KEY_SLACK_BASELINE = "slack_baseline_done"
        private const val KEY_SLACK_PAIR = "slack_pair_code"
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_PHRASE = "wake_phrase"
        private const val KEY_WHATSAPP_PHONE_ID = "whatsapp_phone_number_id"
        private const val KEY_WHATSAPP_OWNER = "whatsapp_owner_number"
        private const val KEY_WHATSAPP_LAST = "whatsapp_last_message_id"
        private const val KEY_WHATSAPP_VERIFY = "whatsapp_verify_token"
        private const val KEY_JENNA_MOOD = "jenna_mood"
        private const val KEY_PROACTIVE_ENABLED = "proactive_messages_enabled"
        private const val KEY_LAST_USER_CHAT_AT = "last_user_chat_at"
        private const val KEY_PROACTIVE_DAY = "proactive_day"
        private const val KEY_PROACTIVE_KINDS = "proactive_kinds_today"
        private const val KEY_PROACTIVE_LAST_AT = "proactive_last_at"
        private const val KEY_MORNING_BRIEF_NOTIFIED_DAY =
            "morning_brief_notified_day"
        private const val KEY_PROACTIVE_NOTIFIED_DAY =
            "proactive_notified_day"
        private const val KEY_PROACTIVE_NOTIFIED_KINDS =
            "proactive_notified_kinds"
        private const val KEY_POWER_PREFIX = "power_on_"
        private const val KEY_BRIDGE_REPO = "bridge_repo"
        private const val KEY_CLOUD_WORKER_URL = "cloud_worker_url"
        private const val KEY_PAIR_FAIL_PREFIX = "pair_fail_"
        private const val KEY_PAIR_LOCK_PREFIX = "pair_lock_"
        private const val KEY_PAIR_LOCK_ELAPSED_PREFIX =
            "pair_lock_elapsed_"
        private const val KEY_PAIR_LOCK_BOOT_PREFIX =
            "pair_lock_boot_"
        private const val KEY_PAIR_LOCK_REMAIN_PREFIX =
            "pair_lock_remain_"
    }
}
