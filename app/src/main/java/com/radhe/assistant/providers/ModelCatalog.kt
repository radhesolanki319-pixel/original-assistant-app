package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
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
 * Provider ke modelon ki suchi — GET {base}/models.
 * Phone par parakh ke liye kaam ki: chuna model server par
 * asal me hai ya nahi, yahi se pata chalta hai. Key sirf
 * header me jati hai, jawab me kabhi nahi aati.
 * Anthropic/Gemini native par yeh darwaza alag hai, isliye
 * waha imaandar wajah milti hai, andaza nahi.
 */
object ModelCatalog {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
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
     * Model naam suchi + usi pal ka chuna model; galti par
     * wajah wala exception. Pata/key/prakar/model ek hi
     * tasveer se — beech me Settings badle toh key galat
     * host par nahi jayegi aur "chuna model" bhi usi
     * provider ka hoga jiski suchi aayi hai.
     */
    suspend fun fetch(
        settings: SettingsStore
    ): Pair<List<String>, String> =
        withContext(Dispatchers.IO) {
            val snap = settings.providerSnapshot()
            val base = snap.url.trim().trimEnd('/')
            require(base.isNotBlank()) { "Provider URL set nahi hai." }
            require(snap.kind == ProviderKind.OPENAI_COMPAT) {
                "Model suchi sirf OpenAI-compatible provider par milti hai."
            }
            val builder = Request.Builder().url("$base/models").get()
            val key = snap.apiKey.trim()
            if (key.isNotEmpty()) {
                builder.header("Authorization", "Bearer $key")
            }
            val call = http.newCall(builder.build())
            // Cancel asal me call band kare: blocking execute()
            // coroutine cancel ko khud nahi sunta tha, isliye
            // naya message bhi ~60s taale ke peeche phansa rehta.
            val cancelHook = currentCoroutineContext()[Job]
                ?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        try { call.cancel() } catch (ignored: Throwable) {}
                    }
                }
            try {
            call.execute().use { response ->
                val text = BoundedRead.text(response.body, 2_000_000)
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        // Server jawab me key/token ghuma kar
                        // wapas bhej sakta hai — saaf karke hi.
                        "Server ne ${response.code} diya: " +
                            CrashRecorder.cleanMessage(text.take(200))
                    )
                }
                parse(text) to snap.model.trim()
            }
            } catch (error: java.io.IOException) {
                // Cancel par call band hoti hai aur IOException
                // aata hai — woh network galti nahi, rukna hai.
                currentCoroutineContext().ensureActive()
                throw error
            } finally {
                try { cancelHook?.dispose() } catch (ignored: Throwable) {}
            }
        }

    /** OpenAI aakar: {"data":[{"id":...}]} — alag jaanch ke liye. */
    fun parse(text: String): List<String> {
        val data = JSONObject(text).optJSONArray("data")
            ?: return emptyList()
        // Scan seema-band: 2 MB jawab me hazaaron dohre/khaali
        // naam ho sakte hain; `id !in names` wali khoj ke saath
        // poora scan thread phasa sakta tha. Bahut lamba naam
        // asal model naam nahi hota — chhod do.
        val names = LinkedHashSet<String>()
        for (i in 0 until minOf(data.length(), MAX_SCAN)) {
            val id = data.optJSONObject(i)?.optString("id")?.trim()
            if (!id.isNullOrEmpty() && id.length <= MAX_ID_CHARS) {
                names.add(id)
            }
            if (names.size >= MAX_MODELS) break
        }
        return names.sorted()
    }

    private const val MAX_MODELS = 500
    private const val MAX_SCAN = 2_000
    private const val MAX_ID_CHARS = 200
}

/** Agent tool: server par kaun se model hain, chuna hai ya nahi. */
class ListModelsTool(private val settings: SettingsStore) : Tool {
    override val name = "list_models"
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
        val (models, chosen) = try {
            ModelCatalog.fetch(settings)
        } catch (error: CancellationException) {
            // Cancel nigalna nahi: turn ruka hai, wajah-wala
            // jawab bankar aage nahi badhna chahiye.
            throw error
        } catch (error: Throwable) {
            return "Model suchi nahi aayi: " +
                CrashRecorder.cleanMessage(error.message)
                    .ifBlank { error.javaClass.simpleName }
        }
        if (models.isEmpty()) return "Server ne koi model nahi bataya."
        val head = "Server par ${models.size} model hain. " +
            if (chosen.isBlank()) {
                "Abhi koi model chuna nahi hai."
            } else if (cleanModelName(chosen) in models) {
                // Chipkaya naam quote/backtick samet stored
                // ho sakta hai; client use saaf karke
                // bhejta hai, isliye milan bhi saaf roop se
                // — warna "suchi me NAHI hai" jhootha alarm.
                "Chuna model '$chosen' suchi me hai."
            } else {
                "Chuna model '$chosen' suchi me NAHI hai — " +
                    "yahi jawab na aane ki wajah ho sakti hai."
            }
        // Ginati filter ke BAAD ki: pehle filter se mile 2
        // modelon par bhi "aur 498" jhoothi khabar aati thi.
        val matched = models
            .filter { filter.isEmpty() || filter in it.lowercase() }
        val shown = matched.take(MAX_SHOWN)
        return head + "\n" + shown.joinToString("\n") +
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
