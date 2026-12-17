package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.cleanProviderBaseUrl
import com.radhe.assistant.providers.isKeyQuotaRefusal
import com.radhe.assistant.providers.keyPoolOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject

/**
 * Awaaz-likhai (transcription) — OpenAI-compatible
 * POST {base}/audio/transcriptions, multipart file upload.
 *
 * Pakke niyam (tasveer wale hi):
 * - Anumati lazmi (kharcha lag sakta hai); dabbe me file + model.
 * - Ek hi safal koshish, retry kabhi nahi — dohra kharcha
 *   nahi. Sirf saaf key/quota mana (401/402/403/429, kaam
 *   shuru hi nahi hua) par agli backup key; safal jawab,
 *   5xx ya network galti par dobara call kabhi nahi.
 * - Key sirf header me, kabhi URL me nahi.
 * - Sirf workspace ke andar ki audio file, 25 MB seema
 *   (aam provider seema), pehchan extension se.
 * Model Settings ke "Voice transcription model" se; na ho toh
 * imaandar wajah — chat model se andaza nahi lagta.
 */
class TranscribeFileTool(
    private val context: Context,
    private val settings: SettingsStore
) : Tool {
    override val name = "transcribe_file"
    override val description =
        "Transcribe an audio file from the workspace " +
            "(mp3/m4a/wav/ogg/webm/flac) to text using the " +
            "provider's transcription model. Use when the user " +
            "asks to write down / read out a voice recording."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"path":{"type":"string","description":"Audio file path inside the workspace"},""" +
            """"language":{"type":"string","description":"Optional language code, e.g. hi or en"},""" +
            """"model":{"type":"string","description":"Empty = Settings transcription model"}},""" +
            """"required":["path"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        // Dabba seema-band: lakhon akshar ka path/model
        // anumati dabbe me poora nahi dikhega.
        val model = ToolArgs.string(args, "model").trim()
            .ifBlank { settings.transcriptionModel.trim() }
            .ifBlank { "(model set nahi)" }
            .take(200)
        val path = ToolArgs.string(args, "path").trim().take(300)
        return "Transcribe this audio file (model: $model) — " +
            "kharcha lag sakta hai: $path"
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val path = ToolArgs.string(args, "path").trim()
            if (path.isEmpty()) return@withContext "path khaali hai."
            if (path.length > 1000) {
                return@withContext "path hadd se lamba hai (1000 akshar seema)."
            }
            val snap = settings.providerSnapshot()
            val base = cleanProviderBaseUrl(snap.url)
            if (base.isBlank()) {
                return@withContext "Provider URL set nahi hai — Settings dekho."
            }
            if (snap.kind != ProviderKind.OPENAI_COMPAT) {
                return@withContext "Awaaz-likhai sirf " +
                    "OpenAI-compatible provider par hoti hai."
            }
            val model = ToolArgs.string(args, "model").trim()
                .ifBlank { snap.transcriptionModel }
            if (model.length > 200) {
                return@withContext "Model ka naam hadd se lamba hai (200 akshar seema)."
            }
            if (model.isBlank()) {
                return@withContext "Awaaz-likhai wala model set " +
                    "nahi hai. Settings me 'Voice transcription " +
                    "model' bharo, ya model ka naam saath batao."
            }
            val file = Workspace(context).resolve(path)
                ?: return@withContext "File workspace ke bahar hai, mana hai."
            if (!file.isFile) {
                return@withContext "File nahi mili: ${PromptFence.strip(path)}"
            }
            val ext = file.extension.lowercase()
            val mime = MIME_BY_EXT[ext]
                ?: return@withContext "Yeh audio file nahi lagti " +
                    "(${PromptFence.strip(ext)}). mp3/m4a/wav/ogg/webm/flac chalta hai."
            if (file.length() > MAX_AUDIO_BYTES) {
                return@withContext "Audio file hadd se badi hai " +
                    "(${file.length() / (1024 * 1024)} MB, seema " +
                    "25 MB). Chhota tukda bhejo."
            }
            if (file.length() == 0L) {
                return@withContext "File khaali hai."
            }
            val language = ToolArgs.string(args, "language").trim()
            if (language.length > 8) {
                return@withContext "language code galat hai " +
                    "(jaise hi ya en) — lamba code nahi chalega."
            }
            try {
                // Key kataar: asal key, phir backup pool.
                // Agli key sirf saaf key/quota mana par —
                // safal jawab aa chuka ho (kharcha lag
                // chuka), 5xx/network galti ho (kaam shuru
                // hua ho sakta hai) toh dobara call kabhi
                // nahi. Network galti exception bankar
                // seedha bahar jati hai.
                var result: String? = null
                val keys = keyPoolOf(snap)
                for ((keyIndex, key) in keys.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val builder = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                            "file", file.name,
                            file.asRequestBody(mime.toMediaType())
                        )
                        .addFormDataPart("model", model)
                    if (language.isNotEmpty()) {
                        builder.addFormDataPart(
                            "language", language
                        )
                    }
                    val requestBuilder = Request.Builder()
                        .url("$base/audio/transcriptions")
                        .post(builder.build())
                    if (key.isNotEmpty()) {
                        requestBuilder.header(
                            "Authorization", "Bearer $key"
                        )
                    }
                    var keyRefused = false
                    val call =
                        http.newCall(requestBuilder.build())
                    // Cancel asal me cancel ho: pehle
                    // execute() bandha hua tha, turn rukne
                    // par bhi upload/server ka kaam callTimeout
                    // (420 second) tak chalta rehta tha aur
                    // kharcha bhi lag sakta tha. Coroutine
                    // ruke toh HTTP call bhi usi pal kate.
                    val cancelHandle =
                        currentCoroutineContext()[Job]
                            ?.invokeOnCompletion { cause ->
                                if (cause is
                                    CancellationException
                                ) {
                                    try {
                                        call.cancel()
                                    } catch (
                                        ignored: Throwable
                                    ) {
                                    }
                                }
                            }
                    result = try {
                        call.execute()
                        .use { response ->
                            val text = BoundedRead.text(
                                response.body, 2_000_000
                            )
                            if (!response.isSuccessful) {
                                keyRefused = isKeyQuotaRefusal(
                                    response.code, text
                                )
                                "Server ne ${response.code} " +
                                    "diya: " +
                                    PromptFence.strip(
                                        CrashRecorder.cleanMessage(
                                            text.take(300)
                                        )
                                    )
                            } else {
                                val transcript = try {
                                    JSONObject(text)
                                        .optString("text").trim()
                                } catch (ignored: Throwable) {
                                    ""
                                }
                                if (transcript.isEmpty()) {
                                    // Kuch server saada text
                                    // hi dete hain.
                                    val plain = text.trim()
                                    if (plain.isEmpty() ||
                                        plain.startsWith("{")
                                    ) {
                                        "Server ke jawab me " +
                                            "likhai nahi mili."
                                    } else {
                                        plain.substring(
                                            0,
                                            BoundedRead.chunkEnd(
                                                plain, 0,
                                                MAX_TRANSCRIPT_CHARS
                                            )
                                        )
                                    }
                                } else {
                                    transcript.substring(
                                        0,
                                        BoundedRead.chunkEnd(
                                            transcript, 0,
                                            MAX_TRANSCRIPT_CHARS
                                        )
                                    )
                                }
                            }
                        }
                    } finally {
                        cancelHandle?.dispose()
                    }
                    if (!keyRefused ||
                        keyIndex == keys.lastIndex
                    ) {
                        break
                    }
                }
                result ?: "Server se jawab nahi aaya."
            } catch (error: CancellationException) {
                // Rukna asal me rukna hai — cancel ko galti
                // bana kar nigalna band.
                throw error
            } catch (error: Throwable) {
                // Cancel se kati call IOException bankar
                // aati hai — use aam galti bana kar nigalna
                // band, rukna rukna hi rahe.
                currentCoroutineContext().ensureActive()
                "Awaaz-likhai fail hui: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName }
            }
        }

    private companion object {
        const val MAX_AUDIO_BYTES = 25L * 1024 * 1024
        const val MAX_TRANSCRIPT_CHARS = 12_000
        val MIME_BY_EXT = mapOf(
            "mp3" to "audio/mpeg",
            "m4a" to "audio/mp4",
            "wav" to "audio/wav",
            "ogg" to "audio/ogg",
            "webm" to "audio/webm",
            "flac" to "audio/flac",
            "mp4" to "audio/mp4",
            "aac" to "audio/aac"
        )
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            // Kul seema: slow-drip server har tukde par
            // readTimeout taaza karke call phansa nahi sakta.
            .callTimeout(420, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            // Redirect band: 307/308 par audio file + key
            // dusre host par dobara bheje ja sakte the.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
