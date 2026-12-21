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
 * `pause_turn` par partial content wapas jod kar
 * seema-band continuation hota hai (streamChat dekho).
 */
class AnthropicClient : ModelClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Connection fail par OkHttp khud dobara POST
            // nahi karega — generation/token ghumav dohra
            // kharcha/login-nuksan ban sakta tha.
            .retryOnConnectionFailure(false)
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
        signal: GenerationSignal?,
        storedLoginHash: (() -> String)?,
        maxOutputTokens: Int?,
        onDelta: (String) -> Unit
    ): ChatResult = withContext(Dispatchers.IO) {
        // Turn ka khata har ant par band hoga — safal,
        // fail, cancel. Koi segment usage bhej chuka
        // ho aur phir call gire/ruke toh kharcha
        // hisaab me rahega; record ek hi baar, saare
        // segment jud kar (UsageLedger dekho). Cancel
        // par aadha jawab pura nahi banta — sirf khata
        // band hota hai, rukna waisa hi aage jata hai.
        val ledger = UsageLedger(model)
        try {
            streamChatInner(
                baseUrl, apiKey, model, messages,
                tools, ledger, signal, maxOutputTokens,
                onDelta
            )
        } finally {
            ledger.recordOnce()
        }
    }

    private suspend fun streamChatInner(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        ledger: UsageLedger,
        signal: GenerationSignal?,
        maxOutputTokens: Int?,
        onDelta: (String) -> Unit
    ): ChatResult {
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

        // pause_turn continuation: server-side tool
        // (web search aadi) ka lamba turn beech me
        // rukta hai; official raasta hai assistant ka
        // partial content waisa hi conversation me
        // wapas jod kar dobara call karna, bina naya
        // user message. Seema bandhi hai — adhiktam
        // MAX_PAUSE_CONTINUATIONS baar; uske baad
        // purana kata-note / abnormal-finish roop.
        // Har segment ka text onDelta se ek hi baar
        // jata hai (continuation aage ka hissa deta
        // hai, peeche wala dohrata nahi), tool maangein
        // judti hain, usage saari calls ka judta hai.
        val continuationContents = mutableListOf<JsonArray>()
        var continuationChars = 0L
        val mergedText = StringBuilder()
        val mergedToolCalls = mutableListOf<ToolCall>()
        // Segment milakar seema se bahar giri maangein
        // chup-chaap nahi girengi — ginati + note.
        var mergedDroppedTools = 0
        var continuations = 0
        // §454: onDelta par bhi kul 8M seema.
        // Pehle har segment apni 8M seema se UI ko
        // text deta tha aur merged budget sirf
        // save hue jawab ko kaat-ta tha — kharab
        // proxy 4 segment x 8M = 32M akshar screen
        // par bhej sakta tha, dikha aur bacha
        // jawab alag. Ab sajha ginati wala wrapper:
        // paar wala tukda kata, kata-note ek baar.
        var emittedChars = 0L
        var emittedCutNote = false
        val boundedDelta: (String) -> Unit = { piece ->
            val room = (BoundedRead
                .MAX_STREAM_TOTAL_CHARS - emittedChars)
                .coerceAtLeast(0L)
            if (piece.length <= room) {
                emittedChars += piece.length
                onDelta(piece)
            } else {
                if (room > 0) {
                    onDelta(piece.take(room.toInt()))
                    emittedChars += room
                }
                if (!emittedCutNote) {
                    emittedCutNote = true
                    onDelta(
                        "\n\n[Jawab seema se lamba " +
                            "tha — aage ka hissa " +
                            "kata gaya.]"
                    )
                }
            }
        }

        // Record yaha nahi hota: streamChat ka finally
        // khata ek hi baar band karta hai, chahe natija
        // safal ho, galti phenki jaye ya cancel aaye.
        fun mergedResult(finishReason: String?): ChatResult =
            ChatResult(
                text = mergedText.toString(),
                toolCalls = mergedToolCalls.withUniqueIds(),
                finishReason = finishReason,
                promptTokens = ledger.promptTokens,
                completionTokens = ledger.completionTokens
            )

        while (true) {
            // Cancel continuation ke beech aaye toh agli
            // call shuru hi nahi hogi; aadha jawab
            // "pura" bankar nahi jayega.
            currentCoroutineContext().ensureActive()
            val body = buildRequestBody(
                cleanModelName(model), messages, tools,
                continuationContents, maxOutputTokens
            )
            val segment = try {
                executeOnce(
                    url, key, apiKey, body, ledger, signal,
                    boundedDelta,
                    allowPauseContinuation =
                        continuations <
                            MAX_PAUSE_CONTINUATIONS,
                    priorVisibleText =
                        hasVisibleText(mergedText),
                    priorHasToolCalls =
                        mergedToolCalls.isNotEmpty()
                )
            } catch (error: ModelCallException) {
                // Continuation call gir gayi par pehle ka
                // dikha jawab / tool maang haath me hai:
                // kata stream wala hi purana bartav —
                // aadha jawab kata-note ke saath bacha
                // rahe, dohra jawab banane wala fallback
                // waise bhi nahi chal sakta tha. Kuch
                // dikha hi na ho (sirf server-side kaam
                // ruka tha) toh galti waisi hi phenko —
                // tag samet, taaki retry/backup-key
                // wala jaal pehchan sake. Cancel yaha
                // nahi phansta: woh ModelCallException
                // nahi hai, seedha upar jata hai.
                if (continuations == 0 ||
                    (!hasVisibleText(mergedText) &&
                        mergedToolCalls.isEmpty())
                ) {
                    // Pehle segment ka kaam ho chuka hai:
                    // asthaayi galti par poori maang dobara
                    // nahi ghumegi (retry jaal).
                    if (continuations > 0 &&
                        !error.generationStarted
                    ) {
                        throw ModelCallException(
                            error.message.orEmpty(),
                            generationStarted = true,
                            streamDeadlineExceeded =
                                error.streamDeadlineExceeded
                        )
                    }
                    // Kharcha streamChat ke finally me
                    // hisaab me jayega — pehle ke segment
                    // ka bhi, is gire segment ka bhi
                    // (executeOnce use khate me jod
                    // chuka hai).
                    throw error
                }
                if (hasVisibleText(mergedText)) {
                    val note = "\n\n[Jawab beech me " +
                        "ruk gaya tha — yeh pura " +
                        "jawab nahi hai.]"
                    mergedText.append(note)
                    onDelta(note)
                }
                return mergedResult("pause_turn")
            }
            // Segment ka usage executeOnce khate me
            // jod chuka hai (safal ho ya gira ho).
            // Kul seema merged par bhi: har segment ki
            // apni 32 tool / 8M seema thi, par 4 segment
            // milkar 128 maang / 32M akshar ek round me
            // de sakte the — MAX_TOOL_CALLS ka vaada
            // "ek turn me adhiktam" hai.
            val textBudget = (BoundedRead.MAX_STREAM_TOTAL_CHARS -
                mergedText.length).coerceAtLeast(0L)
            if (segment.result.text.length <= textBudget) {
                mergedText.append(segment.result.text)
            } else {
                mergedText.append(
                    segment.result.text.take(textBudget.toInt())
                )
                mergedText.append(
                    "\n\n[Jawab seema se lamba tha — " +
                        "aage ka hissa kata gaya.]"
                )
            }
            for (call in segment.result.toolCalls) {
                // Continuation wahi tool_use block
                // dohra de (ek hi id, naam aur args)
                // toh woh ek hi maang hai — do baar
                // chalana galat hoga. Alag args wali
                // do maangein dono rahengi; id takraye
                // toh withUniqueIds alag nishan dega.
                val repeated = mergedToolCalls.any {
                    it.id == call.id &&
                        it.name == call.name &&
                        it.argumentsJson ==
                            call.argumentsJson
                }
                if (repeated) continue
                if (mergedToolCalls.size >=
                    BoundedRead.MAX_TOOL_CALLS
                ) {
                    mergedDroppedTools++
                    continue
                }
                mergedToolCalls.add(call)
            }
            val partial = segment.continuationContent
            if (partial == null) {
                if (mergedDroppedTools > 0 &&
                    mergedToolCalls.isNotEmpty()
                ) {
                    val note = "\n\n[Tool maang seema (" +
                        BoundedRead.MAX_TOOL_CALLS +
                        ") se zyada aayi thi — " +
                        mergedDroppedTools +
                        " maang chhod di gayi, " +
                        "baaki chalengi.]"
                    mergedText.append(note)
                    onDelta(note)
                }
                return mergedResult(
                    segment.result.finishReason
                )
            }
            // §386: raw partial ka kul budget — kharab
            // proxy har segment me ~8M akshar ke block
            // bhej kar heap phula sakta tha. Paar ho toh
            // continuation chhodo, kata jawab imaandari se.
            continuationChars +=
                partial.toString().length
            if (continuationChars >
                BoundedRead.MAX_STREAM_TOTAL_CHARS
            ) {
                if (hasVisibleText(mergedText)) {
                    val note = "\n\n[Jawab beech me " +
                        "ruk gaya tha — yeh pura " +
                        "jawab nahi hai.]"
                    mergedText.append(note)
                    onDelta(note)
                }
                return mergedResult("pause_turn")
            }
            continuationContents.add(partial)
            continuations++
        }
        // Yaha kabhi nahi pahunchta: loop sirf
        // return / throw se nikalta hai.
        // Line sirf compiler ke type ke liye hai.
        @Suppress("UNREACHABLE_CODE")
        mergedResult(null)
    }

    /** Ek Messages API call: maang bhejo, stream
     *  padho. Galti ka roop purana hi hai — HTTP
     *  galti tag samet, network galti saaf shabd me,
     *  key har jagah se scrub. */
    private suspend fun executeOnce(
        url: String,
        key: String,
        apiKey: String,
        body: String,
        ledger: UsageLedger,
        signal: GenerationSignal?,
        onDelta: (String) -> Unit,
        allowPauseContinuation: Boolean,
        priorVisibleText: Boolean,
        priorHasToolCalls: Boolean
    ): SegmentResult {
        // Is segment ka apna khata: safal, fail ya
        // cancel — har ant par turn ke khate me ek
        // hi baar judta hai (neeche finally). Gira
        // segment usage bhej chuka ho toh uska
        // kharcha bhi hisaab me rahega.
        val segmentUsage = UsageLedger("")
        val stallGuard = StreamStallGuard(signal = signal)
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
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) try { call.cancel() } catch (ignored: Throwable) {}
            }
        try {
            return call.execute().use { response ->
                val responseBody = response.body
                    ?: throw ModelCallException("Server ne khaali jawab diya (HTTP ${response.code})")
                if (!response.isSuccessful) {
                    // 3xx par preview padhna hi nahi
                    // (sandesh use istemal nahi karta,
                    // slow-drip body turn phansa sakti
                    // thi); baaki galti-preview samay-
                    // band hai (boundedErrorPreview).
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
                    val preview = try {
                        // Server galti me isi key ko ghuma
                        // sakta hai — kataav se pehle mitao.
                        // §439: kata preview nahi —
                        // extract/retry pehchan tail me
                        // hoti hai (Gemini wala jaal).
                        scrubExactSecret(
                            rawPreview, apiKey
                        )
                    } catch (ignored: Throwable) {
                        ""
                    }
                    // Error body me usage khane hon toh
                    // segment ke khate me rakho — sirf
                    // ank niklte hain, galti ka sandesh
                    // waisa hi. Finally me segment turn
                    // ke khate me ek hi baar judta hai.
                    try {
                        var cacheSoFar = 0
                        for (usageObject in
                            errorBodyUsageObjects(rawPreview)
                        ) {
                            cacheSoFar = readUsage(
                                usageObject, segmentUsage,
                                cacheSoFar
                            )
                        }
                    } catch (ignored: Throwable) {
                        // Usage padhai fail ho toh bhi
                        // asal HTTP galti hi aage jayegi.
                    }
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
                    responseBody, segmentUsage, stallGuard,
                    onDelta,
                    allowPauseContinuation,
                    priorVisibleText,
                    priorHasToolCalls
                )
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            val message = error.message.orEmpty()
            val clean = scrubExactSecret(message, apiKey)
            val started = error.generationStarted ||
                stallGuard.generationStarted
            val deadline = error.streamDeadlineExceeded ||
                (stallGuard.overallExceeded() &&
                    "jawab nahi de raha" in message)
            if (clean == message &&
                started == error.generationStarted &&
                deadline == error.streamDeadlineExceeded
            ) {
                throw error
            }
            throw ModelCallException(clean, started, deadline)
        } catch (error: IOException) {
            // Cancel par call band hoti hai aur IOException aata
            // hai — woh network galti nahi, rukna hai.
            currentCoroutineContext().ensureActive()
            throw ModelCallException(
                "Network galti: " + scrubExactSecret(
                    cleanNetworkError(error), apiKey
                ),
                generationStarted =
                    stallGuard.generationStarted
            )
        } finally {
            ledger.addSegment(segmentUsage)
            try { cancelHandle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    private suspend fun readStream(
        body: okhttp3.ResponseBody,
        ledger: UsageLedger,
        stallGuard: StreamStallGuard,
        onDelta: (String) -> Unit,
        allowPauseContinuation: Boolean,
        priorVisibleText: Boolean,
        priorHasToolCalls: Boolean
    ): SegmentResult {
        // Pehle ke pause segment se dikha jawab / tool
        // maang haath me ho toh is segment ka khaali
        // rukna poora turn nahi girayega — aadha jawab
        // kata-note ke saath bacha rahega (streamChat
        // wala jaal). Pehli call par dono false hain,
        // bartav bilkul purana hai.
        val priorHasContent = priorVisibleText ||
            priorHasToolCalls
        val text = StringBuilder()
        // message_start me aaya text "initial" hai
        // (tool initialInput wala andaaz): kuch proxy
        // poora jawab wahi bhej kar phir aam stream
        // (content_block_start/delta) me wahi text
        // dohra dete the. Pehla asal block/delta aate
        // hi initial hata kar wahi se shuru hoga;
        // delta aaye hi na toh initial hi jawab hai.
        var initialTextLength = 0
        var initialTextPending = false
        // Initial text bubble me turant NAHI jata:
        // asal stream wahi text dohra de toh
        // dropInitialText sirf saved text saaf
        // karta tha, bubble aur fullText (dono
        // append-only) me dohra text bach jata
        // tha. Emission stream ke ant tak ruki
        // rehti hai; asal block/delta aaye toh
        // initial chup-chaap gir jata hai, na
        // aaye toh ant me ek baar dikhta hai.
        val pendingInitialDelta = StringBuilder()
        fun dropInitialText() {
            if (initialTextPending) {
                initialTextPending = false
                pendingInitialDelta.setLength(0)
                text.setLength(
                    (text.length - initialTextLength)
                        .coerceAtLeast(0)
                )
                initialTextLength = 0
            }
        }
        fun flushInitialText() {
            if (initialTextPending &&
                pendingInitialDelta.isNotEmpty()
            ) {
                onDelta(pendingInitialDelta.toString())
            }
            initialTextPending = false
            pendingInitialDelta.setLength(0)
            initialTextLength = 0
        }
        // content_block_start wala text bhi wahi
        // jaal rakhta hai: kuch proxy start me
        // poora text dekar delta me wahi dohra
        // dete hain, kuch delta hi cumulative
        // (ab-tak-ka-poora) bhejte hain. Start
        // text pending rehta hai; delta use
        // dohra raha ho toh delta dabta hai,
        // aage badhe toh sirf aage wala hissa
        // judta hai, delta alag raaste jaye toh
        // delta hi asal hai aur start girta
        // hai. Delta aaye hi na toh block band
        // hone / stream ant par start dikhta hai.
        class BlockTextState {
            var pendingStart: String? = null
            // §430: dohraaya hissa sirf ginati me —
            // pehle har delta par poora candidate
            // do baar copy hota tha (bada start text
            // + chhote delta = quadratic CPU, stream
            // thread atak jata tha). Pending ke
            // andar jagah (offset) hi kaafi hai.
            var reproducedLen = 0
            val visible = StringBuilder()
            var visibleCapped = false
        }
        // Block-text pehchan ki seema raw blockon
        // jitni hi: kharab proxy hazaaron alag index
        // bhej kar har ek ka text yaad rakhwa sakta
        // tha (8M seema ke andar bhi map + nakalein
        // phoolti thi). Seema ke baad text bina
        // pehchan ke seedha judta hai — jawab nahi
        // rukta, sirf dohra-pehchan us block par
        // nahi lagti.
        val blockTexts = mutableMapOf<Int, BlockTextState>()
        fun blockText(index: Int): BlockTextState? {
            blockTexts[index]?.let { return it }
            if (blockTexts.size >= MAX_RAW_BLOCKS) {
                return null
            }
            val state = BlockTextState()
            blockTexts[index] = state
            return state
        }
        fun emitBlockPiece(
            state: BlockTextState?,
            piece: String
        ) {
            if (piece.isEmpty()) return
            text.append(piece)
            onDelta(piece)
            if (state != null && !state.visibleCapped) {
                if (state.visible.length + piece.length >
                    MAX_BLOCK_TEXT_TRACK
                ) {
                    state.visibleCapped = true
                    state.visible.setLength(0)
                } else {
                    state.visible.append(piece)
                }
            }
        }
        fun flushPendingStart(index: Int) {
            val state = blockTexts[index] ?: return
            val pending = state.pendingStart ?: return
            state.pendingStart = null
            state.reproducedLen = 0
            emitBlockPiece(state, pending)
        }
        // Delta ka asal judne wala hissa lautata
        // hai (raw deltaText ke liye bhi wahi).
        fun acceptTextDelta(
            index: Int,
            piece: String
        ): String {
            val state = blockText(index)
            if (state == null) {
                // Seema ke baad wala block: bina
                // pehchan ke seedha jodo.
                emitBlockPiece(null, piece)
                return piece
            }
            val pending = state.pendingStart
            if (pending != null) {
                // §430: candidate banaye bina offset
                // se milan — teenon raaste pehle
                // jaise hi hain (dohra raha hai /
                // aage badh gaya / alag raasta).
                val offset = state.reproducedLen
                val remaining = pending.length - offset
                return when {
                    piece.length <= remaining &&
                        pending.regionMatches(
                            offset, piece, 0, piece.length
                        ) -> {
                        state.reproducedLen =
                            offset + piece.length
                        if (state.reproducedLen ==
                            pending.length
                        ) {
                            state.pendingStart = null
                            state.reproducedLen = 0
                            emitBlockPiece(state, pending)
                        }
                        ""
                    }
                    piece.length > remaining &&
                        piece.startsWith(
                            pending.substring(offset)
                        ) -> {
                        state.pendingStart = null
                        state.reproducedLen = 0
                        emitBlockPiece(state, pending)
                        val excess =
                            piece.substring(remaining)
                        emitBlockPiece(state, excess)
                        excess
                    }
                    else -> {
                        // Delta alag raaste gaya:
                        // delta stream hi asal hai.
                        // Candidate sirf yahi ek baar
                        // banta hai.
                        state.pendingStart = null
                        state.reproducedLen = 0
                        val candidate =
                            pending.substring(0, offset) +
                                piece
                        emitBlockPiece(state, candidate)
                        candidate
                    }
                }
            }
            // Cumulative delta: ab-tak-ka-poora
            // phir se aaya ho toh sirf naya
            // hissa judega, poora dohra nahi.
            if (!state.visibleCapped &&
                state.visible.isNotEmpty() &&
                piece.length >= state.visible.length &&
                piece.startsWith(state.visible.toString())
            ) {
                val excess =
                    piece.substring(state.visible.length)
                emitBlockPiece(state, excess)
                return excess
            }
            emitBlockPiece(state, piece)
            return piece
        }
        val toolBlocks = linkedMapOf<Int, ToolBlockBuilder>()
        // MAX_TOOL_CALLS seema se bahar giri maangein
        // chup-chaap nahi girengi — khana-pehchan se
        // ginati (ek hi block ke tukde dobara nahi
        // ginenge), ant me imaandar note.
        val droppedToolKeys = mutableSetOf<Int>()
        // Kachche content block waisi hi bacha rakho:
        // pause_turn par yahi partial content server
        // ko wapas jata hai. Sirf text/tool_use nahi —
        // server_tool_use, web_search_tool_result,
        // thinking (signature samet) aur ajnabi block
        // bhi, warna wapas bheja content adhura hoga
        // aur server ya toh 400 dega ya kaam dohraega.
        // Continuation band ho (allowPauseContinuation
        // false) toh yeh nakal jama hi nahi hoti —
        // text/thinking/tool-json/citation/base ki
        // dusri copy 8M seema ke andar bhi memory
        // dugni karti thi, aur uska ekmatra istemal
        // continuation hi hai. Khana phir bhi banta
        // hai (seema MAX_RAW_BLOCKS) taaki band hue
        // block ki pehchan (stopped) aur index-dohra
        // wala jaal waisa hi chale.
        val rawBlocks = linkedMapOf<Int, RawBlockBuilder>()
        var rawOverflow = false
        // Ek hi index dobara istemal ho (block band hone
        // ke baad naya start, ya alag tool id) toh naya
        // khana: pehle dusri maang ke id/naam pehli par
        // chadh jate the par arguments/initialInput
        // pehli ke hi rehte the — mili-juli kharab maang
        // chal sakti thi. Delta asal (active) khane me
        // jayega, purana khana waisa hi bacha rahega.
        val activeRawKey = mutableMapOf<Int, Int>()
        val activeToolKey = mutableMapOf<Int, Int>()
        fun rawKey(index: Int): Int =
            activeRawKey[index] ?: index
        fun toolKey(index: Int): Int =
            activeToolKey[index] ?: index
        fun rawBlock(index: Int): RawBlockBuilder? {
            val key = rawKey(index)
            if (key == Int.MIN_VALUE) {
                rawOverflow = true
                return null
            }
            rawBlocks[key]?.let { return it }
            if (rawBlocks.size >= MAX_RAW_BLOCKS) {
                rawOverflow = true
                return null
            }
            val builder = RawBlockBuilder()
            rawBlocks[key] = builder
            return builder
        }
        fun beginBlock(index: Int, block: JsonObject?) {
            val raw = rawBlocks[rawKey(index)]
            val tool = toolBlocks[toolKey(index)]
            val newId = block?.get("id")
                .primitiveContent()
            val reused = raw?.stopped == true ||
                tool?.stopped == true ||
                (tool != null && tool.id.isNotBlank() &&
                    !newId.isNullOrBlank() &&
                    tool.id != newId)
            if (!reused) return
            // §415: text-state bhi taaza khana — pehle
            // raw/tool naya banta tha par blockTexts
            // me purane block ka visible bacha rehta
            // tha; naye block ka pehla delta purane
            // text se shuru ho toh cumulative jaanch
            // use dohra maan kar shuru hissa kaat
            // deti thi. Pending pehle flush, phir saaf.
            flushPendingStart(index)
            // Sirf pehle se yaad wala khana taaza karo;
            // naya khana seema ke bahar nahi banege.
            if (blockTexts.containsKey(index)) {
                blockTexts[index] = BlockTextState()
            }
            activeRawKey[index] =
                if (rawBlocks.size < MAX_RAW_BLOCKS) {
                    (rawBlocks.keys.maxOrNull() ?: -1) + 1
                } else {
                    Int.MIN_VALUE
                }
            activeToolKey[index] =
                (toolBlocks.keys.maxOrNull() ?: -1) + 1
        }
        fun toolBuilder(index: Int): ToolBlockBuilder? {
            val key = toolKey(index)
            toolBlocks[key]?.let { return it }
            if (toolBlocks.size >=
                BoundedRead.MAX_TOOL_CALLS
            ) {
                droppedToolKeys.add(key)
                return null
            }
            val builder = ToolBlockBuilder()
            toolBlocks[key] = builder
            return builder
        }
        var finishReason: String? = null
        // Cache token alag rakho: antim usage me sirf
        // input_tokens aaye toh pehle ginay cache token
        // hisaab se gir jate the.
        var cacheTokens = 0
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
        // Slow-drip jaal bulane wale ka hai.
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                BoundedRead.line(source, BoundedRead.MAX_STREAM_LINE_BYTES)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (hasVisibleText(text) ||
                    toolBlocks.isNotEmpty() ||
                    priorHasContent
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
                    toolBlocks.isNotEmpty() ||
                    priorHasContent
                ) {
                    streamCut = true
                    break
                }
                throw ModelCallException(
                    "Server jawab nahi de raha — stream rok diya gaya"
                )
            }
            // +1 newline ka: khaali/CR linein bina
            // ginati ke flood karke kul seema paar
            // kar jati thi (line lambai 0 rehti thi).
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
            sawAnyData = true

            val root = try {
                if (jsonTooDeep(data)) {
                    throw IllegalStateException("teh")
                }
                json.parseToJsonElement(data).jsonObject
            } catch (ignored: Throwable) {
                continue
            }

            // Ping sirf zinda-nishan hai: lambi soch uske
            // sahare stall jaal se bachegi, par kaam-shuru
            // nahi ginna jayega. Baaki har event kaam
            // shuru ka nishan hai.
            if (root["type"].primitiveContent() == "ping") {
                stallGuard.alive()
            } else {
                stallGuard.markStarted()
            }
            when (root["type"].primitiveContent()) {
                "message_start" -> {
                    // Cache se padhe/likhe token bhi
                    // prompt ka hissa hain (readUsage).
                    cacheTokens = readUsage(
                        (root["message"] as? JsonObject)
                            ?.get("usage") as? JsonObject,
                        ledger, cacheTokens
                    )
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
                        beginBlock(blockIndex, block)
                        // Continuation band ho toh kachchi
                        // nakal jama hi mat karo (neeche
                        // rawBlocks wali tippani dekho).
                        if (allowPauseContinuation) {
                            rawBlock(blockIndex)
                                ?.mergeBase(block)
                        } else {
                            rawBlock(blockIndex)
                        }
                        if (block["type"].primitiveContent() == "text"
                        ) {
                            val piece = block["text"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                text.append(piece)
                                initialTextLength += piece.length
                                initialTextPending = true
                                pendingInitialDelta
                                    .append(piece)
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
                            "tool_use"
                        ) {
                            val builder =
                                toolBuilder(blockIndex)
                                    ?: continue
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
                    if (index < 0) continue
                    val block = root["content_block"] as? JsonObject
                    beginBlock(index, block)
                    if (block != null) {
                        if (allowPauseContinuation) {
                            rawBlock(index)?.mergeBase(block)
                        } else {
                            rawBlock(index)
                        }
                    }
                    // Kuch proxy shuru wale block me hi text
                    // bhej dete hain, delta aata hi nahi.
                    if (block?.get("type").primitiveContent() == "text"
                    ) {
                        // Asal block shuru: message_start
                        // wala initial ab badla jayega,
                        // dohra nahi judega.
                        dropInitialText()
                        val piece = block?.get("text")
                            .primitiveContent()
                        if (!piece.isNullOrEmpty()) {
                            stallGuard.progressed()
                            // Pending rakho: delta
                            // wahi dohra de toh dohra
                            // nahi judega (acceptTextDelta).
                            // Seema ke baad wala block
                            // yaad nahi rakha ja sakta —
                            // text abhi dikha do, gayab
                            // na ho.
                            flushPendingStart(index)
                            val state = blockText(index)
                            if (state != null) {
                                state.pendingStart = piece
                            } else {
                                emitBlockPiece(null, piece)
                            }
                        }
                    }
                    if (block?.get("type").primitiveContent() == "tool_use"
                    ) {
                        val builder = toolBuilder(index)
                        builder?.id = block?.get("id").primitiveContent() ?: ""
                        builder?.name = block?.get("name").primitiveContent() ?: ""
                        // Kuch server/proxy input poora object
                        // yahi bhej dete hain aur partial_json
                        // tukde aate hi nahi — pehle woh args
                        // gayab hokar tool khaali args se
                        // chal sakta tha. Khaali object asal
                        // Anthropic bhi bhejta hai; use chhodo
                        // taaki tukde hi asal args banein.
                        if (builder != null) {
                            applyToolInput(
                                builder, block?.get("input")
                            )
                        }
                    }
                }
                "content_block_delta" -> {
                    val index = root["index"].primitiveInt() ?: 0
                    if (index < 0) continue
                    val delta = root["delta"] as? JsonObject ?: continue
                    when (delta["type"].primitiveContent()) {
                        "text_delta" -> {
                            // Pehla delta bhi initial ko
                            // badalta hai (block_start bina
                            // text ke aaya ho toh bhi).
                            dropInitialText()
                            val piece = delta["text"].primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                val accepted =
                                    acceptTextDelta(index, piece)
                                rawBlock(index)?.let {
                                    if (it.type.isEmpty()) {
                                        it.type = "text"
                                    }
                                    if (allowPauseContinuation) {
                                        it.deltaText
                                            .append(accepted)
                                    }
                                }
                            }
                        }
                        "thinking_delta" -> {
                            val piece = delta["thinking"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                rawBlock(index)?.let {
                                    if (it.type.isEmpty()) {
                                        it.type = "thinking"
                                    }
                                    if (allowPauseContinuation) {
                                        it.deltaText.append(piece)
                                    }
                                }
                            }
                        }
                        "signature_delta" -> {
                            // Thinking block ki mohar:
                            // wapas bhejte waqt waisi hi
                            // chahiye, warna server 400
                            // deta hai.
                            val piece = delta["signature"]
                                .primitiveContent()
                            if (!piece.isNullOrEmpty()) {
                                stallGuard.progressed()
                                rawBlock(index)?.let {
                                    if (it.type.isEmpty()) {
                                        it.type = "thinking"
                                    }
                                    if (allowPauseContinuation) {
                                        it.signature = piece
                                    }
                                }
                            }
                        }
                        "citations_delta" -> {
                            val citation =
                                delta["citation"]
                            if (citation != null &&
                                citation !is JsonNull
                            ) {
                                stallGuard.progressed()
                                if (allowPauseContinuation) {
                                    rawBlock(index)?.let { raw ->
                                        // Citation ginati
                                        // seema-band: chhote
                                        // citation lakhon
                                        // bhej kar suchi
                                        // phulayi ja sakti
                                        // thi. Seema paar
                                        // ho toh kachcha
                                        // content adhura —
                                        // continuation band,
                                        // kata-note raasta.
                                        if (raw.citations.size >=
                                            MAX_CITATIONS_PER_BLOCK
                                        ) {
                                            raw.deltaInvalid =
                                                true
                                        } else {
                                            raw.citations
                                                .add(citation)
                                        }
                                    }
                                } else {
                                    rawBlock(index)
                                }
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
                            // Kachcha tukda tool-seema se
                            // alag bacha rakho — pause par
                            // tool input waisa hi wapas
                            // jayega. Kharab tukda
                            // continuation rokega
                            // (buildRawContent dekho).
                            if (!piece.isNullOrEmpty() ||
                                malformed
                            ) {
                                rawBlock(index)?.let { raw ->
                                    if (allowPauseContinuation) {
                                        if (malformed) {
                                            raw.deltaInvalid =
                                                true
                                        } else if (piece != null) {
                                            raw.hasPartialJson =
                                                true
                                            raw.partialJson
                                                .append(piece)
                                        }
                                    }
                                }
                            }
                            val builder = if (
                                !piece.isNullOrEmpty() ||
                                malformed
                            ) {
                                toolBuilder(index)
                            } else {
                                null
                            }
                            if (builder != null) {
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
                        else -> {
                            // Ajnabi delta tukda: kachcha
                            // block pura nahi ban sakta,
                            // isliye is turn par
                            // continuation nahi hoga —
                            // purana kata-note raasta.
                            if (allowPauseContinuation) {
                                rawBlock(index)
                                    ?.deltaInvalid = true
                            } else {
                                rawBlock(index)
                            }
                        }
                    }
                }
                "content_block_stop" -> {
                    val index =
                        root["index"].primitiveInt() ?: 0
                    if (index < 0) continue
                    flushPendingStart(index)
                    rawBlocks[rawKey(index)]?.stopped = true
                    toolBlocks[toolKey(index)]?.stopped = true
                }
                "message_delta" -> {
                    // Naye server antim usage me input
                    // bhi bhejte hain; cache token uske
                    // saath bhi judenge, pehle wale
                    // cache hisaab se nahi girenge.
                    cacheTokens = readUsage(
                        root["usage"] as? JsonObject,
                        ledger, cacheTokens
                    )
                    val delta = root["delta"] as? JsonObject
                    delta?.get("stop_reason").primitiveContent()?.let {
                        finishReason = it
                    }
                }
                "message_stop" -> sawStop = true
                "error" -> {
                    // Error ke saath usage aaya ho toh
                    // khata me pehle rakho — phenke jaane
                    // par bhi kharcha hisaab me rahega.
                    cacheTokens = readUsage(
                        (root["usage"] as? JsonObject)
                            ?: ((root["message"]
                                as? JsonObject)
                                ?.get("usage")
                                as? JsonObject),
                        ledger, cacheTokens
                    )
                    // type (overloaded_error aadi) bhi bache —
                    // usi par dobara-koshish/wajah line chalti hai.
                    val message =
                        ProviderErrorText.extract(root.toString())
                    if (!hasVisibleText(text) &&
                        toolBlocks.isEmpty() &&
                        !priorHasContent
                    ) {
                        throw ModelCallException("Server galti: $message")
                    }
                    // Asal wajah bacha rakho (sirf tool aaya
                    // ho toh neeche yahi jayegi).
                    serverError = message
                    streamCut = true
                }
            }
            // message_stop antim nishan hai — uske
            // baad aaya text/tool/error is jawab ka
            // hissa nahi. Pehle loop EOF/[DONE] tak
            // chalta rehta tha: server connection
            // khula rakhe toh jawab pura hone par bhi
            // stream atki rehti thi, aur baad wala
            // tukda jawab me ghus sakta tha.
            // stop_reason (message_delta) bhi antim
            // hai: us event ka usage upar padha ja
            // chuka hai aur tool block usse pehle
            // band ho chuke hote hain, isliye
            // message_stop ka intezaar kiye bina
            // yahi ruk jao — proxy message_stop
            // bheje hi na aur connection khula rakhe
            // toh pura jawab atka rehta tha.
            if (streamCut || sawStop ||
                !finishReason.isNullOrBlank()
            ) break
        }

        if (!sawAnyData && plainJson.isNotBlank()) {
            // Saada (bina-stream) JSON jawab:
            // content blocks + stop_reason.
            // Teh seema paar = parse fail wala
            // bartav (root null, neeche imaandar
            // "koi jawab nahi"): gehra JSON parse
            // recursion stack gira sakta tha.
            val root = try {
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
            if (root != null) {
                sawAnyData = true
                sawStop = true
                // Usage galti se PEHLE: galti wale
                // jawab me bhi usage ho toh kharcha
                // hisaab me rahe.
                cacheTokens = readUsage(
                    root["usage"] as? JsonObject,
                    ledger, cacheTokens
                )
                if (root["type"].primitiveContent() == "error" ||
                    (root["error"] != null &&
                        root["error"] !is JsonNull)
                ) {
                    if (!priorHasContent) {
                        throw ModelCallException(
                            "Server galti: " +
                                ProviderErrorText.extract(
                                    plainJson.toString()
                                )
                        )
                    }
                    // Pehle ka dikha jawab haath me
                    // hai: kata stream wala bartav,
                    // neeche kata-note lagega.
                    serverError = ProviderErrorText
                        .extract(plainJson.toString())
                    streamCut = true
                }
                finishReason = root["stop_reason"]
                    .primitiveContent()
                val blocks = root["content"] as? JsonArray
                    ?: JsonArray(emptyList())
                for ((index, element) in
                    blocks.withIndex()) {
                    val block = element as? JsonObject
                        ?: continue
                    beginBlock(index, block)
                    if (allowPauseContinuation) {
                        rawBlock(index)?.mergeBase(block)
                    } else {
                        rawBlock(index)
                    }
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
                            val builder = toolBuilder(index)
                            if (builder != null) {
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

        // Ruka hua initial / block-start text ab
        // ek baar dikhega — asal stream ne use
        // dohra nahi diya, yahi jawab hai. Kata
        // note iske baad lagega, kram sahi rahega.
        flushInitialText()
        for (index in blockTexts.keys.toList()) {
            flushPendingStart(index)
        }

        if (sawAnyData && !sawStop && finishReason == null) {
            streamCut = true
        }

        // pause_turn continuation tabhi hoga jab seema
        // bachi ho, stream kata/truncated na ho, aur
        // kachcha partial content pura ban sake
        // (buildRawContent). Warna neeche purana
        // kata-note / abnormal-finish roop hi chalega
        // — aadha-adhura content server ko wapas
        // bhejkar 400 ya dohra kaam nahi karwana.
        val continuationContent =
            if (allowPauseContinuation &&
                finishReason == "pause_turn" &&
                !streamCut && !streamTruncated &&
                !rawOverflow
            ) {
                buildRawContent(rawBlocks)
            } else {
                null
            }
        val willContinue = continuationContent != null

        if (streamTruncated) {
            toolBlocks.clear()
            if (hasVisibleText(text) || priorVisibleText) {
                val note = "\n\n[Jawab bahut lamba ho gaya tha, isliye yahi rok diya gaya.]"
                text.append(note)
                onDelta(note)
                cutNoteAdded = true
            } else if (!priorHasToolCalls) {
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
            if (hadTools && !hasVisibleText(text) &&
                !priorHasContent
            ) {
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
            if (!cutNoteAdded &&
                (hasVisibleText(text) || priorVisibleText)
            ) {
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
            !hasVisibleText(text) && toolBlocks.isEmpty() &&
            !priorHasContent
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (finishReason == "error" &&
            !hasVisibleText(text) && toolBlocks.isEmpty() &&
            !priorHasContent
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (finishReason == "refusal" &&
            !hasVisibleText(text) && toolBlocks.isEmpty() &&
            !priorHasContent
        ) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        if (!cutNoteAdded && finishReason == "refusal" &&
            (hasVisibleText(text) || priorVisibleText)
        ) {
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // pause_turn: continuation ho raha ho toh na
        // note, na galti — agla segment jawab pura
        // karega. Continuation na ho sake (seema
        // khatm, kata stream, ya kachcha content
        // adhura) toh purana roop: khaali ho toh
        // wajah-wali line (khaali-jawab wali dobara
        // koshish bekaar hai); aadha text ho toh
        // note ke saath bacha rahe. Sirf tool maang
        // aayi ho toh woh waisi hi jayegi, pehle jaisi.
        if (!willContinue &&
            finishReason == "pause_turn" &&
            !hasVisibleText(text) && toolBlocks.isEmpty() &&
            !priorHasContent
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (!willContinue && !cutNoteAdded &&
            finishReason == "pause_turn" &&
            (hasVisibleText(text) || priorVisibleText)
        ) {
            val note = "\n\n[Jawab beech me ruk gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        if (finishReason ==
            "model_context_window_exceeded" &&
            !hasVisibleText(text) && toolBlocks.isEmpty() &&
            !priorHasContent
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
            toolBlocks.isEmpty() && !priorHasContent
        ) {
            serverError?.let {
                throw ModelCallException("Server galti: $it")
            }
            throw ModelCallException(
                "Network galti: stream beech me kat gaya"
            )
        }
        if (!sawAnyData && text.isEmpty() && toolBlocks.isEmpty()) {
            if (priorVisibleText && !cutNoteAdded) {
                // Continuation par server ne kuch bheja
                // hi nahi; pehle ka aadha jawab note ke
                // saath bacha rahe.
                val note = "\n\n[Jawab beech me kat " +
                    "gaya tha — yeh pura jawab nahi hai.]"
                text.append(note)
                onDelta(note)
                cutNoteAdded = true
            } else if (!priorHasContent) {
                throw ModelCallException("Server se koi jawab nahi aaya — model ya URL jaancho")
            }
        }

        // Seema se zyada tool maang giri ho aur bachi
        // maangein chalengi toh imaandar note; finish
        // aam hi rahega taaki bachi maang na ruke.
        if (droppedToolKeys.isNotEmpty() &&
            toolBlocks.isNotEmpty()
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
            finishReason.isNullOrBlank()
        ) {
            finishReason = "error"
        }

        // Usage yaha record nahi hota: executeOnce
        // segment ka khata turn ke khate me jodta hai
        // aur streamChat saare segment jod kar ek
        // baar record karta hai, warna har
        // continuation alag ginati ban jati aur kul
        // hisaab bikharta. Segment gira ho tab bhi
        // wahi judav hota hai (finally).
        return SegmentResult(
            result = ChatResult(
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
                        argumentsValid = valid,
                        // Server di id hai toh nishan
                        // rakho (Gemini/ChatGPT wala
                        // niyam) — withUniqueIds wahi
                        // id dohra aane par dusri
                        // maang chalane nahi dega.
                        idFromServer = builder.id.isNotBlank()
                    )
                }.filter { it.name.isNotBlank() }.withUniqueIds(),
                finishReason = finishReason,
                promptTokens = ledger.promptTokens,
                completionTokens = ledger.completionTokens
            ),
            continuationContent = continuationContent
        )
    }

    /**
     * Usage dabba segment ke khate me rakho, taaza
     * cache ginati wapas do. Cache se padhe/likhe
     * token prompt ka hissa hain; antim usage me
     * sirf input aaye toh pehle ginay cache token
     * hisaab se nahi girenge, aur sirf cache aaye
     * toh pehle wala prompt (input samet) cache
     * bhar se nahi badlega. Sirf total_tokens aaye
     * (kuch proxy) toh kul alag khane me judta hai,
     * bantwara andaaz se nahi banta (UsageLedger).
     * Ulti ginati kachra hai, khaali maano.
     */
    private fun readUsage(
        usage: JsonObject?,
        ledger: UsageLedger,
        cacheSoFar: Int
    ): Int {
        if (usage == null) return cacheSoFar
        fun count(name: String): Int? =
            usageInt(usage[name])?.takeIf { it >= 0 }
        // §447: jod hadd par atke, lapte nahi —
        // banayi/proxy ginati Int.MAX ke paas ho toh
        // cache/prompt jod negative hokar hisaab se
        // gir jata tha (UsageLedger wala hi niyam).
        fun satAdd(a: Int, b: Int): Int =
            (a.toLong() + b.toLong())
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        val cache = satAdd(
            count("cache_creation_input_tokens") ?: 0,
            count("cache_read_input_tokens") ?: 0
        )
        val cacheTokens =
            if (cache > 0) cache else cacheSoFar
        val input = count("input_tokens")
        if (input != null ||
            (cache > 0 && ledger.promptTokens == null)
        ) {
            ledger.promptTokens =
                satAdd(input ?: 0, cacheTokens)
        }
        count("output_tokens")?.let {
            ledger.completionTokens = it
        }
        count("total_tokens")?.let {
            ledger.totalTokens = it
        }
        return cacheTokens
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

    private fun buildRequestBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        continuationContents: List<JsonArray> =
            emptyList(),
        maxOutputTokens: Int? = null
    ): String {
        val systemText = messages
            .filter { it.role == "system" }
            .joinToString("\n\n") { it.content }
        // Purane claude-3-* modelon ki output seema
        // 4096 hai — 8192 maangte hi har turn 400.
        val modelMaxTokens =
            if (model.lowercase().startsWith("claude-3")) {
                4096
            } else {
                MAX_TOKENS
            }
        val root = buildJsonObject {
            put("model", model)
            // Aux seema (§413a) model ki seema se
            // chhoti ho toh wahi, badi ho toh model
            // ki apni seema hi rahegi.
            put(
                "max_tokens",
                minOf(
                    modelMaxTokens,
                    maxOutputTokens ?: modelMaxTokens
                )
            )
            put("stream", true)
            if (systemText.isNotBlank()) {
                // Prompt caching: system hissa har round waisa hi
                // jata hai, isliye use cache me rakho — agle rounds
                // saste aur tez padte hain.
                // §486: mood kinare par kaato — mood har
                // jawab ke tag se badal sakta hai, aur
                // poora system ek cached dabba ho toh ek
                // mood-flip par ~21k akshar ki persona
                // samet sab par dobara cache-write
                // premium lagta tha. Pehla (sthir) hissa
                // cached, mood ke baad wala bina cache;
                // kram/shabd hu-ba-hu. Kinara na mile
                // (subagent/isolated) toh purana ek dabba.
                val moodAt = systemText.indexOf(
                    "\n\nTumhara abhi ka mood:"
                )
                putJsonArray("system") {
                    if (moodAt > 0) {
                        addJsonObject {
                            put("type", "text")
                            put(
                                "text",
                                systemText.substring(0, moodAt)
                            )
                            putJsonObject("cache_control") {
                                put("type", "ephemeral")
                            }
                        }
                        addJsonObject {
                            put("type", "text")
                            put(
                                "text",
                                systemText.substring(moodAt)
                            )
                        }
                    } else {
                        addJsonObject {
                            put("type", "text")
                            put("text", systemText)
                            putJsonObject("cache_control") {
                                put("type", "ephemeral")
                            }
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
                if (continuationContents.isNotEmpty()) {
                    // pause_turn continuation: assistant
                    // ka partial content waisa hi wapas,
                    // naya user message nahi — server
                    // wahi se aage badhta hai. Saare
                    // ruke segment ek hi assistant turn
                    // ke hisse hain, isliye ek hi message
                    // me kram se jude hain (lagataar
                    // assistant message par kuch proxy
                    // 400 dete hain).
                    addJsonObject {
                        put("role", "assistant")
                        put(
                            "content",
                            JsonArray(
                                continuationContents
                                    .flatten()
                            )
                        )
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


    /**
     * Kachche blockon se wapas bhejne layak partial
     * content banao. Kuch bhi adhura/kharab ho toh
     * null — continuation nahi hoga, purana
     * kata-note raasta chalega. Aadha content bhejkar
     * server se 400 lena ya server-side kaam dohra
     * karwana dono se bura hai.
     */
    private fun buildRawContent(
        rawBlocks: Map<Int, RawBlockBuilder>
    ): JsonArray? {
        if (rawBlocks.isEmpty()) return null
        val out = mutableListOf<JsonElement>()
        for (raw in rawBlocks.entries
            .sortedBy { it.key }.map { it.value }
        ) {
            if (raw.deltaInvalid) return null
            val base = raw.base
            val type = raw.type.ifEmpty {
                base?.get("type").primitiveContent() ?: ""
            }
            if (type.isEmpty()) return null
            val fields =
                LinkedHashMap<String, JsonElement>()
            if (base != null) fields.putAll(base)
            fields["type"] = JsonPrimitive(type)
            when (type) {
                "text" -> {
                    val baseText = base?.get("text")
                        .primitiveContent() ?: ""
                    val delta = raw.deltaText.toString()
                    // Kuch proxy delta me poora text
                    // phir se bhej dete hain (base se
                    // shuru) — base+delta jodne par
                    // wahi hissa dohra ho jata tha.
                    val full = if (baseText.isNotEmpty() &&
                        delta.startsWith(baseText)
                    ) {
                        delta
                    } else {
                        baseText + delta
                    }
                    // Khaali text block wapas bhejne par
                    // server 400 deta hai; chhod do.
                    if (full.isEmpty()) continue
                    fields["text"] = JsonPrimitive(full)
                    if (raw.citations.isNotEmpty()) {
                        val old = (base?.get("citations")
                            as? JsonArray)?.toList()
                            ?: emptyList()
                        fields["citations"] =
                            JsonArray(old + raw.citations)
                    }
                }
                "thinking" -> {
                    val baseText = base?.get("thinking")
                        .primitiveContent() ?: ""
                    val delta = raw.deltaText.toString()
                    // Text wala hi jaal: delta poora
                    // thinking phir se laaye (base se
                    // shuru) toh dohra nahi jodega.
                    val full = if (baseText.isNotEmpty() &&
                        delta.startsWith(baseText)
                    ) {
                        delta
                    } else {
                        baseText + delta
                    }
                    val signature = raw.signature
                        ?: base?.get("signature")
                            .primitiveContent()
                    // Mohar (signature) bina thinking
                    // block wapas bheja toh server 400
                    // deta hai — continuation chhodo.
                    if (signature.isNullOrEmpty()) {
                        return null
                    }
                    fields["thinking"] =
                        JsonPrimitive(full)
                    fields["signature"] =
                        JsonPrimitive(signature)
                }
                "tool_use", "server_tool_use" -> {
                    val id = base?.get("id")
                        .primitiveContent()
                    val name = base?.get("name")
                        .primitiveContent()
                    if (id.isNullOrEmpty() ||
                        name.isNullOrEmpty()
                    ) {
                        return null
                    }
                    if (raw.hasPartialJson) {
                        // Tukde jud kar poora object
                        // banna chahiye; aadha JSON
                        // wapas bhejna matlab kharab
                        // maang — continuation chhodo.
                        val parsed = try {
                            json.parseToJsonElement(
                                raw.partialJson.toString()
                            )
                        } catch (ignored: Throwable) {
                            null
                        }
                        if (parsed !is JsonObject) {
                            return null
                        }
                        fields["input"] = parsed
                    } else {
                        when (val input =
                            base?.get("input")) {
                            null, is JsonNull ->
                                fields["input"] =
                                    buildJsonObject { }
                            is JsonObject ->
                                fields["input"] = input
                            else -> return null
                        }
                    }
                }
                else -> {
                    // web_search_tool_result,
                    // redacted_thinking aur ajnabi
                    // block: base waisa hi wapas.
                    // Base hi na ho, ya us par samajh
                    // na aaya delta aaya ho, toh
                    // content adhura hai.
                    if (base == null) return null
                    if (raw.deltaText.isNotEmpty() ||
                        raw.hasPartialJson ||
                        raw.citations.isNotEmpty() ||
                        raw.signature != null
                    ) {
                        return null
                    }
                }
            }
            out.add(JsonObject(fields))
        }
        if (out.isEmpty()) return null
        return JsonArray(out)
    }

    /** Ek segment ka natija + pause par wapas
     *  bhejne wala partial content (null = is
     *  segment ke baad continuation nahi hoga). */
    private class SegmentResult(
        val result: ChatResult,
        val continuationContent: JsonArray?
    )

    /**
     * Ek kachcha content block: shuru wala block
     * (base) + baad ke delta tukde. message_start
     * me poora block aur content_block_start me
     * khaali roop dono aayein (proxy andaaz) toh
     * bhara hissa khaali se nahi mitta.
     */
    private class RawBlockBuilder {
        var type: String = ""
        var base: JsonObject? = null
        val deltaText = StringBuilder()
        val partialJson = StringBuilder()
        var hasPartialJson: Boolean = false
        var signature: String? = null
        val citations = mutableListOf<JsonElement>()
        var deltaInvalid: Boolean = false
        var stopped: Boolean = false

        fun mergeBase(block: JsonObject) {
            val blockType = block["type"]
                .primitiveContent() ?: ""
            if (type.isEmpty()) {
                type = blockType
            } else if (blockType.isNotEmpty() &&
                blockType != type
            ) {
                // Ek hi index par do alag prakar:
                // kachche par bharosa nahi.
                deltaInvalid = true
            }
            val old = base
            if (old == null) {
                base = block
                return
            }
            val merged =
                LinkedHashMap<String, JsonElement>(old)
            for ((key, value) in block) {
                if (value is JsonNull) continue
                val oldValue = merged[key]
                if ((key == "text" ||
                        key == "thinking" ||
                        key == "id" || key == "name") &&
                    value.primitiveContent()
                        .isNullOrEmpty() &&
                    !oldValue.primitiveContent()
                        .isNullOrEmpty()
                ) {
                    continue
                }
                if (key == "input" &&
                    value is JsonObject &&
                    value.isEmpty() &&
                    oldValue is JsonObject &&
                    oldValue.isNotEmpty()
                ) {
                    continue
                }
                merged[key] = value
            }
            base = JsonObject(merged)
        }
    }

    private class ToolBlockBuilder {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
        var initialInput: Boolean = false
        var argumentsInvalid: Boolean = false
        var stopped: Boolean = false
    }

    companion object {
        private const val MAX_TOKENS = 8192
        // pause_turn continuation ki seema: isse
        // zyada ruke toh kata-note ke saath imaandar
        // rukna, bina seema call nahi.
        private const val MAX_PAUSE_CONTINUATIONS = 3
        // Kachche blockon ki seema: isse zyada block
        // aayein toh continuation nahi hoga (memory
        // bandhi rahe, purana kata-note raasta).
        private const val MAX_RAW_BLOCKS = 128
        // Ek block par citation ki seema: paar ho
        // toh continuation nahi hoga (upar dekho).
        private const val MAX_CITATIONS_PER_BLOCK = 128
        // Cumulative-delta pehchan ke liye block
        // text yaad rakhne ki seema; paar ho toh
        // pehchan band, aam jod chalta rahega.
        private const val MAX_BLOCK_TEXT_TRACK = 262_144
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
