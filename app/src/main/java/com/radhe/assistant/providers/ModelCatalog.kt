// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Stored provider pata istemal ke samay saaf: chat wala
 * OpenAiClient poora endpoint chipka ho
 * (".../v1/chat/completions", aakhir me '/' samet bhi)
 * toh use waisa hi chala leta hai, isliye wahi roop
 * stored hone par chat chalti hai. Par suchi/tasveer/
 * awaaz-likhai/video usi pate ke aage apna raasta
 * jodte the (".../chat/completions/models") aur 404
 * par fail hote the. Yahan sirf chat wala chipka
 * endpoint peeche se kaat kar asal base rakha jata
 * hai; stored choice kabhi badli/save nahi hoti.
 * Query/fragment rakha jata hai — andaze se kaatna
 * sahi query (jaise api-version) bhi uda sakta tha;
 * raasta jodne wale providerEndpoint se query se
 * pehle jodein.
 */
fun cleanProviderBaseUrl(raw: String): String {
    // Query/fragment ke peeche chipka endpoint bhi
    // pehchano: ".../chat/completions?api-version=x"
    // pehle waisa hi reh jata tha aur aage ka raasta
    // uske peeche jud kar galat jagah jata tha.
    val trimmed = raw.trim()
    val cut = listOf(
        trimmed.indexOf('?'), trimmed.indexOf('#')
    ).filter { it >= 0 }.minOrNull() ?: trimmed.length
    var path = trimmed.substring(0, cut).trimEnd('/')
    if (path.endsWith("/chat/completions")) {
        path = path.removeSuffix("/chat/completions")
            .trimEnd('/')
    }
    return path + trimmed.substring(cut)
}

/**
 * Provider ke modelon ki suchi — GET {base}/models.
 * Phone par parakh ke liye kaam ki: chuna model server par
 * asal me hai ya nahi, yahi se pata chalta hai. Key sirf
 * header me jati hai, jawab me kabhi nahi aati. Sirf
 * padhai hai, kharcha nahi — asal key key/quota par atke
 * toh backup pool ghumta hai, chat wala hi jaal; pehle
 * suchi mari key par bina koshish fail ho jati thi jabki
 * chat backup se chal rahi hoti thi.
 * Anthropic/Gemini native par yeh darwaza alag hai, isliye
 * waha imaandar wajah milti hai, andaza nahi.
 */
object ModelCatalog {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Connection fail par OkHttp khud dobara POST
            // nahi karega — generation/token ghumav dohra
            // kharcha/login-nuksan ban sakta tha.
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            // Kul seema: slow-drip server har tukde par
            // readTimeout taaza karke call phansa nahi sakta.
            .callTimeout(75, TimeUnit.SECONDS)
            // Redirect band: key wala header ghuma kar
            // dusre host par nahi jayega.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /**
     * Suchi ka natija. [truncated] sach ho toh suchi
     * seema (scan/model ginati, ya §450: 2 MB body
     * seema) par kati hai — "chuna model suchi me
     * NAHI hai" tab pakka nahi kaha ja sakta, woh
     * kate hisse me ho sakta hai.
     */
    class FetchResult(
        val models: List<String>,
        val chosen: String,
        val truncated: Boolean
    )

    /**
     * Model naam suchi + usi pal ka chuna model; galti par
     * wajah wala exception. Pata/key/prakar/model ek hi
     * tasveer se — beech me Settings badle toh key galat
     * host par nahi jayegi aur "chuna model" bhi usi
     * provider ka hoga jiski suchi aayi hai.
     */
    suspend fun fetch(
        settings: SettingsStore
    ): FetchResult =
        withContext(Dispatchers.IO) {
            val snap = settings.providerSnapshot()
            val base = cleanProviderBaseUrl(snap.url)
            require(base.isNotBlank()) { "Provider URL set nahi hai." }
            require(snap.kind == ProviderKind.OPENAI_COMPAT) {
                "Model suchi sirf OpenAI-compatible provider par milti hai."
            }
            // Key kataar: asal key, phir backup pool.
            // Agli key sirf saaf key/quota mana par;
            // network galti par nahi (wahi host hai,
            // dusri key se bhi wahi hoga) aur dusri
            // HTTP galti par bhi nahi — wajah waisi hi
            // aage jati hai jaisi pehle jati thi.
            val keys = keyPoolOf(snap)
            var lastError: IllegalStateException? = null
            for ((keyIndex, key) in keys.withIndex()) {
                currentCoroutineContext().ensureActive()
                // Galat pata ya header me ajnabi akshar
                // wali key par OkHttp ki galti me pura
                // pata/key chipka aata hai, aur woh
                // sandesh Settings me waisa hi dikhta
                // hai — chat wale clienton jaisa saaf
                // sandesh hi bahar jayega.
                val request = try {
                    val builder = Request.Builder()
                        // Raasta query se pehle judega
                        // (providerEndpoint dekho).
                        .url(providerEndpoint(base, "/models"))
                        .get()
                    if (key.isNotEmpty()) {
                        builder.header(
                            "Authorization", "Bearer $key"
                        )
                    }
                    builder.build()
                } catch (ignored: IllegalArgumentException) {
                    throw IllegalStateException(
                        "Server ka pata ya key sahi nahi " +
                            "lag raha."
                    )
                }
                val call = http.newCall(request)
                // Cancel asal me call band kare: blocking
                // execute() coroutine cancel ko khud nahi
                // sunta tha, isliye naya message bhi ~60s
                // taale ke peeche phansa rehta.
                val cancelHook = currentCoroutineContext()[Job]
                    ?.invokeOnCompletion(onCancelling = true) { cause ->
                        if (cause != null) {
                            try { call.cancel() }
                            catch (ignored: Throwable) {}
                        }
                    }
                try {
                    var keyRefused = false
                    val outcome = call.execute().use { response ->
                        // §450: kata-nishan ke saath padho —
                        // pehle 2 MB se badi suchi chup-chaap
                        // kat ti thi aur parse fail par wajah
                        // "suchi jaisa nahi" aati thi, asal
                        // wajah (seema se badi suchi) chhupti
                        // thi; parse safal ho jaye toh bhi
                        // peeche ka hissa kata ho sakta tha
                        // aur "NAHI hai" pakka lagta tha.
                        val (text, bodyTruncated) =
                            BoundedRead.textWithTruncation(
                                response.body, 2_000_000
                            )
                        if (!response.isSuccessful) {
                            // §477: 2MB error body par
                            // poora scrub/scan cancel-blind
                            // CPU khata tha — chat wala
                            // 8192 cap yaha bhi (dikhna
                            // sirf pehle 200 hai).
                            keyRefused = isKeyQuotaRefusal(
                                response.code,
                                text.take(8_192)
                            )
                            // Redirect follow nahi hota
                            // (key suraksha) — pata purana/
                            // galat hai, wahi saaf kehna
                            // hai, khaali jawab wala sandesh
                            // nahi (chat wala hi jaal).
                            lastError = if (
                                response.code in 300..399
                            ) {
                                IllegalStateException(
                                    "Server pata badal raha " +
                                        "hai (HTTP " +
                                        "${response.code}) — " +
                                        "Settings me pata " +
                                        "jaancho."
                                )
                            } else {
                                // Server jawab me key/token
                                // ghuma kar wapas bhej sakta
                                // hai — saari kataar-key ko
                                // kataav se PEHLE mitao,
                                // warna aadhi key bach
                                // sakti thi.
                                IllegalStateException(
                                    // Saaf/extract ke BAAD
                                    // bhi saari key ka scrub:
                                    // JSON-escaped roop
                                    // pehli khoj se bach
                                    // kar yaha khul sakta
                                    // tha.
                                    scrubExactSecrets(
                                        "Server ne " +
                                            "${response.code} " +
                                            "diya: " +
                                            PromptFence.strip(
                                                scrubBareProviderKeys(
                                                    CrashRecorder
                                                        .cleanMessage(
                                                            scrubExactSecrets(
                                                                text.take(8_192),
                                                                keys
                                                            ).take(200)
                                                        )
                                                )
                                            ),
                                        keys
                                    )
                                )
                            }
                            null
                        } else {
                            // Server suchi me hamari key ko
                            // hi model id bana kar ghuma de
                            // toh woh naam Settings/tool
                            // jawab me khul jata tha — saare
                            // naam (aur chuna model) har
                            // kataar-key se scrub karke do,
                            // key-barabar id gira do.
                            // §450: body kati ho aur parse
                            // fail ho toh asal wajah batao
                            // (suchi 2 MB seema se badi thi),
                            // "suchi jaisa nahi" wala andaza
                            // nahi. Sandesh me server ka
                            // tukda nahi hai, key scrub
                            // jaal waisa hi rehta hai.
                            val (parsed, parseTruncated) =
                                try {
                                    parse(text)
                                } catch (
                                    error: IllegalStateException
                                ) {
                                    if (bodyTruncated) {
                                        throw IllegalStateException(
                                            "Server ki model " +
                                                "suchi 2 MB seema " +
                                                "se badi thi aur " +
                                                "kat gayi — poori " +
                                                "suchi nahi padhi " +
                                                "ja saki."
                                        )
                                    }
                                    throw error
                                }
                            FetchResult(
                                parsed.map {
                                    scrubExactSecrets(it, keys)
                                }.filter {
                                    it.isNotBlank() &&
                                        it != "***"
                                }.distinct(),
                                scrubExactSecrets(
                                    snap.model.trim(), keys
                                ),
                                // §450: parse safal ho jaye
                                // tab bhi body kati ho toh
                                // kata-nishan sach — peeche
                                // ka hissa gaya ho sakta
                                // hai, "NAHI hai" pakka nahi.
                                parseTruncated || bodyTruncated
                            )
                        }
                    }
                    if (outcome != null) {
                        return@withContext outcome
                    }
                    if (!keyRefused ||
                        keyIndex == keys.lastIndex
                    ) {
                        throw lastError
                            ?: IllegalStateException(
                                "Server se jawab nahi aaya."
                            )
                    }
                } catch (error: java.io.IOException) {
                    // Cancel par call band hoti hai aur
                    // IOException aata hai — woh network
                    // galti nahi, rukna hai.
                    currentCoroutineContext().ensureActive()
                    throw error
                } finally {
                    try { cancelHook?.dispose() }
                    catch (ignored: Throwable) {}
                }
            }
            throw lastError
                ?: IllegalStateException(
                    "Server se jawab nahi aaya."
                )
        }

    /**
     * OpenAI aakar: {"data":[{"id":...}]} — alag jaanch
     * ke liye. Dusra hissa kata-nishan hai: scan/model
     * seema par rukna pade aur peeche entry bachi hon
     * toh sach — caller "suchi me nahi hai" pakka
     * nahi bolega.
     */
    fun parse(text: String): Pair<List<String>, Boolean> {
        // 200 par bhi jawab JSON na ho (proxy ka HTML/
        // kachra) toh JSONObject ki galti me jawab ka
        // tukda chipka aata tha aur woh sandesh seedha
        // Settings/tool jawab me dikh sakta tha — usi
        // tukde me ghumayi key ho sakti hai. Saaf wajah
        // do, kachcha tukda kabhi nahi.
        val root = try {
            if (jsonTooDeep(text)) {
                throw IllegalStateException(
                    "Server ka jawab model suchi " +
                        "jaisa nahi tha."
                )
            }
            JSONObject(text)
        } catch (ignored: Throwable) {
            throw IllegalStateException(
                "Server ka jawab model suchi jaisa nahi tha."
            )
        }
        // Kuch compatible server "models" khane me
        // suchi dete hain, kuch data me seedhe shabd —
        // pehle dono haal me khaali suchi bankar
        // "koi model nahi bataya" jhootha lagta tha.
        val data = root.optJSONArray("data")
            ?: root.optJSONArray("models")
            ?: return emptyList<String>() to false
        // Scan seema-band: 2 MB jawab me hazaaron dohre/khaali
        // naam ho sakte hain; `id !in names` wali khoj ke saath
        // poora scan thread phasa sakta tha. Bahut lamba naam
        // asal model naam nahi hota — chhod do.
        val names = LinkedHashSet<String>()
        var truncated = data.length() > MAX_SCAN
        for (i in 0 until minOf(data.length(), MAX_SCAN)) {
            val entry = data.opt(i)
            val id = when (entry) {
                is String -> entry.trim()
                is JSONObject ->
                    entry.optString("id").trim()
                        .ifEmpty {
                            entry.optString("name").trim()
                        }
                else -> ""
            }
            // Naam me control akshar (nayi line aadi)
            // asal model naam nahi hai — woh tool
            // natije me nakli linein ghusa sakta tha.
            if (id.isNotEmpty() && id.length <= MAX_ID_CHARS &&
                id.none { it.isISOControl() }
            ) {
                names.add(id)
            } else if (id.isNotEmpty()) {
                // §449: gira hua gair-khaali naam bhi
                // kata-nishan hai — aisa chuna model
                // ho toh "suchi me NAHI hai" pakka
                // jhooth hota tha.
                truncated = true
            }
            if (names.size >= MAX_MODELS) {
                // Seema par ruke aur peeche entry
                // bachi hain toh suchi kati hai.
                if (i + 1 < data.length()) {
                    truncated = true
                }
                break
            }
        }
        return names.sorted() to truncated
    }

    private const val MAX_MODELS = 500
    private const val MAX_SCAN = 2_000
    private const val MAX_ID_CHARS = 200
}

/** Agent tool: server par kaun se model hain, chuna hai ya nahi. */
class ListModelsTool(private val settings: SettingsStore) : Tool {
    override val name = "list_models"
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
    override val description =
        "Provider server par uplabdh modelon ki suchi lao aur batao " +
            "chuna hua model usme hai ya nahi. User model badalne ya " +
            "model na chalne ki baat kare tab use karo."
    override val parametersJson =
        """{"type":"object","properties":{"filter":{"type":"string",""" +
            """"description":"Sirf is shabd wale model dikhao (khaali = sab)"}}}"""

    override suspend fun run(argsJson: String): String {
        val filter = try {
            // optString object/array ko kachcha JSON bana deta
            // tha; sirf asal string, seema-band.
            (JSONObject(argsJson).opt("filter") as? String)
                ?.trim()?.lowercase()?.take(200) ?: ""
        } catch (ignored: Throwable) {
            ""
        }
        val fetched = try {
            ModelCatalog.fetch(settings)
        } catch (error: CancellationException) {
            // Cancel nigalna nahi: turn ruka hai, wajah-wala
            // jawab bankar aage nahi badhna chahiye.
            throw error
        } catch (error: Throwable) {
            return "Model suchi nahi aayi: " +
                PromptFence.strip(
                    scrubBareProviderKeys(
                        CrashRecorder.cleanMessage(error.message)
                    )
                ).ifBlank { error.javaClass.simpleName }
        }
        val models = fetched.models
        val chosen = fetched.chosen
        if (models.isEmpty()) {
            return if (fetched.truncated) {
                "Server ki model suchi bahut lambi thi aur " +
                    "seema par kat gayi — kate hisse me koi " +
                    "sahi naam nahi mila, pakka kuch nahi " +
                    "kaha ja sakta."
            } else {
                "Server ne koi model nahi bataya."
            }
        }
        // §449: kati suchi par ginati "kam se kam" hai
        // aur na-milna pakka nahi — pehle 500-seema ke
        // peeche wala chuna model bhi "NAHI hai" jhootha
        // alarm deta tha.
        val head = (if (fetched.truncated) {
            "Server par kam se kam ${models.size} model " +
                "hain (suchi seema par kati hai). "
        } else {
            "Server par ${models.size} model hain. "
        }) +
            if (chosen.isBlank()) {
                "Abhi koi model chuna nahi hai."
            } else if (cleanModelName(chosen) in models) {
                // Chipkaya naam quote/backtick samet stored
                // ho sakta hai; client use saaf karke
                // bhejta hai, isliye milan bhi saaf roop se
                // — warna "suchi me NAHI hai" jhootha alarm.
                "Chuna model '${PromptFence.strip(chosen)}' suchi me hai."
            } else if (fetched.truncated) {
                "Chuna model '${PromptFence.strip(chosen)}' " +
                    "kati suchi me nahi dikha — server par " +
                    "ho bhi sakta hai, pakka nahi."
            } else {
                "Chuna model '${PromptFence.strip(chosen)}' suchi me NAHI hai — " +
                    "yahi jawab na aane ki wajah ho sakti hai."
            }
        // Ginati filter ke BAAD ki: pehle filter se mile 2
        // modelon par bhi "aur 498" jhoothi khabar aati thi.
        val matched = models
            .filter { filter.isEmpty() || filter in it.lowercase() }
        val shown = matched.take(MAX_SHOWN)
        return head + "\n" +
            PromptFence.strip(shown.joinToString("\n")) +
            if (shown.size < matched.size) {
                "\n... (aur ${matched.size - shown.size}; filter lagao)"
            } else {
                ""
            }
    }

    private companion object {
        const val MAX_SHOWN = 60
    }
}
