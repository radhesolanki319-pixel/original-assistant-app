// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.tools

import android.content.Context
import android.content.Intent
import android.util.Base64
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.providers.jsonTooDeep
import com.radhe.assistant.core.UrlShown
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.ProviderSnapshot
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.core.StoreGuard
import com.radhe.assistant.core.UrlGuard
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.cleanProviderBaseUrl
import com.radhe.assistant.providers.isKeyQuotaRefusal
import com.radhe.assistant.providers.keyPoolOf
import com.radhe.assistant.providers.providerEndpoint
import com.radhe.assistant.ui.ImageActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Tasveer banana — OpenAI-compatible POST {base}/images/generations.
 *
 * Pakke niyam:
 * - Anumati lazmi (kharcha lag sakta hai); dabbe me model + size.
 * - Ek hi safal koshish, retry kabhi nahi — dohra kharcha
 *   nahi. Sirf saaf key/quota mana (401/402/403/429, kaam
 *   shuru hi nahi hua, natija aaya hi nahi) par agli backup
 *   key aazmayi jati hai, chat wala hi jaal; safal jawab,
 *   5xx ya network galti par dobara call kabhi nahi.
 * - Key sirf header me; jawab wala url laate samay key kabhi
 *   nahi bheji jati (woh dusri jagah ka link hota hai).
 * - Sirf https url; tasveer 15 MB seema, pehchan magic byte se.
 * - Tasveer workspace/images me; dikhana show_image se.
 * Model Settings ke "tasveer model" se aata hai; na ho toh
 * imaandar wajah — chat model se tasveer ka andaza nahi lagta.
 */
class ImageGenerateTool(
    private val context: Context,
    private val settings: SettingsStore
) : Tool {
    override val name = "image_generate"
    override val description =
        "Prompt se tasveer banao aur workspace/images me rakho, " +
            "phir show_image se dikhao. User tasveer/photo/image " +
            "banane ko kahe tabhi use karo."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"prompt":{"type":"string","description":"Tasveer kaisi ho"},""" +
            """"size":{"type":"string","enum":["1024x1024","1792x1024","1024x1792"]},""" +
            """"model":{"type":"string","description":"Khaali = Settings wala tasveer model"}},""" +
            """"required":["prompt"]}"""
    override val needsApproval = true

    // Har prompt alag hota hai — "ek baar haan" yaad nahi,
    // dabbe me poora prompt dikhega (pehle 100 akshar hi
    // dikhte the, peeche 4,000 tak ja sakta tha).
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String =
        summaryOf(argsJson, settings.providerSnapshot())

    private fun summaryOf(
        argsJson: String,
        snap: ProviderSnapshot
    ): String {
        val args = ToolArgs.parse(argsJson)
        val model = BoundedRead.takeSafe(
            ToolArgs.string(args, "model").trim()
                .ifBlank { snap.imageModel.trim() }
                .ifBlank { "(model set nahi)" },
            MAX_MODEL_CHARS
        )
        val size = ToolArgs.string(args, "size").trim()
            .takeIf { it in SIZES } ?: "1024x1024"
        val prompt = ToolArgs.string(args, "prompt").trim()
        // Seema se bada prompt run() mana karta hai — dabbe
        // me lakhon akshar bharne ka koi matlab nahi; kul
        // ginati saaf dikhti hai taaki chhupa kuch na rahe.
        val shown = BoundedRead.takeSafe(prompt, MAX_PROMPT_CHARS) +
            if (prompt.length > MAX_PROMPT_CHARS) {
                "\n… (kul ${prompt.length} akshar, seema " +
                    "$MAX_PROMPT_CHARS — itna lamba chalega nahi)"
            } else {
                ""
            }
        // Manzil bhi dabbe me: prompt aur key kis host
        // par jayenge, yeh bina dikhe haan andhere me
        // lagti thi (video/transcribe wala hi niyam —
        // pin sirf dabbe ke BAAD ka badlav rokta hai).
        val host = try {
            UrlShown.origin(cleanProviderBaseUrl(snap.url))
        } catch (ignored: Throwable) {
            null
        }?.take(200) ?: "(provider set nahi)"
        return "Tasveer banani hai (model: $model, size: $size, " +
            "manzil: $host) — kharcha lag sakta hai:\n\n" + shown
    }

    // Dabbe me dikha model hi kharcha karega: pehle
    // summary Settings ka model dikhati thi aur run
    // taaza snapshot leta tha — dabba khula rehte
    // provider/model/key badal jaye (dusri screen/MCP)
    // toh haan purane model par, kharcha naye
    // provider/model/key par lag sakta tha (video/
    // transcribe wala hi jaal, tasveer par bacha tha).
    // Pin me sirf hash hai, key kabhi saaf nahi.
    private fun pinOf(
        argsJson: String,
        snap: ProviderSnapshot
    ): String {
        val args = ToolArgs.parse(argsJson)
        val model = ToolArgs.string(args, "model").trim()
            .ifBlank { snap.imageModel.trim() }
        val material = listOf(
            cleanProviderBaseUrl(snap.url),
            snap.kind.name,
            model
        ) + keyPoolOf(snap)
        // §446: har field lambai-bandha — newline jod
        // me field ke andar ka newline seema ghuma kar
        // dusri setting wahi pin bana sakti thi.
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
        for (field in material) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(
                "${bytes.size}:".toByteArray(Charsets.UTF_8)
            )
            digest.update(bytes)
        }
        return digest.digest()
            .joinToString("") { "%02x".format(it) }
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val snap = settings.providerSnapshot()
        PreparedApproval(
            dialogDetail = summaryOf(argsJson, snap),
            token = pinOf(argsJson, snap)
        )
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = "Kaam ki asal baat anumati dabbe " +
                "ke liye taiyaar nahi ho payi, isliye yeh " +
                "kaam nahi hua. Dobara koshish karo."
        )
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val snap = settings.providerSnapshot()
        if (prepared.token.isNullOrEmpty() ||
            prepared.token != pinOf(argsJson, snap)
        ) {
            return "Anumati ke beech provider ya model badal " +
                "gaya, isliye purani haan yahan nahi " +
                "chalegi. Dobara koshish karo, nayi " +
                "anumati lagegi."
        }
        return runInternal(argsJson, snap)
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, settings.providerSnapshot())

    private suspend fun runInternal(
        argsJson: String,
        snap: ProviderSnapshot
    ): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val prompt = ToolArgs.string(args, "prompt").trim()
            if (prompt.isEmpty()) return@withContext "prompt khaali hai."
            if (prompt.length > MAX_PROMPT_CHARS) {
                return@withContext "Prompt hadd se lamba hai " +
                    "(${prompt.length} akshar, seema " +
                    "$MAX_PROMPT_CHARS) — chhota karke bhejo, " +
                    "chup-chaap kata nahi jayega."
            }
            val base = cleanProviderBaseUrl(snap.url)
            if (base.isBlank()) {
                return@withContext "Provider URL set nahi hai — Settings dekho."
            }
            if (snap.kind != ProviderKind.OPENAI_COMPAT) {
                return@withContext "Tasveer sirf OpenAI-compatible " +
                    "provider par banti hai."
            }
            val model = ToolArgs.string(args, "model").trim()
                .ifBlank { snap.imageModel.trim() }
            if (model.length > MAX_MODEL_CHARS) {
                return@withContext "Model ka naam hadd se lamba " +
                    "hai (${model.length} akshar, seema " +
                    "$MAX_MODEL_CHARS) — sahi naam batao."
            }
            if (model.isBlank()) {
                return@withContext "Tasveer wala model set nahi hai. " +
                    "Settings me 'Tasveer model' bharo, ya model ka " +
                    "naam saath batao."
            }
            val size = ToolArgs.string(args, "size").trim()
                .takeIf { it in SIZES } ?: "1024x1024"
            // Rakhne ki jagah link wali ho toh kharcha
            // karne se pehle mana — tasveer bankar bahar
            // jaati ya kharcha bekaar jata tha.
            if (checkedWorkspaceSubdir(
                    File(context.filesDir, "workspace"), "images"
                ) == null
            ) {
                return@withContext "Tasveer rakhne ki jagah " +
                    "link wali hai — suraksha ke liye tasveer " +
                    "nahi banegi. Workspace ka images folder " +
                    "jaancho."
            }
            try {
                // Key kataar: asal key, phir backup pool.
                // Agli key sirf saaf key/quota mana par —
                // safal jawab aa chuka ho (kharcha lag
                // chuka), 5xx/network galti ho (kaam shuru
                // hua ho sakta hai) toh dobara call kabhi
                // nahi, dohra kharcha nahi banta. Network
                // galti exception bankar seedha bahar jati
                // hai, kataar aage nahi badhti.
                var bytes: ByteArray? = null
                var serverError: String? = null
                // §467: kharcha lag chuke jawab ki
                // imaandar wajah (kata/oversize) —
                // model dobara generate karke dohra
                // kharcha na kare (video wala pattern).
                var paidNote: String? = null
                val keys = keyPoolOf(snap)
                for ((keyIndex, key) in keys.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val body = JSONObject()
                        .put("model", model)
                        .put("prompt", prompt)
                        .put("n", 1)
                        .put("size", size)
                        .toString()
                        .toRequestBody(
                            "application/json".toMediaType()
                        )
                    // Raasta query se pehle judega,
                    // poora endpoint chipka ho toh
                    // dohra nahi (providerEndpoint).
                    val builder = Request.Builder()
                        .url(
                            providerEndpoint(
                                base, "/images/generations"
                            )
                        )
                        .post(body)
                    if (key.isNotEmpty()) {
                        builder.header(
                            "Authorization", "Bearer $key"
                        )
                    }
                    var keyRefused = false
                    serverError = null
                    bytes = executeCancellable(
                        http.newCall(builder.build())
                    ) { response ->
                        // Poora jawab cap bhi asal seema ke
                        // hisab se: base64 roop + JSON
                        // sajawat ki jagah. Pehle 24M tha,
                        // seema se badi tasveer ka jawab
                        // poora RAM me aata tha.
                        val (text, truncated) =
                            BoundedRead.textWithTruncation(
                                response.body,
                                MAX_RESPONSE_BYTES
                            )
                        if (!response.isSuccessful) {
                            keyRefused = isKeyQuotaRefusal(
                                response.code, text
                            )
                            // Server galti me key/token
                            // ghuma kar aa sakta hai —
                            // aakar-scrub ke saath asal key
                            // mulya bhi mitao (transcribe/
                            // video wala hi jaal, tasveer
                            // par bacha tha).
                            serverError =
                                "Server ne ${response.code} " +
                                    "diya: " +
                                    PromptFence.strip(
                                        BoundedRead.takeSafe(
                                            CrashRecorder
                                                .cleanMessage(
                                                    scrubKeys(
                                                        text, keys
                                                    )
                                                ),
                                            300
                                        )
                                    )
                            null
                        } else if (truncated) {
                            // §467: kata jawab parse fail
                            // hokar aam galti banta tha,
                            // kharcha lag chuka hota tha
                            // par model ko pata nahi —
                            // dobara call ka khatra.
                            paidNote =
                                "Tasveer ban chuki ho " +
                                    "sakti hai aur kharcha " +
                                    "lag chuka hai, par " +
                                    "server ka jawab hadd " +
                                    "se bada aakar kat gaya " +
                                    "— dobara mat chalao, " +
                                    "user ko batao."
                            null
                        } else {
                            val got = extractImageBytes(text)
                            if (got == null) {
                                paidNote =
                                    "Server ne safal jawab " +
                                        "diya (kharcha lag " +
                                        "chuka hai) par usme " +
                                        "se tasveer nahi " +
                                        "nikli — ho sakta hai " +
                                        "tasveer hadd se badi " +
                                        "ho. Dobara mat " +
                                        "chalao, user ko batao."
                            }
                            got
                        }
                    }
                    if (!keyRefused ||
                        keyIndex == keys.lastIndex
                    ) {
                        break
                    }
                }
                if (serverError != null) {
                    return@withContext serverError.orEmpty()
                }
                if (bytes == null) {
                    return@withContext paidNote
                        ?: ("Server ke jawab me " +
                            "tasveer nahi mili.")
                }
                if (bytes.size > MAX_IMAGE_BYTES) {
                    return@withContext "Tasveer hadd se " +
                        "badi aayi, nahi rakhi — kharcha " +
                        "lag chuka hai, dobara mat chalao."
                }
                val ext = extensionOf(bytes)
                    ?: return@withContext "Jo aaya woh " +
                        "tasveer nahi lagti, nahi rakhi " +
                        "— kharcha lag chuka hai, dobara " +
                        "mat chalao."
                val dir = checkedWorkspaceSubdir(
                    File(context.filesDir, "workspace"), "images"
                ) ?: return@withContext "Tasveer rakhne ki " +
                    "jagah link wali hai — tasveer nahi rakhi."
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(Date())
                // Ek hi second me dusri tasveer pehli (kharcha
                // lagi hui) ko chup-chaap nahi mitayegi.
                // Manzil aur .part dono khaali naam pakka
                // karke (video wala pattern): pehle seedha
                // manzil par likha jata tha, beech me crash/
                // cancel par aadhi tasveer asal naam se
                // padi reh jati thi.
                var file: File? = null
                var part: File? = null
                for (n in 0 until 100) {
                    val nameSuffix =
                        if (n == 0) "" else "-${n + 1}"
                    val candidate =
                        File(dir, "img-$stamp$nameSuffix.$ext")
                    val candidatePart = File(
                        dir, "img-$stamp$nameSuffix.$ext.part"
                    )
                    try {
                        if (candidate.createNewFile()) {
                            if (candidatePart.createNewFile()) {
                                file = candidate
                                part = candidatePart
                                break
                            }
                            candidate.delete()
                        }
                    } catch (ignored: Throwable) {
                        break
                    }
                }
                if (file == null || part == null) {
                    return@withContext "Tasveer ke liye " +
                        "khaali naam nahi mila, nahi rakhi."
                }
                // Ruka turn kharcha lagi tasveer bhi file
                // bankar nahi chhodega. ensureActive bhi
                // usi jaal me — pehle woh try ke bahar tha
                // aur cancel par khaali file peeche reh
                // jati thi.
                try {
                    currentCoroutineContext().ensureActive()
                    // Naam pakka karne ke baad part link
                    // se badal gaya ho toh likhai link ke
                    // paar nahi jayegi.
                    if (StoreGuard.isSymlink(part)
                    ) {
                        throw IllegalStateException(
                            "tasveer rakhne ki jagah badal gayi"
                        )
                    }
                    java.io.FileOutputStream(part).use { out ->
                        out.write(bytes)
                        out.flush()
                        out.fd.sync()
                    }
                    currentCoroutineContext().ensureActive()
                    if (!part.renameTo(file)) {
                        // Copy wala raasta link ke paar ja
                        // sakta hai — dono asal khaali/
                        // apni file hon tabhi (video wala
                        // hi jaal).
                        if (StoreGuard.isSymlink(part) ||
                            StoreGuard.isSymlink(file) ||
                            file.length() != 0L
                        ) {
                            throw IllegalStateException(
                                "tasveer rakhne ki jagah " +
                                    "badal gayi"
                            )
                        }
                        part.copyTo(file, overwrite = true)
                        part.delete()
                    }
                } catch (error: Throwable) {
                    try { part.delete() } catch (ignored: Throwable) { }
                    try { file.delete() } catch (ignored: Throwable) { }
                    throw error
                }
                "Tasveer ban gayi: images/${file.name} " +
                    "(${bytes.size / 1024} KB). show_image se dikha do."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Cancel par call band hokar IOException
                // aata hai — woh nakami nahi, rukna hai.
                currentCoroutineContext().ensureActive()
                // Aam galti me bhi asal key mitao: kharab
                // JSON wali exception ke message me server
                // ka jawab (key ghuma kar bheji hui samet)
                // ghus sakta tha; cleanMessage sirf aakar
                // saaf karta hai, asal mulya nahi
                // (transcribe wala hi pattern).
                "Tasveer nahi bani: " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(
                            scrubKeys(
                                error.message, keyPoolOf(snap)
                            )
                        )
                    ).ifBlank { error.javaClass.simpleName }
            }
        }

    /**
     * Blocking execute() turn rukne par bhi band ho —
     * pehle cancel ke baad bhi call 300 second tak chalti
     * rehti thi aur tasveer bankar file me aa sakti thi
     * (video wala hi jaal, §252).
     */
    private suspend inline fun <T> executeCancellable(
        call: okhttp3.Call,
        block: suspend (okhttp3.Response) -> T
    ): T {
        val handle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { call.cancel() } catch (ignored: Throwable) {}
                }
            }
        return try {
            call.execute().use { response -> block(response) }
        } finally {
            try { handle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    /** Jawab se tasveer ke byte: b64_json pehle, warna https url. */
    private suspend fun extractImageBytes(text: String): ByteArray? {
        // §480: jawab ~20MB tak — teh-jaanch parse
        // se pehle (§479 wala jaal).
        if (jsonTooDeep(text)) return null
        val data = JSONObject(text).optJSONArray("data") ?: return null
        if (data.length() == 0) return null
        val first = data.optJSONObject(0) ?: return null
        val b64 = first.optString("b64_json").trim()
        if (b64.isNotEmpty()) {
            // Lambai decode se PEHLE asal seema par:
            // 15 MB byte ka base64 ceil(15MB/3)*4
            // akshar hota hai. Pehle seema dugni thi —
            // decode ~23 MB bana kar baad me kataav
            // jaanchta tha. Beech ke whitespace ginati
            // me nahi (lapeta base64 bhi chalega).
            var b64Chars = 0
            for (ch in b64) {
                if (!ch.isWhitespace()) {
                    b64Chars++
                    if (b64Chars > MAX_B64_CHARS) return null
                }
            }
            return try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (ignored: Throwable) {
                null
            }
        }
        var url = first.optString("url").trim()
        // Jawab wala link dusri jagah ka hai: key kabhi
        // nahi, aur ghar/local pata bhi kabhi nahi —
        // provider ghuma kar phone ke andar ki seva tak
        // nahi pahunchega. Redirect haath se, har kadam
        // par wahi jaanch (IP wale pate par DNS jaal
        // lagta hi nahi, isliye kadam-dar-kadam jaanch
        // lazmi hai).
        var hops = 0
        while (true) {
            if (url.length > 4_000 ||
                !url.startsWith("https://") ||
                !UrlGuard.isPublicHttpUrl(url)
            ) {
                return null
            }
            currentCoroutineContext().ensureActive()
            val request = Request.Builder().url(url).get().build()
            // Natija: (redirect pata, tasveer byte) — dono
            // khaali matlab nakami.
            val outcome = executeCancellable(
                publicHttp.newCall(request)
            ) { response ->
                when {
                    response.code in 300..399 -> {
                        val location = response.header("Location")
                            ?.trim()
                        if (location == null) {
                            null to null
                        } else {
                            (try {
                                java.net.URI(url).resolve(location)
                                    .toString()
                            } catch (ignored: Throwable) {
                                location
                            }) to null
                        }
                    }
                    !response.isSuccessful -> null to null
                    else -> {
                        val stream = response.body?.byteStream()
                        if (stream == null) {
                            null to null
                        } else {
                            val buffer = ByteArray(64 * 1024)
                            val out = java.io.ByteArrayOutputStream()
                            var tooBig = false
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                if (out.size() > MAX_IMAGE_BYTES) {
                                    tooBig = true
                                    break
                                }
                            }
                            if (tooBig) null to null
                            else null to out.toByteArray()
                        }
                    }
                }
            }
            if (outcome.second != null) return outcome.second
            val redirect = outcome.first ?: return null
            if (++hops > 5) return null
            url = redirect
        }
    }

    /** Asal key mulya galti-text se mita do. */
    private fun scrubKeys(
        text: String?,
        keys: List<String>
    ): String {
        var out = text ?: ""
        for (key in keys) {
            if (key.isNotEmpty()) out = out.replace(key, "***")
        }
        return out
    }

    private fun extensionOf(bytes: ByteArray): String? = when {
        bytes.size > 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
        bytes.size > 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
        bytes.size > 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "webp"
        else -> null
    }

    companion object {
        private val SIZES = setOf("1024x1024", "1792x1024", "1024x1792")
        private const val MAX_PROMPT_CHARS = 4_000
        private const val MAX_MODEL_CHARS = 200
        private const val MAX_IMAGE_BYTES = 15 * 1024 * 1024

        // ceil(MAX_IMAGE_BYTES / 3) * 4 — 15 MB ka
        // base64 roop isse lamba ho hi nahi sakta.
        private const val MAX_B64_CHARS =
            ((MAX_IMAGE_BYTES + 2) / 3) * 4

        // Jawab = base64 + JSON sajawat (64k jagah).
        private const val MAX_RESPONSE_BYTES =
            MAX_B64_CHARS + 65_536

        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                // Kul seema: slow-drip server har tukde par
                // readTimeout taaza karke call phansa nahi sakta.
                .callTimeout(300, TimeUnit.SECONDS)
                // Redirect band: key + prompt ghuma kar
                // dusre host par nahi jayenge.
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        // Jawab wale link ke liye alag client: provider
        // user ka chuna pata hai (local bhi ho sakta hai),
        // par jawab wala link sirf aam internet ka hoga.
        private val publicHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                // Kul seema: slow-drip server har tukde par
                // readTimeout taaza karke call phansa nahi sakta.
                .callTimeout(120, TimeUnit.SECONDS)
                .dns(UrlGuard.publicOnlyDns)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}

/** Bani tasveer phone par dikhao — sirf workspace/images ke andar. */
class ShowImageTool(private val context: Context) : Tool {
    override val name = "show_image"
    override val description =
        "Workspace/images ki tasveer screen par dikhao. " +
            "name sirf file ka naam, jaise img-20261211-080000.png"
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"name":{"type":"string"}},"required":["name"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    // Dabbe me wahi naam jo asal chalega: pehle poora
    // raasta 300 akshar tak dikhta tha aur run aakhiri
    // hissa chalata tha — lamba aage wala hissa asal
    // file ka naam chhupa deta tha. Link ghum kar asal
    // file alag ho toh woh bhi dikhegi (play_video
    // wala hi jaal, show_image par bacha tha).
    override fun approvalSummary(argsJson: String): String {
        val raw = baseNameOf(argsJson)
        return summaryOf(raw, resolveImage(raw)?.name)
    }

    private fun summaryOf(raw: String, actual: String?): String {
        return "Tasveer dikhani hai: " +
            BoundedRead.takeSafe(raw, 300) +
            if (raw.length > 300) {
                "… (kul ${raw.length} akshar, seema 300 — " +
                    "haan par bhi nahi chalega)"
            } else {
                ""
            } +
            if (actual != null && actual != raw) {
                "\nAsal file: " +
                    BoundedRead.takeSafe(actual, 300) +
                    " (raasta ghum kar wahi jata hai)"
            } else {
                ""
            }
    }

    private fun baseNameOf(argsJson: String): String =
        ToolArgs.string(ToolArgs.parse(argsJson), "name")
            .trim().substringAfterLast('/')
            .substringAfterLast('\\')

    private fun resolveImage(raw: String): File? {
        if (raw.isEmpty() || raw.length > 300) return null
        val dir = checkedWorkspaceSubdir(
            File(context.filesDir, "workspace"), "images"
        ) ?: return null
        val file = try {
            File(dir, raw).canonicalFile
        } catch (ignored: Throwable) {
            return null
        }
        // Sirf seedhi baccha file: ImageActivity sirf
        // naam lekar images/<naam> kholta hai — link
        // sub-folder ki file par ghume toh activity
        // usi naam ki dusri (upar wali) file khol
        // deta tha, aur tool "dikha di" bolta tha.
        return if (file.parentFile?.path ==
            dir.canonicalFile.path && file.isFile
        ) {
            file
        } else {
            null
        }
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        // Dabba aur pin ek hi khoj se — do khoj ke
        // beech link ghume toh dabbe me ek file, pin
        // dusri ka ban sakta tha.
        val raw = baseNameOf(argsJson)
        val file = resolveImage(raw)
        PreparedApproval(
            dialogDetail = summaryOf(raw, file?.name),
            token = file?.path ?: ""
        )
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = "Kaam ki asal baat anumati dabbe " +
                "ke liye taiyaar nahi ho payi, isliye yeh " +
                "kaam nahi hua. Dobara koshish karo."
        )
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val pinned = prepared.token
        val now = resolveImage(baseNameOf(argsJson))?.path
        if (pinned.isNullOrEmpty() || pinned != now) {
            return "Anumati ke beech tasveer badal gayi, " +
                "isliye purani haan yahan nahi chalegi. " +
                "Dobara koshish karo, nayi anumati lagegi."
        }
        return runInternal(argsJson, pinned)
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, null)

    private suspend fun runInternal(
        argsJson: String,
        pinnedPath: String?
    ): String =
        withContext(Dispatchers.Main) {
            val raw = baseNameOf(argsJson)
            if (raw.isEmpty() || raw.length > 300) {
                return@withContext "Tasveer nahi mili."
            }
            // Folder link ho toh bahar ki tasveer sirf
            // naam ki haan par khul jati thi (canonical
            // jaanch link ke paar ke pate se milti thi) —
            // banana wala hi jaal yaha bhi.
            val file = resolveImage(raw)
                ?: return@withContext "Tasveer nahi mili: " +
                    PromptFence.strip(raw)
            if (pinnedPath != null && file.path != pinnedPath) {
                return@withContext "Anumati ke beech tasveer " +
                    "badal gayi, isliye purani haan yahan " +
                    "nahi chalegi."
            }
            try {
                val intent = Intent(context, ImageActivity::class.java)
                    .putExtra(ImageActivity.EXTRA_FILE_NAME, file.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                "Tasveer screen par dikha di: " +
                    PromptFence.strip(file.name)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Tasveer nahi khuli: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName }
            }
        }
}
