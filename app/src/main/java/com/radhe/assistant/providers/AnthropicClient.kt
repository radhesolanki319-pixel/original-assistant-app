package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.UsageRecorder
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
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Anthropic (Claude) native client — Messages API, SSE streaming.
 *
 * OpenAI se farak: system alag field me, key `x-api-key` header me,
 * tool maang `tool_use` block me, tool natija user ke
 * `tool_result` block me wapas jata hai.
 * Key URL me kabhi nahi. Kata stream = jo text aaya wohi natija.
 */
class AnthropicClient : ModelClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // Redirect band: x-api-key custom header hai,
            // OkHttp use dusre host par khud nahi hatata —
            // redirect follow hota toh key wahi chali jati.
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
        onDelta: (String) -> Unit
    ): ChatResult = withContext(Dispatchers.IO) {
        // Poora endpoint chipkaya ho toh dohra raasta
        // nahi, query wala pata ho toh raasta query se
        // pehle (providerEndpoint dekho).
        val url = providerEndpoint(baseUrl, "/messages")
        // Chipki key ke aas-paas khaali jagah header me
        // waisi hi jakar 401 deti thi; khaali key par
        // header hi nahi jayega (bina-key local proxy
        // par khaali x-api-key galat key lagta tha,
        // OpenAI wala hi jaal). Stored key achhuti hai.
        val key = apiKey.trim()
        val body = buildRequestBody(
            cleanModelName(model), messages, tools
        )
        val request = try {
            val builder = Request.Builder()
            .url(url)
            if (key.isNotEmpty()) {
                builder.header("x-api-key", key)
            }
            builder
            .header("anthropic-version", "2023-06-01")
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

        val call = http.newCall(request)
        // Rukna asal me network bhi band kare: blocking read
        // sirf coroutine cancel se nahi rukta, warna naya
        // message purane atke turn ke peeche phas jata hai
        // aur timeout (aux saar) bhi kaam nahi karta.
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion { cause ->
                if (cause != null) try { call.cancel() } catch (ignored: Throwable) {}
            }
        try {
            call.execute().use { response ->
                val responseBody = response.body
                    ?: throw ModelCallException("Server ne khaali jawab diya (HTTP ${response.code})")
                if (!response.isSuccessful) {
                    val preview = try {
                        // Server galti me isi key ko ghuma
                        // sakta hai — kataav se pehle mitao.
                        scrubExactSecret(
                            BoundedRead.text(
                                responseBody, 8_192
                            ),
                            apiKey
                        ).take(4_000)
                    } catch (ignored: Throwable) {
                        ""
                    }
                    throw ModelCallException(
                        httpErrorMessage(
                            response.code, preview,
                            response.header("Retry-After")
                        )
                    )
                }
                readStream(responseBody, model, onDelta)
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            val message = error.message.orEmpty()
            val clean = scrubExactSecret(message, apiKey)
            if (clean == message) throw error
            throw ModelCallException(clean)
        } catch (error: IOException) {
            // Cancel par call band hoti hai aur IOException aata
            // hai — woh network galti nahi, rukna hai.
            currentCoroutineContext().ensureActive()
            throw ModelCallException(
                "Network galti: " + scrubExactSecret(
                    cleanNetworkError(error), apiKey
                )
            )
        } finally {
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    private suspend fun readStream(
        body: okhttp3.ResponseBody,
        model: String,
        onDelta: (String) -> Unit
    ): ChatResult {
        val text = StringBuilder()
        val toolBlocks = linkedMapOf<Int, ToolBlockBuilder>()
        var finishReason: String? = null
        var promptTokens: Int? = null
        // Cache token alag rakho: antim usage me sirf
        // input_tokens aaye toh pehle ginay cache token
        // hisaab se gir jate the.
        var cacheTokens = 0
        var completionTokens: Int? = null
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
        // kata stream bhi ginna jata hai, aur refusal/
        // pause wala note bhi usi par lag sakta tha —
        // pehle do note ek ke baad ek chat/history me
        // jate the.
        var cutNoteAdded = false
        // Stream kata / error aaya toh tool block aadha ho
        // sakta hai — woh kabhi nahi chalega.
        var streamCut = false
        var serverError: String? = null
        // Antim nishan: message_stop ya stop_reason. Dono
        // ke bina EOF ho toh jawab aadha hai, pura nahi.
        var sawStop = false
        // Slow-drip jaal: ping aata rahe par jawab na badhe
        // toh stream kata maana jayega (tool nahi chalega).
        val stallGuard = StreamStallGuard()
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                BoundedRead.line(source, BoundedRead.MAX_STREAM_LINE_BYTES)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (hasVisibleText(text) || toolBlocks.isNotEmpty()) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Stream beech me kat gaya: " +
                        cleanNetworkError(error)
                )
            } ?: break

            if (stallGuard.stalled()) {
                if (hasVisibleText(text) || toolBlocks.isNotEmpty()) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Server jawab nahi de raha — stream rok diya gaya"
                )
            }
            streamChars += line.length
            if (streamChars > BoundedRead.MAX_STREAM_TOTAL_CHARS) {
                streamTruncated = true
                break
            }
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) {
                if (trimmed.startsWith("{") ||
                    plainJson.isNotEmpty()
                ) {
                    plainJson.append(line).append('\n')
                }
                continue
            }
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            sawAnyData = true

            val root = try {
                json.parseToJsonElement(data).jsonObject
            } catch (ignored: Throwable) {
                continue
            }

            when (root["type"].primitiveContent()) {
                "message_start" -> {
                    val usage = (root["message"] as? JsonObject)
                        ?.get("usage") as? JsonObject
                    // Cache se padhe/likhe token bhi
                    // prompt ka hissa hain.
                    val input = usageInt(
                        usage?.get("input_tokens")
                    )
                    val cache = (usageInt(
                        usage?.get("cache_creation_input_tokens")
                    ) ?: 0) + (usageInt(
                        usage?.get("cache_read_input_tokens")
                    ) ?: 0)
                    if (cache > 0) cacheTokens = cache
                    if (input != null || cache > 0) {
                        promptTokens =
                            (input ?: 0) + cacheTokens
                    }
                    usageInt(usage?.get("output_tokens"))
                        ?.let { completionTokens = it }
                    // Kuch proxy message_start me hi poora
                    // text block bhej dete hain, delta aata
                    // hi nahi — pehle woh jawab gayab tha.
                    val startBlocks = ((root["message"]
                        as? JsonObject)?.get("content")
                        as? JsonArray) ?: JsonArray(emptyList())
                    for ((blockIndex, element) in
                        startBlocks.withIndex()) {
                        val block = element as? JsonObject
                            ?: continue
                        if (block["type"].primitiveContent() == "text"
                        ) {
                            val piece = block["text"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                text.append(piece)
                                onDelta(piece)
                            }
                        }
                        // Proxy poora message yahi bhej de
                        // toh tool_use bhi yahi hota hai —
                        // pehle woh gir jata tha aur
                        // stop_reason tool_use ke saath
                        // khaali jawab banta tha. Input
                        // poora object ho tabhi rakho;
                        // khaali object par delta tukde
                        // asal args banayenge.
                        if (block["type"].primitiveContent() ==
                            "tool_use" &&
                            (blockIndex in toolBlocks ||
                                toolBlocks.size <
                                BoundedRead.MAX_TOOL_CALLS)
                        ) {
                            val builder = toolBlocks
                                .getOrPut(blockIndex) {
                                    ToolBlockBuilder()
                                }
                            builder.id = block["id"]
                                .primitiveContent() ?: ""
                            builder.name = block["name"]
                                .primitiveContent() ?: ""
                            applyToolInput(
                                builder, block["input"]
                            )
                            stallGuard.progressed()
                        }
                    }
                }
                "content_block_start" -> {
                    val index = root["index"].primitiveInt() ?: 0
                    val block = root["content_block"] as? JsonObject
                    // Kuch proxy shuru wale block me hi text
                    // bhej dete hain, delta aata hi nahi.
                    if (block?.get("type").primitiveContent() == "text"
                    ) {
                        val piece = block?.get("text")
                            .primitiveContent()
                        if (!piece.isNullOrEmpty()) {
                            stallGuard.progressed()
                            text.append(piece)
                            onDelta(piece)
                        }
                    }
                    if (block?.get("type").primitiveContent() == "tool_use" &&
                        (index in toolBlocks ||
                            toolBlocks.size < BoundedRead.MAX_TOOL_CALLS)
                    ) {
                        val builder = toolBlocks.getOrPut(index) { ToolBlockBuilder() }
                        builder.id = block?.get("id").primitiveContent() ?: ""
                        builder.name = block?.get("name").primitiveContent() ?: ""
                        // Kuch server/proxy input poora object
                        // yahi bhej dete hain aur partial_json
                        // tukde aate hi nahi — pehle woh args
                        // gayab hokar tool khaali args se
                        // chal sakta tha. Khaali object asal
                        // Anthropic bhi bhejta hai; use chhodo
                        // taaki tukde hi asal args banein.
                        applyToolInput(
                            builder, block?.get("input")
                        )
                    }
                }
                "content_block_delta" -> {
                    val index = root["index"].primitiveInt() ?: 0
                    val delta = root["delta"] as? JsonObject ?: continue
                    when (delta["type"].primitiveContent()) {
                        "text_delta" -> {
                            val piece = delta["text"].primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                text.append(piece)
                                onDelta(piece)
                            }
                        }
                        "thinking_delta" -> {
                            val piece = delta["thinking"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                            }
                        }
                        "input_json_delta" -> {
                            val rawPiece = delta["partial_json"]
                            val piece = (rawPiece as?
                                JsonPrimitive)
                                ?.takeIf { it.isString }
                                ?.content
                            // partial_json shabd-tukda hi
                            // hota hai; object/suchi/ank
                            // aaye toh woh kharab maang hai
                            // — pehle woh chup-chaap girta
                            // tha aur tool khaali args se
                            // chal sakta tha.
                            val malformed = rawPiece != null &&
                                rawPiece !is JsonNull &&
                                piece == null
                            if (!piece.isNullOrEmpty() ||
                                malformed
                            ) {
                                stallGuard.progressed()
                            }
                            if ((!piece.isNullOrEmpty() ||
                                    malformed) &&
                                (index in toolBlocks ||
                                    toolBlocks.size < BoundedRead.MAX_TOOL_CALLS)
                            ) {
                                val builder = toolBlocks
                                    .getOrPut(index) {
                                        ToolBlockBuilder()
                                    }
                                // Shuru wala poora input aur
                                // tukde dono aayein toh tukde
                                // hi asal hain — dono jodkar
                                // kharab JSON mat banao.
                                if (builder.initialInput) {
                                    builder.arguments.setLength(0)
                                    builder.initialInput = false
                                    builder.argumentsInvalid =
                                        false
                                }
                                if (malformed) {
                                    builder.argumentsInvalid =
                                        true
                                } else {
                                    builder.arguments.append(piece)
                                }
                            }
                        }
                    }
                }
                "message_delta" -> {
                    (root["usage"] as? JsonObject)?.let { usage ->
                        usageInt(usage["output_tokens"])
                            ?.let { completionTokens = it }
                        // Naye server antim usage me input
                        // bhi bhejte hain; cache token uske
                        // saath bhi judenge, pehle wale
                        // cache hisaab se nahi girenge.
                        val cache = (usageInt(
                            usage["cache_creation_input_tokens"]
                        ) ?: 0) + (usageInt(
                            usage["cache_read_input_tokens"]
                        ) ?: 0)
                        if (cache > 0) cacheTokens = cache
                        usageInt(usage["input_tokens"])
                            ?.let {
                                promptTokens = it + cacheTokens
                            }
                    }
                    val delta = root["delta"] as? JsonObject
                    delta?.get("stop_reason").primitiveContent()?.let {
                        finishReason = it
                    }
                }
                "message_stop" -> sawStop = true
                "error" -> {
                    // type (overloaded_error aadi) bhi bache —
                    // usi par dobara-koshish/wajah line chalti hai.
                    val message =
                        ProviderErrorText.extract(root.toString())
                    if (!hasVisibleText(text) && toolBlocks.isEmpty()) {
                        throw ModelCallException("Server galti: $message")
                    }
                    // Asal wajah bacha rakho (sirf tool aaya
                    // ho toh neeche yahi jayegi).
                    serverError = message
                    streamCut = true
                }
            }
            if (streamCut) break
        }

        if (!sawAnyData && plainJson.isNotBlank()) {
            // Saada (bina-stream) JSON jawab:
            // content blocks + stop_reason.
            val root = try {
                json.parseToJsonElement(
                    plainJson.toString()
                ).jsonObject
            } catch (ignored: Throwable) {
                null
            }
            if (root != null) {
                sawAnyData = true
                sawStop = true
                if (root["type"].primitiveContent() == "error" ||
                    (root["error"] != null &&
                        root["error"] !is JsonNull)
                ) {
                    throw ModelCallException(
                        "Server galti: " +
                            ProviderErrorText.extract(
                                plainJson.toString()
                            )
                    )
                }
                finishReason = root["stop_reason"]
                    .primitiveContent()
                (root["usage"] as? JsonObject)?.let { usage ->
                    val input =
                        usageInt(usage["input_tokens"])
                    val cache = (usageInt(
                        usage["cache_creation_input_tokens"]
                    ) ?: 0) + (usageInt(
                        usage["cache_read_input_tokens"]
                    ) ?: 0)
                    if (input != null || cache > 0) {
                        promptTokens = (input ?: 0) + cache
                    }
                    usageInt(usage["output_tokens"])
                        ?.let { completionTokens = it }
                }
                val blocks = root["content"] as? JsonArray
                    ?: JsonArray(emptyList())
                for ((index, element) in
                    blocks.withIndex()) {
                    val block = element as? JsonObject
                        ?: continue
                    when (block["type"].primitiveContent()) {
                        "text" -> {
                            val piece = block["text"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                text.append(piece)
                                onDelta(piece)
                            }
                        }
                        "tool_use" -> {
                            if (index in toolBlocks ||
                                toolBlocks.size <
                                BoundedRead.MAX_TOOL_CALLS
                            ) {
                                val builder = toolBlocks
                                    .getOrPut(index) {
                                        ToolBlockBuilder()
                                    }
                                builder.id = block["id"]
                                    .primitiveContent() ?: ""
                                builder.name = block["name"]
                                    .primitiveContent() ?: ""
                                applyToolInput(
                                    builder, block["input"]
                                )
                            }
                        }
                    }
                }
            }
        }

        if (sawAnyData && !sawStop && finishReason == null) {
            streamCut = true
        }

        if (streamTruncated) {
            toolBlocks.clear()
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

        // Kata stream ya max_tokens par ruka jawab: tool
        // input aadha ho sakta hai. Tool chhodo; sirf tool hi
        // aaya tha toh imaandar galti (koi text stream nahi
        // hua, bulane wala dobara koshish kar sakta hai).
        // stop_reason "error" (proxy roop) par bhi tool
        // aadha ho sakta hai — pehle woh chal jata tha
        // aur khaali haal me khaali safal jawab banta tha.
        if (streamCut || finishReason == "max_tokens" ||
            finishReason == "error" ||
            finishReason == "model_context_window_exceeded") {
            val hadTools = toolBlocks.isNotEmpty()
            toolBlocks.clear()
            if (hadTools && !hasVisibleText(text)) {
                // Context seema par net ka dosh jhooth hoga.
                if (finishReason ==
                    "model_context_window_exceeded"
                ) {
                    throw ModelCallException(
                        "context_length_exceeded: baat " +
                            "bahut lambi ho gayi"
                    )
                }
                serverError?.let {
                    throw ModelCallException("Server galti: $it")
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

        // max_tokens par sirf soch aayi, asal jawab
        // bana hi nahi — khaali natije par bina-tool
        // dobara koshish bhi wahi degi. Wajah saaf do.
        if (finishReason == "max_tokens" &&
            !hasVisibleText(text) && toolBlocks.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (finishReason == "error" &&
            !hasVisibleText(text) && toolBlocks.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (finishReason == "refusal" &&
            !hasVisibleText(text) && toolBlocks.isEmpty()
        ) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        if (!cutNoteAdded && finishReason == "refusal" &&
            hasVisibleText(text)
        ) {
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // pause_turn: server ka kaam beech me ruka hai,
        // jawab pura nahi. Khaali ho toh wajah-wali line
        // (khaali-jawab wali dobara koshish bekaar hai);
        // aadha text ho toh note ke saath bacha rahe.
        if (finishReason == "pause_turn" &&
            !hasVisibleText(text) && toolBlocks.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (!cutNoteAdded && finishReason == "pause_turn" &&
            hasVisibleText(text)
        ) {
            val note = "\n\n[Jawab beech me ruk gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        if (finishReason ==
            "model_context_window_exceeded" &&
            !hasVisibleText(text) && toolBlocks.isEmpty()
        ) {
            throw ModelCallException(
                "context_length_exceeded: baat bahut " +
                    "lambi ho gayi"
            )
        }
        // Kata stream par kuch bhi na aaya ho (sirf ping/
        // kachra tukde) toh khaali "safal" jawab nahi:
        // retry/backup-key wala jaal chalega.
        if (streamCut && !hasVisibleText(text) &&
            toolBlocks.isEmpty()
        ) {
            serverError?.let {
                throw ModelCallException("Server galti: $it")
            }
            throw ModelCallException(
                "Network galti: stream beech me kat gaya"
            )
        }
        if (!sawAnyData && text.isEmpty() && toolBlocks.isEmpty()) {
            throw ModelCallException("Server se koi jawab nahi aaya — model ya URL jaancho")
        }

        return ChatResult(
            text = text.toString(),
            toolCalls = toolBlocks.values.mapIndexed { index, builder ->
                val rawArgs = builder.arguments.toString()
                    .ifBlank { "{}" }
                val valid = !builder.argumentsInvalid &&
                    validToolArgs(rawArgs)
                ToolCall(
                    id = builder.id.ifBlank {
                        "toolu_${index}_" +
                            System.nanoTime().toString(36)
                    },
                    name = builder.name,
                    argumentsJson = if (valid) rawArgs else "{}",
                    argumentsValid = valid
                )
            }.filter { it.name.isNotBlank() }.withUniqueIds(),
            finishReason = finishReason,
            promptTokens = promptTokens,
            completionTokens = completionTokens
        ).also {
            UsageRecorder.record(model, it.promptTokens, it.completionTokens)
        }
    }

    /**
     * Shuru wala tool input rakho. Poora object ho toh
     * wahi args hain (khaali object par delta tukde asal
     * args banayenge). Input object hi na ho (shabd/
     * suchi/ank) toh maang invalid nishan ke saath
     * rahegi — pehle woh chup-chaap girta tha, arguments
     * khaali rehte the aur tool "{}" se chal sakta tha
     * (OpenAI/Gemini par yeh jaal pehle se tha). Baad me
     * asal partial_json tukde aayein toh wahi jeetenge:
     * initialInput ke saath invalid nishan bhi utarta
     * hai, aur poora object dobara aaye toh bhi.
     */
    private fun applyToolInput(
        builder: ToolBlockBuilder,
        input: JsonElement?
    ) {
        when (input) {
            null, is JsonNull -> Unit
            is JsonObject -> {
                if (input.isNotEmpty() &&
                    builder.arguments.isEmpty()
                ) {
                    builder.arguments.append(input.toString())
                    builder.initialInput = true
                    builder.argumentsInvalid = false
                }
            }
            else -> {
                if (builder.arguments.isEmpty()) {
                    builder.argumentsInvalid = true
                    builder.initialInput = true
                }
            }
        }
    }

    /** Tool input poora JSON object hona chahiye; aadha
     *  partial_json kabhi nahi chalega. Khaali = bina-arg. */
    private fun validToolArgs(args: String): Boolean {
        if (args.isBlank()) return true
        return try {
            json.parseToJsonElement(args) is JsonObject
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun buildRequestBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>
    ): String {
        val systemText = messages
            .filter { it.role == "system" }
            .joinToString("\n\n") { it.content }
        val root = buildJsonObject {
            put("model", model)
            // Purane claude-3-* modelon ki output seema
            // 4096 hai — 8192 maangte hi har turn 400.
            put(
                "max_tokens",
                if (model.lowercase().startsWith("claude-3")) {
                    4096
                } else {
                    MAX_TOKENS
                }
            )
            put("stream", true)
            if (systemText.isNotBlank()) {
                // Prompt caching: system hissa har round waisa hi
                // jata hai, isliye use cache me rakho — agle rounds
                // saste aur tez padte hain.
                putJsonArray("system") {
                    addJsonObject {
                        put("type", "text")
                        put("text", systemText)
                        putJsonObject("cache_control") {
                            put("type", "ephemeral")
                        }
                    }
                }
            }
            putJsonArray("messages") {
                var index = 0
                while (index < messages.size) {
                    val message = messages[index]
                    index++
                    when (message.role) {
                        "system" -> Unit
                        "tool" -> {
                            // Anthropic niyam: ek assistant turn ke
                            // SAARE tool_result ek hi agle user
                            // message me — alag-alag bhejne par
                            // parallel tool call par 400 aata tha.
                            val results = mutableListOf(message)
                            while (index < messages.size &&
                                messages[index].role == "tool"
                            ) {
                                results.add(messages[index])
                                index++
                            }
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("content") {
                                    for (result in results) {
                                        addJsonObject {
                                            put("type", "tool_result")
                                            put(
                                                "tool_use_id",
                                                result.toolCallId ?: ""
                                            )
                                            put(
                                                "content",
                                                result.content.ifBlank {
                                                    "(khaali natija)"
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        "assistant" -> addJsonObject {
                            put("role", "assistant")
                            putJsonArray("content") {
                                if (message.content.isNotBlank()) {
                                    addJsonObject {
                                        put("type", "text")
                                        put(
                                            "text",
                                            message.content.ifBlank { "…" }
                                        )
                                    }
                                }
                                for (toolCall in message.toolCalls) {
                                    addJsonObject {
                                        put("type", "tool_use")
                                        put("id", toolCall.id)
                                        put("name", toolCall.name)
                                        // Input hamesha object:
                                        // history dusre raaste
                                        // se aayi ho aur args
                                        // suchi/shabd ho toh
                                        // har turn 400 deta tha.
                                        put(
                                            "input",
                                            try {
                                                json.parseToJsonElement(
                                                    toolCall.argumentsJson
                                                ) as? JsonObject
                                                    ?: buildJsonObject { }
                                            } catch (ignored: Throwable) {
                                                buildJsonObject { }
                                            }
                                        )
                                    }
                                }
                                if (message.content.isBlank() && message.toolCalls.isEmpty()) {
                                    addJsonObject {
                                        put("type", "text")
                                        put("text", "…")
                                    }
                                }
                            }
                        }
                        else -> addJsonObject {
                            put("role", "user")
                            if (message.imageBase64 != null) {
                                putJsonArray("content") {
                                    addJsonObject {
                                        put("type", "image")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", message.imageMime)
                                            put("data", message.imageBase64)
                                        }
                                    }
                                    addJsonObject {
                                        put("type", "text")
                                        // Khaali text block par
                                        // server 400 deta hai
                                        // (bina caption wali
                                        // tasveer) — baaki
                                        // shakhaon wala hi jaal.
                                        put(
                                            "text",
                                            message.content
                                                .ifBlank { "…" }
                                        )
                                    }
                                }
                            } else {
                                put("content", message.content.ifBlank { "…" })
                            }
                        }
                    }
                }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for ((index, tool) in tools.withIndex()) {
                        addJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put(
                                "input_schema",
                                objectToolSchema(
                                    json, tool.parametersJson
                                )
                            )
                            // Aakhri tool par cache nishan: poori
                            // tool suchi cache ho jati hai.
                            if (index == tools.lastIndex) {
                                putJsonObject("cache_control") {
                                    put("type", "ephemeral")
                                }
                            }
                        }
                    }
                }
            }
        }
        return root.toString()
    }


    private class ToolBlockBuilder {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
        var initialInput: Boolean = false
        var argumentsInvalid: Boolean = false
    }

    companion object {
        private const val MAX_TOKENS = 8192
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
