package com.radhe.assistant.providers

import com.radhe.assistant.core.ProviderSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Peeche wali model call (subagent/MoA/plan/aux) ke liye wahi
 * jaal jo asal chat turn par hai: asal key atke (401/403/429/
 * quota/invalid) toh backup key ek-ek karke, server bheed/
 * network par dobara koshish. Pehle yeh raaste seedha asal key
 * par chalte the — chat backup se jawab de deti thi, par usi
 * turn ka delegate/ask_models mari key par fail ho jata tha.
 *
 * Text ek akshar bhi aa chuka ho toh dobara koshish kabhi
 * nahi — dohra jawab nahi banta. Rukna (cancel) aage jata hai.
 *
 * [fallbackModel] (chhoti/aux call ke liye asal model): chhota
 * model naam galat ho toh har saar/naam/review/yojana chup-
 * chaap marti thi, chat chalti rehti thi — koi nishan nahi.
 * Naam-na-mile wali galti par ek baar asal model se koshish;
 * stored chunav ko haath nahi lagta, sirf is call ka raasta
 * badalta hai. Zyada se zyada do model, dohra chakkar nahi.
 */
/**
 * Tasveer ke prakar ka sahi client — ChatGPT par
 * app-pehchan aur ghumta refresh token tijori tak
 * pahunchane wala raasta bhi saath jata hai. Har
 * jagah yahi ek factory hai taaki koi raasta galat
 * client par na chale.
 */
// Bina-haalat wale client ek hi baar bante hain: har
// aux/subagent/MoA call aur har kataar-switch par naya
// OkHttpClient banta tha — har ek ka apna connection
// pool/dispatcher thread, jo band hone me samay leta
// hai. Client ke andar koi badalne wali haalat nahi
// hai (sab kuch call ke andar local hai), isliye ek
// hi namuna sab jagah surakshit hai. ChatGPT wala
// tasveer ki pehchan rakhta hai, woh har baar naya.
private val sharedOpenAiClient by lazy { OpenAiClient() }
private val sharedAnthropicClient by lazy { AnthropicClient() }
private val sharedGeminiClient by lazy { GeminiClient() }
private val sharedGoogleLoginClient by lazy {
    GeminiClient(loginMode = true)
}

fun modelClientFor(snap: ProviderSnapshot): ModelClient =
    when (snap.kind) {
        ProviderKind.OPENAI_COMPAT -> sharedOpenAiClient
        ProviderKind.ANTHROPIC -> sharedAnthropicClient
        ProviderKind.GEMINI -> sharedGeminiClient
        ProviderKind.GOOGLE_LOGIN ->
            sharedGoogleLoginClient
        ProviderKind.CHATGPT_LOGIN -> ChatGptClient(
            snap.chatGptClientId,
            snap.onChatGptRefreshRotated,
            snap.chatGptSubject
        )
    }

suspend fun streamWithKeyPool(
    client: ModelClient,
    snap: ProviderSnapshot,
    model: String,
    messages: List<ChatMessage>,
    tools: List<ToolSpec> = emptyList(),
    fallbackModel: String? = null,
    // Bulane wala 429-retry khud tay kar sakta hai:
    // MoA ki chaar parallel call ek saath quota par
    // atkein toh har ek ruk-ruk kar wahi kataar
    // dohrati thi (4 guna bekaar call/der) — wahan
    // retry band karke ek hi fallback call chalti
    // hai. Null = purana niyam (aakhri raaste par hi
    // retry).
    retryRateLimit: Boolean? = null,
    // Peeche dusra dimag ho toh asthaayi galti par isi
    // raaste ki andar-wali retry bhi band: woh budget
    // kha kar dusre dimag ko der se laati thi. Null =
    // purana niyam (aakhri raaste par hi retry);
    // bulane wala saaf false de toh wohi chalega —
    // pehle false bhi aakhri-raasta jaanch se sach
    // ban jata tha jab kataar me ek hi raasta ho.
    retryTransient: Boolean? = null,
    // Koshish ka generation nishan watchdog ke liye
    // (streamWithRouteDeadlines dekho): kataar ke
    // andar har koshish wahi nishan bharti hai.
    signal: GenerationSignal? = null,
    // Jawab ki seema (token); null = seema nahi,
    // purana bartav. Sirf aux call deti hai (§413a).
    maxOutputTokens: Int? = null,
    onDelta: (String) -> Unit = {}
): ChatResult {
    // Adrishya shuruaat (mood tag/soch) gate me rukti
    // hai: woh "jawab dikha" nahi hai, isliye beech-
    // stream quota par backup/agla dimag chalega aur
    // adhura <think> agli koshish ka jawab nahi niglega.
    val gate = VisibleDeltaGate(onDelta)
    // Teen dimag ki kataar: pehla user ka chuna
    // dimag, phir bache hue jude dimag pakke kram me
    // (Antigravity-login, ChatGPT, Gemini key — kram
    // tasveer banate samay tay hota hai). Har dimag
    // ek call me ek hi baar; ek akshar bhi dikh gaya
    // ho toh switch kabhi nahi, dohra jawab nahi
    // banta. Stored chunav ko haath nahi lagta, sirf
    // is call ka raasta badalta hai.
    val routes = listOf(snap) + snap.fallbacks
    var lastError: ModelCallException? = null
    for ((index, route) in routes.withIndex()) {
        val routeModel = when {
            index == 0 -> model
            model == snap.auxModel &&
                snap.auxModel != snap.model -> route.auxModel
            else -> route.model
        }
        try {
            val result = streamWithKeyPoolRoute(
                if (index == 0) client else modelClientFor(route),
                route, routeModel, messages, tools,
                // Chhota (aux) naam is raaste par na mile
                // toh wahan ka asal model peeche khada
                // rahe; pehle raaste par bulane wale ka
                // diya fallbackModel hi chalega.
                fallbackModel = if (index == 0) {
                    fallbackModel
                } else if (routeModel != route.model) {
                    route.model
                } else {
                    null
                },
                gate = gate,
                // Peeche agla dimag khada ho toh 429 par
                // isi raaste par ruk-ruk kar retry nahi
                // — quota wahi jalta tha, agla dimag der
                // se aata tha (asal chat wala hi niyam).
                // Aakhri/akele raaste par retry waisa hi.
                retryRateLimit = retryRateLimit
                    ?: (index == routes.lastIndex),
                retryTransient = retryTransient
                    ?: (index == routes.lastIndex),
                signal = signal,
                maxOutputTokens = maxOutputTokens
            )
            // Khaali jawab safal nahi — dusra dimag
            // khada ho toh wahi aazmayega; aakhri par
            // purana bartav (saar/naam null) waisa hi
            // (§345). Safety-khaali exception hai,
            // yaha nahi aata.
            if (index != routes.lastIndex &&
                !gate.forwarded &&
                result.toolCalls.isEmpty() &&
                !hasVisibleText(result.text)
            ) {
                gate.resetHeld()
                continue
            }
            gate.finish()
            return result
        } catch (error: CancellationException) {
            throw error
        } catch (error: ModelCallException) {
            lastError = error
            // Retry khatm hone ke baad 5xx/network par
            // bhi agla dimag (§345) — retry pehle isi
            // raaste par chal chuka hai.
            val lowerError =
                (error.message ?: "").lowercase()
            if (gate.forwarded ||
                retryBlockedAfterStart(error) ||
                index == routes.lastIndex ||
                !(isRouteProblem(lowerError) ||
                    isTransientRouteProblem(lowerError))
            ) {
                throw error
            }
            // Agla dimag apne aap aazmayega; aakhri
            // dimag bhi atke toh usi ki wajah aage jati
            // hai — woh zyada kaam ki hai (login purana
            // ho toh wahi kehna hai).
        }
    }
    throw lastError
        ?: ModelCallException("Model jawab nahi aaya.")
}

/** Ek raaste par key-pool + model-naam fallback. */
private suspend fun streamWithKeyPoolRoute(
    client: ModelClient,
    snap: ProviderSnapshot,
    model: String,
    messages: List<ChatMessage>,
    tools: List<ToolSpec>,
    fallbackModel: String?,
    gate: VisibleDeltaGate,
    retryRateLimit: Boolean = true,
    retryTransient: Boolean = true,
    signal: GenerationSignal? = null,
    maxOutputTokens: Int? = null
): ChatResult {
    try {
        return streamWithKeyPoolOnce(
            client, snap, model, messages, tools,
            stopOnModelNotFound = fallbackModel != null,
            gate = gate,
            retryRateLimit = retryRateLimit,
            retryTransient = retryTransient,
            signal = signal,
            maxOutputTokens = maxOutputTokens
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: ModelCallException) {
        val fallback = fallbackModel?.trim().orEmpty()
        // Naam wahi ho (Gemini par saaf roop bhi wahi) toh
        // doosri koshish bilkul wahi call hogi — mat karo.
        val sameModel = fallback.isBlank() ||
            normalizedModelName(snap.kind, fallback) ==
            normalizedModelName(snap.kind, model)
        if (gate.forwarded || sameModel ||
            retryBlockedAfterStart(error) ||
            !isModelNotFound((error.message ?: "").lowercase())
        ) {
            throw error
        }
        return streamWithKeyPoolOnce(
            client, snap, fallback, messages, tools,
            stopOnModelNotFound = false,
            gate = gate,
            retryRateLimit = retryRateLimit,
            retryTransient = retryTransient,
            signal = signal,
            maxOutputTokens = maxOutputTokens
        )
    }
}

/** Ek model par key-pool + retry wala asal chakkar. */
private suspend fun streamWithKeyPoolOnce(
    client: ModelClient,
    snap: ProviderSnapshot,
    model: String,
    messages: List<ChatMessage>,
    tools: List<ToolSpec>,
    stopOnModelNotFound: Boolean,
    gate: VisibleDeltaGate,
    retryRateLimit: Boolean = true,
    retryTransient: Boolean = true,
    signal: GenerationSignal? = null,
    maxOutputTokens: Int? = null
): ChatResult {
    // keyPoolOf hi kataar hai: bina key wala local
    // provider (asal chat waha chalti hai) peeche wali
    // call par ek khaali koshish payega — pehle kataar
    // khaali bankar bina call kiye hi "jawab nahi aaya"
    // phenk deti thi, aux/subagent/MoA chup-chaap marte
    // the. Aas-paas ki khaali jagah wali key bhi saaf
    // roop me jayegi, dohre bhi nahi ghumenge.
    val keys = keyPoolOf(snap)
    // Seema (§413a) server mana kare toh ek baar
    // bina seema wahi koshish (neeche jaal); uske
    // baad is model/raaste par seema phir nahi
    // jayegi — backup chaabi par bhi wahi mana
    // milega, bekaar call bachegi.
    var effectiveMaxOutputTokens = maxOutputTokens
    var lastError: ModelCallException? = null
    for ((keyIndex, key) in keys.withIndex()) {
        var attempt = 0
        while (true) {
            attempt++
            // Har koshish taaza: pichli koshish ka roka
            // adrishya hissa saaf, warna adhura tag/soch
            // is koshish ke jawab ko nigal leta tha.
            gate.resetHeld()
            try {
                val result = try {
                    client.streamChat(
                        snap.url, key, model, messages,
                        tools,
                        signal = signal,
                        storedLoginHash =
                            snap.storedLoginHash,
                        maxOutputTokens =
                            effectiveMaxOutputTokens
                    ) { piece -> gate.accept(piece) }
                } catch (error: ModelCallException) {
                    // Compat jaal (§413a): seema wala
                    // khana server na maane (400/422)
                    // aur jawab ka text abhi gaya na ho
                    // toh bina seema ek koshish. Kaam
                    // shuru ho chuka ho toh dobara nahi
                    // (dohra kharcha); rukna (cancel)
                    // yaha phansta hi nahi, seedha
                    // aage jata hai.
                    val lower =
                        (error.message ?: "").lowercase()
                    val primary = primaryHttpCode(lower)
                    // §430: sirf 400/422 kaafi nahi —
                    // context-bada / safety / kharab
                    // aakar par bhi wahi prompt bina
                    // seema dobara ja kar wahi galti
                    // khata tha (kharcha + der). Seema
                    // wale khane ka naam galti me ho
                    // tabhi bina-seema koshish.
                    val capNamed = listOf(
                        "max_tokens",
                        "max_completion_tokens",
                        "max_output_tokens",
                        "maxoutputtokens",
                        "output token limit",
                        "output limit"
                    ).any { lower.contains(it) }
                    val capRefused = capNamed &&
                        (primary == 400 ||
                            primary == 422 ||
                            (primary == null &&
                                (hasErrorTag(lower, "400") ||
                                    hasErrorTag(lower, "422"))))
                    if (effectiveMaxOutputTokens == null ||
                        gate.forwarded ||
                        error.generationStarted ||
                        !capRefused
                    ) {
                        throw error
                    }
                    effectiveMaxOutputTokens = null
                    // Roka adrishya hissa saaf, warna
                    // woh bina-seema jawab ko nigal
                    // lega.
                    gate.resetHeld()
                    client.streamChat(
                        snap.url, key, model, messages,
                        tools,
                        signal = signal,
                        storedLoginHash =
                            snap.storedLoginHash,
                        maxOutputTokens = null
                    ) { piece -> gate.accept(piece) }
                }
                return result.clearToolsOnSafetyStop()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelCallException) {
                // Server galti ke shabdon me kataar ki
                // koi bhi key (sirf is koshish wali
                // nahi) ghuma sakta hai — har bahar
                // jaane wala roop (throw/lastError)
                // saaf wala hi ho. Badlaav ho tabhi
                // naya exception, pehchan wale khane
                // (generationStarted/deadline) waise
                // ke waise.
                val cleanMessage = scrubExactSecrets(
                    error.message ?: "", keys
                )
                val safeError =
                    if (cleanMessage == (error.message ?: "")) {
                        error
                    } else {
                        ModelCallException(
                            cleanMessage,
                            error.generationStarted,
                            error.streamDeadlineExceeded
                        )
                    }
                if (gate.forwarded) throw safeError
                // Kaam shuru hone ke baad asthaayi galti:
                // isi key par retry bhi nahi, backup key
                // bhi nahi — dohra kharcha. Key/quota mana
                // is jaal se bahar hai (helper dekho).
                if (retryBlockedAfterStart(safeError)) {
                    throw safeError
                }
                lastError = safeError
                val message = (safeError.message ?: "").lowercase()
                // Naam hi galat hai aur peeche asal model
                // khada hai: backup key ghumana ya 5xx-retry
                // bekaar hai (404 ke shabdon me "unavailable"/
                // "quota" bhi ho sakta hai) — seedha bahar,
                // wahan asal model aazmayega. Peeche asal
                // model na bhi ho toh wahi galat naam isi
                // key par dobara ghumana bekaar hai — pehle
                // 404 ke shabdon me "unavailable" hote hi
                // wahi call do baar aur jati thi. Key/quota
                // nishan saath ho toh backup key ka mauka
                // phir bhi rahega (neeche wala jaal).
                if (isModelNotFound(message) &&
                    (stopOnModelNotFound ||
                        !isKeyProblem(message))
                ) {
                    throw safeError
                }
                // Key ki galti: agli backup key, isi par
                // dobara koshish bekaar hai. Par aakhri/
                // akeli key par bheed (429) ho toh asal
                // chat wala jaal yaha bhi: server ke kahe
                // samay (<=20s) ruk kar isi key par dobara
                // — pehle aux/subagent/MoA chhote 429 par
                // turant marte the, Google-login par backup
                // key hoti hi nahi.
                if (isKeyProblem(message)) {
                    val rateLimit = listOf(
                        "http 429", "resource_exhausted",
                        "rate_limit", "rate limit",
                        "too many requests"
                    ).any { it in message } ||
                        hasErrorTag(message, "429")
                    // Peeche dusra raasta khada ho
                    // (retryRateLimit band) toh 429 par
                    // yahi rukna nahi — agli key/dusra
                    // raasta turant aazmayega.
                    if (!retryRateLimit || !rateLimit ||
                        keyIndex != keys.lastIndex ||
                        attempt > 2
                    ) break
                    val serverWait = retryAfterSeconds(message)
                    if (serverWait != null && serverWait > 20) {
                        throw safeError
                    }
                    delay(
                        maxOf(
                            if (attempt == 1) 2_000L else 5_000L,
                            (serverWait ?: 0) * 1_000L
                        )
                    )
                    continue
                }
                // Server bheed/network: isi key par 2 baar
                // aur, phir haar (backup key server ki
                // gadbad ka ilaaj nahi hai). Khaamosh
                // server (stall jaal) bhi wahi net wali
                // baat hai — pehle uske shabdon ka koi
                // match nahi tha, jabki adhuri line par
                // kata stream ("stream beech me kat")
                // dobara koshish pata tha. Beech-stream
                // error me HTTP code tag bankar aata hai
                // ("[503]"), woh bhi wahi pehchan hai.
                // Pakka mana wala 4xx ho toh body ke
                // koi bhi nishan ("http 503",
                // "internal_error", "[503]" aadi)
                // retry nahi banayenge — jaal poori
                // pehchan par hai, sirf aam shabdon
                // par nahi.
                val retryable = retryTransient &&
                    attempt <= 2 &&
                    !hasDeterministic4xx(message) &&
                    (listOf(
                    "network galti", "stream beech me kat",
                    "jawab nahi de raha",
                    "http 408", "http 500", "http 502",
                    "http 503", "http 504", "http 529",
                    "deadline_exceeded", "internal_error"
                ).any { it in message } ||
                    listOf(
                        "overloaded", "unavailable",
                        "internal error"
                    ).any { it in message } || listOf(
                    "408", "500", "502", "503", "504", "529"
                ).any { hasErrorTag(message, it) })
                if (!retryable) throw safeError
                // 503/529 par bhi server ka rukne ka samay
                // maano — usse pehle dobara call wahi
                // bheed phir layegi; 20s se zyada rukna
                // peeche wale kaam ko phansa dega.
                val serverWait = retryAfterSeconds(message)
                if (serverWait != null && serverWait > 20) {
                    throw safeError
                }
                delay(
                    maxOf(
                        if (attempt == 1) 2_000L else 5_000L,
                        (serverWait ?: 0) * 1_000L
                    )
                )
            }
        }
        // Agli key hai hi nahi toh aakhri galti hi jawab hai.
        if (keyIndex == keys.lastIndex) {
            throw lastError
                ?: ModelCallException("Model jawab nahi aaya.")
        }
    }
    throw lastError ?: ModelCallException("Model jawab nahi aaya.")
}

/**
 * Naam-na-mile wali galti ki pehchan. Beech-stream error
 * event me HTTP code hota hi nahi, sirf status/shabd aate
 * hain — isliye shabd-nishan lazmi hain. Akela HTTP 404 bhi
 * ginna hai par key/quota nishan ke saath nahi: pata (URL)
 * galat ho toh asal model bhi wahi 404 dega, ek tez call
 * aur lagegi, asal wajah chhupati nahi.
 */
private fun primaryHttpCode(lowerMessage: String): Int? =
    Regex("""http (\d{3})""")
        .find(lowerMessage.take(64))?.groupValues?.get(1)
        ?.toIntOrNull()

fun isModelNotFound(lowerMessage: String): Boolean {
    // §409: asal code 401/403/429/422 ho toh body ke
    // "does not exist" jaise shabd model-na-mile
    // nahi hain — galat fallback se prompt dusre
    // provider tak jata tha.
    val primary = primaryHttpCode(lowerMessage)
    if (primary != null && primary !in
        listOf(400, 404)
    ) {
        return false
    }
    // 5xx/408 ke body me "does not exist" jaise shabd
    // model-na-mile nahi hai — warna asal-model/
    // dusra-dimag fallback se wahi POST dohra jata
    // tha jabki pehla kaam shuru ho chuka ho sakta
    // tha (isServerSideError wala hi jaal).
    if (isServerSideError(lowerMessage)) return false
    val markers = listOf(
        "model_not_found", "model not found",
        "not_found_error", "not found for api version",
        "is not a valid model", "no endpoints found",
        "not supported for generatecontent",
        "unknown model", "invalid model"
    )
    if (markers.any { it in lowerMessage }) return true
    // "does not exist" akela kaafi nahi (file bhi
    // nahi hoti) — model ke saath ho tabhi.
    if ("does not exist" in lowerMessage &&
        "model" in lowerMessage
    ) {
        return true
    }
    // Beech-stream error me HTTP code/status tag bankar
    // aata hai ("[404 NOT_FOUND]", wajah ke shabd aam
    // "Requested entity was not found" jaise) — pehle
    // woh pehchan hi nahi hoti thi, asal model wala
    // fallback chalta hi nahi tha.
    return ("http 404" in lowerMessage ||
        hasErrorTag(lowerMessage, "404") ||
        hasErrorTag(lowerMessage, "not_found")) &&
        !isKeyProblem(lowerMessage)
}

/**
 * ProviderErrorText wajah ke code tag bankar jodta hai:
 * "sandes [429 RESOURCE_EXHAUSTED]". Beech-stream error
 * me HTTP code wala "http 429" hissa hota hi nahi, sirf
 * yahi tag rehta hai — tag ke andar poora shabd mile
 * tabhi pehchan hai, sandes ke beech ka ank nahi.
 */
fun hasErrorTag(
    lowerMessage: String,
    tag: String
): Boolean =
    // Sirf kone-wale dabbe ke andar ka poora shabd:
    // sandes ke beech ka ank ("429 token lage") tag
    // nahi hai, aur "[retry-after:429s]" bhi nahi.
    Regex("""\[([^\]]*)\]""").findAll(lowerMessage)
        .any { group ->
            group.groupValues[1].split(' ').any {
                it == tag
            }
        }

/** Do naam asal me ek hi model hain ya nahi — provider ke
 *  saaf roop se milao (Gemini "google/x" aur "x" ek hi hai). */
private fun normalizedModelName(
    kind: ProviderKind,
    raw: String
): String {
    val cleaned = cleanModelName(raw)
    return if (kind == ProviderKind.GEMINI ||
        kind == ProviderKind.GOOGLE_LOGIN
    ) {
        // GeminiClient wali hi safai: chipka "?alt=..."
        // /"#..." ya aakhir ka "/" asal naam ka hissa
        // nahi hai — warna ek hi model do naam lagta
        // tha aur wahi call dobara jati thi.
        cleaned.trimEnd('/')
            .substringBefore('?')
            .substringBefore('#')
            .removePrefix("models/")
            .substringAfterLast('/')
            .substringBefore(':')
            .filterNot { it.isWhitespace() }
    } else {
        cleaned
    }
}

/**
 * Raasta badalne layak galti: key/quota wali, Google
 * login wali (login purana, purane Antigravity version
 * par Google ki rok), ya ChatGPT login wali (login
 * purana, plan quota khatam, plan-access band, model/
 * feature is raaste par nahi chalta). Server bheed/
 * network par raasta badalna ilaaj nahi — woh retry
 * ka kaam hai.
 */
fun isRouteProblem(lowerMessage: String): Boolean =
    isKeyProblem(lowerMessage) ||
        // Model is raaste par hai hi nahi (retired/
        // plan me nahi) toh dusra dimag asal ilaaj
        // hai — pehle kataar yahi ruk jati thi, dusra
        // dimag setup hote hue bhi jawab nahi milta tha.
        isModelNotFound(lowerMessage) || listOf(
        "google-login", "unsupported_client",
        "no longer supported",
        "chatgpt-login",
        // Ajnabi tool namespace is raaste ki seema hai,
        // jawab ki galti nahi — pehle yeh nishan kataar
        // ko dikhta hi nahi tha, dusra dimag aazmaya hi
        // nahi jata tha (plan-scope wala hi jaal).
        "chatgpt-namespace",
        "subscription_sharing_usage_limit_exceeded",
        "subscription_sharing_invalid_user",
        "subscription_sharing_user_not_eligible",
        "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability",
        "chatpass_v2_scope_not_authorized",
        "chatpass_v2_invalid_authorization_context"
    ).any { it in lowerMessage }

/**
 * Asal HTTP code pakka mana wala 4xx hai kya
 * (400/401/403/404/422 — 408/429 bheed wale hain,
 * woh nahi). Pehla "http NNN" hi pakka code hai
 * (isServerSideError wala hi aakar); woh na ho toh
 * beech-stream wala tag. Aisi galti par body ke
 * aam shabd ("unavailable"/"overloaded"/"internal
 * error") use asthaayi nahi banayenge — wahi mari
 * call dobara ghumti thi / dusra dimag bekaar
 * aazmaya jata tha.
 */
fun hasDeterministic4xx(lowerMessage: String): Boolean {
    val primary = Regex("""http (\d{3})""")
        .find(lowerMessage.take(64))?.groupValues?.get(1)
        ?.toIntOrNull()
    if (primary != null) {
        return primary in setOf(400, 401, 403, 404, 422)
    }
    return listOf("400", "401", "403", "404", "422").any {
        hasErrorTag(lowerMessage, it)
    }
}

/**
 * Asthaayi server/network gadbad: isi raaste par retry
 * khatm hone ke baad dusra dimag aazmane layak hai
 * (§345). Pehle retry waisa hi chalta hai — bheed par
 * turant switch nahi hota, switch retry ke baad hi.
 */
fun isTransientRouteProblem(lowerMessage: String): Boolean =
    // Pakka mana wala 4xx ho toh body ke koi bhi
    // nishan ("http 503", "internal_error",
    // "[503]" aadi) raasta nahi badlwayenge — jaal
    // poori pehchan par hai.
    !hasDeterministic4xx(lowerMessage) &&
    (listOf(
        // Khaali jawab exception bankar aaye toh bhi
        // dusra dimag ilaaj hai (§371): pehle khaali
        // result par hi switch hota tha, HTTP 200 par
        // khaali body wala exception kataar yahi rok
        // deta tha. safety-block jaan-bujh kar bahar
        // hai — woh switch nahi hoga.
        "khaali jawab", "koi jawab nahi aaya",
        "abnormal-finish", "malformed-tool-call",
        "unsupported-language",
        "network galti", "stream beech me kat",
        "jawab nahi de raha",
        "http 408", "http 500", "http 502",
        "http 503", "http 504", "http 529",
        "overloaded_error", "deadline_exceeded",
        "internal_error"
    ).any { it in lowerMessage } ||
        listOf(
            "overloaded", "unavailable",
            "internal error"
        ).any { it in lowerMessage } ||
        listOf("408", "500", "502", "503", "504", "529")
            .any { hasErrorTag(lowerMessage, it) })

private val KEY_PROBLEM_MARKERS = listOf(
    "http 401", "http 403", "http 429", "http 402",
    "api key not valid", "api_key_invalid",
    "invalid api key", "api key expired",
    "api_key_expired", "permission_denied",
    "permission denied", "authentication_error",
    "insufficient_quota", "billing",
    "resource_exhausted", "quota", "rate_limit",
    "rate limit", "too many requests",
    // Beech-stream error event me HTTP code hota hi
    // nahi, sirf code/status aata hai — yeh wahi
    // pehchan hain jo errorLine pehle se quota/key
    // maanti hai (OpenAI invalid_api_key, Anthropic
    // credit balance/permission_error, Google
    // UNAUTHENTICATED/FAILED_PRECONDITION). Pehle
    // yaha na hone se aisi galti par backup key/
    // dusra raasta aazmaya hi nahi jata tha.
    "invalid_api_key", "credit balance",
    "failed_precondition", "permission_error",
    "unauthenticated"
)

/**
 * 400 par chalne wale pakke nishan (§415): asal
 * key-galti 400 par aati hai (Gemini
 * API_KEY_INVALID, Anthropic credit balance,
 * Google FAILED_PRECONDITION), par validation
 * wale 400 ke shabdon me aam "quota"/"billing"
 * bhi aa sakta hai — woh nishan yaha nahi hain.
 * Chat wali isKeyProblem aur isKeyQuotaRefusal
 * dono yahi suchi maante hain, taaki dono raaste
 * ek hi pehchan par chalein.
 */
private val STRICT_400_KEY_MARKERS = listOf(
    "api_key_invalid", "invalid_api_key",
    "api key not valid", "api_key_expired",
    "api key expired", "credit balance",
    "failed_precondition", "permission_error",
    "authentication_error", "unauthenticated",
    // §420: pakke underscore code-roop bhi — gateway
    // 400 par insufficient_quota de toh backup/dusra
    // dimag ruk jata tha. Aam shabd phir bhi bahar.
    "insufficient_quota", "resource_exhausted",
    "rate_limit", "permission_denied",
    "invalid api key"
)

/**
 * Pakke key/quota code-nishan: KEY_PROBLEM_MARKERS
 * me se woh jo asal code/phrase hain, aam shabd
 * ("quota", "billing", "rate limit", "too many
 * requests", "permission denied") nahi. Beech-
 * stream validation galti ke shabdon me woh aam
 * shabd aa sakte hain, par yeh nishan aaye hon
 * toh key/quota hi asal wajah hai.
 */
private val DEFINITE_KEY_MARKERS = listOf(
    "api key not valid", "api_key_invalid",
    "invalid api key", "api key expired",
    "api_key_expired", "permission_denied",
    "authentication_error", "insufficient_quota",
    "resource_exhausted", "rate_limit",
    "invalid_api_key", "credit balance",
    "failed_precondition", "permission_error",
    "unauthenticated"
)

/**
 * Pakki mana wali (deterministic) galti ke code
 * tag: request hi galat hai, key badalne se wahi
 * mana phir milega. Beech-stream error me HTTP
 * code hota nahi, sirf yahi tag rehta hai — aisi
 * galti ke shabdon me "quota"/"billing"/"rate
 * limit" aa jaye (jaise "'quota' field is not
 * supported") toh woh key/quota pehchan nahi hai.
 */
private val DETERMINISTIC_ERROR_TAGS = listOf(
    "invalid_request_error", "invalid_argument",
    "invalid_request", "validation_error",
    "bad_request", "context_length_exceeded",
    "content_policy_violation", "safety-block",
    "model_not_found", "not_found_error",
    "not_found", "unimplemented", "out_of_range",
    "request_too_large", "payload_too_large"
)

/**
 * Shudh model-na-mile (key/quota nishan bina): backup
 * key usi galat model naam se ghumana bekaar hai
 * (§371) — seedha dusra dimag aazmayega. Key nishan
 * saath ho toh backup key wala purana raasta hi hai.
 */
fun isPureModelNotFound(lowerMessage: String): Boolean =
    isModelNotFound(lowerMessage) &&
        !isKeyProblem(lowerMessage)

/**
 * Asal HTTP code server-gadbad (5xx) hai ya nahi.
 * Pehla "http NNN" hi pakka code hai (client ka
 * apna aakar: "Server galti HTTP 500: <body>") —
 * body ke shabdon me baad me aaya ank code nahi.
 * Beech-stream me code tag bankar aata hai.
 *
 * Yeh jaal isliye: 5xx ke jawab-body me "quota"
 * shabd hote hi isKeyProblem sach ho jata tha aur
 * backup key se wahi POST dobara jaata tha, jabki
 * pehla kaam server par shuru ho chuka ho sakta
 * tha (dohra kharcha/side-effect). 5xx par ilaaj
 * isi key par seemit retry hai, backup key nahi —
 * isKeyQuotaRefusal wala hi niyam chat par bhi.
 */
fun isServerSideError(lowerMessage: String): Boolean {
    // Sirf shuruaat ka code: asal aakar "Server galti
    // HTTP 500: ..." / "khaali jawab diya (HTTP 500)"
    // hai, nishan-laga roop ("quota-login-hint: ...")
    // bhi 64 akshar me aa jata hai. Body ke beech
    // udhrit "http 429" asal code ko nahi badlega.
    val primary = Regex("""http (\d{3})""")
        .find(lowerMessage.take(64))?.groupValues?.get(1)
        ?.toIntOrNull()
    if (primary != null) {
        return primary in 500..599 || primary == 408
    }
    if (listOf("401", "402", "403", "429").any {
            hasErrorTag(lowerMessage, it)
        }
    ) {
        return false
    }
    return listOf(
        "408", "500", "502", "503", "504", "529"
    ).any { hasErrorTag(lowerMessage, it) }
}

private fun isKeyProblem(lowerMessage: String): Boolean {
    // §409: asal code key/quota wala na ho (400/422
    // validation me "quota" shabd) toh backup key
    // ghumana bekaar hai aur prompt har fallback
    // provider ko jata tha.
    // §415: par kuch asal key-galti HTTP 400 par hi
    // aati hai (Gemini API_KEY_INVALID, Anthropic
    // credit balance, Google FAILED_PRECONDITION) —
    // chat message me "http 400" prefix hote hi pehle
    // backup key / dusra dimag ruk jata tha, jabki
    // isKeyQuotaRefusal wahi pehchan 400 par maanta
    // hai. 400 par sirf pakke code-nishan chalenge,
    // aam "quota"/"billing" shabd nahi (§409 waisa hi).
    val primary = primaryHttpCode(lowerMessage)
    if (primary == 400) {
        return STRICT_400_KEY_MARKERS.any {
            it in lowerMessage
        }
    }
    if (primary != null && primary !in
        listOf(401, 402, 403, 429)
    ) {
        return false
    }
    if (primary == null) {
        // Beech-stream galti me HTTP code tag bankar
        // aata hai ("[400 invalid_argument]") —
        // wahi niyam jo asal code par hai: 400 par
        // sirf pakke nishan, 404/422 par key-galti
        // hai hi nahi. Pehle tag wala 400 aam
        // shabdon se backup key ghuma deta tha.
        if (hasErrorTag(lowerMessage, "400")) {
            return STRICT_400_KEY_MARKERS.any {
                it in lowerMessage
            }
        }
        if (listOf("404", "422").any {
                hasErrorTag(lowerMessage, it)
            }
        ) {
            return false
        }
        // Pakki mana wala code tag ho toh aam shabd
        // ("quota"/"billing"/"rate limit") key/
        // quota pehchan nahi banenge — validation
        // galti "'quota' field is not supported
        // [invalid_request_error]" par backup key
        // aur dusra dimag bekaar ghumta tha, prompt
        // har fallback provider ko jata tha. Pakka
        // key/quota code-nishan ya 401/402/403/429
        // tag saath ho toh wohi asal wajah hai
        // (Anthropic credit balance invalid_request_
        // error ke saath hi aata hai), woh chalega.
        if (DETERMINISTIC_ERROR_TAGS.any {
                hasErrorTag(lowerMessage, it)
            }
        ) {
            return !isServerSideError(lowerMessage) &&
                (DEFINITE_KEY_MARKERS.any {
                    it in lowerMessage
                } || listOf("401", "402", "403", "429")
                    .any { hasErrorTag(lowerMessage, it) })
        }
    }
    return !isServerSideError(lowerMessage) &&
        (KEY_PROBLEM_MARKERS.any { it in lowerMessage } ||
        // Beech-stream error me sirf code tag rehta hai
        // ("[429]", "[401]") — shabd-nishan na ho toh
        // pehle backup key / dusra dimag aazmaya hi
        // nahi jata tha, quota par kataar ruk jati thi.
        listOf("401", "402", "403", "429").any {
            hasErrorTag(lowerMessage, it)
        })
}

/**
 * Ek raaste ki key kataar: asal key pehle, phir backup
 * pool, dohre bina. Ek bhi key na ho toh ek khaali
 * koshish — bina key wale local provider par purana
 * bartav (header hi nahi jata) waisa hi rahega.
 * Chat/aux ke alawa tasveer/awaaz-likhai/video/model-
 * suchi wali call bhi yahi kataar ghumati hain; pehle
 * woh sirf asal key par atki rehti thi, backup rakhi
 * hote hue bhi bina koshish fail ho jati thi.
 */
fun keyPoolOf(snap: ProviderSnapshot): List<String> {
    val keys = (listOf(snap.apiKey) + snap.backupKeys)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    return keys.ifEmpty { listOf("") }
}

/**
 * Kaam shuru hone ke baad dobara bhejna roko kya.
 * Server asal event/soch/tool tukda bhej chuka ho aur
 * phir asthaayi galti (network/stall/5xx) aaye toh wahi
 * maang isi key, backup key ya dusre dimag par dobara
 * bhejna dohra kharcha hai — pehla kaam server par ho
 * chuka/bill ho chuka ho sakta hai. Key/quota/login/
 * model-na-mile mana isse bahar hai: server ne aage kaam
 * mana kiya hai, dusra raasta wahi asal ilaaj hai
 * (teen-dimag kataar ka pakka niyam). Kul stream seema
 * paar ho toh bhi dobara nahi — wahi lambi call phir
 * ghumegi. Pehle-event se pehle ki galti par purana
 * retry waisa hi hai.
 */
fun retryBlockedAfterStart(error: ModelCallException): Boolean {
    if (error.streamDeadlineExceeded) return true
    if (!error.generationStarted) return false
    val lower = (error.message ?: "").lowercase()
    // Key/quota/login mana ke message me "unavailable"
    // jaisa asthaayi shabd bhi ho toh bhi dusra dimag
    // chalega — route-mana pehle jeet-ta hai (§397).
    // Sirf asthaayi galti (route-mana bina) band hai.
    return !isRouteProblem(lower)
}

/**
 * Server ka saaf key/quota mana: HTTP code 401/402/403/
 * 429, ya 400 par jawab ke shabdon me wahi pehchan jo
 * chat wali isKeyProblem maanti hai (Gemini galat key
 * par 400 + API_KEY_INVALID, Anthropic credit balance
 * par 400 deta hai). Sirf isi haalat me agli backup
 * key aazmayi jati hai — server ne kaam shuru hi nahi
 * kiya, natija aaya hi nahi, isliye dohra kharcha nahi
 * banta. Safal jawab (natija aa chuka, kharcha lag
 * chuka), 5xx ya network galti (kaam shuru hua ho
 * sakta hai) par yeh kabhi sach nahi hota aur dobara
 * call nahi jati — pehle shabd-nishan har code par
 * chalta tha, isliye tasveer/video create par 500 ke
 * jawab me "quota" shabd hote hi dusri key se wahi
 * create dobara ja sakta tha, jabki pehla kaam server
 * par shuru ho chuka ho sakta tha.
 */
fun isKeyQuotaRefusal(code: Int, body: String): Boolean =
    code == 401 || code == 402 || code == 403 ||
        code == 429 ||
        // Kachche body me "http 400" prefix hota hi
        // nahi, isliye isKeyProblem ka 400 wala sakht
        // jaal (§415) chalta hi nahi tha aur
        // validation wale 400 ke aam shabd ("quota"/
        // "billing") backup key ghuma dete the —
        // chat wale raaste ke bilkul ulta. Prefix
        // jod kar wahi sakht pehchan chalao.
        (code == 400 && isKeyProblem(
            "http 400 " + body.lowercase()
        ))

/**
 * Safety par ruka jawab (Gemini SAFETY aadi, Anthropic
 * refusal, OpenAI content_filter): saath aayi tool maang
 * kabhi nahi chalegi. Client safety jaal sirf khaali
 * tool-suchi par lagta tha — text/tool dono aaye hon toh
 * aadhi maang asal chat me chal padti thi, jabki jawab
 * udhar se roka gaya tha. Dikhne wala text ho toh woh
 * (client ka kata-note samet) waisa hi rahega, sirf tool
 * suchi saaf hogi; text hi na ho toh wahi maujooda
 * safety-block wajah jayegi jo khaali haal me jati hai
 * (Jenna ki boli wahi purani, nayi line nahi). Dono
 * streamChat raaste (asal chat + peeche wali call) yahi
 * jaal lagate hain, isliye koi client chhoota nahi.
 */
/**
 * §440: jawab adhura ruka kya — kata (length/
 * MAX_TOKENS/max_tokens), safety/refusal, error,
 * pause_turn, ya koi ajnabi finish. Sirf aam
 * pura-finish (stop/end_turn/tool maang) hi pura
 * hai; null matlab client ne koi finish nahi diya
 * (kata-note wahi sambhalta hai). Aux/MoA/plan/
 * subagent sab yahi ek pehchan use karte hain —
 * pehle har jagah apni adhuri suchi thi aur Gemini
 * SAFETY wala aadha saar cache me pakka ho jata tha.
 */
fun ChatResult.isAbnormalFinish(): Boolean {
    val finish = finishReason?.trim()?.lowercase()
    if (finish.isNullOrEmpty()) return false
    return finish !in setOf(
        "stop", "end_turn", "tool_calls",
        "tool_use", "function_call", "stop_sequence"
    )
}

fun ChatResult.clearToolsOnSafetyStop(): ChatResult {
    if (toolCalls.isEmpty()) return this
    val safetyStop = finishReason in setOf(
        // Gemini
        "SAFETY", "RECITATION", "BLOCKLIST",
        "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY",
        "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION",
        // Anthropic / OpenAI
        "refusal", "content_filter"
    )
    if (!safetyStop) return this
    if (!hasVisibleText(text)) {
        throw ModelCallException(
            "safety-block: jawab udhar se rok diya gaya"
        )
    }
    return copy(toolCalls = emptyList())
}
