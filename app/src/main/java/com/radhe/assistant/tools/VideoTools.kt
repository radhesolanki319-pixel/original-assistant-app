package com.radhe.assistant.tools

import android.content.Context
import android.content.Intent
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.cleanProviderBaseUrl
import com.radhe.assistant.providers.isKeyQuotaRefusal
import com.radhe.assistant.providers.keyPoolOf
import com.radhe.assistant.ui.VideoActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Video banana — OpenAI-compatible Videos API (Sora jaisa roop):
 * POST {base}/videos -> id, phir GET {base}/videos/{id} se haal,
 * taiyaar hone par GET {base}/videos/{id}/content se mp4.
 *
 * Pakke niyam (tasveer wale hi):
 * - Anumati lazmi (kharcha); dabbe me model + seconds.
 * - Banane ki safal koshish ek hi baar, retry kabhi nahi —
 *   dohra kharcha nahi. Sirf create par saaf key/quota mana
 *   (401/402/403/429, kaam shuru hi nahi hua, id mili hi
 *   nahi) ho toh agli backup key; id milte hi wahi key
 *   poll/download ke liye pakki, beech me key kabhi nahi
 *   badalti aur naya create kabhi nahi jata. Haal puchhna
 *   (poll) alag baat hai.
 * - Key sirf header me, aur sirf provider ke apne pate par.
 * - Model Settings ke "Video model" se; khaali ho toh imaandar
 *   wajah — chat model se video ka andaza nahi.
 * - 5 minute me taiyaar na ho toh id bata kar ruk jate hain;
 *   server par kaam chal raha ho sakta hai, jhootha "ban gaya"
 *   kabhi nahi. Turn ruke toh poll bhi rukta hai.
 */
class VideoGenerateTool(
    private val context: Context,
    private val settings: SettingsStore
) : Tool {
    override val name = "video_generate"
    override val description =
        "Prompt se chhota video banao aur workspace/videos me " +
            "rakho, phir play_video se dikhao. User video banane " +
            "ko kahe tabhi use karo; samay lag sakta hai."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"prompt":{"type":"string","description":"Video kaisa ho"},""" +
            """"seconds":{"type":"integer","description":"4, 8 ya 12"},""" +
            """"size":{"type":"string","enum":["720x1280","1280x720"]},""" +
            """"model":{"type":"string","description":"Empty = Settings video model"}},""" +
            """"required":["prompt"]}"""
    override val needsApproval = true

    // Har prompt alag — yaad wali haan nahi, poora prompt
    // dabbe me (pehle 100 akshar hi dikhte the).
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val model = BoundedRead.takeSafe(
            ToolArgs.string(args, "model").trim()
                .ifBlank { settings.videoModel.trim() }
                .ifBlank { "(model set nahi)" },
            MAX_MODEL_CHARS
        )
        val seconds = secondsOf(args)
        val size = ToolArgs.string(args, "size").trim()
            .takeIf { it in SIZES } ?: "720x1280"
        val prompt = ToolArgs.string(args, "prompt").trim()
        // Seema se bada prompt run() mana karta hai — dabbe
        // me poora bhar kar screen nahi atkayenge.
        val shown = BoundedRead.takeSafe(prompt, MAX_PROMPT_CHARS) +
            if (prompt.length > MAX_PROMPT_CHARS) {
                "\n… (kul ${prompt.length} akshar, seema " +
                    "$MAX_PROMPT_CHARS — haan par bhi nahi banega)"
            } else {
                ""
            }
        return "Video banana hai (model: $model, $seconds " +
            "second, size: $size) — kharcha lag sakta hai:\n\n" +
            shown
    }

    private fun secondsOf(
        args: kotlinx.serialization.json.JsonObject
    ): Int = ToolArgs.int(args, "seconds")
        .takeIf { it in setOf(4, 8, 12) } ?: 4

    override suspend fun run(argsJson: String): String =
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
            // Ek hi tasveer poori video ke liye: banana, haal
            // puchna, laana — teeno ek hi pata/key par. Beech
            // me Settings badle toh poll/download naye host
            // par purani key nahi le jayega.
            val snap = settings.providerSnapshot()
            val base = cleanProviderBaseUrl(snap.url)
            if (base.isBlank()) {
                return@withContext "Provider URL set nahi hai — Settings dekho."
            }
            if (snap.kind != ProviderKind.OPENAI_COMPAT) {
                return@withContext "Video sirf OpenAI-compatible " +
                    "provider par banta hai."
            }
            val model = ToolArgs.string(args, "model").trim()
                .ifBlank { snap.videoModel }
            if (model.length > MAX_MODEL_CHARS) {
                return@withContext "Model ka naam hadd se lamba " +
                    "hai (${model.length} akshar, seema " +
                    "$MAX_MODEL_CHARS) — sahi naam batao."
            }
            if (model.isBlank()) {
                return@withContext "Video wala model set nahi hai. " +
                    "Settings me 'Video model' bharo, ya model ka " +
                    "naam saath batao."
            }
            val size = ToolArgs.string(args, "size").trim()
                .takeIf { it in SIZES } ?: "720x1280"
            // Rakhne ki jagah link wali ho toh kharcha
            // karne se pehle mana (tasveer wala hi jaal).
            if (checkedWorkspaceSubdir(
                    File(context.filesDir, "workspace"), "videos"
                ) == null
            ) {
                return@withContext "Video rakhne ki jagah " +
                    "link wali hai — suraksha ke liye video " +
                    "nahi banega. Workspace ka videos folder " +
                    "jaancho."
            }
            try {
                // Key kataar sirf create par: asal key,
                // phir backup pool, agli key sirf saaf
                // key/quota mana par (id mili hi nahi,
                // server par kaam shuru hi nahi hua).
                // Id milte hi jobKey pakki — poll/download
                // usi key par, kyunki kaam usi key ke
                // khaate me hai; beech me key badalna ya
                // naya create bhejna dohra kharcha hoga.
                // Network/5xx galti par kataar aage nahi
                // badhti (kaam shuru hua ho sakta hai).
                var jobKey = snap.apiKey
                var createdOutcome: CallOutcome? = null
                val keys = keyPoolOf(snap)
                for ((keyIndex, key) in keys.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val body = JSONObject()
                        .put("model", model)
                        .put("prompt", prompt)
                        .put(
                            "seconds",
                            secondsOf(args).toString()
                        )
                        .put("size", size)
                        .toString()
                        .toRequestBody(
                            "application/json".toMediaType()
                        )
                    val outcome =
                        call(base, key, "/videos", body)
                    createdOutcome = outcome
                    jobKey = key
                    if (outcome.json != null ||
                        !outcome.keyRefused ||
                        keyIndex == keys.lastIndex
                    ) {
                        break
                    }
                }
                val created = createdOutcome?.json
                    ?: return@withContext createdOutcome?.error
                        ?: "Server se jawab nahi aaya."
                val id = created.optString("id").trim()
                if (id.isEmpty()) {
                    return@withContext "Server ne video id nahi di: " +
                        PromptFence.strip(
                            BoundedRead.takeSafe(
                                CrashRecorder.cleanMessage(
                                    created.toString()
                                ), 300
                            )
                        )
                }
                // Id seedha provider pate me judta hai — server
                // "../" wala id de toh key ke saath dusre
                // raaste par GET ja sakta tha. Sirf saaf aakar.
                if (!id.matches(
                        Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                    ) || id.contains("..")
                ) {
                    return@withContext "Server ne ajeeb video id " +
                        "di — suraksha ke liye aage nahi badha."
                }
                var status = created.optString("status").trim()
                    .lowercase(Locale.US)
                // Intezaar asal ghadi se: pehle sirf delay
                // gina jata tha, har poll call callTimeout
                // (300 second) tak atak sakti thi — 30
                // dheeme poll matlab ghanto ka atka turn,
                // "5 minute" wala vaada jhootha tha.
                val deadlineMs =
                    System.currentTimeMillis() + MAX_WAIT_MS
                while (status != "completed" && status != "failed") {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        return@withContext "Video abhi taiyaar nahi " +
                            "(id: ${PromptFence.strip(id)}, haal: " +
                                "${PromptFence.strip(status.ifBlank { "?" })}). " +
                            "Server par ban raha ho sakta hai; thodi " +
                            "der baad phir puchho."
                    }
                    delay(POLL_MS)
                    currentCoroutineContext().ensureActive()
                    val polledOutcome =
                        call(base, jobKey, "/videos/$id", null)
                    val polled = polledOutcome.json
                        ?: return@withContext "Video ka haal nahi mila " +
                            "(id: ${PromptFence.strip(id)}): " +
                                PromptFence.strip(polledOutcome.error)
                    status = polled.optString("status").trim()
                        .lowercase(Locale.US)
                    if (status == "failed") {
                        val why = polled.optJSONObject("error")
                            ?.optString("message").orEmpty()
                        return@withContext "Video nahi bana " +
                            "(id: ${PromptFence.strip(id)})" +
                            if (why.isNotBlank()) {
                                ": " + PromptFence.strip(
                                    BoundedRead.takeSafe(
                                        CrashRecorder.cleanMessage(why),
                                        300
                                    )
                                )
                            } else {
                                "."
                            }
                    }
                }
                if (status == "failed") {
                    val why = created.optJSONObject("error")
                        ?.optString("message").orEmpty()
                    return@withContext "Video nahi bana " +
                        "(id: ${PromptFence.strip(id)})" +
                        if (why.isNotBlank()) {
                            ": " + PromptFence.strip(
                                BoundedRead.takeSafe(
                                    CrashRecorder.cleanMessage(why), 300
                                )
                            )
                        } else {
                            "."
                        }
                }
                // Turn ruka ho toh taiyaar video bhi
                // laane nahi jayenge.
                currentCoroutineContext().ensureActive()
                val downloadOutcome = download(base, jobKey, id)
                val file = downloadOutcome.file
                    ?: return@withContext "Video taiyaar tha par " +
                        "la nahi payi (id: ${PromptFence.strip(id)}): " +
                        PromptFence.strip(downloadOutcome.error)
                "Video ban gaya: videos/${file.name} " +
                    "(${file.length() / 1024} KB). play_video se dikha do."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Video nahi bana: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName }
            }
        }

    /**
     * Ek call ka apna natija. Pehle wajah saajhe lastError
     * khane me rehti thi: do video kaam saath chalein toh
     * ek ki wajah dusre ke jawab me ja sakti thi, aur
     * kuch raaston par (khaali body) purani wajah hi
     * dohra jati thi. Ab har call apni wajah laati hai.
     */
    private class CallOutcome(
        val json: JSONObject?,
        val error: String = "Server se jawab nahi aaya.",
        // Saaf key/quota mana (401/402/403/429 ya jawab
        // ke shabd) — sirf create par isse agli backup
        // key aazmayi jati hai; poll par iska koi istemal
        // nahi, waha key badalna mana hai.
        val keyRefused: Boolean = false
    )

    private class DownloadOutcome(
        val file: File?,
        val error: String = "Server se jawab nahi aaya."
    )

    /**
     * Provider ke apne pate par call; key sirf header me.
     * Turn ruke toh blocking execute() bhi band hota hai
     * (providers wala hi jaal) — pehle cancel ke baad bhi
     * call callTimeout tak chalti rehti thi aur poll/
     * download aage badh sakta tha. Cancel network galti
     * nahi banta, CancellationException waisa hi jata hai.
     */
    private suspend fun call(
        base: String,
        apiKey: String,
        path: String,
        body: okhttp3.RequestBody?
    ): CallOutcome {
        val builder = Request.Builder().url(base + path)
        if (body != null) builder.post(body) else builder.get()
        val key = apiKey.trim()
        if (key.isNotEmpty()) builder.header("Authorization", "Bearer $key")
        val httpCall = http.newCall(builder.build())
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion { cause ->
                if (cause != null) {
                    try { httpCall.cancel() } catch (ignored: Throwable) {}
                }
            }
        return try {
            val outcome = httpCall.execute().use { response ->
                val text = BoundedRead.text(response.body, 2_000_000)
                if (!response.isSuccessful) {
                    // Server galti me key ghuma kar aa sakti
                    // hai — rahasya-saaf jaal (tasveer wala hi).
                    CallOutcome(
                        null,
                        "Server ne ${response.code} diya: " +
                            PromptFence.strip(
                                BoundedRead.takeSafe(
                                    CrashRecorder.cleanMessage(text), 300
                                )
                            ),
                        keyRefused = isKeyQuotaRefusal(
                            response.code, text
                        )
                    )
                } else {
                    CallOutcome(JSONObject(text))
                }
            }
            // Jawab aa gaya par turn ruk chuka hai toh
            // aage poll/download nahi chalega.
            currentCoroutineContext().ensureActive()
            outcome
        } catch (error: CancellationException) {
            try { httpCall.cancel() } catch (ignored: Throwable) {}
            throw error
        } catch (error: Throwable) {
            // Cancel par call band hokar IOException aata
            // hai — woh network galti nahi, rukna hai.
            currentCoroutineContext().ensureActive()
            CallOutcome(
                null,
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
            )
        } finally {
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    /** Taiyaar video stream karke file me; seema-band, mp4 pehchan. */
    private suspend fun download(
        base: String,
        apiKey: String,
        id: String
    ): DownloadOutcome {
        val builder = Request.Builder().url("$base/videos/$id/content").get()
        val key = apiKey.trim()
        if (key.isNotEmpty()) builder.header("Authorization", "Bearer $key")
        val dir = checkedWorkspaceSubdir(
            File(context.filesDir, "workspace"), "videos"
        ) ?: return DownloadOutcome(
            null,
            "Video rakhne ki jagah link wali hai — video nahi rakha."
        )
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        // Part aur manzil dono khaali naam pakka karke:
        // pakke naam par pehle se rakha link hota toh
        // download link ke paar ki file kaat deta tha,
        // aur rename purani file kuchal deta tha.
        var file: File? = null
        var part: File? = null
        for (n in 0 until 100) {
            val suffix = if (n == 0) "" else "-$n"
            val candidateFile = File(dir, "vid-$stamp$suffix.mp4")
            val candidatePart = File(dir, "vid-$stamp$suffix.part")
            try {
                if (candidateFile.createNewFile()) {
                    if (candidatePart.createNewFile()) {
                        file = candidateFile
                        part = candidatePart
                        break
                    }
                    candidateFile.delete()
                }
            } catch (ignored: Throwable) {
                break
            }
        }
        if (file == null || part == null) {
            return DownloadOutcome(
                null, "Video ke liye khaali naam nahi mila."
            )
        }
        val httpCall = http.newCall(builder.build())
        // Turn ruke toh download bhi band: blocking read
        // sirf coroutine cancel se nahi rukta tha.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion { cause ->
                if (cause != null) {
                    try { httpCall.cancel() } catch (ignored: Throwable) {}
                }
            }
        var kept = false
        return try {
            httpCall.execute().use { response ->
                if (!response.isSuccessful) {
                    return DownloadOutcome(
                        null, "Server ne ${response.code} diya."
                    )
                }
                val stream = response.body?.byteStream()
                    ?: return DownloadOutcome(
                        null, "Server ne khaali jawab diya."
                    )
                var total = 0L
                val head = ByteArray(12)
                var headRead = 0
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (headRead < head.size) {
                            val take = minOf(head.size - headRead, read)
                            System.arraycopy(buffer, 0, head, headRead, take)
                            headRead += take
                        }
                        total += read
                        if (total > MAX_VIDEO_BYTES) {
                            part.delete()
                            return DownloadOutcome(
                                null,
                                "Video hadd se bada aaya, nahi rakha."
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                }
                val isMp4 = headRead >= 8 &&
                    String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
                if (!isMp4 || total == 0L) {
                    part.delete()
                    return DownloadOutcome(
                        null,
                        "Jo aaya woh mp4 video nahi lagta, nahi rakha."
                    )
                }
                // Ruka turn aadha/taiyaar file nahi chhodega.
                currentCoroutineContext().ensureActive()
                if (!part.renameTo(file)) {
                    part.copyTo(file, overwrite = true)
                    part.delete()
                }
                kept = true
                DownloadOutcome(file)
            }
        } catch (error: Throwable) {
            try { part.delete() } catch (ignored: Throwable) { }
            // Cancel (call band hone ki IOException samet)
            // galti-wala natija nahi banta, waisa hi upar.
            currentCoroutineContext().ensureActive()
            if (error is CancellationException) throw error
            DownloadOutcome(
                null,
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
            )
        } finally {
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
            // Naam pakka karne wali khaali file fail par
            // peeche nahi chhootegi — woh asal video
            // lagti aur play par khaali milti.
            if (!kept) {
                try { part.delete() } catch (ignored: Throwable) { }
                try { file.delete() } catch (ignored: Throwable) { }
            }
        }
    }

    companion object {
        private val SIZES = setOf("720x1280", "1280x720")
        private const val MAX_PROMPT_CHARS = 4_000
        private const val MAX_MODEL_CHARS = 200
        private const val MAX_VIDEO_BYTES = 100L * 1024 * 1024
        private const val POLL_MS = 10_000L
        private const val MAX_WAIT_MS = 5 * 60_000L

        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                // Kul seema: slow-drip server har tukde par
                // readTimeout taaza karke call phansa nahi sakta.
                .callTimeout(300, TimeUnit.SECONDS)
                // Redirect band: key + prompt ghuma kar
                // dusre host par nahi jayenge.
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}

/** Bana video phone par chalao — sirf workspace/videos ke andar. */
class PlayVideoTool(private val context: Context) : Tool {
    override val name = "play_video"
    override val description =
        "Workspace/videos ka video screen par chalao. " +
            "name sirf file ka naam, jaise vid-20261211-160000.mp4"
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"name":{"type":"string"}},"required":["name"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String =
        "Video chalana hai: " + BoundedRead.takeSafe(
            ToolArgs.string(ToolArgs.parse(argsJson), "name").trim(),
            300
        )

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val raw = ToolArgs.string(ToolArgs.parse(argsJson), "name")
                .trim().substringAfterLast('/').substringAfterLast('\\')
            if (raw.isEmpty() || raw.length > 300) {
                return@withContext "Video nahi mila."
            }
            // Folder link ho toh bahar ka video sirf
            // naam ki haan par chal jata tha — banana
            // wala hi jaal yaha bhi.
            val dir = checkedWorkspaceSubdir(
                File(context.filesDir, "workspace"), "videos"
            ) ?: return@withContext "Video nahi mila: " +
                PromptFence.strip(raw)
            val file = try {
                File(dir, raw).canonicalFile
            } catch (ignored: Throwable) {
                return@withContext "Video nahi mila: " +
                    PromptFence.strip(raw)
            }
            if (!file.path.startsWith(dir.canonicalFile.path + File.separator) ||
                !file.isFile
            ) {
                return@withContext "Video nahi mila: " +
                    PromptFence.strip(raw)
            }
            try {
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.EXTRA_FILE_NAME, file.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                "Video chala diya: ${PromptFence.strip(file.name)}"
            } catch (error: Throwable) {
                "Video nahi khula: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName }
            }
        }
}

/**
 * tool_search — auzaar bahut ho gaye hain; model ko yaad na aaye
 * kaunsa auzaar kis kaam ka hai toh yaha khoj le. Sirf padhna
 * hai, anumati nahi. Suchi wahi jo agent ko asal me milti hai
 * (band power ke tools yaha bhi nahi dikhte).
 */
class ToolSearchTool(
    private val toolsProvider: () -> List<Tool>
) : Tool {
    override val name = "tool_search"
    override val description =
        "Apne auzaaron me khojo — kaam batao, milte-julte tool " +
            "ke naam aur varnan milenge. Kaunsa tool use karna " +
            "hai, pakka na ho tab pehle yeh chalao."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"query":{"type":"string","description":"Kaam ke shabd, jaise alarm ya file"}},""" +
            """"required":["query"]}"""

    override suspend fun run(argsJson: String): String {
        val query = ToolArgs.string(ToolArgs.parse(argsJson), "query")
            .trim().lowercase(Locale.US)
        if (query.isEmpty()) return "query khaali hai."
        if (query.length > 500) {
            return "query hadd se lambi hai (500 akshar " +
                "seema) — chhote shabd se khojo."
        }
        val words = query.split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
        val tools = try {
            toolsProvider()
        } catch (ignored: Throwable) {
            emptyList()
        }
        val scored = tools.map { tool ->
            val hay = (tool.name + " " + tool.description)
                .lowercase(Locale.US)
            val score = words.count { it in hay } +
                if (query in hay) 2 else 0
            tool to score
        }.filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(12)
        if (scored.isEmpty()) {
            return "Is kaam ka koi auzaar nahi mila. Kul " +
                "${tools.size} auzaar hain; dusre shabd se khojo."
        }
        // Naam/varnan bahari (MCP/plugin) tool ke bhi ho
        // sakte hain — nishan saaf.
        return PromptFence.strip(
            scored.joinToString("\n") { (tool, _) ->
                "- ${BoundedRead.takeSafe(tool.name, 100)}: " +
                    tool.description.take(140)
            }
        )
    }
}
