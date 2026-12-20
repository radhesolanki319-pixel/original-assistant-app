// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.PromptFence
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Ek chat message — model ko bhejne ke liye. */
data class ChatMessage(
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    /** User ki bheji tasveer (sirf chalu turn; history me nahi rakhi jati). */
    val imageBase64: String? = null,
    val imageMime: String = "image/jpeg"
)

/** Model ki tool maang. */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    /**
     * false = model ke arguments poora JSON object nahi the.
     * Aisi maang chalayi NAHI jati, par chup-chaap gayab bhi
     * nahi hoti: agent model ko tool-natije me wajah deta
     * hai taaki woh sahi JSON se dobara bulaye. Pehle aisi
     * maang filter me gir jati thi — saath text ho toh
     * jawab "pura" lagta tha jabki kaam hua hi nahi tha.
     * argumentsJson aisi haal me "{}" rakha jata hai taaki
     * history wapas bhejne par server 400 na de.
     */
    val argumentsValid: Boolean = true,
    /**
     * Gemini 3 ka thoughtSignature (functionCall part ke saath
     * aata hai) — agle round me waisa hi wapas bhejna lazmi hai,
     * warna server 400 deta hai. Dusre provider ise nahi chhute.
     */
    val thoughtSignature: String? = null,
    /**
     * true = id server ne diya hai (Gemini 3 functionCall.id)
     * — agle round me waisa hi wapas bhejna lazmi hai.
     * Apna banaya id server ko kabhi nahi bhejte.
     */
    val idFromServer: Boolean = false,
    /**
     * ChatGPT Responses ki reasoning haalat (encrypted
     * reasoning items ka JSON array) — agle round me
     * function_call se pehle waisa hi wapas bhejna hai.
     * Dusre provider ise nahi chhute, aur yeh chat/
     * history me kabhi nahi dikhta.
     */
    val responseState: String? = null
) {
    /** Kharab-args maang ka tool-natija (model ke liye). */
    fun invalidArgsResult(): String =
        "Tool '${PromptFence.strip(name)}' nahi chalaya gaya: uske arguments poora " +
            "JSON object nahi the (aadha ya kharab JSON aaya). " +
            "Wahi tool sahi, poore JSON arguments ke saath " +
            "dobara bulao."
}

/** Model ko bataya jaane wala tool. */
data class ToolSpec(
    val name: String,
    val description: String,
    val parametersJson: String
)

/** Ek model jawab ka poora natija. */
data class ChatResult(
    val text: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    // Server ne batayi token ginati (na bataye toh null) —
    // usage hisaab ke liye, core/Usage.kt dekho.
    val promptTokens: Int? = null,
    val completionTokens: Int? = null
)

/**
 * Model call ki imaandar galti — wajah ke saath.
 * [generationStarted]: server kaam shuru kar chuka tha
 * (asal event/soch/tool tukda aaya tha) — asthaayi galti
 * par wahi maang dobara bhejna dohra kharcha hoga, retry
 * jaal isiliye rukta hai. Key/quota/login mana par dusra
 * raasta phir bhi chal sakta hai (server ne aage kaam
 * mana kiya hai). [streamDeadlineExceeded]: kul stream
 * seema paar hui — dobara wahi lambi call nahi ghumegi.
 */
open class ModelCallException(
    message: String,
    val generationStarted: Boolean = false,
    val streamDeadlineExceeded: Boolean = false
) : Exception(message)

/**
 * OpenAI-compatible chat client — SSE streaming ke saath.
 *
 * Niyam jo Hermes se seekhe:
 * - Key sirf Authorization header me jayegi, URL me kabhi nahi.
 * - Server so raha ho toh pehla jawab der se aata hai; timeout lamba rakha hai.
 * - Streaming beech me kate toh jo text aa chuka hai wohi imaandar
 *   natija hai; chup-chaap dobara bhejkar text dohra nahi karte.
 * - Cancellation par network call bhi band hoti hai.
 */
class OpenAiClient : ModelClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Connection fail par OkHttp khud dobara POST
            // nahi karega — generation/token ghumav dohra
            // kharcha/login-nuksan ban sakta tha.
            .retryOnConnectionFailure(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // Redirect band: key + baatcheet jis pate par
            // bheji, wahi jayegi — ghuma kar dusre host ya
            // http par nahi. 3xx imaandar galti banega.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Ek chat turn stream karo. Har text tukda onDelta se milega.
     * Galti par ModelCallException — bulane wala Throwable jaal rakhe.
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
        // Poora endpoint chipkaya ho toh dohra raasta
        // nahi, aur query wala pata ho toh raasta query
        // se pehle judega (providerEndpoint dekho).
        val url = providerEndpoint(
            baseUrl, "/chat/completions"
        )
        // Chipki key ke aas-paas khaali jagah ho toh
        // header me waisi hi jakar 401 deti thi (peeche
        // wali call keyPoolOf se saaf key bhejti thi,
        // asal chat nahi). Stored key achhuti hai.
        val key = apiKey.trim()
        val body = buildRequestBody(
            cleanModelName(model), messages, tools,
            // Asal OpenAI pehchan ek hi jagah se
            // (buildRequestBody dekho).
            realOpenAiHost = isRealOpenAiHost(baseUrl),
            maxOutputTokens = maxOutputTokens
        )
        val request = try {
            val builder = Request.Builder()
            .url(url)
            // Bina key wale local provider par header hi
            // nahi jayega — khaali "Bearer" kuch local
            // server ko galat key lag kar 401 deta tha,
            // jabki bina header wahi call chalti thi
            // (model suchi wala raasta pehle se aisa hai).
            if (key.isNotEmpty()) {
                builder.header(
                    "Authorization", "Bearer $key"
                )
            }
            builder
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        } catch (error: IllegalArgumentException) {
            // Galat pata/model par OkHttp yahi phenkta hai —
            // woh aam "jawab atak gaya" nahi, saaf wajah hai.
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
        // Khata HTTP call se pehle banta hai aur har
        // ant par band hoga — safal, fail, cancel.
        // Non-2xx error body me bhi usage aaya ho toh
        // woh kharcha hisaab me rahega; record ek hi
        // baar (UsageLedger dekho).
        val usage = UsageLedger(model)
        // Guard bahar banta hai taaki beech-stream galti
        // par "kaam shuru ho chuka tha" nishan catch me
        // lag sake — retry jaal usi par rukta hai.
        val stallGuard = StreamStallGuard(signal = signal)
        try {
            call.execute().use { response ->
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
                        // sakta hai — kataav se pehle mitao,
                        // warna aadhi key bach sakti thi.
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
                    currentCoroutineContext().ensureActive()
                    throw ModelCallException(
                        httpErrorMessage(
                            response.code, preview,
                            response.header("Retry-After")
                        )
                    )
                }
                // 2xx aa gaya matlab server ne kaam
                // shuru kar diya — pehla event aane
                // se pehle kataav/gadbad par bhi
                // wahi maang dobara nahi jayegi.
                stallGuard.markStarted()
                readStream(
                    responseBody, usage, stallGuard, onDelta
                )
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            // Beech-stream galti ke shabdon me bhi isi
            // key ka ghumaya roop ho sakta hai.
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
        val toolCalls = linkedMapOf<Int, ToolCallBuilder>()
        // Index -> asal khana: ek hi index par dusri
        // maang aaye toh uske bina-id tukde bhi naye
        // khane me jayein, pehli maang me nahi.
        val activeToolSlot = mutableMapOf<Int, Int>()
        // MAX_TOOL_CALLS seema se bahar giri maangein:
        // pehle chup-chaap girti thi, jawab pura lagta
        // tha. Alag pehchan se ginati (dohra chunk /
        // tukda dobara nahi ginega), ant me imaandar
        // note lagega.
        val droppedToolKeys = mutableSetOf<String>()
        var finishReason: String? = null
        var sawAnyData = false
        // Kuch model asal jawab reasoning_content me rakh dete
        // hain aur content khaali chhodte hain. Soch chat me
        // nahi dikhayenge — sirf tab kaam aayegi jab asal
        // jawab aaya hi na ho (khaali bulbule se behtar).
        val reasoning = StringBuilder()
        // Model mana kare toh jawab content me nahi,
        // refusal me aata hai — pehle woh gayab hokar
        // khaali jawab banta tha.
        val refusal = StringBuilder()
        // Kuch proxy stream chunk me delta ki jagah poora
        // message (har baar bada hota hua) bhejte hain.
        // null matlab aakhri haalat jama text hi hai
        // (delta se bani) — har tukde par poora text
        // copy karne se lamba jawab quadratic banta
        // tha. Asal string sirf tab rakhi jati hai
        // jab poora-message wala chunk aaye, aur woh
        // bhi wahi jo JSON se aayi thi, nayi copy
        // nahi. Dedup ke pal hi milan hota hai.
        var lastMessageText: String? = null
        // Kuch server stream maangne par bhi saada JSON bhej
        // dete hain — woh linein yaha jama hoti hain.
        val plainJson = StringBuilder()

        val source = SseReassemblingInputStream(
            body.byteStream().buffered()
        )
        var streamChars = 0L
        var streamTruncated = false
        // Kata-note ek hi baar: seema par ruka jawab
        // kata stream bhi ginna jata hai, aur safety/
        // error wala note bhi usi par lag sakta tha —
        // pehle do note ek ke baad ek chat/history me
        // jate the.
        var cutNoteAdded = false
        // Stream beech me kata / server error aaya toh tool
        // maang aadhi ho sakti hai — woh kabhi nahi chalegi.
        var streamCut = false
        var serverError: String? = null
        // Antim nishan: [DONE] ya finish_reason. Dono ke
        // bina stream band ho (EOF) toh jawab aadha hai —
        // pehle woh pura maan liya jata tha, aadhi tool
        // maang bhi chal sakti thi.
        var sawDone = false
        // finish_reason aa chuka: uske baad sirf ek
        // usage-only chunk (asal OpenAI ka antim
        // khaali-choices wala) padh kar rukenge —
        // baad wala text/tool/error is jawab ka
        // hissa nahi, aur server connection khula
        // rakhe toh pura jawab atka nahi rahega.
        var finishSeen = false
        // Slow-drip jaal bulane wale ka hai (wahi galti
        // par kaam-shuru nishan lagata hai).
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                BoundedRead.line(source, BoundedRead.MAX_STREAM_LINE_BYTES)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                // Beech me kata stream: jo text aa chuka hai wohi
                // natija; aadhi tool maang neeche chhod di jayegi.
                // Sirf soch (reasoning) aayi ho toh woh
                // dikha jawab nahi hai — kataav galti
                // bankar jayega taaki dobara koshish/
                // backup chal sake, aadhi soch jawab
                // bankar chat me nahi ghusegi.
                if (hasVisibleText(text) ||
                    toolCalls.isNotEmpty()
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
                    toolCalls.isNotEmpty()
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
            // finish ke baad keepalive/garbage line
            // aati rahe toh bhi ruk — usage chunk
            // data: wala hi hota hai, woh ek padh
            // kar neeche rukte hain. Warna pura
            // jawab stall-seema (300s) tak atka rehta.
            // Khaali line SSE event ki seema hai —
            // usage chunk uske baad aata hai, woh
            // chhod kar aage badho.
            if (finishSeen && trimmed.isNotEmpty() &&
                !trimmed.startsWith("data:")
            ) {
                break
            }
            if (!trimmed.startsWith("data:")) {
                if (trimmed.isNotEmpty()) stallGuard.alive()
                if (trimmed.startsWith("{") || plainJson.isNotEmpty()) {
                    stallGuard.markStarted()
                    plainJson.append(line).append('\n')
                }
                continue
            }
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) {
                if (finishSeen) break
                continue
            }
            if (data == "[DONE]") {
                stallGuard.alive()
                sawDone = true
                break
            }
            sawAnyData = true

            val root = try {
                if (jsonTooDeep(data)) {
                    throw IllegalStateException("teh")
                }
                json.parseToJsonElement(data).jsonObject
            } catch (ignored: Throwable) {
                // finish ke baad wala ek chunk yahi
                // tha, parse na ho toh bhi ruk.
                if (finishSeen) break
                continue
            }

            // Asal chunk aaya: kaam shuru ho chuka hai.
            stallGuard.markStarted()
            // Usage error/choices se PEHLE padho: asal
            // OpenAI ka antim usage chunk khaali choices
            // ke saath aata hai, aur error wale chunk me
            // bhi usage ho sakta hai — peeche rakha toh
            // fail hui call ki ginati gum ho jati thi.
            // Khaali choices par neeche continue hai:
            // na crash, na khaali-jawab galti. Ginati
            // assignment hai, jod nahi — kuch server
            // har chunk me badhti kul ginati bhejte
            // hain, dohra ginati kabhi nahi hoti.
            readUsage(root["usage"] as? JsonObject, usage)
            // finish_reason ke baad wala ek chunk:
            // usage upar padh liya, baaki (text/tool/
            // error) is jawab ka hissa nahi — yahi ruk.
            if (finishSeen) break

            // Kuch server stream ke beech me error object bhejte hain.
            // "error":null asal galti nahi hai — kuch proxy har
            // sahi chunk me woh khana khaali bhej dete hain;
            // use galti manne par sahi jawab bhi mar jata tha.
            root["error"]?.takeUnless { it is JsonNull }?.let {
                // Sirf message nahi, wajah ke code bhi —
                // warna beech-stream ki galti par backup
                // key / wajah-wali line andhi reh jati thi.
                val message = ProviderErrorText.extract(data)
                // Sirf soch aayi ho toh bhi galti hi
                // jayegi: pehle soch ko "jawab aaya"
                // maan kar quota/key galti par backup
                // key/dusra raasta ruk jata tha aur
                // kachchi soch hi jawab bankar chat me
                // aa jati thi (Anthropic/Gemini me soch
                // kabhi text nahi banti).
                if (!hasVisibleText(text) &&
                    toolCalls.isEmpty()
                ) {
                    throw ModelCallException("Server galti: $message")
                }
                // Error ke baad aayi tool maang poori maanna
                // surakshit nahi — text rakho, tool chhodo.
                // Asal wajah bacha rakho: sirf tool aaya ho
                // toh neeche yahi galti jayegi, warna quota/
                // 429 network galti bankar backup key kabhi
                // aazmayi hi nahi jati thi.
                serverError = message
                streamCut = true
            }
            if (streamCut) break

            val choice = (root["choices"] as? JsonArray)
                ?.firstOrNull() as? JsonObject ?: continue
            choice["finish_reason"].primitiveContent()?.let {
                finishReason = it
            }
            val delta = choice["delta"] as? JsonObject
            if (delta == null || delta.isEmpty()) {
                // Delta na ho (ya khaali dabba ho aur asal
                // jawab message me ho) toh message/text
                // roop dekho — pehle aisa jawab poora
                // gayab ho jata tha.
                val message = choice["message"] as? JsonObject
                contentText(message?.get("refusal"))
                    ?.let { refusal.append(it) }
                contentText(message?.get("content"))?.let { full ->
                    // Poora message har chunk me dohra aata
                    // hai; sirf naya hissa jodo. Milan
                    // jama text se seedha hai, uski copy
                    // bana kar nahi.
                    val last: CharSequence =
                        lastMessageText ?: text
                    val piece = if (full.startsWith(last)) {
                        full.substring(last.length)
                    } else if (last.isEmpty()) {
                        full
                    } else {
                        ""
                    }
                    if (full.isNotEmpty()) lastMessageText = full
                    if (piece.isNotEmpty()) {
                        stallGuard.progressed()
                        text.append(piece)
                        onDelta(piece)
                    }
                }
                // Message roop me tool maang bhi aati hai
                // (proxy poora message bhejta hai) — pehle
                // woh chup-chaap gir jati thi: text na ho
                // toh khaali jawab, kaam hua hi nahi.
                // Poora message har chunk me dohra aata
                // hai, isliye har index ka builder taaza
                // banta hai, jodkar dohra nahi hota.
                (message?.get("tool_calls") as? JsonArray)
                    ?.forEachIndexed { index, element ->
                        val callObject = element as? JsonObject
                            ?: return@forEachIndexed
                        if (index !in toolCalls &&
                            toolCalls.size >=
                            BoundedRead.MAX_TOOL_CALLS
                        ) {
                            droppedToolKeys.add("msg:$index")
                            return@forEachIndexed
                        }
                        val builder = ToolCallBuilder()
                        builder.id = callObject["id"]
                            .primitiveContent() ?: ""
                        val function = callObject["function"]
                            as? JsonObject
                        appendToolName(
                            builder,
                            function?.get("name")
                                .primitiveContent() ?: ""
                        )
                        appendToolArguments(
                            builder, function?.get("arguments")
                        )
                        if (builder.name.isNotBlank()) {
                            toolCalls[index] = builder
                            stallGuard.progressed()
                        }
                    }
                (message?.get("function_call") as? JsonObject)
                    ?.let { legacy ->
                        // Poora message dohra aata hai, isliye
                        // tool_calls ki tarah har baar taaza
                        // builder: pehle sirf pehla tukda
                        // rakha jata tha aur baad wala poora
                        // naam/args kabhi aata hi nahi tha.
                        // Legacy sirf tab jab modern
                        // tool_calls builder ek bhi na
                        // ho — dono saath aayein toh
                        // wahi maang do baar chalti thi.
                        // Cap bhi wahi MAX_TOOL_CALLS.
                        if (toolCalls.keys.all { it == -1 } &&
                            (-1 in toolCalls ||
                                toolCalls.size <
                                BoundedRead.MAX_TOOL_CALLS)
                        ) {
                            val builder = ToolCallBuilder()
                            appendToolName(
                                builder,
                                legacy["name"]
                                    .primitiveContent() ?: ""
                            )
                            appendToolArguments(
                                builder, legacy["arguments"]
                            )
                            if (builder.name.isNotBlank()) {
                                toolCalls[-1] = builder
                                stallGuard.progressed()
                            }
                        }
                    }
                // Purana completions roop: choice.text tukda.
                if (message == null) {
                    contentText(choice["text"])?.let { piece ->
                        if (piece.isNotEmpty()) {
                            stallGuard.progressed()
                            text.append(piece)
                            lastMessageText = null
                            onDelta(piece)
                        }
                    }
                }
                // finish_reason isi chunk me aaya ho
                // aur usage bhi mil chuka ho toh yahi
                // ruk; usage bacha ho toh ek chunk aur.
                if (finishReason != null) {
                    if (usage.promptTokens != null ||
                        usage.completionTokens != null ||
                        usage.totalTokens != null
                    ) {
                        break
                    }
                    finishSeen = true
                }
                continue
            }
            contentText(delta["refusal"])?.let {
                if (it.isNotEmpty()) stallGuard.progressed()
                refusal.append(it)
            }

            contentText(delta["content"])?.let { piece ->
                if (piece.isNotEmpty()) {
                    stallGuard.progressed()
                    text.append(piece)
                    // Kuch server tukdo ke baad aakhri chunk
                    // me poora message bhej dete hain — jama
                    // text se milan na ho toh poora jawab
                    // dohra jud jata tha ("HelloHello").
                    // null nishan matlab milan jama text
                    // se hi hoga, copy bana kar nahi.
                    lastMessageText = null
                    onDelta(piece)
                }
            }
            // Kuch server delta me "text" bhejte hain (content nahi).
            if (delta["content"] == null) {
                contentText(delta["text"])?.let { piece ->
                    if (piece.isNotEmpty()) {
                        stallGuard.progressed()
                        text.append(piece)
                        lastMessageText = null
                        onDelta(piece)
                    }
                }
            }
            contentText(delta["reasoning_content"])
                ?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                    reasoning.append(it)
                }
            contentText(delta["reasoning"])
                ?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                    reasoning.append(it)
                }

            val toolArray = delta["tool_calls"] as? JsonArray
            toolArray?.forEachIndexed { position, element ->
                val callObject = element as? JsonObject
                    ?: return@forEachIndexed
                // Kuch server index bhejte hi nahi — pehle
                // saari alag maangein ek hi khane me jud
                // kar naam/args kharab kar deti thi. Index
                // na ho toh id se pehchano; id bhi na ho
                // toh ek tukde wali suchi pichli maang ka
                // hissa hai, badi suchi me har hissa alag.
                val callId = callObject["id"]
                    .primitiveContent()
                    ?.takeIf { it.isNotBlank() }
                val index = callObject["index"]
                    .primitiveInt()
                    ?: usageInt(callObject["index"])
                    ?: callId?.let { id ->
                        toolCalls.entries
                            .firstOrNull { it.value.id == id }
                            ?.key
                    }
                    ?: if (callId != null) {
                        (toolCalls.keys.maxOrNull() ?: -1) + 1
                    } else if (toolArray.size > 1) {
                        position
                    } else {
                        toolCalls.keys.maxOrNull() ?: 0
                    }
                // Index seema ke bahar (negative samet:
                // woh purane function_call ke -1 khane se
                // takrata tha) toh tukda chhodo — galat
                // khane me judkar dusri maang kharab
                // nahi hogi.
                if (index !in 0 until
                    BoundedRead.MAX_TOOL_CALLS
                ) {
                    if (index >=
                        BoundedRead.MAX_TOOL_CALLS
                    ) {
                        droppedToolKeys.add(
                            "delta-index:$index"
                        )
                    }
                    return@forEachIndexed
                }
                // Ek hi index par dusri maang (alag id):
                // pehli ke naam/args me dusri ke tukde
                // jud jate the aur ek hi kharab maang
                // banti thi. Alag id = nayi maang, naya
                // khana.
                val existing = toolCalls[index]
                val byId = callId?.let { id ->
                    toolCalls.entries
                        .firstOrNull { it.value.id == id }
                        ?.key
                }
                val slot = when {
                    byId != null -> byId
                    existing != null &&
                        existing.id.isNotBlank() &&
                        callId != null &&
                        existing.id != callId ->
                        (toolCalls.keys.maxOrNull() ?: -1) + 1
                    else -> activeToolSlot[index] ?: index
                }
                activeToolSlot[index] = slot
                if (slot !in toolCalls &&
                    toolCalls.size >= BoundedRead.MAX_TOOL_CALLS
                ) {
                    droppedToolKeys.add(
                        callId?.let { "id:$it" }
                            ?: "slot:$slot"
                    )
                    return@forEachIndexed
                }
                val builder = toolCalls.getOrPut(slot) { ToolCallBuilder() }
                callId?.let { builder.id = it }
                val function = callObject["function"] as? JsonObject
                function?.get("name").primitiveContent()?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                    appendToolName(builder, it)
                }
                appendToolArguments(
                    builder, function?.get("arguments")
                )?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                }
            }
            // Purane OpenAI-compatible server tool_calls ki
            // jagah delta.function_call bhejte hain — pehle
            // woh maang chup-chaap gayab ho jati thi aur
            // jawab khaali/aadha lagta tha.
            (delta["function_call"] as? JsonObject)?.let { legacy ->
                // Legacy sirf bina-modern haalat me
                // aur MAX_TOOL_CALLS cap ke andar:
                // dono roop saath aayein toh wahi
                // maang do baar chalti thi, aur bina
                // cap ke -1 khana seema se bahar
                // jud jata tha. Chal raha legacy
                // (-1 maujood) aage badhega.
                if (toolCalls.keys.any { it != -1 } ||
                    (-1 !in toolCalls &&
                        toolCalls.size >=
                        BoundedRead.MAX_TOOL_CALLS)
                ) {
                    if (toolCalls.keys.none { it != -1 } &&
                        -1 !in toolCalls
                    ) {
                        droppedToolKeys.add("legacy")
                    }
                    return@let
                }
                val builder = toolCalls.getOrPut(-1) {
                    ToolCallBuilder()
                }
                legacy["name"].primitiveContent()?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                    appendToolName(builder, it)
                }
                appendToolArguments(
                    builder, legacy["arguments"]
                )?.let {
                    if (it.isNotEmpty()) stallGuard.progressed()
                }
            }
            // finish_reason isi chunk me aaya: chunk
            // ka text/tool upar padh liya. Usage bhi
            // mil chuka ho toh yahi ruk, warna ek
            // usage-only chunk aur padh kar rukenge
            // (finishSeen wala jaal upar hai).
            if (finishReason != null) {
                if (usage.promptTokens != null ||
                    usage.completionTokens != null ||
                    usage.totalTokens != null
                ) {
                    break
                }
                finishSeen = true
            }
        }

        if (sawAnyData && !sawDone && finishReason == null) {
            streamCut = true
        }

        if (!sawAnyData && text.isEmpty() && toolCalls.isEmpty() &&
            plainJson.isNotBlank()
        ) {
            // Saada (bina-stream) JSON jawab: choices[0].message.
            // Teh seema paar = parse fail (null),
            // gehra JSON stack nahi girayega.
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
            readUsage(
                root?.get("usage") as? JsonObject, usage
            )
            val choice = (root?.get("choices") as? JsonArray)
                ?.firstOrNull() as? JsonObject
            val message = choice?.get("message") as? JsonObject
            finishReason = choice?.get("finish_reason")
                .primitiveContent()
            contentText(message?.get("content"))?.let { piece ->
                if (piece.isNotEmpty()) {
                    text.append(piece)
                    onDelta(piece)
                }
            }
            contentText(message?.get("refusal"))
                ?.let { refusal.append(it) }
            contentText(message?.get("reasoning_content"))
                ?.let { reasoning.append(it) }
            contentText(message?.get("reasoning"))
                ?.let { reasoning.append(it) }
            (message?.get("tool_calls") as? JsonArray)?.forEachIndexed { index, element ->
                val callObject = element as? JsonObject ?: return@forEachIndexed
                val function = callObject["function"] as? JsonObject
                if (index !in toolCalls &&
                    toolCalls.size >= BoundedRead.MAX_TOOL_CALLS
                ) {
                    droppedToolKeys.add("plain:$index")
                    return@forEachIndexed
                }
                val builder = toolCalls.getOrPut(index) { ToolCallBuilder() }
                builder.id = callObject["id"].primitiveContent() ?: ""
                builder.name.append(
                    function?.get("name").primitiveContent() ?: ""
                )
                appendToolArguments(
                    builder, function?.get("arguments")
                )
            }
            (message?.get("function_call") as? JsonObject)?.let { legacy ->
                if (toolCalls.isEmpty()) {
                    val builder = ToolCallBuilder()
                    builder.name.append(
                        legacy["name"].primitiveContent() ?: ""
                    )
                    appendToolArguments(
                        builder, legacy["arguments"]
                    )
                    if (builder.name.isNotBlank()) {
                        toolCalls[0] = builder
                    }
                }
            }
            // §477: saada JSON me error ho toh
            // text/tool ke hote hue bhi fail-closed
            // (SSE wala hi niyam) — pehle proxy ka
            // error chhup kar tool chal jate the.
            // streamCut aage tool saaf karke imaandar
            // note/galti deta hai.
            if (root?.get("error") != null &&
                root.get("error") !is JsonNull
            ) {
                val extracted =
                    ProviderErrorText.extract(plainJson.toString())
                serverError = extracted.ifBlank {
                    "server ne galti bheji"
                }
                streamCut = true
            }
        }

        if (streamTruncated) {
            // Aadhi tool maang chalana surakshit nahi — chhodo.
            toolCalls.clear()
            if (hasVisibleText(text)) {
                val note = "\n\n[Jawab bahut lamba ho gaya tha, isliye yahi rok diya gaya.]"
                text.append(note)
                onDelta(note)
                cutNoteAdded = true
            } else if (reasoning.isNotBlank()) {
                // Seema par ruki sirf-soch neeche jawab
                // banti hai — kata-note uske saath bhi,
                // warna aadhi soch pura jawab bankar
                // chat/history me jati thi (kata
                // stream par yeh note pehle se tha).
                reasoning.append(
                    "\n\n[Jawab beech me kat gaya tha — " +
                        "yeh pura jawab nahi hai.]"
                )
                cutNoteAdded = true
            } else if (reasoning.isBlank()) {
                throw ModelCallException(
                    "Server ka jawab seema se bada tha, rok diya gaya"
                )
            }
        }

        // Kata stream ya seema par ruka jawab (finish_reason
        // length): tool arguments aadhe ho sakte hain, chahe
        // JSON galti se sahi aakar ka lage. Tool chhodo; sirf
        // tool hi aaya tha toh imaandar galti — bulane wala
        // (koi text stream nahi hua) dobara koshish kar sakta hai.
        // finish_reason "error" par bhi tool aadha ho
        // sakta hai — pehle woh kata stream/length se
        // alag reh kar tool chala deta tha.
        if (streamCut || finishReason == "length" ||
            finishReason == "error"
        ) {
            val hadTools = toolCalls.isNotEmpty()
            toolCalls.clear()
            // Tool aaya ho aur dikha text na ho toh soch
            // ke hote hue bhi galti hi jayegi — warna
            // quota wali asal wajah soch-jawab ke peeche
            // chhup jati thi aur backup nahi chalta tha.
            if (hadTools && !hasVisibleText(text)) {
                serverError?.let {
                    throw ModelCallException("Server galti: $it")
                }
                throw ModelCallException(
                    "Network galti: stream beech me kat gaya, " +
                        "aadha tool kaam nahi chalaya gaya"
                )
            }
            if (!cutNoteAdded && !hasVisibleText(text) &&
                reasoning.isNotBlank()
            ) {
                reasoning.append(
                    "\n\n[Jawab beech me kat gaya tha — " +
                        "yeh pura jawab nahi hai.]"
                )
                cutNoteAdded = true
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

        // Mana kiya gaya jawab khaali nahi hai — soch
        // (reasoning) ko jawab bana kar mat dikhao,
        // wajah-wali safety line jayegi.
        if (refusal.isNotBlank() && !hasVisibleText(text) &&
            toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        if (!hasVisibleText(text) && toolCalls.isEmpty() &&
            reasoning.isNotBlank()
        ) {
            val piece = reasoning.toString().trim()
            text.append(piece)
            onDelta(piece)
        }

        // length par sirf soch aayi, asal jawab bana
        // hi nahi — khaali natije par bina-tool dobara
        // koshish bhi wahi degi. Wajah saaf do.
        if (finishReason == "length" &&
            !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (finishReason == "content_filter" &&
            !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "safety-block: jawab udhar se rok diya gaya"
            )
        }
        if (!cutNoteAdded &&
            (finishReason == "content_filter" ||
                refusal.isNotBlank()) && hasVisibleText(text)
        ) {
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // Kuch compatible server galti par finish_reason
        // "error" bhejte hain — khaali jawab nahi hai,
        // wajah-wali line jayegi, bina-tool dobara
        // koshish bekaar hai.
        if (finishReason == "error" &&
            !hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            throw ModelCallException(
                "abnormal-finish: jawab beech me ruk gaya"
            )
        }
        if (!cutNoteAdded && finishReason == "error" &&
            hasVisibleText(text) && toolCalls.isEmpty()
        ) {
            // Galti par ruka aadha text pura jawab
            // bankar chat/history me nahi jayega
            // (content_filter wala hi jaal).
            val note = "\n\n[Jawab yahi rok diya gaya tha — " +
                "yeh pura jawab nahi hai.]"
            text.append(note)
            onDelta(note)
        }
        // Kata stream par kuch bhi na aaya ho (sirf ping/
        // usage/kachra tukde) toh khaali "safal" jawab nahi:
        // retry/backup-key wala jaal chalega. Pehle yeh
        // khaali ChatResult bankar saari dobara-koshish
        // bypass kar deta tha.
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
        // maangein chalengi toh imaandar note: finish
        // aam hi rahega (error karne par kata-jawab
        // wale jaal bachi maang bhi rok sakte the),
        // note model/user dono ko sach batayega.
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
        // Kata stream/seema par finish khaali reh jaye
        // toh isAbnormalFinish use pura jawab maan
        // leta tha — ant me error nishan pakka karo.
        if ((streamCut || streamTruncated) &&
            finishReason.isNullOrBlank() &&
            refusal.isBlank()
        ) {
            finishReason = "error"
        }

        return ChatResult(
            text = text.toString(),
            toolCalls = toolCalls.values.mapIndexed { index, builder ->
                val rawArgs = builder.arguments.toString()
                    .ifBlank { "{}" }
                val valid = !builder.argumentsInvalid &&
                    validToolArgs(rawArgs)
                ToolCall(
                    id = builder.id.ifBlank {
                        // Har round index 0 se shuru hota hai —
                        // bina unique hisse ke round 3 me do
                        // call_0 takra kar 400 dete the.
                        "call_${index}_" +
                            System.nanoTime().toString(36)
                    },
                    name = builder.name.toString(),
                    // Kharab args history me wapas nahi jayenge
                    // (server 400 de sakta hai); maang phir bhi
                    // rehti hai taaki model ko wajah mile.
                    argumentsJson = if (valid) rawArgs else "{}",
                    argumentsValid = valid,
                    // Server di id ka nishan (Gemini/
                    // ChatGPT wala niyam) — dohra id
                    // withUniqueIds me rukega.
                    idFromServer = builder.id.isNotBlank()
                )
            }.filter { it.name.isNotBlank() }.withUniqueIds(),
            // Refusal aaya ho toh woh safety wala rukna
            // hai, chahe finish_reason "stop" hi kyun na
            // ho — warna saath aayi tool maang
            // clearToolsOnSafetyStop se bach kar chal
            // jati thi.
            finishReason = if (refusal.isNotBlank()) {
                "content_filter"
            } else {
                finishReason
            },
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens
        )
    }

    /**
     * Tool arguments poora JSON object hona chahiye. Kata
     * stream aadha JSON de sakta hai ({"path":"/x) — woh
     * chalana surakshit nahi. Khaali arguments = bina-arg
     * tool, woh theek hai.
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

    /** Content saada text bhi ho sakta hai, tukdo ki suchi bhi. */
    private fun contentText(
        element: kotlinx.serialization.json.JsonElement?
    ): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.mapNotNull { part ->
            // Tukda saada shabd bhi ho sakta hai —
            // pehle woh hissa gayab ho jata tha.
            (part as? JsonPrimitive)?.contentOrNull
                ?: (part as? JsonObject)?.let { obj ->
                    obj["text"].primitiveContent()
                        ?: obj["content"]
                            .primitiveContent()
                        ?: obj["output_text"]
                            .primitiveContent()
                        ?: obj["refusal"]
                            .primitiveContent()
                }
        }.joinToString("").ifEmpty { null }
        else -> null
    }

    /**
     * Pata asal OpenAI ka hai kya — sirf host dekho,
     * raasta/query/userinfo nahi ("api.openai.com@"
     * wala nakli pata ya raaste me likha naam asal
     * host nahi hai). Samajh na aaye toh false:
     * surakshit taraf wahi hai jaha ajnabi khana
     * bheja hi na jaye.
     */
    private fun isRealOpenAiHost(baseUrl: String): Boolean =
        try {
            val trimmed = baseUrl.trim().lowercase()
            val afterScheme =
                trimmed.substringAfter("://", trimmed)
            val authority = afterScheme
                .substringBefore('/').substringBefore('?')
                .substringBefore('#').substringAfterLast('@')
            authority.substringBefore(':').trimEnd('.') ==
                "api.openai.com"
        } catch (ignored: Throwable) {
            false
        }

    /**
     * Usage dabba khate me rakho. Kuch server
     * input_tokens/output_tokens naam bhejte hain,
     * ginati shabd me bhi (usageInt). Ulti
     * (negative) ginati kachra hai — woh khana
     * khaali maano, dusra sahi khana phir bhi jude.
     * Sirf total_tokens aaye toh kul khate me jata
     * hai: bheje/aaye ka bantwara andaaz se nahi
     * banta, kul alag khane me judta hai
     * (core/Usage.kt UsageLedger dekho).
     */
    private fun readUsage(
        usage: JsonObject?,
        ledger: UsageLedger
    ) {
        if (usage == null) return
        (usageInt(usage["prompt_tokens"])
            ?: usageInt(usage["input_tokens"]))
            ?.takeIf { it >= 0 }
            ?.let { ledger.promptTokens = it }
        (usageInt(usage["completion_tokens"])
            ?: usageInt(usage["output_tokens"]))
            ?.takeIf { it >= 0 }
            ?.let { ledger.completionTokens = it }
        (usageInt(usage["total_tokens"])
            ?: usageInt(usage["totalTokens"]))
            ?.takeIf { it >= 0 }
            ?.let { ledger.totalTokens = it }
    }

    private fun buildRequestBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        realOpenAiHost: Boolean,
        maxOutputTokens: Int?
    ): String {
        val root = buildJsonObject {
            put("model", model)
            put("stream", true)
            if (maxOutputTokens != null) {
                // Seema sirf aux call deti hai (§413a):
                // asal OpenAI naya naam maangta hai,
                // baaki compatible server purana.
                put(
                    if (realOpenAiHost) {
                        "max_completion_tokens"
                    } else {
                        "max_tokens"
                    },
                    maxOutputTokens
                )
            }
            if (realOpenAiHost) {
                // Asal OpenAI streaming me usage tabhi
                // bhejta hai jab yeh maango — bina iske
                // token hisaab hamesha khaali rehta tha.
                // Par kai OpenAI-compatible server ajnabi
                // khane par 400 de dete hain, isliye yeh
                // sirf api.openai.com par jata hai
                // (isRealOpenAiHost); baaki serveron ka
                // bartav bilkul pehle jaisa.
                putJsonObject("stream_options") {
                    put("include_usage", true)
                }
            }
            putJsonArray("messages") {
                for (message in messages) {
                    addJsonObject {
                        put("role", message.role)
                        if (message.imageBase64 != null) {
                            // Tasveer wala user message: text + image_url tukde.
                            putJsonArray("content") {
                                // §430: khaali caption par
                                // khaali text tukda sakht
                                // server 400 se rok dete
                                // hain (Anthropic/Gemini
                                // me yahi jaal pehle se
                                // hai) — tukda hi chhodo.
                                if (message.content.isNotBlank()) {
                                    addJsonObject {
                                        put("type", "text")
                                        put("text", message.content)
                                    }
                                }
                                addJsonObject {
                                    put("type", "image_url")
                                    putJsonObject("image_url") {
                                        put(
                                            "url",
                                            "data:" + message.imageMime +
                                                ";base64," + message.imageBase64
                                        )
                                    }
                                }
                            }
                        } else if (message.content.isNotEmpty() ||
                            message.toolCalls.isEmpty()
                        ) {
                            put("content", message.content)
                        }
                        if (message.toolCallId != null) {
                            put("tool_call_id", message.toolCallId)
                        }
                        if (message.toolCalls.isNotEmpty()) {
                            putJsonArray("tool_calls") {
                                for (toolCall in message.toolCalls) {
                                    addJsonObject {
                                        put("id", toolCall.id)
                                        put("type", "function")
                                        putJsonObject("function") {
                                            put("name", toolCall.name)
                                            put("arguments", toolCall.argumentsJson)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in tools) {
                        addJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    objectToolSchema(
                                        json, tool.parametersJson
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
        return root.toString()
    }


    private class ToolCallBuilder {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
        var argumentsInvalid: Boolean = false
    }

    /**
     * Tool arguments aam taur par JSON string ke tukde hote
     * hain, par kuch server poora object bhej dete hain.
     * Object ko waisa hi rakho; suchi/ank jaisa ajnabi
     * aakar aaye toh maang invalid nishan ke saath rahe —
     * khaali args se galat tool kabhi nahi chalega.
     * Wapas woh text jo pragati ginne ke kaam aaye.
     */
    /**
     * Naam tukdo me bhi aata hai, kuch proxy har baar
     * poora badhta hua naam bhejte hain — dono sambhalo,
     * warna naam dohra jud kar tool milta hi nahi tha.
     */
    /**
     * Jama hissa [piece] se shuru hota hai kya — poora
     * jama text copy kiye bina. Pehle har tukde par
     * builder.toString() banta tha: bade tool args
     * (file likhne wali maang) hazaaron chhote tukdo me
     * aayein toh har tukda poora jama args copy karta
     * tha — chaukor samay, turn phansa lagta tha aur
     * stall guard bhi nahi pakadta tha (pragati to ho
     * rahi thi). Milan ab sirf tukde ki lambai tak hai;
     * badhta-hua poora roop aaye toh uski apni lambai
     * hi kul seema hai (stream seema-band hai).
     */
    private fun builderStartsWith(
        builder: StringBuilder,
        piece: String
    ): Boolean {
        if (piece.length > builder.length) return false
        for (index in piece.indices) {
            if (builder[index] != piece[index]) return false
        }
        return true
    }

    /** [piece] jama hisse se shuru hota hai kya. */
    private fun pieceStartsWithBuilder(
        piece: String,
        builder: StringBuilder
    ): Boolean {
        if (piece.length < builder.length) return false
        for (index in 0 until builder.length) {
            if (piece[index] != builder[index]) return false
        }
        return true
    }

    private fun appendToolName(
        builder: ToolCallBuilder,
        piece: String
    ) {
        when {
            piece.isEmpty() -> Unit
            builder.name.isEmpty() ->
                builder.name.append(piece)
            pieceStartsWithBuilder(piece, builder.name) -> {
                builder.name.setLength(0)
                builder.name.append(piece)
            }
            // Sirf bilkul barabar dohra tukda chhodo.
            // Chhota tukda jama naam ka shuru hissa ho
            // ("search_" ke baad "search") toh woh asal
            // agla tukda hai — pehle woh gir jata tha
            // aur naam "search_" reh kar tool milta hi
            // nahi tha. Badhta-poora roop kabhi chhota
            // hokar wapas nahi aata.
            builder.name.length == piece.length &&
                builderStartsWith(builder.name, piece) -> Unit
            else -> builder.name.append(piece)
        }
    }

    private fun appendToolArguments(
        builder: ToolCallBuilder,
        element: JsonElement?
    ): String? {
        // null = bina-arg tool, galti nahi.
        if (element == null || element is JsonNull) return null
        val piece = when (element) {
            is JsonObject -> element.toString()
            is JsonPrimitive ->
                if (element.isString) element.contentOrNull
                else null
            else -> null
        }
        if (piece == null) {
            builder.argumentsInvalid = true
            return null
        }
        if (element is JsonObject) {
            // Object poora args hai, tukda nahi — dohra
            // aaye ya pehle tukde aa chuke hon, antim
            // poora roop hi rakho, jodkar kharab mat karo.
            // Poora roop pehle ke kharab tukde ko bhi
            // badal deta hai, isliye invalid nishan bhi
            // utrega (Anthropic wala hi jaal) — pehle
            // sahi poora args aane par bhi maang
            // invalid reh jati thi.
            builder.arguments.setLength(0)
            builder.arguments.append(piece)
            builder.argumentsInvalid = false
            return piece
        }
        // Kuch proxy arguments bhi har baar poora badhta
        // hua bhejte hain — jod doge toh JSON kharab.
        // Milan copy-bina (builderStartsWith dekho):
        // bartav bilkul wahi, chaukor copy nahi.
        when {
            builder.arguments.isEmpty() ->
                builder.arguments.append(piece)
            pieceStartsWithBuilder(
                piece, builder.arguments
            ) -> {
                builder.arguments.setLength(0)
                builder.arguments.append(piece)
            }
            builderStartsWith(builder.arguments, piece) &&
                validToolArgs(piece) -> Unit
            else -> builder.arguments.append(piece)
        }
        return piece
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
