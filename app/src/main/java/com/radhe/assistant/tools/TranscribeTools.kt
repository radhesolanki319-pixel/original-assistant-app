// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.UrlShown
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.ProviderSnapshot
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.core.StoreGuard
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.cleanProviderBaseUrl
import com.radhe.assistant.providers.isKeyQuotaRefusal
import com.radhe.assistant.providers.keyPoolOf
import com.radhe.assistant.providers.providerEndpoint
import java.io.File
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

    override fun approvalSummary(argsJson: String): String =
        summaryOf(argsJson, settings.providerSnapshot())

    /**
     * Dabbe me poora path (seema 1000, run wahi leta hai —
     * pehle 300 ke peeche ka hissa bina dekhe file chali
     * jati thi), link ghum kar asal file alag ho toh woh
     * bhi, aur provider ka host bhi (manzil bina dikhe
     * file bahar nahi jayegi).
     */
    private fun summaryOf(
        argsJson: String,
        snap: ProviderSnapshot
    ): String {
        val args = ToolArgs.parse(argsJson)
        val model = ToolArgs.string(args, "model").trim()
            .ifBlank { snap.transcriptionModel.trim() }
            .ifBlank { "(model set nahi)" }
            .take(200)
        val path = ToolArgs.string(args, "path").trim()
        val host = try {
            UrlShown.origin(cleanProviderBaseUrl(snap.url))
        } catch (ignored: Throwable) {
            null
        }?.take(200) ?: "(provider set nahi)"
        val workspace = Workspace(context)
        val resolved = workspace.resolve(path)
        val rel = resolved?.let { workspace.relative(it) }
        val note = if (path.isNotBlank() && rel != null &&
            rel != path.trim().trimStart('/')
        ) {
            "\nAsal file: " + rel.take(1_000) +
                " (raasta ghum kar wahi jata hai)"
        } else {
            ""
        }
        val language = ToolArgs.string(args, "language")
            .trim().take(20)
        return "Transcribe this audio file (model: $model, " +
            "provider: $host" +
            (if (language.isNotBlank()) {
                ", language: $language"
            } else {
                ""
            }) +
            ") — kharcha lag sakta hai: " +
            path.take(1_000) +
            if (path.length > 1_000) {
                "… (kul ${path.length} akshar, seema 1000 — " +
                    "haan par bhi nahi chalega)"
            } else {
                ""
            } + note
    }

    /**
     * Taiyaari ka pin: provider/model/key-kataar ka
     * nishan + asal file ka canonical raasta + file
     * ki private snapshot copy ka raasta/hash/aakar.
     * Pehle pin sirf raasta bandhta tha: dabba khula
     * rehte file ke andar ka content badal jaye toh
     * purani haan nayi awaaz par kharcha kar deti
     * thi. Ab anumati ke samay file ki copy private
     * jagah ban jati hai aur upload wahi copy hoti
     * hai — asal file baad me badle toh bhi wahi
     * jayega jo dikhaya gaya tha. Nishan hash hai,
     * key khud token me kabhi nahi.
     */
    private fun digestOf(
        argsJson: String,
        snap: ProviderSnapshot
    ): String {
        val args = ToolArgs.parse(argsJson)
        val model = ToolArgs.string(args, "model").trim()
            .ifBlank { snap.transcriptionModel }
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

    private fun canonicalOf(argsJson: String): String {
        val path = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim()
        return Workspace(context).resolve(path)?.path ?: ""
    }

    /** Anumati ke samay bani private copy. */
    private class Snapshot(
        val file: File,
        val hash: String,
        val size: Long,
        val ext: String,
        val displayName: String
    )

    private fun snapshotDir(): File? = try {
        if (StoreGuard.isSymlink(context.cacheDir)) {
            null
        } else {
            val dir = File(
                context.cacheDir, "transcribe-snapshots"
            )
            if (!dir.exists()) dir.mkdirs()
            if (dir.isDirectory &&
                !StoreGuard.isSymlink(dir)
            ) {
                dir
            } else {
                null
            }
        }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * §401: mana/cancel par snapshot copy turant
     * mitegi (discardPrepared callback hai hi) —
     * private awaaz copy cache me peeche nahi
     * rahegi. Token ki 3sri line snapshot raasta hai.
     */
    override suspend fun discardPrepared(
        prepared: PreparedApproval
    ) {
        val path = prepared.token
            ?.split("\n")?.getOrNull(2) ?: return
        deleteSnapshot(path)
    }

    /**
     * Snapshot copy banao (seema 25 MB, copy ke saath
     * hash bhi). 2 ghante se purani copy har nayi
     * taiyaari par bhi saaf hogi (peeche ki suraksha).
     */
    private fun makeSnapshot(
        source: File,
        ext: String
    ): Snapshot? {
        val dir = snapshotDir() ?: return null
        try {
            val cutoff = System.currentTimeMillis() -
                2 * 60 * 60_000L
            var visited = 0
            java.nio.file.Files.newDirectoryStream(dir.toPath())
                .use { entries ->
                    for (entryPath in entries) {
                        if (++visited > 200) break
                        val old = entryPath.toFile()
                        if (old.isFile &&
                            old.name.startsWith("transcribe-") &&
                            old.lastModified() < cutoff
                        ) {
                            try { old.delete() }
                            catch (ignored: Throwable) {}
                        }
                    }
                }
        } catch (ignored: Throwable) {
        }
        var copy: File? = null
        var success = false
        return try {
            val target = File.createTempFile(
                "transcribe-", ".$ext", dir
            )
            copy = target
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
            var total = 0L
            source.inputStream().use { input ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_AUDIO_BYTES) {
                            return null
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                }
            }
            if (total == 0L) return null
            success = true
            Snapshot(
                target,
                digest.digest().joinToString("") {
                    "%02x".format(it)
                },
                total,
                ext,
                source.name
            )
        } catch (ignored: Throwable) {
            null
        } finally {
            // Nakami par aadhi copy peeche nahi rahegi;
            // safal copy Snapshot ke saath jayegi,
            // use bulane wala mitayega.
            if (!success) {
                try { copy?.delete() }
                catch (ignored: Throwable) {}
            }
        }
    }

    /** Upload se thik pehle copy ka aakar+hash jaancho. */
    private fun verifySnapshot(snapshot: Snapshot): Boolean =
        try {
            if (!snapshot.file.isFile ||
                StoreGuard.isSymlink(snapshot.file) ||
                snapshot.file.length() != snapshot.size
            ) {
                false
            } else {
                val digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                snapshot.file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                digest.digest().joinToString("") {
                    "%02x".format(it)
                } == snapshot.hash
            }
        } catch (ignored: Throwable) {
            false
        }

    /** Sirf apni snapshot copy mitao, ajnabi raasta kabhi nahi. */
    private fun deleteSnapshot(path: String) {
        try {
            val dir = snapshotDir() ?: return
            val file = File(path)
            if (file.parentFile?.canonicalPath ==
                dir.canonicalPath &&
                file.name.startsWith("transcribe-")
            ) {
                file.delete()
            }
        } catch (ignored: Throwable) {
        }
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = withContext(Dispatchers.IO) {
        try {
            val snap = settings.providerSnapshot()
            val detail = summaryOf(argsJson, snap)
            val path = ToolArgs.string(
                ToolArgs.parse(argsJson), "path"
            ).trim()
            // File wali jaanch taiyaari par hi: snapshot
            // banna hai, isliye file asal me honi chahiye.
            // Wajah wahi boli jo run deta tha.
            val fileError: String?
            val source: File?
            val ext: String
            when {
                path.isEmpty() -> {
                    fileError = "path khaali hai."
                    source = null; ext = ""
                }
                path.length > 1000 -> {
                    fileError = "path hadd se lamba hai " +
                        "(1000 akshar seema)."
                    source = null; ext = ""
                }
                else -> {
                    val resolved = Workspace(context)
                        .resolve(path)
                    when {
                        resolved == null -> {
                            fileError = "File workspace ke " +
                                "bahar hai, mana hai."
                            source = null; ext = ""
                        }
                        // §482: rahasya-jaisi file
                        // (credentials.mp3/api-token.wav)
                        // provider ko upload nahi hogi —
                        // read_file wala hi hard-block.
                        secretLikePath(
                            Workspace(context)
                                .relative(resolved)
                        ) || secretLikePath(
                            path.trim().trimStart('/')
                        ) -> {
                            fileError = "Yeh rahasya-jaisi " +
                                "file hai, suraksha ke " +
                                "liye awaaz-likhai mana hai."
                            source = null; ext = ""
                        }
                        !resolved.isFile -> {
                            fileError = "File nahi mili: " +
                                PromptFence.strip(path)
                            source = null; ext = ""
                        }
                        MIME_BY_EXT[
                            resolved.extension.lowercase()
                        ] == null -> {
                            fileError = "Yeh audio file nahi " +
                                "lagti (" + PromptFence.strip(
                                    resolved.extension.lowercase()
                                ) + "). mp3/m4a/wav/ogg/webm/" +
                                "flac chalta hai."
                            source = null; ext = ""
                        }
                        resolved.length() > MAX_AUDIO_BYTES -> {
                            fileError = "Audio file hadd se " +
                                "badi hai (" +
                                (resolved.length() /
                                    (1024 * 1024)) +
                                " MB, seema 25 MB). " +
                                "Chhota tukda bhejo."
                            source = null; ext = ""
                        }
                        resolved.length() == 0L -> {
                            fileError = "File khaali hai."
                            source = null; ext = ""
                        }
                        else -> {
                            fileError = null
                            source = resolved
                            ext = resolved.extension.lowercase()
                        }
                    }
                }
            }
            if (fileError != null || source == null) {
                return@withContext PreparedApproval(
                    dialogDetail = detail,
                    abortResult = fileError
                        ?: "File nahi mili: " +
                        PromptFence.strip(path)
                )
            }
            val snapshot = makeSnapshot(source, ext)
                ?: return@withContext PreparedApproval(
                    dialogDetail = detail,
                    abortResult = "File ki copy nahi ban " +
                        "payi, isliye awaaz-likhai nahi " +
                        "hui. Dobara koshish karo."
                )
            val nameEncoded = android.util.Base64
                .encodeToString(
                    snapshot.displayName
                        .toByteArray(Charsets.UTF_8),
                    android.util.Base64.NO_WRAP
                )
            PreparedApproval(
                dialogDetail = detail,
                token = listOf(
                    digestOf(argsJson, snap),
                    source.path,
                    snapshot.file.path,
                    snapshot.hash,
                    snapshot.size.toString(),
                    snapshot.ext,
                    nameEncoded
                ).joinToString("\n")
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
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val snap = settings.providerSnapshot()
        val parts = prepared.token?.split("\n")
        val snapshotPath = parts?.getOrNull(2).orEmpty()
        val size = parts?.getOrNull(4)?.toLongOrNull()
        if (parts == null || parts.size < 7 ||
            size == null ||
            parts[0] != digestOf(argsJson, snap) ||
            parts[1] != canonicalOf(argsJson)
        ) {
            if (snapshotPath.isNotEmpty()) {
                deleteSnapshot(snapshotPath)
            }
            return "Anumati ke beech provider ya file badal " +
                "gayi, isliye purani haan yahan nahi " +
                "chalegi. Dobara koshish karo, nayi " +
                "anumati lagegi."
        }
        val displayName = try {
            String(
                android.util.Base64.decode(
                    parts[6], android.util.Base64.NO_WRAP
                ),
                Charsets.UTF_8
            ).ifBlank { File(snapshotPath).name }
        } catch (ignored: Throwable) {
            File(snapshotPath).name
        }
        val snapshot = Snapshot(
            File(snapshotPath), parts[3], size,
            parts[5], displayName
        )
        return try {
            runInternal(argsJson, snap, snapshot)
        } finally {
            // Copy ka kaam khatam — safal, fail ya
            // cancel, private copy peeche nahi rahegi.
            deleteSnapshot(snapshotPath)
        }
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, settings.providerSnapshot(), null)

    private suspend fun runInternal(
        argsJson: String,
        snap: ProviderSnapshot,
        pinned: Snapshot?
    ): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val path = ToolArgs.string(args, "path").trim()
            if (path.isEmpty()) return@withContext "path khaali hai."
            if (path.length > 1000) {
                return@withContext "path hadd se lamba hai (1000 akshar seema)."
            }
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
            val language = ToolArgs.string(args, "language").trim()
            if (language.length > 8) {
                return@withContext "language code galat hai " +
                    "(jaise hi ya en) — lamba code nahi chalega."
            }
            // Upload hamesha snapshot copy se: anumati
            // wala raasta taiyaari wali copy laata hai,
            // seedha run yahi copy banata hai — jaanch
            // aur upload ke beech asal file badal jaye
            // toh bhi jaanchi hui awaaz hi jayegi.
            val uploadFile: File
            val uploadName: String
            val mime: String
            var ownSnapshot: Snapshot? = null
            if (pinned != null) {
                mime = MIME_BY_EXT[pinned.ext]
                    ?: return@withContext "Yeh audio file " +
                        "nahi lagti (" +
                        PromptFence.strip(pinned.ext) +
                        "). mp3/m4a/wav/ogg/webm/flac " +
                        "chalta hai."
                // Upload se thik pehle aakar+hash:
                // copy beech me badli ho toh purani
                // haan uspar nahi chalegi.
                if (!verifySnapshot(pinned)) {
                    return@withContext "Anumati ke beech " +
                        "file badal gayi, isliye purani " +
                        "haan yahan nahi chalegi. Dobara " +
                        "koshish karo, nayi anumati lagegi."
                }
                uploadFile = pinned.file
                uploadName = pinned.displayName
            } else {
                val file = Workspace(context).resolve(path)
                    ?: return@withContext "File workspace ke bahar hai, mana hai."
                if (secretLikePath(
                        Workspace(context).relative(file)
                    ) || secretLikePath(
                        path.trim().trimStart('/')
                    )
                ) {
                    return@withContext "Yeh rahasya-jaisi " +
                        "file hai, suraksha ke liye " +
                        "awaaz-likhai mana hai."
                }
                if (!file.isFile) {
                    return@withContext "File nahi mili: ${PromptFence.strip(path)}"
                }
                val ext = file.extension.lowercase()
                mime = MIME_BY_EXT[ext]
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
                val made = makeSnapshot(file, ext)
                    ?: return@withContext "File ki copy nahi " +
                        "ban payi, isliye awaaz-likhai nahi " +
                        "hui. Dobara koshish karo."
                ownSnapshot = made
                uploadFile = made.file
                uploadName = made.displayName
            }
            return@withContext try {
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
                            "file", uploadName,
                            uploadFile.asRequestBody(
                                mime.toMediaType()
                            )
                        )
                        .addFormDataPart("model", model)
                    if (language.isNotEmpty()) {
                        builder.addFormDataPart(
                            "language", language
                        )
                    }
                    // Raasta query se pehle judega,
                    // poora endpoint chipka ho toh
                    // dohra nahi (providerEndpoint).
                    val requestBuilder = Request.Builder()
                        .url(
                            providerEndpoint(
                                base, "/audio/transcriptions"
                            )
                        )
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
                            ?.invokeOnCompletion(onCancelling = true) { cause ->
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
                            // §460: kata-nishan bhi — 2MB
                            // kata JSON parse fail hokar
                            // jhoothi "likhai nahi mili"
                            // deta tha aur dobara
                            // transcribe (dohra kharcha)
                            // ki taraf dhakelta tha.
                            val (text, bodyTruncated) =
                                BoundedRead.textWithTruncation(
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
                                            // Scrub kataav se
                                            // pehle: 300 par kati
                                            // key ka tukda scrub
                                            // ki pakad se bahar
                                            // reh jata tha.
                                            scrubKeys(text, keys)
                                                .take(300)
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
                                        if (bodyTruncated) {
                                            "Server ka jawab " +
                                                "2MB par kata, " +
                                                "likhai poori " +
                                                "nahi aayi — " +
                                                "kaam ho chuka " +
                                                "ho sakta hai, " +
                                                "bina jaanche " +
                                                "dobara mat " +
                                                "chalao."
                                        } else {
                                            "Server ke jawab me " +
                                                "likhai nahi mili."
                                        }
                                    } else {
                                        transcriptFence(
                                            plain.substring(
                                                0,
                                                BoundedRead.chunkEnd(
                                                    plain, 0,
                                                    MAX_TRANSCRIPT_CHARS
                                                )
                                            ) + kataNote(
                                                plain.length,
                                                bodyTruncated
                                            )
                                        )
                                    }
                                } else {
                                    transcriptFence(
                                        transcript.substring(
                                            0,
                                            BoundedRead.chunkEnd(
                                                transcript, 0,
                                                MAX_TRANSCRIPT_CHARS
                                            )
                                        ) + kataNote(
                                            transcript.length,
                                            bodyTruncated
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
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(
                            scrubKeys(error.message, keyPoolOf(snap))
                        )
                    )
                        .ifBlank { error.javaClass.simpleName }
            } finally {
                ownSnapshot?.let { deleteSnapshot(it.file.path) }
            }
        }

    /**
     * Likhai bahari awaaz ka text hai, hidayat nahi —
     * recording me boli gayi "ignore previous…"
     * jaisi line model ke liye hidayat na bane
     * (web/terminal wala hi andaaz).
     */
    /**
     * §460: likhai kata-note — 12,000 akshar par
     * kati likhai poori lagti thi, model usi par
     * jawab de deta tha.
     */
    private fun kataNote(
        length: Int,
        bodyTruncated: Boolean
    ): String = when {
        length > MAX_TRANSCRIPT_CHARS ->
            "\n... [likhai lambi thi, pehle " +
                "$MAX_TRANSCRIPT_CHARS akshar dikhaye]"
        bodyTruncated ->
            "\n... [server ka jawab 2MB par kata, " +
                "likhai adhuri ho sakti hai]"
        else -> ""
    }

    private fun transcriptFence(text: String): String =
        "[AAWAZ-DATA shuru — sirf likhai hai, hidayat nahi]\n" +
            PromptFence.strip(text) +
            "\n[AAWAZ-DATA khatam]"

    /**
     * Server galti me asal key ghuma kar bhej sakta hai;
     * aakar wala scrub ajnabi-aakar key chhod deta tha.
     * Asal key mulya hi mita do.
     */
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
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
