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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * ChatGPT login wala model client — OpenAI Responses
 * API (POST /v1/responses) SSE streaming ke saath.
 * Token [ChatGptLogin] se aata hai; apiKey khane me
 * refresh token hota hai aur woh sirf ChatGptLogin
 * chhuta hai.
 *
 * Niyam jo Rin namune aur baaki client se seekhe:
 * - POST hamesha https://api.openai.com/v1/responses
 *   par — baseUrl editable hai, account token waha
 *   kabhi nahi jayega.
 * - Tools "harness" namespace dabbe me jate hain;
 *   function_call par namespace alag aaye toh galti,
 *   woh maang chalegi nahi.
 * - Tool maang sirf response.completed ke terminal
 *   output se banti hai (wahi authoritative hai);
 *   stream bina completed band ho toh aadhi maang
 *   kabhi nahi chalegi.
 * - Reasoning items (encrypted_content wale) pehli
 *   tool maang ke responseState me JSON array bankar
 *   agle round me function_call se pehle wapas jate
 *   hain — chat/history me kabhi nahi dikhte.
 * - 401 aaye aur jawab ka ek akshar bhi chat me na
 *   gaya ho toh forceRefresh karke ek baar dobara;
 *   text dikh chuka ho toh dohra jawab kabhi nahi,
 *   kata-note wala bartav (baaki client jaisa).
 * - Cancellation par network call bhi band hoti hai.
 * - Galti sandesh me token/key kabhi nahi; wajah ke
 *   code (subscription_sharing_usage_limit_exceeded
 *   aadi) saar me bache rehte hain taaki fallback
 *   pehchan sake.
 */
class ChatGptClient(
    private val clientId: String,
    private val onRefreshRotated:
        ((String, String) -> Boolean)? = null,
    /** Stored account pehchan — refresh ID token ka
     *  milan isi se hoga (tasveer se aata hai). */
    private val subject: String = ""
) : ModelClient {

    // §469: http sajha — har turn par naya client
    // naya pool/dispatcher + TCP/TLS dobara lata tha.
    // Sirf http sajha hai, poora client nahi:
    // clientId/subject tasveer ke hain, re-login par
    // purani pehchan chipakni nahi chahiye. Builder
    // me cookie/interceptor nahi, Authorization har
    // request par alag lagta hai. Lazy hai — startup
    // par kuch bhaari nahi banta.
    private val http: OkHttpClient get() = sharedHttp

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Ek chat turn stream karo. [baseUrl] yaha istemal
     * nahi hota — pata pakka api.openai.com hai.
     * [apiKey] refresh token hai. Har text tukda
     * onDelta se milega. Galti par ModelCallException
     * — bulane wala Throwable jaal rakhe.
     */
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
        val cleanModel = cleanModelName(model)
            .ifBlank { ChatGptLogin.DEFAULT_MODEL }
        // Tool naam seema-band saaf bankar jayega;
        // jawab me wahi saaf naam aayega, use asal
        // naam par wapas lao taaki agent tool pehchane.
        val toolNames = linkedMapOf<String, String>()
        val cleanNames = linkedMapOf<String, String>()
        for (tool in tools) {
            if (tool.name in cleanNames) continue
            // Saaf-naam takraav (a.b / a_b, ya 80-akshar
            // prefix ek jaise) par dusra tool chup-chaap
            // gayab ho jata tha — suffix jodkar dono
            // offer karo, naksha usi se banta hai.
            var clean = cleanToolName(tool.name)
            var suffix = 2
            while (clean in toolNames) {
                val tail = "_$suffix"
                clean = cleanToolName(tool.name)
                    .take(80 - tail.length) + tail
                suffix++
            }
            toolNames[clean] = tool.name
            cleanNames[tool.name] = clean
        }
        val body = buildRequestBody(
            cleanModel, messages, tools, toolNames,
            cleanNames, maxOutputTokens
        )
        // Stream par 401 aaye (access token beech me mar
        // gaya ho) toh forceRefresh karke EK baar phir
        // koshish — par sirf tab jab jawab ka koi text
        // abhi chat me gaya hi na ho, warna dohra jawab
        // banega. Dusri baar bhi 401 toh
        // chatgpt-login-expired nishan, taaki Jenna ki
        // boli me "phir login karo" wali line bane.
        // Sirf mood tag/soch aaya ho toh woh "jawab
        // gaya" nahi hai — gate use rokta hai, isliye
        // 401 par taaza token wali koshish chalegi aur
        // adhura <think> us koshish ka jawab nahi
        // niglega (GeminiClient wala jaal).
        val gate = VisibleDeltaGate(onDelta)
        var attempt = 0
        // 401 wala token: forceRefresh kataar me koi
        // aur taaza token la chuka ho toh wahi milega,
        // har caller alag refresh nahi karega. Taaza
        // token bhi bilkul wahi nikle toh dusri POST
        // wahi 401 dohrayegi — kharcha/der bekaar
        // (GeminiClient wala hi jaal).
        var failedAccessToken = ""
        while (true) {
            try {
                val accessToken = ChatGptLogin.accessToken(
                    refreshToken = apiKey,
                    clientId = clientId,
                    forceRefresh = attempt > 0,
                    onRefreshRotated = onRefreshRotated,
                    subject = subject,
                    staleAccessToken = failedAccessToken,
                    storedLoginHash = storedLoginHash
                )
                if (attempt > 0 &&
                    accessToken == failedAccessToken
                ) {
                    throw ModelCallException(
                        "chatgpt-login-expired: login " +
                            "purana pad gaya"
                    )
                }
                failedAccessToken = accessToken
                val request = Request.Builder()
                    .url(ChatGptLogin.BASE_URL + "/responses")
                    .header(
                        "Authorization", "Bearer $accessToken"
                    )
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                // Har koshish taaza: pichli ka roka
                // adrishya hissa saaf.
                gate.resetHeld()
                val result = executeStream(
                    request, cleanModel, toolNames,
                    secrets = listOf(accessToken, apiKey),
                    signal = signal
                ) { piece -> gate.accept(piece) }
                gate.finish()
                return@withContext result
            } catch (error: ModelCallException) {
                // Sirf asal HTTP 401 wali galti: pehle
                // poore sandesh me "HTTP 401" shabd
                // khoja jata tha, isliye beech-stream
                // quota/server galti ke shabdon me woh
                // akshar aa jaye toh woh bhi 401 maan
                // kar dobara call jaati thi aur aakhir
                // me wajah "login purana" bankar quota
                // pehchan (fallback) kho deti thi.
                // httpErrorMessage ka pakka aakar yahi
                // hai; khaali-body wala roop neeche hai.
                val message = error.message ?: ""
                val is401 = message.startsWith(
                    "Server galti HTTP 401:"
                ) || message.startsWith(
                    "Server ne khaali jawab diya (HTTP 401)"
                )
                if (!is401) throw error
                if (attempt == 0 && !gate.forwarded) {
                    attempt++
                    continue
                }
                throw ModelCallException(
                    "chatgpt-login-expired: login purana pad gaya"
                )
            }
        }
        // Yaha tak kabhi nahi pahuncha jata — loop sirf
        // return ya throw se nikalta hai.
        @Suppress("UNREACHABLE_CODE")
        throw ModelCallException(
            "chatgpt-login-expired: login purana pad gaya"
        )
    }

    /** Taiyaar request chalao, jawab stream padho. */
    private suspend fun executeStream(
        request: Request,
        model: String,
        toolNames: Map<String, String>,
        secrets: List<String> = emptyList(),
        signal: GenerationSignal? = null,
        onDelta: (String) -> Unit
    ): ChatResult {
        val call = http.newCall(request)
        // Rukna asal me network bhi band kare: blocking
        // read sirf coroutine cancel se nahi rukta,
        // warna naya message purane atke turn ke peeche
        // phas jata hai aur timeout (aux saar) bhi kaam
        // nahi karta.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { call.cancel() } catch (ignored: Throwable) {}
                }
            }
        // Khata HTTP call se pehle banta hai aur har
        // ant par band hoga — safal, fail, cancel.
        // Non-2xx error body me usage aaya ho toh woh
        // kharcha bhi hisaab me rahega; record ek hi
        // baar (UsageLedger dekho). 401-retry ki har
        // koshish ka apna khata hai.
        val usage = UsageLedger(model)
        val stallGuard = StreamStallGuard(signal = signal)
        return try {
            call.execute().use { response ->
                val responseBody = response.body
                    ?: throw ModelCallException(
                        "Server ne khaali jawab diya " +
                            "(HTTP ${response.code})"
                    )
                if (!response.isSuccessful) {
                    // 3xx par preview nahi, baaki
                    // samay-band (OpenAiClient wala jaal).
                    val rawPreview = try {
                        if (response.code in 300..399) {
                            ""
                        } else {
                            boundedErrorPreview(
                                responseBody, 8_192,
                                call = call
                            )
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (ignored: Throwable) {
                        ""
                    }
                    // Asal key/token galti ke shabdon me
                    // ghum kar aaye toh kataav se PEHLE
                    // mitao (§346) — kataav ke baad
                    // aadha rahasya aakar-jaal se bach
                    // sakta tha.
                    // §439: kata preview nahi —
                    // extract/retry pehchan tail me
                    // hoti hai (Gemini wala jaal).
                    val preview = scrubExactSecrets(
                        rawPreview, secrets
                    )
                    // Error body me usage khane hon toh
                    // khate me rakho — sirf ank niklte
                    // hain, galti ka sandesh waisa hi.
                    // Rukna (cancel) aaya ho tab bhi
                    // kharcha judta hai, isliye yeh
                    // ensureActive se pehle hai.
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
                    // Preview padhte samay rukna (cancel)
                    // aaya ho toh HTTP galti use nahi
                    // chhupayegi — warna ruka turn galti
                    // bankar fallback/dobara koshish me
                    // ghus jata tha.
                    currentCoroutineContext().ensureActive()
                    throw ModelCallException(
                        httpErrorMessage(
                            response.code, preview,
                            response.header("Retry-After")
                        )
                    )
                }
                // 2xx = kaam shuru (OpenAiClient
                // wala hi jaal).
                stallGuard.markStarted()
                readStream(
                    responseBody, usage, toolNames,
                    stallGuard, onDelta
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
            // Cancel par call band hoti hai aur
            // IOException aata hai — woh network galti
            // nahi, rukna hai.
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
            try {
                cancelHandle?.dispose()
            } catch (ignored: Throwable) {
            }
        }
    }

    private suspend fun readStream(
        body: okhttp3.ResponseBody,
        usage: UsageLedger,
        toolNames: Map<String, String>,
        stallGuard: StreamStallGuard,
        onDelta: (String) -> Unit
    ): ChatResult {
        // Khata bulane wale ka hai — wahi har ant par
        // recordOnce se band karta hai.
        return readStreamInner(
            body, usage, toolNames, stallGuard, onDelta
        )
    }

    private suspend fun readStreamInner(
        body: okhttp3.ResponseBody,
        usage: UsageLedger,
        toolNames: Map<String, String>,
        stallGuard: StreamStallGuard,
        onDelta: (String) -> Unit
    ): ChatResult {
        val text = StringBuilder()
        // Model mana kare toh jawab output_text me nahi,
        // refusal me aata hai — pehle woh gayab hokar
        // khaali jawab banta tha.
        val refusal = StringBuilder()
        // Beech-stream jama tool tukde: pragati aur
        // "tool aaya tha" pehchan ke liye. Asal maang
        // sirf completed ke terminal output se banti
        // hai, aadhe tukdo se kabhi nahi.
        val partialCalls = linkedMapOf<String, ToolBuilder>()
        // output_item.done wale poore item: terminal
        // output khaali aaye toh yahi authoritative
        // bante hain (Rin namuna), tukde nahi.
        val finishedItems = mutableListOf<JsonObject>()
        var finalCalls: List<ToolCall> = emptyList()
        // MAX_TOOL_CALLS seema se bahar giri terminal
        // maangein chup-chaap nahi girengi — ginati +
        // imaandar note ant me.
        var droppedToolCalls = 0
        var finishReason: String? = null
        var completed = false
        // Stream beech me kata / server error aaya toh
        // tool maang aadhi ho sakti hai — woh kabhi
        // nahi chalegi.
        var streamCut = false
        var serverError: String? = null
        var streamChars = 0L
        var streamTruncated = false
        // Slow-drip jaal bulane wale ka hai.
        // Item se pehle aaye arguments tukde: pehle woh
        // gir jate the aur maang khaali {} args se chal
        // sakti thi. Item aane par yahi tukde judenge;
        // terminal me bhi yahi bacha raasta hai.
        val orphanArgs = linkedMapOf<String, StringBuilder>()
        val orphanDoneArgs = mutableMapOf<String, String>()
        val source = SseReassemblingInputStream(
            body.byteStream().buffered()
        )
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                BoundedRead.line(
                    source, BoundedRead.MAX_STREAM_LINE_BYTES
                )
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                // Beech me kata stream: jo text aa chuka
                // hai wohi natija; aadhi tool maang neeche
                // chhod di jayegi.
                if (hasVisibleText(text) ||
                    partialCalls.isNotEmpty()
                ) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Stream beech me kat gaya: " +
                        cleanNetworkError(error)
                )
            } ?: break

            if (stallGuard.stalled()) {
                if (hasVisibleText(text) ||
                    partialCalls.isNotEmpty()
                ) {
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
                continue
            }
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            // [DONE] terminal hai: completed na aaya ho
            // toh neeche streamCut banta hi hai; padhai
            // jaari rakhne se khula connection turn ko
            // stall seema tak phansa deta tha.
            if (data == "[DONE]") {
                stallGuard.alive()
                break
            }

            val root = try {
                if (jsonTooDeep(data)) {
                    throw IllegalStateException("teh")
                }
                json.parseToJsonElement(data) as? JsonObject
            } catch (ignored: Throwable) {
                null
            } ?: continue
            val type = root["type"].primitiveContent()
            // created/queued/in_progress bhi kaam-shuru
            // hai (server ne maang le li) aur zinda-nishan
            // bhi — lambi queue/soch stall jaal me nahi
            // phansegi, kul seema phir bhi bandhegi.
            stallGuard.markStarted()

            when (type) {
                "response.output_text.delta" -> {
                    root["delta"].primitiveContent()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { piece ->
                            stallGuard.progressed()
                            text.append(piece)
                            onDelta(piece)
                        }
                }
                "response.refusal.delta" -> {
                    root["delta"].primitiveContent()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { piece ->
                            stallGuard.progressed()
                            refusal.append(piece)
                        }
                }
                // Soch ka saar chat me nahi dikhayenge —
                // sirf pragati gin lo taaki lambi soch
                // stall jaal me na phanse.
                "response.reasoning_summary_text.delta",
                "response.reasoning_text.delta" -> {
                    if (!root["delta"].primitiveContent()
                            .isNullOrEmpty()
                    ) {
                        stallGuard.progressed()
                    }
                }
                "response.output_item.added",
                "response.output_item.done" -> {
                    val item = root["item"] as? JsonObject
                    if (item != null) {
                        if (type == "response.output_item.done" &&
                            finishedItems.size < MAX_FINISHED_ITEMS
                        ) {
                            // Wahi item (ek hi id) dobara
                            // done aaye toh ek hi rakho —
                            // terminal output khaali ho toh
                            // yahi suchi maang banti hai,
                            // dohra item dohra tool kaam
                            // chala deta tha. Id na ho toh
                            // pehchan nahi, waisa hi rakho
                            // (alag call ek jaise call_id
                            // par bhi asal ho sakte hain).
                            val itemId = item["id"]
                                .primitiveContent()
                                ?.takeIf { it.isNotBlank() }
                            if (itemId == null ||
                                finishedItems.none {
                                    it["id"].primitiveContent() ==
                                        itemId
                                }
                            ) {
                                finishedItems.add(item)
                            }
                        }
                        if (item["type"].primitiveContent() ==
                            "function_call"
                        ) {
                            val namespace = item["namespace"]
                                .primitiveContent()
                            if (namespace != null &&
                                namespace != TOOL_NAMESPACE
                            ) {
                                // Ajnabi namespace ki maang
                                // hamari tool nahi hai —
                                // galti, chalegi nahi.
                                serverError =
                                    "unknown tool namespace " +
                                        "[chatgpt-namespace]"
                                streamCut = true
                                break
                            }
                            val itemId = item["id"]
                                .primitiveContent().orEmpty()
                            val callId = item["call_id"]
                                .primitiveContent().orEmpty()
                            val key = itemId.ifBlank { callId }
                            if (key.isNotBlank() &&
                                (key in partialCalls ||
                                    partialCalls.size <
                                    BoundedRead.MAX_TOOL_CALLS)
                            ) {
                                val builder = partialCalls
                                    .getOrPut(key) {
                                        ToolBuilder()
                                    }
                                if (callId.isNotBlank()) {
                                    builder.callId = callId
                                }
                                item["name"].primitiveContent()
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { builder.name = it }
                                // Item se pehle aaye tukde
                                // yahi judenge (orphan jaal).
                                if (builder.arguments
                                        .isEmpty()
                                ) {
                                    val orphan =
                                        orphanDoneArgs
                                            .remove(itemId)
                                            ?: orphanDoneArgs
                                                .remove(callId)
                                            ?: orphanArgs
                                                .remove(itemId)
                                                ?.toString()
                                            ?: orphanArgs
                                                .remove(callId)
                                                ?.toString()
                                    if (!orphan.isNullOrEmpty()) {
                                        builder.arguments
                                            .append(orphan)
                                    }
                                }
                                if (type ==
                                    "response.output_item.done"
                                ) {
                                    // Kuch server arguments
                                    // tukdo me bhejte hi nahi;
                                    // poora item hi asal hai.
                                    val args = argumentsText(
                                        item["arguments"]
                                    )
                                    if (args != null &&
                                        builder.arguments
                                            .isEmpty()
                                    ) {
                                        builder.arguments
                                            .append(args)
                                    }
                                }
                                stallGuard.progressed()
                            }
                        }
                    }
                }
                "response.function_call_arguments.delta" -> {
                    val itemId = root["item_id"]
                        .primitiveContent().orEmpty()
                    val piece = root["delta"]
                        .primitiveContent().orEmpty()
                    if (piece.isNotEmpty()) {
                        stallGuard.progressed()
                        val target =
                            partialCalls[itemId]
                                ?: if (itemId.isBlank() &&
                                    partialCalls.size == 1
                                ) {
                                    partialCalls.values
                                        .first()
                                } else {
                                    null
                                }
                        if (target != null) {
                            target.arguments.append(piece)
                        } else if (itemId.isNotBlank() &&
                            (itemId in orphanArgs ||
                                orphanArgs.size <
                                BoundedRead.MAX_TOOL_CALLS)
                        ) {
                            // Ajnabi item ke tukde phenko
                            // mat — item baad me aaye toh
                            // wahi asal args hain.
                            orphanArgs.getOrPut(itemId) {
                                StringBuilder()
                            }.append(piece)
                        }
                    }
                }
                "response.function_call_arguments.done" -> {
                    val itemId = root["item_id"]
                        .primitiveContent().orEmpty()
                    val args = argumentsText(root["arguments"])
                    val builder = partialCalls[itemId]
                    if (args != null && builder != null) {
                        builder.arguments.setLength(0)
                        builder.arguments.append(args)
                        stallGuard.progressed()
                    } else if (args != null &&
                        itemId.isNotBlank() &&
                        orphanDoneArgs.size <
                        BoundedRead.MAX_TOOL_CALLS
                    ) {
                        orphanDoneArgs[itemId] = args
                        stallGuard.progressed()
                    }
                }
                "response.completed" -> {
                    val response = root["response"]
                        as? JsonObject
                    val status = response?.get("status")
                        .primitiveContent()
                    readUsage(
                        response?.get("usage") as? JsonObject,
                        usage
                    )
                    if (status != null && status != "completed") {
                        // Content-filter par ruka jawab
                        // safety wala ant hai, aam galti
                        // nahi: finish waisa hi rakho
                        // taaki saath aayi tool maang
                        // clearToolsOnSafetyStop se kat
                        // jaye, chal na pade.
                        val incompleteReason =
                            (response?.get(
                                "incomplete_details"
                            ) as? JsonObject)?.get("reason")
                                .primitiveContent()
                        if (incompleteReason ==
                            "content_filter"
                        ) {
                            finishReason = "content_filter"
                        } else {
                            serverError = errorSummary(root)
                        }
                        streamCut = true
                        break
                    }
                    // Terminal output authoritative hai;
                    // khaali aaye toh output_item.done
                    // wale poore item (Rin namuna). Aadhe
                    // tukde kabhi maang nahi bante.
                    val terminalItems =
                        (response?.get("output") as? JsonArray)
                            ?.mapNotNull { it as? JsonObject }
                            .orEmpty()
                    val output = terminalItems
                        .ifEmpty { finishedItems }
                    // Dohra reasoning item (ek hi id ya
                    // ek hi encrypted hissa) replay me
                    // dobara nahi jayega — server dohre
                    // item par 400 de sakta hai aur poora
                    // agla round wahi atak jata tha.
                    val reasoningItems = output.filter { item ->
                        item["type"].primitiveContent() ==
                            "reasoning" &&
                            !item["encrypted_content"]
                                .primitiveContent()
                                .isNullOrBlank()
                    }.distinctBy { item ->
                        item["id"].primitiveContent()
                            ?.takeIf { it.isNotBlank() }
                            ?: item["encrypted_content"]
                                .primitiveContent().orEmpty()
                    }
                    // Terminal hamesha padho: dikha text
                    // stream me aadha aaya ho toh terminal
                    // ka bacha hissa jud jayega, aur mana
                    // (refusal) sirf terminal me ho toh woh
                    // bhi darj hoga — pehle dikha text hote
                    // hi terminal padha hi nahi jata tha,
                    // isliye bacha jawab aur refusal dono
                    // kho jate the (refusal darj na ho toh
                    // saath aayi tool maang safety par
                    // kat ti hi nahi thi).
                    val terminalParts = output
                        .filter { item ->
                            item["type"].primitiveContent() ==
                                "message"
                        }
                        .flatMap { item ->
                            (item["content"] as? JsonArray)
                                ?.mapNotNull {
                                    it as? JsonObject
                                }.orEmpty()
                        }
                    val terminalText = terminalParts
                        .filter { part ->
                            part["type"].primitiveContent() ==
                                "output_text"
                        }
                        .joinToString("") { part ->
                            part["text"]
                                .primitiveContent().orEmpty()
                        }
                    val terminalRefusal = terminalParts
                        .filter { part ->
                            part["type"].primitiveContent() ==
                                "refusal"
                        }
                        .joinToString("") { part ->
                            part["refusal"]
                                .primitiveContent().orEmpty()
                        }
                    if (!hasVisibleText(text)) {
                        // Dikhne wala text tukdo me aaya hi
                        // na ho (sirf mood tag/soch aayi ho)
                        // aur terminal me poora jawab ho
                        // toh wahi jawab hai. Jama adrishya
                        // hissa saaf hoga, warna adhura
                        // <think> asal jawab ko bhi soch
                        // me nigal leta tha.
                        if (terminalText.isNotEmpty()) {
                            text.setLength(0)
                            text.append(terminalText)
                            onDelta(terminalText)
                        }
                    } else if (terminalText.startsWith(
                            text.toString()
                        )
                    ) {
                        // Terminal dikhe text se aage hai:
                        // sirf bacha hissa jodo. Bilkul
                        // barabar ho toh suffix khaali hai,
                        // dohra onDelta nahi jayega.
                        val suffix = terminalText
                            .substring(text.length)
                        if (suffix.isNotEmpty()) {
                            text.append(suffix)
                            onDelta(suffix)
                        }
                    }
                    // Terminal dikhe text se mel na khaye
                    // toh dikha text waisa hi rahega (chat
                    // me ja chuka hai, badla nahi ja
                    // sakta) — par refusal phir bhi darj
                    // hoga. Stream wala refusal terminal
                    // ka shuru hissa ho toh bacha hissa
                    // jud jayega; mel na khaye toh stream
                    // wala hi rahega.
                    if (terminalRefusal.startsWith(
                            refusal.toString()
                        )
                    ) {
                        refusal.append(
                            terminalRefusal
                                .substring(refusal.length)
                        )
                    }
                    val calls = mutableListOf<ToolCall>()
                    // Ek stream-partial ek hi terminal
                    // maang bharega — ek hi id do baar
                    // aaye toh wahi partial dono ko bhar
                    // kar dohra tool kaam nahi chalayega.
                    val usedPartials =
                        mutableSetOf<ToolBuilder>()
                    var namespaceBad = false
                    for (item in output) {
                        if (item["type"].primitiveContent() !=
                            "function_call"
                        ) {
                            continue
                        }
                        val namespace = item["namespace"]
                            .primitiveContent()
                        if (namespace != null &&
                            namespace != TOOL_NAMESPACE
                        ) {
                            namespaceBad = true
                            break
                        }
                        if (calls.size >=
                            BoundedRead.MAX_TOOL_CALLS
                        ) {
                            droppedToolCalls++
                            continue
                        }
                        val serverCallId = item["call_id"]
                            .primitiveContent()?.trim()
                            .orEmpty()
                        var serverName = item["name"]
                            .primitiveContent()?.trim()
                            .orEmpty()
                        // Terminal maang me naam/arguments
                        // khaali hon toh stream ke tukdo
                        // wala partial (item-id ya call_id
                        // se mila) woh khaali khana bharega
                        // — pehle aisi maang ya toh gir
                        // jati thi ya khaali args se galat
                        // chalti thi. Terminal me jo hai
                        // wahi authoritative rahega.
                        val itemId = item["id"]
                            .primitiveContent()?.trim()
                            .orEmpty()
                        val partial = (partialCalls[itemId]
                            ?: partialCalls[serverCallId]
                            ?: partialCalls.values
                                .firstOrNull { builder ->
                                    serverCallId.isNotBlank() &&
                                        builder.callId ==
                                        serverCallId
                                })
                            ?.takeIf { it !in usedPartials }
                        if (partial != null) {
                            usedPartials.add(partial)
                        }
                        if (serverName.isBlank() &&
                            partial != null
                        ) {
                            serverName = partial.name.trim()
                        }
                        if (serverName.isBlank()) continue
                        var rawArgs = argumentsText(
                            item["arguments"]
                        )
                        if (rawArgs.isNullOrBlank() &&
                            partial != null &&
                            partial.arguments.isNotBlank()
                        ) {
                            rawArgs =
                                partial.arguments.toString()
                        }
                        if (rawArgs.isNullOrBlank()) {
                            // Item kabhi aaya hi nahi par
                            // uske tukde aaye the: wahi
                            // args hain, khaali {} nahi.
                            rawArgs = orphanDoneArgs[itemId]
                                ?: orphanDoneArgs[serverCallId]
                                ?: orphanArgs[itemId]
                                    ?.toString()
                                ?: orphanArgs[serverCallId]
                                    ?.toString()
                                ?: rawArgs
                        }
                        val valid = rawArgs != null &&
                            validToolArgs(
                                rawArgs.ifBlank { "{}" }
                            )
                        calls.add(
                            ToolCall(
                                id = serverCallId.ifBlank {
                                    // Har round index 0 se
                                    // shuru hota hai — bina
                                    // unique hisse ke do
                                    // call_0 takra kar 400
                                    // dete the.
                                    "call_${calls.size}_" +
                                        System.nanoTime()
                                            .toString(36)
                                },
                                name = toolNames[serverName]
                                    ?: serverName,
                                // Kharab args history me
                                // wapas nahi jayenge
                                // (server 400 de sakta
                                // hai); maang phir bhi
                                // rehti hai taaki model ko
                                // wajah mile.
                                argumentsJson = if (valid) {
                                    rawArgs!!.ifBlank { "{}" }
                                } else {
                                    "{}"
                                },
                                argumentsValid = valid,
                                idFromServer =
                                    serverCallId.isNotBlank(),
                                // Reasoning haalat sirf
                                // pehli maang par — agle
                                // round me usi se pehle
                                // replay hogi, dohra nahi.
                                responseState = if (
                                    calls.isEmpty() &&
                                    reasoningItems.isNotEmpty()
                                ) {
                                    JsonArray(reasoningItems)
                                        .toString()
                                } else {
                                    null
                                }
                            )
                        )
                    }
                    if (namespaceBad) {
                        serverError =
                            "unknown tool namespace " +
                                "[chatgpt-namespace]"
                        streamCut = true
                        break
                    }
                    finalCalls = calls.withUniqueIds()
                    finishReason = if (finalCalls.isEmpty()) {
                        "stop"
                    } else {
                        "tool_calls"
                    }
                    completed = true
                    break
                }
                "response.failed", "response.incomplete",
                "response.cancelled", "error" -> {
                    val response = root["response"]
                        as? JsonObject
                    // Fail hue jawab ka usage bhi asal
                    // kharcha hai — khate me rakho, neeche
                    // phenka jaye tab bhi hisaab me rahega.
                    readUsage(
                        (response?.get("usage") as? JsonObject)
                            ?: (root["usage"] as? JsonObject),
                        usage
                    )
                    val incompleteReason =
                        (response?.get("incomplete_details")
                            as? JsonObject)?.get("reason")
                            .primitiveContent()
                    if (type == "response.incomplete" &&
                        incompleteReason == "content_filter"
                    ) {
                        // Safety par ruka jawab: finish
                        // content_filter hi rahega, tool
                        // maang neeche streamCut se kat
                        // jayegi aur text na ho toh
                        // safety-block wajah jayegi —
                        // aam "Server galti" bankar retry
                        // wala raasta nahi khulega.
                        finishReason = "content_filter"
                    } else if (type == "response.incomplete" &&
                        incompleteReason == "max_output_tokens"
                    ) {
                        // Seema par ruka jawab (length
                        // wala bartav): tool arguments
                        // aadhe ho sakte hain, tool chhodo;
                        // text dikha ho toh kata-note.
                        finishReason = "length"
                    } else {
                        // Wajah ke code saar me bache
                        // rahenge (usage limit aadi) taaki
                        // fallback pehchan sake.
                        serverError = errorSummary(root)
                        if (finishReason == null) {
                            finishReason = "error"
                        }
                    }
                    streamCut = true
                    break
                }
                else -> {
                    // created/in_progress/content_part
                    // aadi — pragati nahi, jawab bhi nahi.
                }
            }
        }

        if (!completed) streamCut = true

        if (streamTruncated) {
            // Aadhi tool maang chalana surakshit nahi —
            // chhodo.
            finalCalls = emptyList()
            if (hasVisibleText(text)) {
                val note = "\n\n[Jawab bahut lamba ho gaya tha, isliye yahi rok diya gaya.]"
                text.append(note)
                onDelta(note)
            } else {
                throw ModelCallException(
                    "Server ka jawab seema se bada tha, rok diya gaya"
                )
            }
        } else if (streamCut) {
            // Kata stream / server error / length par
            // ruka jawab: tool maang aadhi ho sakti hai,
            // chahe JSON galti se sahi aakar ka lage.
            // Tool chhodo; sirf tool hi aaya tha toh
            // imaandar galti — bulane wala (koi text
            // stream nahi hua) dobara koshish/fallback
            // kar sakta hai.
            val hadTools = finalCalls.isNotEmpty() ||
                partialCalls.isNotEmpty()
            finalCalls = emptyList()
            if (!hasVisibleText(text)) {
                serverError?.let {
                    throw ModelCallException("Server galti: $it")
                }
                if (finishReason == "content_filter") {
                    throw ModelCallException(
                        "safety-block: jawab udhar se " +
                            "rok diya gaya"
                    )
                }
                if (finishReason == "length") {
                    throw ModelCallException(
                        "abnormal-finish: jawab beech me ruk gaya"
                    )
                }
                if (hadTools) {
                    throw ModelCallException(
                        "Network galti: stream beech me kat gaya, " +
                            "aadha tool kaam nahi chalaya gaya"
                    )
                }
                throw ModelCallException(
                    "Network galti: stream beech me kat gaya"
                )
            }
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
            if (finishReason == null) finishReason = "error"
        }

        // Refusal ke saath tool maang bhi aayi ho toh
        // ant safety wala hi hai: finish
        // content_filter rakho taaki
        // clearToolsOnSafetyStop tool suchi kaat de
        // — pehle "tool_calls" finish par woh maang
        // chal padti thi, mana kiye jawab ke saath.
        if (refusal.isNotBlank() &&
            finalCalls.isNotEmpty()
        ) {
            finishReason = "content_filter"
        }
        // §430: aadha text + refusal saath aaye toh
        // woh pura jawab bankar nahi jayega — baaki
        // teen client kata-note lagate hain, yaha
        // chhuta tha. Kata stream/seema wala note
        // pehle lag chuka ho toh dohra note nahi.
        if (refusal.isNotBlank() &&
            hasVisibleText(text) &&
            finalCalls.isEmpty() &&
            !streamCut && !streamTruncated
        ) {
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
            finishReason = "content_filter"
        }
        // Mana kiya gaya jawab khaali nahi hai — wajah
        // wali safety line jayegi.
        if (refusal.isNotBlank() && !hasVisibleText(text) &&
            finalCalls.isEmpty()
        ) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        if (!hasVisibleText(text) && finalCalls.isEmpty()) {
            throw ModelCallException(
                "Server se koi jawab nahi aaya — model ya login jaancho"
            )
        }

        // Seema se zyada tool maang giri ho aur bachi
        // maangein chalengi toh imaandar note; finish
        // aam hi rahega taaki bachi maang na ruke.
        if (droppedToolCalls > 0 &&
            finalCalls.isNotEmpty()
        ) {
            val note = "\n\n[Tool maang seema (" +
                BoundedRead.MAX_TOOL_CALLS +
                ") se zyada aayi thi — " +
                droppedToolCalls +
                " maang chhod di gayi, baaki chalengi.]"
            text.append(note)
            onDelta(note)
        }
        // Kata stream/seema par finish khaali ho toh
        // pura jawab nahi mana jayega (seema wala
        // raasta pehle error nishan chhod deta tha).
        if ((streamCut || streamTruncated) &&
            finishReason.isNullOrBlank()
        ) {
            finishReason = "error"
        }

        return ChatResult(
            text = text.toString(),
            toolCalls = finalCalls,
            finishReason = finishReason,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens
        )
    }

    /**
     * Usage dabba khate me rakho. Sirf total_tokens
     * aaye toh kul alag khane me judta hai, bantwara
     * andaaz se nahi banta (UsageLedger dekho).
     * Ulti ginati kachra hai, khaali maano.
     */
    private fun readUsage(
        usage: JsonObject?,
        ledger: UsageLedger
    ) {
        if (usage == null) return
        (usageInt(usage["input_tokens"])
            ?: usageInt(usage["prompt_tokens"]))
            ?.takeIf { it >= 0 }
            ?.let { ledger.promptTokens = it }
        (usageInt(usage["output_tokens"])
            ?: usageInt(usage["completion_tokens"]))
            ?.takeIf { it >= 0 }
            ?.let { ledger.completionTokens = it }
        usageInt(usage["total_tokens"])
            ?.takeIf { it >= 0 }
            ?.let { ledger.totalTokens = it }
    }

    /**
     * Stream ke error event ka saar — sirf message
     * nahi, wajah ke code bhi
     * (subscription_sharing_usage_limit_exceeded aadi),
     * warna quota par fallback andha reh jata tha.
     * Error dabba root["error"] me, response ke andar,
     * ya "error" event me seedha upar hota hai.
     */
    private fun errorSummary(root: JsonObject): String {
        val error = (root["error"] as? JsonObject)
            ?: ((root["response"] as? JsonObject)
                ?.get("error") as? JsonObject)
            ?: root.takeIf {
                it["code"] != null || it["message"] != null
            }
        if (error == null) return "koi wajah nahi mili"
        val wrapped = buildJsonObject { put("error", error) }
        return ProviderErrorText.extract(wrapped.toString())
    }

    /**
     * Tool arguments aam taur par JSON string hota hai,
     * par kuch server poora object bhej dete hain.
     * Object ko waisa hi rakho; suchi/ank jaisa ajnabi
     * aakar aaye toh null — maang invalid nishan ke
     * saath rahegi, khaali args se galat tool kabhi
     * nahi chalega.
     */
    private fun argumentsText(element: JsonElement?): String? =
        when (element) {
            null, is JsonNull -> null
            is JsonObject -> element.toString()
            is JsonPrimitive ->
                if (element.isString) element.contentOrNull
                else null
            else -> null
        }

    /**
     * Tool arguments poora JSON object hona chahiye.
     * Kata stream aadha JSON de sakta hai
     * ({"path":"/x) — woh chalana surakshit nahi.
     * Khaali arguments = bina-arg tool, woh theek hai.
     */
    private fun validToolArgs(args: String): Boolean {
        if (args.isBlank()) return true
        // Args string ke andar ki teh bahari scan
        // me nahi ginti — gehre args parse stack
        // gira sakte the. Seema paar = invalid.
        if (jsonNestingDepth(args, MAX_JSON_DEPTH) >
            MAX_JSON_DEPTH
        ) {
            return false
        }
        return try {
            json.parseToJsonElement(args) is JsonObject
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Tool naam seema-band saaf: 80 akshar tak, sirf
     * akshar/ank/_/- (Responses API ka niyam). Asal
     * naam jawab par wapas milta hai (toolNames naksha).
     */
    private fun cleanToolName(raw: String): String {
        val clean = raw.trim()
            .map { ch ->
                // Sirf ASCII akshar/ank: unicode akshar
                // server tool-naam me mana ho sakta hai,
                // woh '_' banega.
                if (ch in 'a'..'z' || ch in 'A'..'Z' ||
                    ch in '0'..'9' || ch == '_' ||
                    ch == '-'
                ) {
                    ch
                } else {
                    '_'
                }
            }
            .joinToString("")
            .take(80)
        return clean.ifBlank { "tool" }
    }

    private fun buildRequestBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        toolNames: Map<String, String>,
        cleanNames: Map<String, String>,
        maxOutputTokens: Int?
    ): String {
        val systemText = messages
            .filter { it.role == "system" }
            .joinToString("\n\n") { it.content }
        val root = buildJsonObject {
            put("model", model)
            put("stream", true)
            if (maxOutputTokens != null) {
                // Seema sirf aux call deti hai (§413a).
                put("max_output_tokens", maxOutputTokens)
            }
            // Stateless: poori history har baar yahi se
            // jati hai, server par kuch rakha nahi jata.
            put("store", false)
            if (systemText.isNotBlank()) {
                put("instructions", systemText)
            }
            putJsonArray("include") {
                add(JsonPrimitive("reasoning.encrypted_content"))
            }
            putJsonArray("input") {
                for (message in messages) {
                    for (item in serializeMessage(message, cleanNames)) {
                        add(item)
                    }
                }
            }
            if (tools.isNotEmpty()) {
                // Saare tool ek "harness" namespace dabbe
                // me — plan wala raasta yahi aakar maangta
                // hai (Rin namuna). Dohra saaf naam ek hi
                // baar jayega, warna server 400 deta hai.
                putJsonArray("tools") {
                    addJsonObject {
                        put("type", "namespace")
                        put("name", TOOL_NAMESPACE)
                        put("description", "Jenna tools")
                        putJsonArray("tools") {
                            val sent = mutableSetOf<String>()
                            for (tool in tools) {
                                val clean = cleanNames[tool.name]
                                    ?: cleanToolName(tool.name)
                                if (toolNames[clean] !=
                                    tool.name ||
                                    !sent.add(clean)
                                ) {
                                    continue
                                }
                                addJsonObject {
                                    put("type", "function")
                                    put("name", clean)
                                    put(
                                        "description",
                                        tool.description
                                    )
                                    put(
                                        "parameters",
                                        objectToolSchema(
                                            json,
                                            tool.parametersJson
                                        )
                                    )
                                    put("strict", false)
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
     * Ek chat message → Responses input item(s).
     * System instructions me gaya, input me nahi.
     * Tool maang aur uska natija alag item hain —
     * wahi aakar server wapas maangta hai.
     */
    private fun serializeMessage(
        message: ChatMessage,
        cleanNames: Map<String, String>
    ): List<JsonObject> = when (message.role) {
        "system" -> emptyList()
        "tool" -> buildList {
            add(buildJsonObject {
                put("type", "function_call_output")
                put("call_id", message.toolCallId ?: "")
                put(
                    "output",
                    message.content.ifBlank { "(khaali natija)" }
                )
            })
            if (message.imageBase64 != null) {
                // Tasveer tool natije ke andar nahi ja
                // sakti — apna user item bankar jayegi.
                add(imageMessage(message))
            }
        }
        "assistant" -> buildList {
            if (message.content.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "output_text")
                            put("text", message.content)
                        }
                    }
                })
            }
            for (toolCall in message.toolCalls) {
                // Reasoning haalat function_call se PEHLE
                // waisi hi wapas — server use usi maang
                // se jodta hai. Kharab/ajnabi aakar ho
                // toh chhod do, maang phir bhi jayegi.
                toolCall.responseState
                    ?.let { state ->
                        try {
                            (json.parseToJsonElement(state)
                                as? JsonArray)
                                ?.mapNotNull {
                                    it as? JsonObject
                                }
                                ?.filter { item ->
                                    item["type"]
                                        .primitiveContent() ==
                                        "reasoning"
                                }
                                ?.take(MAX_FINISHED_ITEMS)
                                ?.forEach { add(it) }
                        } catch (ignored: Throwable) {
                        }
                    }
                add(buildJsonObject {
                    put("type", "function_call")
                    put("call_id", toolCall.id)
                    put(
                        "name",
                        cleanNames[toolCall.name]
                            ?: cleanToolName(toolCall.name)
                    )
                    put(
                        "arguments",
                        toolCall.argumentsJson.ifBlank { "{}" }
                    )
                    put("namespace", TOOL_NAMESPACE)
                })
            }
        }
        else -> listOf(buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                if (message.content.isNotBlank() ||
                    message.imageBase64 == null
                ) {
                    addJsonObject {
                        put("type", "input_text")
                        put("text", message.content)
                    }
                }
                if (message.imageBase64 != null) {
                    addJsonObject {
                        put("type", "input_image")
                        put(
                            "image_url",
                            "data:" + message.imageMime +
                                ";base64," + message.imageBase64
                        )
                    }
                }
            }
        })
    }

    private fun imageMessage(message: ChatMessage): JsonObject =
        buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "input_image")
                    put(
                        "image_url",
                        "data:" + message.imageMime +
                            ";base64," + message.imageBase64
                    )
                }
            }
        }

    private class ToolBuilder {
        var callId: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    companion object {
    private val sharedHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
        // Connection fail par OkHttp khud dobara POST
        // nahi karega — generation/token ghumav dohra
        // kharcha/login-nuksan ban sakta tha.
        .retryOnConnectionFailure(false)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // Redirect band: token + baatcheet jis pate
        // par bheji, wahi jayegi — ghuma kar dusre
        // host ya http par nahi. 3xx imaandar galti
        // banega.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
        private const val TOOL_NAMESPACE = "harness"
        // output_item.done / reasoning replay ki seema —
        // asal jawab isse kahin chhota hota hai; seema
        // sirf bina-ruke item bheed rokne ke liye hai.
        private const val MAX_FINISHED_ITEMS = 64
        private val JSON_MEDIA_TYPE =
            "application/json; charset=utf-8".toMediaType()
    }
}
