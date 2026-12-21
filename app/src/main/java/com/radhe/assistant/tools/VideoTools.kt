// invokeOnCompletion(onCancelling=true): cancel par

// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.tools

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import android.content.Intent
import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.UrlShown
import com.radhe.assistant.core.BoundedRead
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
 * - Id milte hi pending job private file me likha jata
 *   hai (id + provider pata + key ka hash, key khud
 *   kabhi nahi). Poll/timeout/download fail ya turn
 *   cancel par job wahi rehta hai aur resume_id se
 *   wahi bana video la sakte hain — naya create matlab
 *   dohra kharcha, woh kabhi apne aap nahi hoga.
 */
class VideoGenerateTool(
    private val context: Context,
    private val settings: SettingsStore
) : Tool {
    override val name = "video_generate"
    override val description =
        "Prompt se chhota video banao aur workspace/videos me " +
            "rakho, phir play_video se dikhao. User video banane " +
            "ko kahe tabhi use karo; samay lag sakta hai. " +
            "Pehle bana video laana ho toh prompt ki jagah " +
            "resume_id me wahi id do — naya video nahi banega."
    // prompt required nahi: resume_id akela bhi asal
    // raasta hai (run dono me se ek lazmi jaanchta
    // hai). Pehle schema prompt maangta tha, isliye
    // resume wala call aakar me hi atak sakta tha ya
    // model khaali prompt bhar deta tha. Anumati pin
    // resume_id ko pehle se bandhta hai (pinOf +
    // summaryOf dono resume raasta dekhte hain).
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"prompt":{"type":"string","description":"Video kaisa ho (resume_id ho toh khaali chhodo)"},""" +
            """"resume_id":{"type":"string","description":"Pehle bane video ki id — wahi video laana ho toh prompt ki jagah yahi do"},""" +
            """"seconds":{"type":"integer","description":"4, 8 ya 12"},""" +
            """"size":{"type":"string","enum":["720x1280","1280x720"]},""" +
            """"model":{"type":"string","description":"Empty = Settings video model"}}}"""
    override val needsApproval = true

    // Har prompt alag — yaad wali haan nahi, poora prompt
    // dabbe me (pehle 100 akshar hi dikhte the).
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
                .ifBlank { snap.videoModel.trim() }
                .ifBlank { "(model set nahi)" },
            MAX_MODEL_CHARS
        )
        val host = try {
            UrlShown.origin(cleanProviderBaseUrl(snap.url))
        } catch (ignored: Throwable) {
            null
        }?.take(200) ?: "(provider set nahi)"
        val seconds = secondsOf(args)
        val size = ToolArgs.string(args, "size").trim()
            .takeIf { it in SIZES } ?: "720x1280"
        val resumeId = ToolArgs.string(args, "resume_id").trim()
        if (resumeId.isNotEmpty()) {
            return "Pehle bana video laana hai (id: " +
                BoundedRead.takeSafe(resumeId, 128) +
                ", provider: $host) — naya video nahi " +
                "banega, naya kharcha nahi lagega."
        }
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
        return "Video banana hai (model: $model, provider: " +
            "$host, $seconds second, size: $size) — kharcha " +
            "lag sakta hai:\n\n" + shown
    }

    /**
     * Taiyaari ka pin: provider/model/key-kataar ka
     * nishan (hash, key khud kabhi nahi). Dabba khula
     * rehte Settings badle toh purani haan naye
     * provider/model par kharcha nahi karegi.
     */
    private fun pinOf(
        argsJson: String,
        snap: ProviderSnapshot
    ): String {
        val args = ToolArgs.parse(argsJson)
        val model = ToolArgs.string(args, "model").trim()
            .ifBlank { snap.videoModel }
        val material = listOf(
            cleanProviderBaseUrl(snap.url),
            snap.kind.name,
            model,
            ToolArgs.string(args, "resume_id").trim()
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

    private fun secondsOf(
        args: kotlinx.serialization.json.JsonObject
    ): Int = ToolArgs.int(args, "seconds")
        .takeIf { it in setOf(4, 8, 12) } ?: 4

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, settings.providerSnapshot())

    private suspend fun runInternal(
        argsJson: String,
        snap: ProviderSnapshot
    ): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val prompt = ToolArgs.string(args, "prompt").trim()
            val resumeId = ToolArgs.string(args, "resume_id").trim()
            if (resumeId.isNotEmpty() &&
                (!resumeId.matches(
                    Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                ) || resumeId.contains(".."))
            ) {
                return@withContext "resume_id ka aakar sahi nahi hai."
            }
            if (prompt.isEmpty() && resumeId.isEmpty()) {
                return@withContext "prompt khaali hai."
            }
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
            if (model.isBlank() && resumeId.isEmpty()) {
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
            // Pending record save fail ho toh chup nahi
            // rahenge: wajah natije ke saath jayegi, taaki
            // id haath se sambhalne ki baat saaf ho. Kaam
            // phir bhi aage badhega — bana video ek record
            // ki galti par chhodna galat hoga.
            var pendingWarning = ""
            fun notePendingSave(saved: Boolean) {
                pendingWarning = if (saved) {
                    ""
                } else {
                    " Pending record phone me save nahi " +
                        "hua — resume_id wala id sambhal " +
                        "kar rakho; provider/key ki " +
                        "jaankari us record se nahi milegi."
                }
            }
            try {
                val keys = keyPoolOf(snap)
                var jobKey = snap.apiKey
                var status = ""
                var createdError = ""
                val id: String
                if (resumeId.isNotEmpty()) {
                    // Resume: naya create bilkul nahi —
                    // wahi bana kaam poll/download hoga.
                    // Pending record me key ka hash ho toh
                    // kataar me wahi key pakki; na mile toh
                    // pehli key se shuru, poll par saaf
                    // key-mana aaye toh agli key (GET par
                    // kharcha nahi, kaam usi khaate ka hai
                    // jis key se bana tha).
                    id = resumeId
                    val pending = readPending(id)
                    val pendingBase = pending
                        ?.optString("base").orEmpty()
                    if (pendingBase.isNotEmpty() &&
                        pendingBase != base
                    ) {
                        return@withContext "Yeh video dusre " +
                            "provider par bana tha — Settings " +
                            "me wahi provider wapas set karke " +
                            "resume_id se lao, naya video " +
                            "mat banao."
                    }
                    val wantedHash = pending
                        ?.optString("keyHash").orEmpty()
                    jobKey = keys.firstOrNull {
                        keyHash(it) == wantedHash
                    } ?: keys.firstOrNull() ?: snap.apiKey
                } else {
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
                    var createdOutcome: CallOutcome? = null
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
                        val outcome = call(
                            base, key, "/videos", body,
                            salvageIdOnTruncation = true
                        )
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
                        ?: return@withContext (
                            createdOutcome?.error
                                ?: "Server se jawab nahi aaya."
                            ) + if (
                                createdOutcome?.keyRefused == true
                            ) {
                                ""
                            } else {
                                " Server par kaam shuru hua ho " +
                                    "sakta hai — turant dobara " +
                                    "video mat banao, pehle " +
                                    "user ko batao."
                            }
                    id = created.optString("id").trim()
                    if (id.isEmpty()) {
                        return@withContext "Server ne video id nahi di: " +
                            PromptFence.strip(
                                BoundedRead.takeSafe(
                                    CrashRecorder.cleanMessage(
                                        scrubKeys(
                                            created.toString(), keys
                                        )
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
                    status = created.optString("status").trim()
                        .lowercase(Locale.US)
                    createdError = created.optJSONObject("error")
                        ?.optString("message").orEmpty()
                }
                // Id milte hi pending record: poll/timeout/
                // download fail ya turn cancel ho jaye toh
                // bhi resume_id se wahi kaam milega, dohra
                // kharcha nahi. Key khud kabhi nahi, hash.
                notePendingSave(
                    savePending(id, base, jobKey)
                )
                // Intezaar asal ghadi se: pehle sirf delay
                // gina jata tha, har poll call callTimeout
                // (300 second) tak atak sakti thi — 30
                // dheeme poll matlab ghanto ka atka turn,
                // "5 minute" wala vaada jhootha tha.
                // Ek-disha ghadi: phone ki ghadi peeche
                // ho jaye toh intezaar ghanto khisak
                // jata tha (terminal wala hi niyam).
                val deadlineMs =
                    android.os.SystemClock.elapsedRealtime() +
                        MAX_WAIT_MS
                // Poll ki ek galti (network jhatka/server
                // 500) par bana kaam chhut jata tha. Ab
                // deadline ke andar lagatar 3 galti tak
                // dobara poll; resume me saaf key-mana par
                // agli key (GET, kharcha nahi).
                var pollFailures = 0
                val triedKeys = mutableSetOf(jobKey)
                while (status != "completed" && status != "failed") {
                    if (android.os.SystemClock
                            .elapsedRealtime() >= deadlineMs
                    ) {
                        return@withContext "Video abhi taiyaar nahi " +
                            "(id: ${PromptFence.strip(id)}, haal: " +
                                "${PromptFence.strip(status.ifBlank { "?" })}). " +
                            "Server par ban raha ho sakta hai; thodi " +
                            "der baad resume_id me yahi id dekar " +
                            "wahi video lao — naya video mat banao." +
                            pendingWarning
                    }
                    // Delay aur poll call dono deadline ke
                    // andar: pehle delay ke baad call apni
                    // 300s seema tak ja sakti thi, kul intezaar
                    // 5 minute ke vaade se dugna ho jata tha.
                    val remainingMs = deadlineMs -
                        android.os.SystemClock.elapsedRealtime()
                    if (remainingMs <= 0) continue
                    delay(minOf(POLL_MS, remainingMs))
                    currentCoroutineContext().ensureActive()
                    val pollTimeoutMs = deadlineMs -
                        android.os.SystemClock.elapsedRealtime()
                    if (pollTimeoutMs <= 0) continue
                    val polledOutcome = call(
                        base, jobKey, "/videos/$id", null,
                        timeoutMs = pollTimeoutMs
                    )
                    val polled = polledOutcome.json
                    if (polled == null) {
                        if (resumeId.isNotEmpty() &&
                            polledOutcome.keyRefused
                        ) {
                            val nextKey = keys.firstOrNull {
                                it !in triedKeys
                            }
                            if (nextKey != null) {
                                triedKeys.add(nextKey)
                                jobKey = nextKey
                                notePendingSave(
                                    savePending(
                                        id, base, jobKey
                                    )
                                )
                                continue
                            }
                        }
                        pollFailures++
                        if (pollFailures < MAX_POLL_FAILURES &&
                            android.os.SystemClock
                                .elapsedRealtime() < deadlineMs
                        ) {
                            continue
                        }
                        return@withContext "Video ka haal nahi mila " +
                            "(id: ${PromptFence.strip(id)}): " +
                                PromptFence.strip(polledOutcome.error) +
                            " Thodi der baad resume_id me yahi " +
                            "id dekar wahi video lao — naya " +
                            "video mat banao." + pendingWarning
                    }
                    pollFailures = 0
                    status = polled.optString("status").trim()
                        .lowercase(Locale.US)
                    if (status == "failed") {
                        clearPending(id)
                        val why = polled.optJSONObject("error")
                            ?.optString("message").orEmpty()
                        return@withContext "Video nahi bana " +
                            "(id: ${PromptFence.strip(id)})" +
                            if (why.isNotBlank()) {
                                ": " + PromptFence.strip(
                                    BoundedRead.takeSafe(
                                        CrashRecorder.cleanMessage(
                                            scrubKey(why, jobKey)
                                        ),
                                        300
                                    )
                                )
                            } else {
                                "."
                            }
                    }
                }
                if (status == "failed") {
                    clearPending(id)
                    val why = createdError
                    return@withContext "Video nahi bana " +
                        "(id: ${PromptFence.strip(id)})" +
                        if (why.isNotBlank()) {
                            ": " + PromptFence.strip(
                                BoundedRead.takeSafe(
                                    CrashRecorder.cleanMessage(
                                        scrubKey(why, jobKey)
                                    ), 300
                                )
                            )
                        } else {
                            "."
                        }
                }
                // Turn ruka ho toh taiyaar video bhi
                // laane nahi jayenge.
                currentCoroutineContext().ensureActive()
                // Download phase ki kul ghadi: har koshish
                // apni 300s seema leti thi, do koshish
                // matlab 10 minute tak atka turn. Ab dono
                // koshish ek hi deadline ke andar hain.
                val downloadDeadlineMs =
                    android.os.SystemClock.elapsedRealtime() +
                        DOWNLOAD_DEADLINE_MS
                var downloadOutcome = download(
                    base, jobKey, id, downloadDeadlineMs
                )
                if (downloadOutcome.file == null &&
                    downloadOutcome.retryable
                ) {
                    // Taiyaar video laane me network/5xx
                    // jhatka aaye toh ek aur koshish —
                    // paisa kata hua kaam ek jhatke par na
                    // chhute. Pakki nakami (hadd se bada,
                    // mp4 nahi, 404 jaisi) par dobara
                    // laana wahi natija dega aur samay/
                    // bandwidth dono khayega — woh retry
                    // nahi hogi. Deadline bachi ho tabhi.
                    val remainingMs = downloadDeadlineMs -
                        android.os.SystemClock.elapsedRealtime()
                    if (remainingMs > 5_000L) {
                        currentCoroutineContext().ensureActive()
                        downloadOutcome = download(
                            base, jobKey, id,
                            downloadDeadlineMs
                        )
                    }
                }
                val file = downloadOutcome.file
                    ?: return@withContext "Video taiyaar tha par " +
                        "la nahi payi (id: ${PromptFence.strip(id)}): " +
                        PromptFence.strip(downloadOutcome.error) +
                        " resume_id me yahi id dekar phir " +
                        "lao — naya video mat banao." +
                        pendingWarning
                clearPending(id)
                "Video ban gaya: videos/${file.name} " +
                    "(${file.length() / 1024} KB). play_video se dikha do."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Video nahi bana: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName } +
                    pendingWarning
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
        val keyRefused: Boolean = false,
        // §466: jawab 2MB seema par kata tha —
        // parse-fail kataav se hai ya kharab
        // JSON se, yahi farq batata hai.
        val truncated: Boolean = false
    )

    private class DownloadOutcome(
        val file: File?,
        val error: String = "Server se jawab nahi aaya.",
        // Dobara koshish ka matlab hai ya nahi: sirf
        // network jhatka / 5xx (aur khaali jawab) par
        // true. Hadd se bada, mp4-nahi, 404 jaisi pakki
        // nakami par false — retry wahi dega.
        val retryable: Boolean = false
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
        body: okhttp3.RequestBody?,
        timeoutMs: Long? = null,
        // §466: sirf create par — kata jawab me
        // id shuru me ho toh bacha lo (neeche).
        // Poll par nahi: waha id pata hai aur
        // {id}-only jawab status khaali dekar
        // deadline tak ghumayega.
        salvageIdOnTruncation: Boolean = false
    ): CallOutcome {
        // Raasta query se pehle judega, poora
        // endpoint chipka ho toh dohra nahi
        // (providerEndpoint) — poll wala
        // "/videos/$id" bhi yahi se jata hai.
        val builder = Request.Builder()
            .url(providerEndpoint(base, path))
        if (body != null) builder.post(body) else builder.get()
        val key = apiKey.trim()
        if (key.isNotEmpty()) builder.header("Authorization", "Bearer $key")
        val client = if (timeoutMs != null) {
            http.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            http
        }
        val httpCall = client.newCall(builder.build())
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { httpCall.cancel() } catch (ignored: Throwable) {}
                }
            }
        return try {
            val outcome = httpCall.execute().use { response ->
                // §466: kata-nishan bhi (Transcribe
                // §460 wala hi jaal) — 2MB se bada
                // create-jawab katkar parse fail
                // hota tha, paisa kata kaam ki id
                // kho jati thi, resume_id dene ko
                // kuch bachta hi nahi tha.
                val (text, bodyTruncated) =
                    BoundedRead.textWithTruncation(
                        response.body, 2_000_000
                    )
                if (!response.isSuccessful) {
                    // Server galti me key ghuma kar aa sakti
                    // hai — rahasya-saaf jaal (tasveer wala hi).
                    CallOutcome(
                        null,
                        "Server ne ${response.code} diya: " +
                            PromptFence.strip(
                                BoundedRead.takeSafe(
                                    CrashRecorder.cleanMessage(
                                        scrubKey(text, apiKey)
                                    ), 300
                                )
                            ),
                        keyRefused = isKeyQuotaRefusal(
                            response.code, text
                        ),
                        truncated = bodyTruncated
                    )
                } else {
                    try {
                        if (jsonTooDeep(text)) {
                            throw IllegalArgumentException()
                        }
                        CallOutcome(
                            JSONObject(text),
                            truncated = bodyTruncated
                        )
                    } catch (error: Throwable) {
                        // §466: kata jawab parse nahi
                        // hoga. Create par id aam
                        // taur par JSON ke shuru me
                        // hoti hai — anchored scan
                        // se sirf upar-wali "id"
                        // bacha lo (nested error.id/
                        // model.id galti se nahi
                        // uthegi); aage ka pending/
                        // poll/download rasta waisa
                        // hi chalega. Na mile toh
                        // kata-note imaandar wajah —
                        // keyRefused jhooth hi
                        // rahega, agli key par dohra
                        // create nahi jayega.
                        val salvaged = if (
                            bodyTruncated &&
                            salvageIdOnTruncation
                        ) {
                            Regex(
                                "^\\s*\\{\\s*\"id\"" +
                                    "\\s*:\\s*\"" +
                                    "([A-Za-z0-9]" +
                                    "[A-Za-z0-9._-]" +
                                    "{0,127})\""
                            ).find(text)
                                ?.groupValues?.get(1)
                                ?.takeIf { ".." !in it }
                        } else {
                            null
                        }
                        if (salvaged != null) {
                            CallOutcome(
                                JSONObject().put(
                                    "id", salvaged
                                ),
                                truncated = true
                            )
                        } else {
                            CallOutcome(
                                null,
                                if (bodyTruncated) {
                                    "Server ka jawab " +
                                        "2MB par kata, " +
                                        "poora nahi " +
                                        "aaya — kaam " +
                                        "shuru ho chuka " +
                                        "ho sakta hai, " +
                                        "id nahi mili, " +
                                        "bina jaanche " +
                                        "dobara video " +
                                        "mat banao."
                                } else {
                                    PromptFence.strip(
                                        CrashRecorder
                                            .cleanMessage(
                                                scrubKey(
                                                    error
                                                        .message,
                                                    apiKey
                                                )
                                            )
                                    ).ifBlank {
                                        error.javaClass
                                            .simpleName
                                    }
                                },
                                truncated = bodyTruncated
                            )
                        }
                    }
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
                PromptFence.strip(
                    CrashRecorder.cleanMessage(
                        scrubKey(error.message, apiKey)
                    )
                ).ifBlank { error.javaClass.simpleName }
            )
        } finally {
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    /** Asal key mulya galti-text se mita do (aakar-scrub
     *  ajnabi-aakar key chhod deta tha). */
    private fun scrubKey(text: String?, key: String): String =
        if (key.isEmpty()) text ?: ""
        else (text ?: "").replace(key, "***")

    private fun scrubKeys(
        text: String?,
        keys: List<String>
    ): String {
        var out = text ?: ""
        for (key in keys) out = scrubKey(out, key)
        return out
    }

    /** Taiyaar video stream karke file me; seema-band, mp4 pehchan. */
    private suspend fun download(
        base: String,
        apiKey: String,
        id: String,
        deadlineMs: Long
    ): DownloadOutcome {
        // Raasta query se pehle judega
        // (providerEndpoint dekho).
        val builder = Request.Builder()
            .url(providerEndpoint(base, "/videos/$id/content"))
            .get()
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
        // Is koshish ki callTimeout bachi hui kul
        // deadline se zyada nahi hogi.
        val remainingMs = deadlineMs -
            android.os.SystemClock.elapsedRealtime()
        if (remainingMs <= 0L) {
            try { part.delete() } catch (ignored: Throwable) {}
            try { file.delete() } catch (ignored: Throwable) {}
            return DownloadOutcome(
                null, "Video laane ka samay khatam ho gaya."
            )
        }
        val client = http.newBuilder()
            .callTimeout(
                minOf(300_000L, remainingMs),
                TimeUnit.MILLISECONDS
            )
            .build()
        val httpCall = client.newCall(builder.build())
        // Turn ruke toh download bhi band: blocking read
        // sirf coroutine cancel se nahi rukta tha.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { httpCall.cancel() } catch (ignored: Throwable) {}
                }
            }
        var kept = false
        // Network phase: jawab aana/padhna. Uske baad
        // ki galti (rename/copy jaisi sthaniya) retry
        // se nahi sudhregi, isliye catch me yahi jhanda
        // retryable tay karega.
        var networkPhase = true
        return try {
            httpCall.execute().use { response ->
                if (!response.isSuccessful) {
                    return DownloadOutcome(
                        null, "Server ne ${response.code} diya.",
                        retryable = response.code in 500..599
                    )
                }
                val stream = response.body?.byteStream()
                    ?: return DownloadOutcome(
                        null, "Server ne khaali jawab diya.",
                        retryable = true
                    )
                // Naam pakka karne ke baad part link se
                // badal gaya ho toh likhai link ke paar
                // nahi jayegi.
                if (StoreGuard.isSymlink(part)) {
                    return DownloadOutcome(
                        null, "Video rakhne ki jagah badal gayi."
                    )
                }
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
                networkPhase = false
                // Ruka turn aadha/taiyaar file nahi chhodega.
                currentCoroutineContext().ensureActive()
                if (!part.renameTo(file)) {
                    // Copy wala raasta link ke paar ja sakta
                    // hai — dono asal khaali file hon tabhi.
                    if (StoreGuard.isSymlink(part) ||
                        StoreGuard.isSymlink(file) ||
                        file.length() != 0L
                    ) {
                        return DownloadOutcome(
                            null,
                            "Video rakhne ki jagah badal gayi."
                        )
                    }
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
                    .ifBlank { error.javaClass.simpleName },
                retryable = networkPhase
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

    // Pending job record — private folder me, workspace
    // ke bahar (backup zip me nahi jayega). Id + provider
    // pata + key ka hash; key khud kabhi nahi.
    private fun pendingFile(): File =
        File(context.filesDir, "pending-video.json")

    private fun keyHash(key: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // Har pending kaam apni id ke khane me: pehle ek
    // hi khana tha, dusra video bante hi pehle paid
    // kaam ka record kuchal jata tha aur uska
    // provider/key-hash kho jata tha. Purani ek-khana
    // file ({"id":...}) bhi padhi jati hai aur agle
    // save par naye roop me ghul jati hai.
    private fun readPendingJobsLocked(): JSONObject {
        val jobs = JSONObject()
        try {
            val file = pendingFile()
            if (!file.isFile ||
                file.length() !in 1..MAX_PENDING_BYTES
            ) {
                return jobs
            }
            val pendingText = file.readText()
            if (jsonTooDeep(pendingText)) return jobs
            val root = JSONObject(pendingText)
            val stored = root.optJSONObject("jobs")
            if (stored != null) {
                val names = stored.names()
                if (names != null) {
                    for (i in 0 until names.length()) {
                        val jobId = names.optString(i)
                        val record =
                            stored.optJSONObject(jobId)
                        if (jobId.isNotEmpty() &&
                            record != null
                        ) {
                            // Khane ki chaabi hi asal id.
                            record.put("id", jobId)
                            jobs.put(jobId, record)
                        }
                    }
                }
            } else {
                // Purana ek-khana roop.
                val jobId = root.optString("id")
                if (jobId.isNotEmpty()) {
                    jobs.put(jobId, root)
                }
            }
        } catch (ignored: Throwable) {
        }
        return jobs
    }

    /** Save hua ya nahi — bulane wala nakami batayega. */
    private fun savePending(
        id: String, base: String, key: String
    ): Boolean = try {
        synchronized(PENDING_LOCK) {
            val jobs = readPendingJobsLocked()
            jobs.put(
                id,
                JSONObject()
                    .put("id", id)
                    .put("base", base)
                    .put("keyHash", keyHash(key))
                    .put("at", System.currentTimeMillis())
            )
            // Seema: sabse purane khane chhodo, taaki
            // file bina ruke na badhe. Abhi wala kaam
            // kabhi nahi chhutega.
            while (jobs.length() > MAX_PENDING_JOBS) {
                var oldestId: String? = null
                var oldestAt = Long.MAX_VALUE
                val names = jobs.names()
                if (names != null) {
                    for (i in 0 until names.length()) {
                        val jobId = names.optString(i)
                        if (jobId == id) continue
                        val at = jobs.optJSONObject(jobId)
                            ?.optLong("at", 0L) ?: 0L
                        if (at < oldestAt) {
                            oldestAt = at
                            oldestId = jobId
                        }
                    }
                }
                val drop = oldestId ?: break
                jobs.remove(drop)
            }
            AtomicWrite.text(
                pendingFile(),
                JSONObject().put("jobs", jobs).toString()
            )
        }
    } catch (ignored: Throwable) {
        false
    }

    private fun readPending(id: String): JSONObject? = try {
        synchronized(PENDING_LOCK) {
            readPendingJobsLocked().optJSONObject(id)
        }
    } catch (ignored: Throwable) {
        null
    }

    private fun clearPending(id: String) {
        try {
            synchronized(PENDING_LOCK) {
                val jobs = readPendingJobsLocked()
                // Sirf apna khana mitao — dusre pending
                // kaam bache rahenge.
                if (jobs.remove(id) != null) {
                    if (jobs.length() == 0) {
                        pendingFile().delete()
                    } else {
                        AtomicWrite.text(
                            pendingFile(),
                            JSONObject()
                                .put("jobs", jobs)
                                .toString()
                        )
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    companion object {
        private val PENDING_LOCK = Any()
        private const val MAX_PENDING_JOBS = 20
        private const val MAX_PENDING_BYTES = 256 * 1024L
        private const val MAX_POLL_FAILURES = 3
        private val SIZES = setOf("720x1280", "1280x720")
        private const val MAX_PROMPT_CHARS = 4_000
        private const val MAX_MODEL_CHARS = 200
        private const val MAX_VIDEO_BYTES = 100L * 1024 * 1024
        private const val POLL_MS = 10_000L
        private const val MAX_WAIT_MS = 5 * 60_000L
        // Download phase ki kul seema (dono koshish
        // milakar) — ek koshish ki 300s callTimeout se
        // thoda zyada, taaki tez fail par retry bache
        // par dheemi do koshish turn na phansayein.
        private const val DOWNLOAD_DEADLINE_MS = 6 * 60_000L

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

    /**
     * Dabbe me wahi naam jo asal chalega: pehle poora
     * raasta 300 akshar tak dikhta tha aur run aakhiri
     * hissa chalata tha — lamba aage wala hissa asal
     * file ka naam chhupa deta tha. Link ghum kar asal
     * file alag ho toh woh bhi dikhegi.
     */
    override fun approvalSummary(argsJson: String): String {
        val raw = baseNameOf(argsJson)
        return summaryOf(raw, resolveVideo(raw)?.name)
    }

    private fun summaryOf(raw: String, actual: String?): String {
        return "Video chalana hai: " +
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

    private fun resolveVideo(raw: String): File? {
        if (raw.isEmpty() || raw.length > 300) return null
        val dir = checkedWorkspaceSubdir(
            File(context.filesDir, "workspace"), "videos"
        ) ?: return null
        val file = try {
            File(dir, raw).canonicalFile
        } catch (ignored: Throwable) {
            return null
        }
        // Sirf seedhi baccha file (show_image wala hi
        // jaal): VideoActivity sirf naam lekar
        // videos/<naam> kholta hai — link sub-folder ki
        // file par ghume toh activity usi naam ki dusri
        // (upar wali) file chala deta tha, aur tool
        // "chala diya" bolta tha.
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
        // dusri ka ban sakta tha (show_image wala hi jaal).
        val raw = baseNameOf(argsJson)
        val file = resolveVideo(raw)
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
        val now = resolveVideo(baseNameOf(argsJson))?.path
        if (pinned.isNullOrEmpty() || pinned != now) {
            return "Anumati ke beech video badal gaya, " +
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
                return@withContext "Video nahi mila."
            }
            // Wahi ek khoj jo dabbe/pin me lagi thi —
            // folder link, bahar ka raasta aur sub-folder
            // wali dusri file, teeno yahi rukte hain.
            val file = resolveVideo(raw)
                ?: return@withContext "Video nahi mila: " +
                    PromptFence.strip(raw)
            if (pinnedPath != null && file.path != pinnedPath) {
                return@withContext "Anumati ke beech video " +
                    "badal gaya, isliye purani haan yahan " +
                    "nahi chalegi."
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
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
    // §382: cron me read-only chalega (natija sirf
    // apni chat/notification me); gateway/MCP nahi.
    override val cronReadAllowed = true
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
