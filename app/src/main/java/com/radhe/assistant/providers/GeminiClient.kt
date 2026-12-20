// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.UsageLedger
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google Gemini native client — streamGenerateContent (SSE).
 *
 * OpenAI se farak: role user/model, system alag instruction me,
 * tool maang `functionCall` part me, tool natija `functionResponse`
 * part me (naam lazmi). Key `x-goog-api-key` header me —
 * URL me kabhi nahi (Google ka purana ?key= tareeka mana hai).
 * Kata stream = jo text aaya wohi natija.
 */
class GeminiClient(
    /**
     * true = Google login wala raasta: apiKey khane me
     * refresh token aata hai, call Code Assist backend
     * (daily-cloudcode-pa) par lapete hue body se jati
     * hai. Request banana aur jawab padhna wahi jaal
     * hai jo key wale raaste ka hai — sirf darwaza
     * alag hai. GoogleLogin.kt dekho.
     */
    private val loginMode: Boolean = false
) : ModelClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Connection fail par OkHttp khud dobara POST
            // nahi karega — generation/token ghumav dohra
            // kharcha/login-nuksan ban sakta tha.
            .retryOnConnectionFailure(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // Redirect band: x-goog-api-key custom header
            // hai, dusre host par khud nahi hatta — key
            // ghuma kar kahin aur nahi jayegi.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        signal: GenerationSignal?,
        storedLoginHash: (() -> String)?,
        maxOutputTokens: Int?,
        onDelta: (String) -> Unit
    ): ChatResult = withContext(Dispatchers.IO) {
        // Poora endpoint chipkaya ho toh dohra raasta
        // 404 deta tha: ".../models" ya
        // "...:streamGenerateContent?alt=sse" peeche se
        // kaat kar asal base rakho.
        var base = baseUrl.trim().trimEnd('/')
        // Chipki query/fragment pata ka hissa nahi hai:
        // fragment reh jaye toh uske baad ka poora
        // raasta OkHttp fragment maan leta hai aur
        // call galat pate par jati hai.
        base = base.substringBefore('?')
            .substringBefore('#').trimEnd('/')
        if (base.contains(":streamGenerateContent")) {
            base = base.substringBeforeLast("/models/")
                .trimEnd('/')
        } else if (base.endsWith("/models")) {
            base = base.removeSuffix("/models").trimEnd('/')
        }
        // Dusre provider se aaya naam ("google/gemini-…",
        // "gemini-…:free", beech me space) Google par 404
        // deta tha — asal Gemini model naam me '/', ':'
        // ya space kabhi nahi hota. Chipka "?alt=..."/
        // "#..." ya aakhir ka "/" bhi naam ka hissa
        // nahi hai: "?" reh jaye toh uske baad ka
        // ":streamGenerateContent" query ban jata tha
        // aur call galat raaste par 404 deti thi.
        val cleanModel = cleanModelName(model)
            .trimEnd('/')
            .substringBefore('?')
            .substringBefore('#')
            .removePrefix("models/")
            .substringAfterLast('/')
            .substringBefore(':')
            .filterNot { it.isWhitespace() }
        if (loginMode) {
            // Stored pata jo bhi ho, login token sirf
            // Google ke Code Assist pate par jayega.
            loginStream(
                cleanModel, apiKey, messages, tools,
                signal, storedLoginHash, maxOutputTokens,
                onDelta
            )
        } else {
        val url = "$base/models/$cleanModel:streamGenerateContent?alt=sse"
        val body = buildRequestBody(
            messages, tools, maxOutputTokens
        )
        // §477: OpenAI/Anthropic wala hi niyam —
        // key trim, khaali ho toh header hi nahi
        // (aage-peeche jagah wali stored key main
        // call par 401 deti thi, aux par chalti thi).
        val cleanKey = apiKey.trim()
        val request = try {
            Request.Builder()
            .url(url)
            .apply {
                if (cleanKey.isNotEmpty()) {
                    header("x-goog-api-key", cleanKey)
                }
            }
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        } catch (error: IllegalArgumentException) {
            throw ModelCallException(
                "invalid-url: server ka pata ya model " +
                    "sahi nahi lag raha"
            )
        }

        executeStream(
            request, model,
            secrets = listOf(cleanKey),
            signal = signal,
            onDelta = onDelta
        )
        }
    }

    /**
     * Google login wali call: refresh token se access
     * token + account project, phir wahi request body
     * Code Assist ke lapete {model, project,
     * user_prompt_id, request} me. Jawab bhi lapeta
     * {response:{...}} aata hai — readStream use khol
     * deta hai, baaki jaal ek hi hai.
     */
    private suspend fun loginStream(
        cleanModel: String,
        refreshToken: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        signal: GenerationSignal?,
        storedLoginHash: (() -> String)?,
        maxOutputTokens: Int?,
        onDelta: (String) -> Unit
    ): ChatResult {
        // Stream par 401 aaye (access token beech me mar
        // gaya ho) toh cache saaf karke taaza token se
        // EK baar phir koshish — par sirf tab jab jawab
        // ka koi text abhi chat me gaya hi na ho, warna
        // dohra jawab banega. Dusri baar bhi 401 toh
        // google-login-expired nishan, taaki Jenna ki
        // boli me "phir login karo" wali line bane.
        // Sirf mood tag/soch aaya ho toh woh "jawab gaya"
        // nahi hai — gate use rokta hai, isliye 401 par
        // taaza token wali koshish chalegi aur adhura
        // <think> us koshish ka jawab nahi niglega.
        // 403 (quota wala nahi) par stale project ka
        // shak hai: sirf project cache saaf karke taaza
        // project se EK koshish; phir bhi 403 toh asal
        // galti waisi hi aage (login-purana nahi banti,
        // kataar dusra dimag aazmayegi). Dono ilaaj
        // alag-alag ginne hain: pehle ek hi gin-ti thi,
        // isliye 401 ke baad 403 (ya ulta) aaye toh
        // dusri galti ko ilaaj milta hi nahi tha. Har
        // ilaaj ek baar, kul zyada se zyada 2 dobara
        // koshish. Cache saaf
        // hamesha isi refresh token ke hash se bandha
        // hai — purane account ki der se aayi galti
        // naye login ka cache nahi udayegi.
        val gate = VisibleDeltaGate(onDelta)
        var tried401 = false
        var tried403 = false
        // Pichli nakam koshish ki pehchan: taaza token/
        // project bhi bilkul wahi nikle toh dusri call
        // wahi galti dohrayegi — kharcha/der bekaar.
        var failedAccessToken = ""
        var failedProject = ""
        var failedError: ModelCallException? = null
        while (true) {
            try {
                val accessToken = GoogleLogin.accessToken(
                    refreshToken, storedLoginHash
                )
                val project = GoogleLogin.projectId(
                    accessToken, refreshToken,
                    storedLoginHash
                )
                if ((tried401 || tried403) &&
                    accessToken == failedAccessToken &&
                    project == failedProject
                ) {
                    throw failedError ?: ModelCallException(
                        "google-login-expired: login purana pad gaya"
                    )
                }
                failedAccessToken = accessToken
                failedProject = project
                val innerBody = try {
                    json.parseToJsonElement(
                        buildRequestBody(
                            messages, tools,
                            maxOutputTokens
                        )
                    )
                } catch (ignored: Throwable) {
                    throw ModelCallException(
                        "invalid-request: request nahi ban payi"
                    )
                }
                val wrapped = buildJsonObject {
                    put("model", cleanModel)
                    put("project", project)
                    put(
                        "user_prompt_id",
                        java.util.UUID.randomUUID().toString()
                    )
                    put("request", innerBody)
                }.toString()
                val request = Request.Builder()
                    .url(
                        GoogleLogin.BASE_URL +
                            "/v1internal:streamGenerateContent?alt=sse"
                    )
                    .header(
                        "Authorization", "Bearer $accessToken"
                    )
                    .header(
                        "User-Agent", GoogleLogin.USER_AGENT
                    )
                    .header(
                        "X-Goog-Api-Client",
                        GoogleLogin.API_CLIENT
                    )
                    .header(
                        "Client-Metadata",
                        GoogleLogin.CLIENT_METADATA
                    )
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .post(
                        wrapped.toRequestBody(JSON_MEDIA_TYPE)
                    )
                    .build()
                // Har koshish taaza: pichli ka roka
                // adrishya hissa saaf.
                gate.resetHeld()
                val result = executeStream(
                    request, cleanModel, refreshToken,
                    secrets = listOf(
                        accessToken, refreshToken
                    ),
                    signal = signal
                ) { piece -> gate.accept(piece) }
                gate.finish()
                return result
            } catch (error: ModelCallException) {
                // Sirf asal HTTP code, sandesh ke shuru
                // se bandha: pehle poore sandesh me
                // "HTTP 401" khoja jata tha, isliye quota
                // (429) ya server (5xx) galti ke shabdon
                // me woh akshar aa jaye toh woh bhi
                // login-purana bankar cache uda deti thi
                // aur quota pehchan/kataar-switch ruk
                // jata tha (ChatGPT/GoogleLogin wala hi
                // jaal).
                val message = error.message ?: ""
                val is401 = message.startsWith(
                    "Server galti HTTP 401:"
                )
                // Quota wala 403 project ki galti nahi
                // hai — use saaf karke dobara call quota
                // hi jalayegi, kataar-switch der se hoga.
                val is403 = message.startsWith(
                    "Server galti HTTP 403:"
                ) && !isQuotaText(message.lowercase())
                if (!is401 && !is403) throw error
                // Har ilaaj sirf ek baar: 401 wala
                // ho chuka ho toh 403 wala phir bhi
                // chalega (aur ulta bhi), par wahi
                // galti dobara aaye toh dusri koshish
                // nahi — kul 2 dobara koshish se zyada
                // kabhi nahi.
                val canRetry = (is401 && !tried401) ||
                    (is403 && !tried403)
                if (canRetry && !gate.forwarded) {
                    if (is401) {
                        tried401 = true
                    } else {
                        tried403 = true
                    }
                    failedError = error
                    if (is401) {
                        GoogleLogin.clearCachesForRefresh(
                            refreshToken
                        )
                    } else {
                        GoogleLogin
                            .clearProjectCacheForRefresh(
                                refreshToken
                            )
                    }
                    continue
                }
                if (is401) {
                    throw ModelCallException(
                        "google-login-expired: login purana pad gaya"
                    )
                }
                throw error
            }
        }
    }

    /** Quota wale shabd: aisi galti par project/token
     *  cache saaf karna ilaaj nahi hai. */
    private fun isQuotaText(lowerMessage: String): Boolean =
        listOf(
            "resource_exhausted", "quota", "rate_limit",
            "rate limit", "too many requests"
        ).any { it in lowerMessage }

    /** Taiyaar request chalao, jawab stream padho.
     *  [refreshToken] sirf login raaste par aata hai —
     *  401/403 par cache saaf usi ke hash se bandha
     *  rahega, purani call naye login ka cache nahi
     *  udayegi. */
    private suspend fun executeStream(
        request: Request,
        model: String,
        refreshToken: String? = null,
        secrets: List<String> = emptyList(),
        signal: GenerationSignal? = null,
        onDelta: (String) -> Unit
    ): ChatResult {
        val call = http.newCall(request)
        // Rukna asal me network bhi band kare: blocking read
        // sirf coroutine cancel se nahi rukta, warna naya
        // message purane atke turn ke peeche phas jata hai
        // aur timeout (aux saar) bhi kaam nahi karta.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) try { call.cancel() } catch (ignored: Throwable) {}
            }
        // Khata HTTP call se pehle banta hai aur har
        // ant par band hoga — safal, fail, cancel.
        // Non-2xx error body me usageMetadata aaya ho
        // toh woh kharcha bhi hisaab me rahega; record
        // ek hi baar (UsageLedger dekho). Login-retry
        // ki har koshish ka apna khata hai
        // (executeStream har baar naya).
        val usage = UsageLedger(model)
        val stallGuard = StreamStallGuard(signal = signal)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    // Body khaali ho tab bhi asal HTTP
                    // wajah (429/quota, Retry-After) aur
                    // login-401 ki taaza-token koshish
                    // bachi rahe — pehle khaali body par
                    // "khaali jawab" bankar quota pehchan
                    // aur kataar-switch dono ruk jate the.
                    // 3xx par preview nahi, baaki
                    // samay-band (OpenAiClient wala jaal).
                    val rawPreview = try {
                        if (response.code in 300..399) {
                            ""
                        } else {
                            boundedErrorPreview(
                                response.body, 8_192,
                                call = call
                            )
                        }
                    } catch (error: CancellationException) {
                        // §408: rukna galti-preview me
                        // ghul kar HTTP galti nahi
                        // banega (ChatGptClient wala
                        // jaal) — ruka turn fallback/
                        // pause-continuation me safal
                        // bankar tool nahi chalayega.
                        throw error
                    } catch (ignored: Throwable) {
                        ""
                    }
                    // Asal key/token galti ke shabdon me
                    // ghum kar aaye toh kataav se PEHLE
                    // mitao (§346) — kataav ke baad
                    // aadha rahasya aakar-jaal se bach
                    // sakta tha.
                    // §439: kata preview extract ko jata
                    // tha — 4000 paar JSON parse fail,
                    // retryDelay/quota tag kho jata tha.
                    // Pura scrubbed preview (8192 bandha
                    // hai), extract apna output bandhta hai.
                    val preview = scrubExactSecrets(
                        rawPreview, secrets
                    )
                    // Error body me usageMetadata ho toh
                    // khate me rakho — sirf ank niklte
                    // hain, galti ka sandesh waisa hi.
                    try {
                        for (usageObject in
                            errorBodyUsageObjects(rawPreview)
                        ) {
                            readUsage(usageObject, usage)
                        }
                    } catch (ignored: Throwable) {
                        // Usage padhai fail ho toh bhi
                        // asal HTTP galti hi aage jayegi.
                    }
                    // Login token purana pad gaya ho toh
                    // cache saaf — agli koshish taaza token
                    // layegi, wahi mara token nahi ghumega.
                    // Saaf sirf isi call ke refresh token
                    // ke hash se bandha hai: purane account
                    // ki der se aayi 401 beech me lage naye
                    // login ka cache nahi udayegi. 403
                    // (quota wala nahi) par stale project
                    // ka shak hai — sirf project cache
                    // saaf, token achhuta. Jawab ka text
                    // ja chuka ho tab bhi yeh saaf lazmi
                    // hai, warna agli call wahi mara
                    // token/stale project phir ghumayegi.
                    // §408: ruka turn cache saaf karke
                    // taaza-token kataar me nahi ghusega.
                    currentCoroutineContext().ensureActive()
                    if (loginMode && refreshToken != null) {
                        if (response.code == 401) {
                            GoogleLogin.clearCachesForRefresh(
                                refreshToken
                            )
                        } else if (response.code == 403 &&
                            !isQuotaText(preview.lowercase())
                        ) {
                            GoogleLogin
                                .clearProjectCacheForRefresh(
                                    refreshToken
                                )
                        }
                    }
                    throw ModelCallException(
                        httpErrorMessage(
                            response.code, preview,
                            response.header("Retry-After")
                        )
                    )
                }
                val responseBody = response.body
                    ?: throw ModelCallException("Server ne khaali jawab diya (HTTP ${response.code})")
                // 2xx = kaam shuru (OpenAiClient
                // wala hi jaal).
                stallGuard.markStarted()
                readStream(
                    responseBody, usage, stallGuard, onDelta
                )
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            // Beech-stream galti bhi wahi jaal:
            // sandesh me asal rahasya ho toh mita
            // kar naya sandesh, warna waisa hi.
            val message = error.message ?: ""
            val clean = scrubExactSecrets(message, secrets)
            val started = error.generationStarted ||
                stallGuard.generationStarted
            val deadline = error.streamDeadlineExceeded ||
                (stallGuard.overallExceeded() &&
                    "jawab nahi de raha" in message)
            if (clean != message ||
                started != error.generationStarted ||
                deadline != error.streamDeadlineExceeded
            ) {
                throw ModelCallException(
                    clean, started, deadline
                )
            }
            throw error
        } catch (error: IOException) {
            // Cancel par call band hoti hai aur IOException aata
            // hai — woh network galti nahi, rukna hai.
            currentCoroutineContext().ensureActive()
            throw ModelCallException(
                "Network galti: " + scrubExactSecrets(
                    cleanNetworkError(error), secrets
                ),
                generationStarted =
                    stallGuard.generationStarted
            )
        } finally {
            usage.recordOnce()
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    private suspend fun readStream(
        body: okhttp3.ResponseBody,
        usage: UsageLedger,
        stallGuard: StreamStallGuard,
        onDelta: (String) -> Unit
    ): ChatResult {
        // Khata bulane wale ka hai — wahi har ant par
        // recordOnce se band karta hai.
        return readStreamInner(
            body, usage, stallGuard, onDelta
        )
    }

    private suspend fun readStreamInner(
        body: okhttp3.ResponseBody,
        usage: UsageLedger,
        stallGuard: StreamStallGuard,
        onDelta: (String) -> Unit
    ): ChatResult {
        val text = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        // MAX_TOOL_CALLS seema se bahar giri maangein
        // chup-chaap nahi girengi — alag pehchan se
        // ginati, ant me imaandar note.
        val droppedToolKeys = mutableSetOf<String>()
        var finishReason: String? = null
        var blockReason: String? = null
        var sawAnyData = false
        // Kuch server/proxy stream maangne par bhi saada
        // JSON bhej dete hain — woh linein yaha jama hoti
        // hain, warna asal jawab "koi jawab nahi" banta tha.
        val plainJson = StringBuilder()

        val source = SseReassemblingInputStream(
            body.byteStream().buffered()
        )
        var streamChars = 0L
        var streamTruncated = false
        // Kata-note ek hi baar: seema par ruka jawab
        // kata stream bhi ginna jata hai, aur safety/
        // ajeeb-wajah wala note bhi usi par lag sakta
        // tha — pehle do note ek ke baad ek chat/
        // history me jate the.
        var cutNoteAdded = false
        // Stream kata / error aaya toh aage ke tool call
        // chhoote ho sakte hain — aadhi yojana nahi chalegi.
        var streamCut = false
        var serverError: String? = null
        // Antim nishan: finishReason (ya [DONE]). Dono ke
        // bina EOF ho toh jawab aadha hai, pura nahi.
        var sawDone = false
        // Slow-drip jaal bulane wale ka hai.
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                BoundedRead.line(source, BoundedRead.MAX_STREAM_LINE_BYTES)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (hasVisibleText(text) || toolCalls.isNotEmpty()) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Stream beech me kat gaya: " +
                        cleanNetworkError(error)
                )
            } ?: break

            if (stallGuard.stalled()) {
                if (hasVisibleText(text) || toolCalls.isNotEmpty()) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Server jawab nahi de raha — stream rok diya gaya"
                )
            }
            // +1 newline ka: khaali/CR line flood
            // kul seema se bach jata tha.
            streamChars += line.length + 1
            if (streamChars > BoundedRead.MAX_STREAM_TOTAL_CHARS) {
                streamTruncated = true
                break
            }
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) {
                if (trimmed.isNotEmpty()) stallGuard.alive()
                if (trimmed.startsWith("{") ||
                    plainJson.isNotEmpty()
                ) {
                    stallGuard.markStarted()
                    plainJson.append(line).append('\n')
                }
                continue
            }
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            if (data == "[DONE]") {
                stallGuard.alive()
                sawDone = true
                break
            }
            sawAnyData = true

            val parsedRoot = try {
                if (jsonTooDeep(data)) {
                    throw IllegalStateException("teh")
                }
                json.parseToJsonElement(data).jsonObject
            } catch (ignored: Throwable) {
                continue
            }
            // Login raaste ka jawab lapeta aata hai:
            // {response:{candidates...}, traceId} —
            // andar wala hi asal jawab hai.
            val root = (parsedRoot["response"] as? JsonObject)
                ?: parsedRoot

            stallGuard.markStarted()
            // Usage error se PEHLE padho: error wale
            // chunk me bhi usageMetadata ho sakta hai —
            // peeche rakha toh fail hui call ki ginati
            // gum ho jati thi.
            readUsage(
                root["usageMetadata"] as? JsonObject, usage
            )

            // "error":null asal galti nahi (proxy ka khaali khana).
            // Lapete jawab me galti andar bhi aa sakti hai
            // aur bahar bhi — bahar wali pehle chup-chaap
            // gir jati thi aur kata jawab pura lagta tha.
            (root["error"]?.takeUnless { it is JsonNull }
                ?: parsedRoot["error"]
                    ?.takeUnless { it is JsonNull })?.let {
                // Sirf message nahi, wajah ke code bhi
                // (status/details.reason) — warna beech-
                // stream ki galti par jaal andhe rehte the.
                val message = ProviderErrorText.extract(data)
                if (!hasVisibleText(text) && toolCalls.isEmpty()) {
                    throw ModelCallException("Server galti: $message")
                }
                // Asal wajah bacha rakho (sirf tool aaya
                // ho toh neeche yahi jayegi).
                serverError = message
                streamCut = true
            }
            if (streamCut) break

            // Prompt hi rok diya gaya ho toh candidates
            // aate hi nahi — wajah yaha pakdo, warna jawab
            // khaali bankar "phir bolo" wala jhooth banta tha.
            ((root["promptFeedback"] as? JsonObject)
                ?.get("blockReason").primitiveContent())?.let { blockReason = it }
            val candidate = (root["candidates"] as? JsonArray)
                ?.firstOrNull() as? JsonObject ?: continue
            candidate["finishReason"].primitiveContent()?.let {
                finishReason = it
            }
            // finishReason ke saath parts na bhi hon toh
            // yahi terminal hai — continue karne se
            // padhai EOF tak jaari rehti thi.
            val parts = ((candidate["content"] as? JsonObject)
                ?.get("parts") as? JsonArray)
                ?: JsonArray(emptyList())
            // Id-less functionCall replay jaal: kuch
            // proxy wahi call agle chunk me dohra dete
            // hain, id na ho toh har baar naya id ban
            // kar tool do baar chal jata tha. Is chunk
            // se pehle ke id-less (naam+args) yaad rakho;
            // alag chunk me bilkul wahi aaye toh replay
            // maan kar girao. Ek hi chunk ke andar ke
            // parallel ek-jaise call achhute rahenge —
            // pehchan chunk shuru ki hai, aur har giraya
            // replay ek pehchan khata hai.
            val priorIdlessCalls = toolCalls
                .filter { !it.idFromServer }
                .map { it.name to it.argumentsJson }
                .toMutableList()
            for (element in parts) {
                val part = element as? JsonObject ?: continue
                // Soch wala hissa chat me nahi dikhana, par
                // soch chal rahi hai — pragati maano.
                if (isThoughtPart(part)) {
                    val thought = part["text"]
                        .primitiveContent()
                    if (!thought.isNullOrEmpty()) {
                        stallGuard.progressed()
                    }
                    continue
                }
                part["text"].primitiveContent()?.let { piece ->
                    if (piece.isNotEmpty()) {
                        stallGuard.progressed()
                        text.append(piece)
                        onDelta(piece)
                    }
                }
                (part["functionCall"] as? JsonObject)?.let { callObject ->
                    val name = callObject["name"].primitiveContent()
                    if (!name.isNullOrBlank()) {
                        stallGuard.progressed()
                        // args object na ho (suchi/shabd) toh
                        // khaali args se tool chalana galat hai —
                        // maang invalid nishan ke saath rehti
                        // hai, model ko wajah milti hai.
                        val argsElement = callObject["args"]
                        val valid = argsElement == null ||
                            argsElement is JsonObject
                        val serverId = callObject["id"]
                            .primitiveContent()
                        val argsJson = if (valid) {
                            argsElement?.toString() ?: "{}"
                        } else {
                            "{}"
                        }
                        val replay = serverId.isNullOrBlank() &&
                            priorIdlessCalls.remove(
                                name to argsJson
                            )
                        if (!replay &&
                            toolCalls.size >=
                            BoundedRead.MAX_TOOL_CALLS
                        ) {
                            droppedToolKeys.add(
                                serverId?.takeIf {
                                    it.isNotBlank()
                                } ?: (name + "\u0001" + argsJson)
                            )
                        }
                        if (!replay &&
                            toolCalls.size < BoundedRead.MAX_TOOL_CALLS) toolCalls.add(
                            ToolCall(
                                id = serverId
                                    ?.takeIf { it.isNotBlank() }
                                    ?: "gemini_${toolCalls.size}_" +
                                        System.nanoTime().toString(36),
                                idFromServer =
                                    !serverId.isNullOrBlank(),
                                name = name,
                                argumentsJson = argsJson,
                                argumentsValid = valid,
                                // Gemini 3: signature agle round
                                // me echo lazmi, warna 400.
                                thoughtSignature = part["thoughtSignature"]
                                    .primitiveContent()
                                    ?.takeIf { it.length <= 2_000_000 }
                            )
                        )
                    }
                }
            }
            // Terminal chunk ke parts ho gaye — ab rukho.
            // Aage padhne se dohra chunk/text judta tha,
            // finishReason badal sakta tha, error chunk
            // poore jawab ko kata bana deta tha, aur
            // connection khula rahe toh turn 300s
            // phansa rehta tha.
            if (finishReason != null) break
        }

        if (!sawAnyData && plainJson.isNotBlank()) {
            // Saada (bina-stream) JSON jawab.
            // Teh seema paar = parse fail (null),
            // gehra JSON stack nahi girayega.
            val parsedPlain = try {
                if (jsonNestingDepth(
                        plainJson.toString(),
                        MAX_JSON_DEPTH
                    ) > MAX_JSON_DEPTH
                ) {
                    null
                } else {
                    json.parseToJsonElement(
                        plainJson.toString()
                    ).jsonObject
                }
            } catch (ignored: Throwable) {
                null
            }
            val root = (parsedPlain?.get("response")
                as? JsonObject) ?: parsedPlain
            if (root != null) {
                sawAnyData = true
                sawDone = true
                // Usage galti se PEHLE: galti wale
                // jawab me bhi usageMetadata ho toh
                // kharcha hisaab me rahe.
                readUsage(
                    root["usageMetadata"] as? JsonObject,
                    usage
                )
                // Galti lapete ke andar bhi, bahar bhi —
                // dono dekho (stream wala hi jaal).
                if ((root["error"] != null &&
                        root["error"] !is JsonNull) ||
                    (parsedPlain?.get("error") != null &&
                        parsedPlain?.get("error") !is JsonNull)
                ) {
                    throw ModelCallException(
                        "Server galti: " +
                            ProviderErrorText.extract(
                                plainJson.toString()
                            )
                    )
                }
                ((root["promptFeedback"] as? JsonObject)
                    ?.get("blockReason").primitiveContent())?.let { blockReason = it }
                val candidate = (root["candidates"]
                    as? JsonArray)?.firstOrNull()
                    as? JsonObject
                candidate?.get("finishReason")
                    .primitiveContent()?.let {
                        finishReason = it
                    }
                val parts = ((candidate?.get("content")
                    as? JsonObject)?.get("parts")
                    as? JsonArray) ?: JsonArray(emptyList())
                for (element in parts) {
                    val part = element as? JsonObject
                        ?: continue
                    if (isThoughtPart(part)) continue
                    part["text"].primitiveContent()?.let { piece ->
                            if (piece.isNotEmpty()) {
                                text.append(piece)
                                onDelta(piece)
                            }
                        }
                    (part["functionCall"] as? JsonObject)
                        ?.let { callObject ->
                            val name = callObject["name"]
                                .primitiveContent()
                            if (!name.isNullOrBlank() &&
                                toolCalls.size >=
                                BoundedRead.MAX_TOOL_CALLS
                            ) {
                                droppedToolKeys.add(
                                    callObject["id"]
                                        .primitiveContent()
                                        ?.takeIf {
                                            it.isNotBlank()
                                        } ?: (name + "\u0001" +
                                            (callObject["args"]
                                                ?.toString()
                                                ?: "{}"))
                                )
                            }
                            if (!name.isNullOrBlank() &&
                                toolCalls.size <
                                BoundedRead.MAX_TOOL_CALLS
                            ) {
                                val argsElement =
                                    callObject["args"]
                                val valid =
                                    argsElement == null ||
                                        argsElement is JsonObject
                                toolCalls.add(
                                    ToolCall(
                                        id = callObject["id"]
                                            .primitiveContent()
                                            ?.takeIf {
                                                it.isNotBlank()
                                            } ?: "gemini_" +
                                            "${toolCalls.size}_" +
                                            System.nanoTime()
                                                .toString(36),
                                        idFromServer = !callObject["id"]
                                            .primitiveContent()
                                            .isNullOrBlank(),
                                        name = name,
                                        argumentsJson = if (valid) {
                                            argsElement?.toString()
                                                ?: "{}"
                                        } else {
                                            "{}"
                                        },
                                        argumentsValid = valid,
                                        thoughtSignature =
                                            part["thoughtSignature"]
                                                .primitiveContent()
                                                ?.takeIf {
                                                    it.length <=
                                                        2_000_000
                                                }
                                    )
                                )
                            }
                        }
                }
            }
        }

        if (sawAnyData && !sawDone && finishReason == null) {
            streamCut = true
        }

        if (streamTruncated) {
            toolCalls.clear()
            if (hasVisibleText(text)) {
                val note = "\n\n[Jawab bahut lamba ho gaya tha, isliye yahi rok diya gaya.]"
                text.append(note)
                onDelta(note)
                cutNoteAdded = true
            } else {
                throw ModelCallException(
                    "Server ka jawab seema se bada tha, rok diya gaya"
                )
            }
        }

        // Kata stream ya MAX_TOKENS par ruka jawab: tool
        // suchi aadhi ho sakti hai. Tool chhodo; sirf tool
        // hi aaya tha toh imaandar galti.
        if (streamCut || finishReason == "MAX_TOKENS") {
            val hadTools = toolCalls.isNotEmpty()
            toolCalls.clear()
            if (hadTools && !hasVisibleText(text)) {
                serverError?.let {
                    throw ModelCallException("Server galti: $it")
                }
                // MAX_TOKENS par ruka jawab net ki galti
                // nahi hai: wahi maang dobara bhejne par
                // wahi seema phir lagegi — pehle net-wale
                // shabdon par wahi call do baar aur
                // ghumti thi (kharcha bhi, der bhi) aur
                // boli bhi "net atak raha hai" wali galat
                // banti thi. Sirf-soch MAX_TOKENS wala
                // hi jaal hai.
                if (finishReason == "MAX_TOKENS" &&
                    !streamCut
                ) {
                    throw ModelCallException(
                        "abnormal-finish: jawab beech me " +
                            "ruk gaya"
                    )
                }
                throw ModelCallException(
                    "Network galti: stream beech me kat gaya, " +
                        "aadha tool kaam nahi chalaya gaya"
                )
            }
            if (!cutNoteAdded && hasVisibleText(text)) {
                // Sirf text wala jawab kata ho toh bhi note
                // lazmi hai — warna aadha jawab pura bankar
                // chat aur history dono me chala jata tha.
                val note = if (hadTools) {
                    "\n\n[Jawab beech me kat gaya tha, " +
                        "isliye aadha kaam nahi chalaya gaya.]"
                } else {
                    "\n\n[Jawab beech me kat gaya tha — " +
                        "yeh pura jawab nahi hai.]"
                }
                text.append(note)
                onDelta(note)
                cutNoteAdded = true
            }
        }

        // MAX_TOKENS par sirf soch aayi, asal jawab
        // bana hi nahi — khaali ChatResult lautane par
        // bina-tool dobara koshish bhi wahi soch-budget
        // kha kar wahi natija deti thi. Wajah saaf do.
        if (finishReason == "MAX_TOKENS" &&
            !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        // Safety par ruka jawab khaali nahi hai — wajah
        // alag hai, user ko dusre shabdon me bolna hai.
        // Aadha text aaya ho toh woh bacha rehta hai.
        val safetyStop = (blockReason != null &&
                blockReason != "BLOCK_REASON_UNSPECIFIED") ||
            finishReason in setOf(
                "SAFETY", "RECITATION", "BLOCKLIST",
                "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY",
                "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION"
            )
        if (safetyStop && !hasVisibleText(text) && toolCalls.isEmpty()) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        // promptFeedback blockReason safety ho aur
        // candidate ka finishReason aam (STOP aadi)
        // ho, saath me functionCall bhi aaya ho —
        // toh finish SAFETY hi rakho, warna
        // clearToolsOnSafetyStop use pehchan nahi
        // pata tha aur roke jawab ki tool maang
        // chal padti thi.
        if (safetyStop && toolCalls.isNotEmpty() &&
            finishReason !in setOf(
                "SAFETY", "RECITATION", "BLOCKLIST",
                "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY",
                "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION"
            )
        ) {
            finishReason = "SAFETY"
        }
        if (!cutNoteAdded && safetyStop && hasVisibleText(text)) {
            // Aadha text safety par ruka ho toh note lazmi —
            // warna aadha jawab pura bankar chat/history me
            // chala jata tha.
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // Bhasha samajh na aaye ya jawab ajeeb wajah se
        // ruke (OTHER/NO_IMAGE/IMAGE_OTHER) toh khaali
        // jawab nahi hai — wajah alag hai. Pehle yeh
        // khaali bankar bina-tool dobara koshish +
        // "jawab khaali aa gaya" dohrata tha.
        if (finishReason == "LANGUAGE" &&
            !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "unsupported-language: bhasha udhar " +
                    "samajh nahi aayi"
            )
        }
        if (finishReason in setOf(
                "OTHER", "NO_IMAGE", "IMAGE_OTHER"
            ) && !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        // Model ki tool maang hi kharab bani ho toh jawab
        // khaali nahi hai — wajah alag hai. Pehle yeh
        // khaali jawab bankar bina-tool dobara koshish aur
        // "jawab khaali aa gaya" dohrata tha, jabki asal
        // baat phir bolne se banti hai.
        if (finishReason in setOf(
                "MALFORMED_FUNCTION_CALL",
                "UNEXPECTED_TOOL_CALL",
                "TOO_MANY_TOOL_CALLS",
                "MISSING_THOUGHT_SIGNATURE"
            ) && !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "malformed-tool-call: model ki tool maang " +
                    "kharab bani"
            )
        }
        // Ajeeb wajah/kharab tool maang par ruka aadha
        // text pura jawab bankar chat/history me nahi
        // jayega (safety wala hi jaal; tool maang saath
        // ho toh agla round jawab pura karega, note
        // beech me nahi lagega).
        if (!cutNoteAdded && finishReason in setOf(
                "OTHER", "IMAGE_OTHER",
                "MALFORMED_FUNCTION_CALL",
                "UNEXPECTED_TOOL_CALL",
                "TOO_MANY_TOOL_CALLS",
                "MISSING_THOUGHT_SIGNATURE"
            ) && hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // Kata stream par kuch bhi na aaya ho toh khaali
        // "safal" jawab nahi: retry/backup-key wala jaal
        // chalega.
        if (streamCut && !hasVisibleText(text) &&
            toolCalls.isEmpty()
        ) {
            serverError?.let {
                throw ModelCallException("Server galti: $it")
            }
            throw ModelCallException(
                "Network galti: stream beech me kat gaya"
            )
        }
        if (!sawAnyData && text.isEmpty() && toolCalls.isEmpty()) {
            throw ModelCallException("Server se koi jawab nahi aaya — model ya URL jaancho")
        }

        // Seema se zyada tool maang giri ho aur bachi
        // maangein chalengi toh imaandar note; finish
        // aam hi rahega taaki bachi maang na ruke.
        if (droppedToolKeys.isNotEmpty() &&
            toolCalls.isNotEmpty()
        ) {
            val note = "\n\n[Tool maang seema (" +
                BoundedRead.MAX_TOOL_CALLS +
                ") se zyada aayi thi — " +
                droppedToolKeys.size +
                " maang chhod di gayi, baaki chalengi.]"
            text.append(note)
            onDelta(note)
        }
        // Kata stream/seema par finish khaali ho toh
        // pura jawab nahi mana jayega.
        if ((streamCut || streamTruncated) &&
            finishReason.isNullOrBlank() && !safetyStop
        ) {
            finishReason = "error"
        }

        return ChatResult(
            text.toString(), toolCalls.withUniqueIds(),
            finishReason,
            usage.promptTokens, usage.completionTokens
        )
    }

    /**
     * usageMetadata khate me rakho. Ginati assignment
     * hai, jod nahi — har chunk me badhti kul ginati
     * aati hai, dohri ginati nahi hoti. Soch ke token
     * bhi kharcha hain — hisaab me woh chhut jate the.
     * Sirf totalTokenCount aaye (bantwara na aaye) toh
     * kul alag khane me judta hai, bantwara andaaz se
     * nahi banta (UsageLedger dekho). Ulti ginati
     * kachra hai, khaali maano.
     */
    private fun readUsage(
        usage: JsonObject?,
        ledger: UsageLedger
    ) {
        if (usage == null) return
        usageInt(usage["promptTokenCount"])
            ?.takeIf { it >= 0 }
            ?.let { ledger.promptTokens = it }
        val candidates = usageInt(
            usage["candidatesTokenCount"]
        )?.takeIf { it >= 0 }
        val thoughts = usageInt(
            usage["thoughtsTokenCount"]
        )?.takeIf { it >= 0 } ?: 0
        if (candidates != null || thoughts > 0) {
            // §447: jod hadd par atke, lapte nahi —
            // banayi/proxy ginati Int.MAX ke paas ho
            // toh jod negative hokar hisaab se gir
            // jata tha (UsageLedger wala hi niyam).
            ledger.completionTokens =
                ((candidates ?: 0).toLong() +
                    thoughts.toLong())
                    .coerceIn(0L, Int.MAX_VALUE.toLong())
                    .toInt()
        }
        usageInt(usage["totalTokenCount"])
            ?.takeIf { it >= 0 }
            ?.let { ledger.totalTokens = it }
    }

    /** Soch wala hissa: thought kabhi boolean, kabhi
     *  proxy ke haath shabd ("true") bankar aata hai —
     *  shabd roop me soch chat me leak ho jati thi. */
    private fun isThoughtPart(part: JsonObject): Boolean {
        val flag = part["thought"] as? JsonPrimitive ?: return false
        return flag.booleanOrNull == true ||
            flag.contentOrNull?.trim()?.lowercase() == "true"
    }

    private fun buildRequestBody(
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        maxOutputTokens: Int?
    ): String {
        val systemText = messages
            .filter { it.role == "system" }
            .joinToString("\n\n") { it.content }
        // Tool natije ke liye naam chahiye — pichli
        // maangon se. Ek hi id alag round me dobara
        // aaye toh saada id->naam naksha pehle natije
        // ko bhi aakhri naam de deta tha; isliye har
        // id ki kataar (queue) message kram me rakho,
        // har natija ek occurrence kharch karega.
        // Gemini 3: server ka diya functionCall id
        // jawab (functionResponse) me waisa hi wapas
        // lazmi hai — woh bhi usi occurrence se aayega.
        val toolCallsById =
            mutableMapOf<String, ArrayDeque<ToolCall>>()
        for (message in messages) {
            for (toolCall in message.toolCalls) {
                toolCallsById.getOrPut(toolCall.id) {
                    ArrayDeque()
                }.addLast(toolCall)
            }
        }
        val root = buildJsonObject {
            if (systemText.isNotBlank()) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        addJsonObject { put("text", systemText) }
                    }
                }
            }
            putJsonArray("contents") {
                var index = 0
                while (index < messages.size) {
                    val message = messages[index]
                    index++
                    when (message.role) {
                        "system" -> Unit
                        "tool" -> {
                            // Ek turn ke saare functionResponse ek
                            // hi user content me (Anthropic wala
                            // hi niyam; parallel call surakshit).
                            val results = mutableListOf(message)
                            while (index < messages.size &&
                                messages[index].role == "tool"
                            ) {
                                results.add(messages[index])
                                index++
                            }
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("parts") {
                                    for (result in results) {
                                        // Kataar se is natije ki
                                        // apni occurrence nikalo;
                                        // na mile toh purana
                                        // fallback ("tool" naam,
                                        // id nahi jayega).
                                        val occurrence =
                                            result.toolCallId?.let {
                                                toolCallsById[it]
                                                    ?.removeFirstOrNull()
                                            }
                                        addJsonObject {
                                            putJsonObject("functionResponse") {
                                                if (occurrence
                                                        ?.idFromServer ==
                                                    true
                                                ) {
                                                    put(
                                                        "id",
                                                        result.toolCallId
                                                    )
                                                }
                                                put(
                                                    "name",
                                                    occurrence?.name
                                                        ?: "tool"
                                                )
                                                putJsonObject("response") {
                                                    put("result", result.content)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        "assistant" -> addJsonObject {
                            put("role", "model")
                            putJsonArray("parts") {
                                if (message.content.isNotBlank()) {
                                    addJsonObject {
                                    put(
                                        "text",
                                        message.content.ifBlank { "…" }
                                    )
                                }
                                }
                                for (toolCall in message.toolCalls) {
                                    addJsonObject {
                                        toolCall.thoughtSignature?.let {
                                            put("thoughtSignature", it)
                                        }
                                        putJsonObject("functionCall") {
                                            if (toolCall.idFromServer) {
                                                put("id", toolCall.id)
                                            }
                                            put("name", toolCall.name)
                                            put(
                                                "args",
                                                try {
                                                    json.parseToJsonElement(toolCall.argumentsJson)
                                                } catch (ignored: Throwable) {
                                                    buildJsonObject { }
                                                }
                                            )
                                        }
                                    }
                                }
                                if (message.content.isBlank() && message.toolCalls.isEmpty()) {
                                    addJsonObject { put("text", "…") }
                                }
                            }
                        }
                        else -> addJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                if (message.imageBase64 != null) {
                                    addJsonObject {
                                        putJsonObject("inlineData") {
                                            put("mimeType", message.imageMime)
                                            put("data", message.imageBase64)
                                        }
                                    }
                                }
                                // Khaali text part par Gemini
                                // 400 deta hai (assistant wale
                                // hisse me jaal tha, user me nahi).
                                addJsonObject {
                                    put(
                                        "text",
                                        message.content.ifBlank { "…" }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (maxOutputTokens != null) {
                // Seema sirf aux call deti hai (§413a);
                // key/login dono raaste yahi body
                // banate hain, dono par lagti hai.
                putJsonObject("generationConfig") {
                    put(
                        "maxOutputTokens",
                        maxOutputTokens
                    )
                }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    addJsonObject {
                        putJsonArray("functionDeclarations") {
                            for (tool in tools) {
                                addJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put(
                                        "parameters",
                                        sanitizeSchema(
                                            objectToolSchema(
                                                json,
                                                tool.parametersJson
                                            )
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return root.toString()
    }

    /**
     * Gemini ka schema hissa chhota hai — additionalProperties aur
     * $schema jaise ajnabi field poori maang gira dete hain.
     * Bahari (MCP/plugin) tool ke schema me yeh aam hain:
     * $ref/$defs, oneOf/anyOf/allOf/not, const, type ki
     * suchi (["string","null"]), ank wala enum, aur
     * required me woh naam jo properties me hai hi nahi.
     * Ek ajnabi field = poori chat 400, isliye sab saaf.
     * Mana-suchi (denylist) kaafi nahi thi: jo naam
     * suchi me nahi tha woh seedha nikal jata tha
     * (multipleOf, uniqueItems, x- extension aadi).
     * Ab sirf Gemini Schema ke pakke khane rahenge,
     * baaki har star par chhut jayega. default/example/
     * anyOf Gemini ke naye kagaz me hain, par is
     * raaste (login backend samet) par woh pehle se
     * 400 dete aaye hain — woh band hi rahenge.
     */
    private fun sanitizeSchema(element: JsonElement): JsonElement {
        if (element is JsonArray) {
            return buildJsonArray {
                for (item in element) add(sanitizeSchema(item))
            }
        }
        if (element !is JsonObject) return element
        // Gemini Schema ke pakke khane hi. Iske bahar
        // ka har naam — additionalProperties, $ref,
        // oneOf, multipleOf, extension, kuch bhi —
        // chhut jayega, chahe woh kitna hi sahi
        // JSON Schema kyun na ho.
        val allowed = setOf(
            "type", "format", "title", "description",
            "nullable", "enum", "items", "minItems",
            "maxItems", "properties", "required",
            "minProperties", "maxProperties", "minimum",
            "maximum", "minLength", "maxLength",
            "pattern", "propertyOrdering"
        )
        val propertyNames = (element["properties"] as? JsonObject)
            ?.keys ?: emptySet()
        // type me "null" ho toh nullable pakka true —
        // baad me aaya nullable:false use ulta na kare
        // (kram par nirbhar nahi rahenge).
        val nullType =
            (element["type"] as? JsonPrimitive)
                ?.contentOrNull == "null" ||
                (element["type"] as? JsonArray)?.any {
                    (it as? JsonPrimitive)?.contentOrNull ==
                        "null"
                } == true
        return buildJsonObject {
            for ((key, value) in element) {
                if (key !in allowed) continue
                when (key) {
                    // type suchi me aaye toh pehla asal
                    // prakar; "null" saath ho toh nullable.
                    "type" -> {
                        if (value is JsonArray) {
                            val types = value.mapNotNull {
                                (it as? JsonPrimitive)
                                    ?.contentOrNull
                            }
                            val main = types.firstOrNull {
                                it != "null"
                            }
                            if (main != null) put("type", main)
                            if ("null" in types) {
                                put("nullable", true)
                            }
                        } else {
                            // Akela "type":"null" ya ajnabi
                            // prakar Gemini ke enum me nahi
                            // hai — 400. Pakke prakar hi
                            // jayenge; null = nullable shabd.
                            val single = (value as?
                                JsonPrimitive)?.contentOrNull
                            val known = setOf(
                                "string", "number", "integer",
                                "boolean", "array", "object"
                            )
                            when {
                                single == null -> { }
                                single in known ->
                                    put("type", single)
                                single == "null" -> {
                                    put("type", "string")
                                    put("nullable", true)
                                }
                                else -> put("type", "string")
                            }
                        }
                    }
                    // Gemini format sirf kuch pakke shabd
                    // leta hai; MCP/plugin schema ka
                    // "uuid"/"uri"/"email" har turn 400
                    // kar deta tha. Format sirf ishara hai,
                    // ajnabi ho toh chhod do.
                    "format" -> {
                        val fmt = (value as? JsonPrimitive)
                            ?.contentOrNull
                        if (fmt in setOf(
                                "float", "double", "int32",
                                "int64", "enum", "date-time"
                            )
                        ) {
                            put(key, fmt)
                        }
                    }
                    // Gemini enum sirf shabd leta hai.
                    "enum" -> {
                        if (value is JsonArray) {
                            // Khaali shabd wala enum bhi
                            // Gemini 400 deta hai.
                            val words = value.filter {
                                it is JsonPrimitive &&
                                    it.isString &&
                                    it.contentOrNull
                                        ?.isNotEmpty() == true
                            }
                            if (words.isNotEmpty()) {
                                put(
                                    key,
                                    JsonArray(words)
                                )
                            }
                        }
                    }
                    // required me ajnabi naam = 400.
                    "required" -> {
                        if (value is JsonArray) {
                            val kept = value.filter {
                                val name = (it as?
                                    JsonPrimitive)
                                    ?.contentOrNull
                                // Properties hi na hon toh bhi
                                // ajnabi required 400 deta hai.
                                name != null &&
                                    name in propertyNames
                            }
                            if (kept.isNotEmpty()) {
                                put(key, JsonArray(kept))
                            }
                        }
                    }
                    "properties" -> {
                        if (value is JsonObject) {
                            putJsonObject(key) {
                                for ((name, sub) in value) {
                                    put(
                                        name,
                                        if (sub is JsonObject) {
                                            sanitizeSchema(sub)
                                        } else {
                                            buildJsonObject {
                                                put(
                                                    "type",
                                                    "string"
                                                )
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    // Boolean schema ("items":true) Gemini
                    // nahi leta — shabd schema rakho.
                    "items" -> {
                        if (value is JsonObject) {
                            put(key, sanitizeSchema(value))
                        } else {
                            putJsonObject(key) {
                                put("type", "string")
                            }
                        }
                    }
                    // Shabd wale khane: object/ank aaye
                    // toh woh aakar Gemini ko 400 dega —
                    // khana hi chhod do.
                    "title", "description" -> {
                        val word = (value as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                        if (word != null) put(key, word)
                    }
                    "nullable" -> {
                        val flag = (value as? JsonPrimitive)
                            ?.takeIf { !it.isString }
                            ?.booleanOrNull
                        if (nullType) {
                            put(key, true)
                        } else if (flag != null) {
                            put(key, flag)
                        }
                    }
                    // Ank wale khane: shabd/bool/object
                    // aaye toh chhod do.
                    "minimum", "maximum" -> {
                        val prim = value as? JsonPrimitive
                        val amount = prim
                            ?.takeIf { !it.isString }
                            ?.contentOrNull
                            ?.toDoubleOrNull()
                        if (prim != null && amount != null &&
                            amount.isFinite()
                        ) {
                            put(key, prim)
                        }
                    }
                    // Ginati wale khane Gemini kagaz me
                    // int64 (shabd) hain, JSON Schema me
                    // ank aate hain — dono chalenge, par
                    // ghata/kata ank nahi.
                    "minItems", "maxItems",
                    "minProperties", "maxProperties",
                    "minLength", "maxLength" -> {
                        val prim = value as? JsonPrimitive
                        val count = if (prim?.isString ==
                            true
                        ) {
                            prim.contentOrNull
                                ?.toLongOrNull()
                                ?.takeIf { it >= 0 }
                                ?.toDouble()
                        } else {
                            prim?.contentOrNull
                                ?.toDoubleOrNull()
                                ?.takeIf {
                                    it >= 0 && it.isFinite() &&
                                        it % 1.0 == 0.0
                                }
                        }
                        if (prim != null && count != null) {
                            put(key, prim)
                        }
                    }
                    // Toota pattern poori maang girata
                    // hai; bandish chhodna surakshit hai.
                    "pattern" -> {
                        val word = (value as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                        if (word != null && try {
                                Regex(word); true
                            } catch (ignored: Throwable) {
                                false
                            }
                        ) {
                            put(key, word)
                        }
                    }
                    // Kram sirf asal properties ka;
                    // ajnabi/dohra naam 400 deta hai.
                    "propertyOrdering" -> {
                        if (value is JsonArray) {
                            val kept = value.mapNotNull {
                                (it as? JsonPrimitive)
                                    ?.takeIf { prim ->
                                        prim.isString
                                    }
                                    ?.contentOrNull
                            }.filter { it in propertyNames }
                                .distinct()
                            if (kept.isNotEmpty()) {
                                put(
                                    key,
                                    JsonArray(
                                        kept.map {
                                            JsonPrimitive(it)
                                        }
                                    )
                                )
                            }
                        }
                    }
                    // Allowlist ke bahar kuch yahan tak
                    // aana hi nahi chahiye; aaye toh bhi
                    // aage nahi jayega.
                    else -> Unit
                }
            }
            // "type":"array" bina items ke bhi 400 hai.
            val declaredType = (element["type"] as?
                JsonPrimitive)?.contentOrNull
            val arrayInList = (element["type"] as? JsonArray)
                ?.any {
                    (it as? JsonPrimitive)?.contentOrNull ==
                        "array"
                } == true
            if ((declaredType == "array" || arrayInList) &&
                element["items"] == null
            ) {
                putJsonObject("items") {
                    put("type", "string")
                }
            }
        }
    }


    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
