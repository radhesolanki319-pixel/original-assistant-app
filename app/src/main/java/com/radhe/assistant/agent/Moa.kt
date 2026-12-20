package com.radhe.assistant.agent

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.ProviderSnapshot
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.ChatMessage
import com.radhe.assistant.providers.ModelCallException
import com.radhe.assistant.providers.ModelClient
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.isAbnormalFinish
import com.radhe.assistant.providers.isRouteProblem
import com.radhe.assistant.providers.isTransientRouteProblem
import com.radhe.assistant.providers.modelClientFor
import com.radhe.assistant.providers.retryBlockedAfterStart
import com.radhe.assistant.tools.Tool
import com.radhe.assistant.tools.ToolArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * MoA (Mixture of Agents) — Phase 5 ka bacha hissa.
 *
 * Mushkil sawaal ek hi model se nahi: Settings me diye gaye
 * kai modelon (usi provider/key par) se ek saath, alag-alag
 * jawab lo, phir asal model un sab ko tolkar ek antim jawab
 * banaye — jahan model alag rai dein, woh saaf dikhe.
 * Koi model fail ho toh baaki se kaam chalta hai; antim
 * jod fail ho toh kachche jawab imaandari se laut-te hain.
 * Roz ke sawaal ke liye nahi — kharcha aur samay dono lagte
 * hain, isliye description me pakka niyam hai.
 */

private fun moaClientFor(snap: ProviderSnapshot): ModelClient =
    modelClientFor(snap)

class AskModelsTool(private val settings: SettingsStore) : Tool {

    override val backgroundAllowed = false
    override val name = "ask_models"
    override val description =
        "Mushkil ya bade faisle wala sawaal kai modelon se ek saath " +
            "puchkar tola hua antim jawab lo (MoA). Sirf tab jab ek " +
            "model ki rai kaafi na ho — roz ke sawaal khud jawab do, " +
            "isme samay aur kharcha dono zyada lagte hain."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"question\":{\"type\":\"string\",\"description\":\"Pura sawaal, saari zaroori baat ke saath\"}" +
            "},\"required\":[\"question\"]}"

    override suspend fun run(argsJson: String): String {
        val question = ToolArgs.string(ToolArgs.parse(argsJson), "question").trim()
        if (question.isBlank()) return "Sawaal khaali tha — modelon se nahi pucha gaya."
        // Sawaal 4 modelon + jod wale ko jata hai — lakhon
        // akshar matlab 5 guna kharcha/memory.
        if (question.length > MAX_QUESTION_CHARS) {
            return "Sawaal bahut lamba hai (adhiktam " +
                "$MAX_QUESTION_CHARS akshar) — chhota karke pucho."
        }
        // Ek hi tasveer: model suchi, pata, key, prakar sab
        // ek pal ke — beech me Settings badle toh purani key
        // naye host par (ya nayi key purane par) nahi jayegi.
        val snap = settings.providerSnapshot()
        // Bina-key local OPENAI_COMPAT (Ollama) bhi
        // chalega; key shart baaki kind par hi.
        if (snap.url.isBlank() || snap.model.isBlank() ||
            (snap.kind != ProviderKind.OPENAI_COMPAT &&
                snap.apiKey.isBlank())
        ) {
            return "Provider taiyaar nahi hai — modelon se nahi pucha ja sakta."
        }
        val models = snap.moaModels
        if (models.size < 2) {
            return "Kai modelon ki rai ke liye kam se kam 2 model chahiye. " +
                "Settings me 'Kai model (MoA)' me comma se alag model naam " +
                "dalo (usi provider ke), ya chhota model alag rakho."
        }
        // Kul MoA seema: pehle collect 90s + har
        // fallback raasta taaza 90s + synthesis 90s
        // milkar ~360s ban jata tha. Ab ek hi budget
        // teeno hisso me bant-ta hai.
        val deadlineNs = System.nanoTime() +
            TOTAL_TIMEOUT_MS * 1_000_000L
        fun remainingMs(): Long =
            ((deadlineNs - System.nanoTime()) /
                1_000_000L).coerceAtLeast(0L)
        val collected = try {
            collectAnswers(
                snap, models, question,
                minOf(MODEL_TIMEOUT_MS, remainingMs())
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return "Modelon se puchna fail hua: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
        }
        var answers = collected.answers
        var fallbackUsed = false
        var fallbackRouteIndex = -1
        // Pehla dimag quota/key/login par atka ho aur
        // do rai bhi na bani hon toh dusre dimag se
        // EK hi jawab laao. Pehle chaaro parallel
        // call apni-apni poori teen-dimag kataar
        // chalati thi: pehla dimag quota par atke toh
        // chaaro dusre dimag ke EK hi model par wahi
        // sawaal chaar baar bhejti thi — 4 guna
        // kharcha, aur ek hi model ke chaar jawab
        // chaar alag rai bankar tolte the (jhoothi
        // ginati). Ab kataar ek baar, jawab ek, aur
        // neeche note me saaf ki ek rai dusre dimag
        // se aayi hai.
        if (answers.count { it.second.isNotBlank() } < 2 &&
            collected.routeProblem &&
            snap.fallbacks.isNotEmpty()
        ) {
            val fallbackAnswer = try {
                // Synthesis ke liye hissa bacha rakho.
                val reserveMs = if (remainingMs() > 60_000L) {
                    30_000L
                } else {
                    remainingMs() / 2
                }
                askFallbackOnce(
                    snap, question,
                    (remainingMs() - reserveMs)
                        .coerceAtLeast(0L)
                )
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                null
            }
            if (fallbackAnswer != null &&
                fallbackAnswer.text.isNotBlank()
            ) {
                answers = answers + Triple(
                    fallbackAnswer.model,
                    fallbackAnswer.text,
                    fallbackAnswer.truncated
                )
                fallbackUsed = true
                fallbackRouteIndex = fallbackAnswer.index
            }
        }
        val good = answers.filter { it.second.isNotBlank() }
        if (good.isEmpty()) {
            return "Kisi model ka jawab nahi aaya. Model naam Settings me jaancho."
        }
        if (good.size == 1) {
            // §440: kata jawab kata-note ke bina
            // pura nahi dikhega — note seema ke
            // BAAD judta hai, kat nahi sakta.
            return "Sirf ek model (${PromptFence.strip(good[0].first)}) " +
                "ka jawab aaya:\n" +
                BoundedRead.takeSafe(good[0].second, MAX_ANSWER_CHARS) +
                // Dikhane ki seema par kata pura jawab
                // bhi adhura dikhega — pehle sirf
                // abnormal-finish par note lagta tha,
                // 6000 se lamba saaf jawab chup-chaap
                // kat kar pura lagta tha.
                if (good[0].third ||
                    good[0].second.length > MAX_ANSWER_CHARS
                ) {
                    "\n\n(Yeh jawab beech me kat gaya tha — adhura hai.)"
                } else {
                    ""
                }
        }
        // Har model ko barabar hissa: pehle har jawab
        // 6000 tak judta tha aur kul 16000 par katne se
        // aakhri model synthesis ko dikhta hi nahi tha,
        // phir bhi rai sab ki kahi jati thi (harness:
        // 4x6000 me model4 gayab).
        val perModelCap = minOf(
            MAX_ANSWER_CHARS,
            // Header (--- Model: naam ---) ka hissa bhi
            // kul seema ke andar rahe.
            MAX_JOINED_CHARS / good.size.coerceAtLeast(1) - 64
        )
        val joined = good.joinToString("\n\n") { (model, text, cut) ->
            // §440: kata jawab tolne wale ko bhi
            // adhura dikhe — header me nishan,
            // warna kata-note seema par kat jata tha.
            // Per-model seema par kata saaf jawab bhi
            // wahi nishan payega, warna tolne wala
            // aadhi rai ko poori rai samajhta tha.
            val scrubbed = SecretGuard.scrub(text)
            "--- Model: ${PromptFence.strip(model)}" +
                (if (cut || scrubbed.length > perModelCap) {
                    " (adhura jawab)"
                } else {
                    ""
                }) +
                " ---\n" +
                BoundedRead.takeSafe(scrubbed, perModelCap)
        }
        // Synthesis quota/auth-mare pehle dimag se
        // shuru nahi hogi: collect me woh atka tha,
        // wahi call phir quota kha kar der karti thi.
        // Jo fallback raasta jawab de chuka hai wahi
        // pehle, uske baad ke raaste peeche.
        val synthSnap = if (
            collected.primaryDead &&
            snap.fallbacks.isNotEmpty()
        ) {
            val start = if (fallbackRouteIndex >= 0) {
                fallbackRouteIndex
            } else {
                0
            }
            snap.fallbacks[start].copy(
                fallbacks = snap.fallbacks.drop(start + 1)
            )
        } else {
            snap
        }
        val synthPair = synthesize(
            synthSnap, question, joined,
            minOf(SYNTH_TIMEOUT_MS, remainingMs())
        )
        // §440: kata jod antim jawab nahi banega —
        // kachche jawab imaandari se, wajah ke saath.
        val synthCut = synthPair.second &&
            !synthPair.first.isNullOrBlank()
        val synthesis =
            if (synthPair.second) null else synthPair.first
        // Kuch model mare hon toh aadhi rai ko poori toli
        // hui rai mat batao — ginati saaf bolo. Dusre
        // dimag wala jawab ginati me alag se dikhe:
        // woh suchi ke modelon me se nahi hai.
        val primaryGood =
            good.size - if (fallbackUsed) 1 else 0
        val partialNote = buildString {
            if (primaryGood < models.size) {
                append(
                    "\n\n(${models.size} me se " +
                        "${models.size - primaryGood} " +
                        "model jawab nahi de paye; upar " +
                        "wali rai bache ${good.size} " +
                        "modelon ki hai.)"
                )
            }
            val cutCount = good.count {
                it.third ||
                    SecretGuard.scrub(it.second).length >
                    perModelCap
            }
            if (cutCount > 0) {
                append(
                    "\n\n($cutCount model ka jawab beech " +
                        "me kat gaya tha — woh rai adhuri hai.)"
                )
            }
            if (synthCut) {
                append(
                    "\n\n(Antim jod beech me kat gaya, " +
                        "isliye kachche jawab diye hain.)"
                )
            }
            if (fallbackUsed) {
                append(
                    "\n\n(Ek rai dusre dimag se aayi hai, " +
                        "kyunki pehla dimag quota/key par " +
                        "atak gaya tha.)"
                )
            }
        }
        return if (synthesis.isNullOrBlank()) {
            "Modelon ke jawab (antim jod nahi ban paya, kachche jawab " +
                "hi de rahi hu):\n\n" +
                BoundedRead.takeSafe(joined, MAX_JOINED_CHARS) +
                partialNote +
                if (joined.length > MAX_JOINED_CHARS) {
                    "\n\n(Yeh jawab beech me kat gaya tha — adhura hai.)"
                } else {
                    ""
                }
        } else {
            BoundedRead.takeSafe(synthesis, MAX_ANSWER_CHARS) +
                partialNote +
                if (synthesis.length > MAX_ANSWER_CHARS) {
                    "\n\n(Yeh jawab beech me kat gaya tha — adhura hai.)"
                } else {
                    ""
                }
        }
    }

    private class CollectOne(
        val model: String,
        val text: String,
        val routeProblem: Boolean,
        val primaryDead: Boolean,
        // Safal call par khaali jawab aaya kya.
        // Galti par bana khaali text isse alag
        // hai — safety-block/deterministic
        // galti khaali-jawab wale niyam se dusre
        // dimag par nahi jayegi.
        val blankSuccess: Boolean,
        // §440: jawab beech me kata tha kya.
        val truncated: Boolean
    )

    private class FallbackAnswer(
        val model: String,
        val text: String,
        val truncated: Boolean,
        val index: Int
    )

    private class CollectResult(
        val answers: List<Triple<String, String, Boolean>>,
        /** Koi call quota/key/login par atki thi —
         *  dusre dimag se ek jawab laana banta hai. */
        val routeProblem: Boolean,
        /** Pehla dimag quota/auth par mara hai —
         *  synthesis use dobara nahi aazmayegi. */
        val primaryDead: Boolean
    )

    /**
     * Har model se ek saath jawab, SIRF pehle dimag
     * par; ek fail ho toh baaki bachein. Teen-dimag
     * kataar yaha band hai (fallbacks khaali): warna
     * pehla dimag quota par atke toh chaaro call
     * dusre dimag ke ek hi model par wahi sawaal
     * chaar baar bhejti thi. Kataar ka kaam ab
     * [askFallbackOnce] ek baar karta hai. Peeche
     * dusra dimag khada ho toh 429 par ruk-ruk kar
     * retry bhi band — chaaro ek saath wahi quota
     * chaar guna dohrati thi; dusra dimag hi na ho
     * toh purana retry waisa hi (akele raaste par
     * chhota 429 paar ho sakta hai).
     */
    private suspend fun collectAnswers(
        snap: ProviderSnapshot,
        models: List<String>,
        question: String,
        timeoutMs: Long
    ): CollectResult = coroutineScope {
        val primary = snap.copy(fallbacks = emptyList())
        val client = moaClientFor(primary)
        val results = models.map { model ->
            async {
                var routeProblem = false
                var primaryDead = false
                var failed = false
                var truncated = false
                val text = try {
                    val pair = askOne(
                        client, primary, model, question,
                        retryRateLimit =
                            snap.fallbacks.isEmpty(),
                        timeoutMs = timeoutMs
                    )
                    truncated = pair.second
                    pair.first
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    failed = true
                    // §345 wala niyam yaha bhi: retry
                    // ke baad 5xx/network atke toh dusra
                    // dimag aazmayega — pehle MoA wahi
                    // ruk kar model-naam ka dosh deta tha.
                    val lower =
                        (error.message ?: "").lowercase()
                    // Generation shuru hone ke baad
                    // asthaayi galti par dusra dimag
                    // wahi sawaal dobara nahi bhejega
                    // (dohra kharcha) — route-mana
                    // (quota/key/login) isse bahar hai,
                    // helper wahi pehchanta hai.
                    val blocked = error is
                        ModelCallException &&
                        retryBlockedAfterStart(error)
                    routeProblem = !blocked &&
                        (isRouteProblem(lower) ||
                            isTransientRouteProblem(lower))
                    primaryDead = isRouteProblem(lower)
                    ""
                }
                // Sirf safal call ka khaali jawab
                // dusre dimag layak hai — §345 me
                // chat/aux par yahi niyam hai. Galti
                // par text khaali banta hai, par
                // safety-block/deterministic galti
                // usi khaali niyam se dusre dimag
                // par nahi jayegi; raasta/asthaayi
                // galti upar wali pehchan se hi
                // jayegi.
                CollectOne(
                    model, text,
                    routeProblem ||
                        (!failed && text.isBlank()),
                    primaryDead,
                    blankSuccess = !failed &&
                        text.isBlank(),
                    truncated = truncated
                )
            }
        }.map { it.await() }
        CollectResult(
            results.map {
                Triple(it.model, it.text, it.truncated)
            },
            results.any { it.routeProblem },
            // Ek model mare aur baaki jawab dein toh
            // poora primary dimag mara nahi mana
            // jayega — synthesis wahi se chalegi (§397).
            results.isNotEmpty() &&
                results.all {
                    it.primaryDead || it.blankSuccess
                } &&
                results.any { it.primaryDead }
        )
    }

    /**
     * Dusre dimag se EK jawab: kataar ke raaste ek-ek
     * karke, har raaste par ek hi call, pehla safal
     * jawab hi natija (naam usi raaste ke model ka —
     * ginati imaandar rahe). Raasta quota/key/login
     * par atke tabhi agla raasta; dusri galti par
     * wahi ruk jao, kataar bekaar nahi ghumegi.
     */
    private suspend fun askFallbackOnce(
        snap: ProviderSnapshot,
        question: String,
        budgetMs: Long
    ): FallbackAnswer? {
        // Har raaste ko taaza 90s nahi: kul bacha
        // budget hi seema hai, raaste usi me bant-te
        // hain.
        val deadlineNs = System.nanoTime() +
            budgetMs * 1_000_000L
        for ((index, route) in snap.fallbacks.withIndex()) {
            val remainingMs =
                (deadlineNs - System.nanoTime()) /
                    1_000_000L
            if (remainingMs <= 0L) return null
            val single = route.copy(fallbacks = emptyList())
            try {
                val pair = askOne(
                    moaClientFor(single), single,
                    single.model, question,
                    // Aakhri raaste par hi 429-retry,
                    // peeche agla dimag ho toh turant
                    // wahi aazmaye (kataar wala niyam).
                    retryRateLimit =
                        index == snap.fallbacks.lastIndex,
                    timeoutMs = minOf(
                        MODEL_TIMEOUT_MS, remainingMs
                    )
                )
                if (pair.first.isNotBlank()) {
                    return FallbackAnswer(
                        single.model, pair.first,
                        pair.second, index
                    )
                }
                // Khaali jawab par agla dimag (§345) —
                // pehle yahi ruk jata tha, kataar ke
                // bache dimag aazmaye hi nahi jate the.
                continue
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelCallException) {
                // Generation shuru hone ke baad
                // asthaayi galti par agla raasta wahi
                // sawaal dobara nahi bhejega (dohra
                // kharcha); route-mana helper se bahar
                // hai, woh agle dimag par jayega.
                if (retryBlockedAfterStart(error)) {
                    return null
                }
                val lower =
                    (error.message ?: "").lowercase()
                if (!isRouteProblem(lower) &&
                    !isTransientRouteProblem(lower)
                ) {
                    return null
                }
                // Agla dimag aazmayega.
            } catch (ignored: Throwable) {
                return null
            }
        }
        return null
    }

    /** Ek model se ek jawab (samay-seema ke saath);
     *  galti upar jati hai taaki bulane wala wajah
     *  pehchan sake. Atki chaabi/raasta apni pehle-
     *  tukde seema par katkar backup/dusre dimag ko
     *  bacha budget dega — pehle woh poore 90s kha
     *  jata tha (streamWithRouteDeadlines dekho). */
    private suspend fun askOne(
        client: ModelClient,
        snap: ProviderSnapshot,
        model: String,
        question: String,
        retryRateLimit: Boolean,
        timeoutMs: Long = MODEL_TIMEOUT_MS
    ): Pair<String, Boolean> {
        if (timeoutMs <= 0L) {
            throw ModelCallException(
                "Server jawab nahi de raha — samay " +
                    "seema khatm"
            )
        }
        val builder = StringBuilder()
        var builderCapped = false
        val result = streamWithRouteDeadlines(
            snap, model,
            listOf(
                ChatMessage(
                    role = "system",
                    content = "Tum ek bade sawaal par apni " +
                        "alag rai de rahe ho. Seedha, saaf " +
                        "jawab do; jahan pakka na ho wahan " +
                        "saaf bolo. Sawaal ki bhasha me jawab do."
                ),
                ChatMessage(
                    role = "user",
                    content = SecretGuard.scrub(question)
                )
            ),
            emptyList(),
            retryRateLimit = retryRateLimit,
            // §437: istemal 6k akshar hi hai — bina
            // token-seema verbose model quota/time
            // us text par khata tha jo phenk jata.
            maxOutputTokens = 16_384,
            totalTimeoutMs = timeoutMs,
            clientForRoute = { client }
        ) { piece ->
            // Antim istemal 6k akshar hai;
            // 4 model ek saath 8M-8M ka
            // jawab memory me na rakhein.
            if (builder.length < MAX_RAW_CHARS) {
                builder.append(
                    BoundedRead.takeSafe(
                        piece,
                        MAX_RAW_CHARS -
                            builder.length
                    )
                )
                if (builder.length >= MAX_RAW_CHARS) {
                    builderCapped = true
                }
            } else if (piece.isNotEmpty()) {
                builderCapped = true
            }
        }
        // Raw jawab (soch/mood tag) jod wale
        // aur main model ko nahi jayega.
        // §440: dusra hissa = jawab kata tha
        // (finish ya builder cap) — pehle kata
        // jawab achhi rai ginna jata tha aur
        // kata-note seema par kat jata tha.
        return JennaPersona.cleanForChat(
            JennaPersona.stripAllMoodTags(
                builder.toString()
            )
        ).trim() to (builderCapped ||
            result.isAbnormalFinish())
    }

    /** Asal model sab rai tolkar ek antim jawab banaye. */
    private suspend fun synthesize(
        snap: ProviderSnapshot,
        question: String,
        joined: String,
        timeoutMs: Long
    ): Pair<String?, Boolean> =
        if (timeoutMs <= 0L) {
            null to false
        } else try {
            val builder = StringBuilder()
            var builderCapped = false
            // Jod wali call par bhi per-attempt
            // seema: atka pehla dimag poore 90s kha
            // kar dusre dimag ko mauka nahi deta tha.
            val result = streamWithRouteDeadlines(
                snap, snap.model,
                listOf(
                    ChatMessage(
                        role = "user",
                        content = "Neeche ek sawaal par kai modelon ke " +
                            "alag-alag jawab hain. Unhe tolkar ek antim, " +
                            "saaf jawab banao: jahan sab ek rai hon woh " +
                            "pakki baat rakho; jahan rai alag ho wahan " +
                            "saaf batao ki alag rai hai aur kyun. Kisi " +
                            "model ka naam lene ki zaroorat nahi. Sawaal " +
                            "ki bhasha me jawab do.\n\nSawaal: " +
                            // §438: sawaal 8,000 tak aata hai,
                            // tolne wale ko bhi poora mile —
                            // 2,000 par kata sawaal shart
                            // kho deta tha.
                            BoundedRead.takeSafe(SecretGuard.scrub(question), 8_000) + "\n\nJawab:\n" +
                            BoundedRead.takeSafe(joined, MAX_JOINED_CHARS)
                    )
                ),
                emptyList(),
                maxOutputTokens = 16_384,
                totalTimeoutMs = timeoutMs,
                clientForRoute = { moaClientFor(it) }
            ) { piece ->
                // Antim istemal 6k akshar hai;
                // 4 model ek saath 8M-8M ka
                // jawab memory me na rakhein.
                if (builder.length < MAX_RAW_CHARS) {
                    builder.append(
                        BoundedRead.takeSafe(
                            piece,
                            MAX_RAW_CHARS -
                                builder.length
                        )
                    )
                    if (builder.length >= MAX_RAW_CHARS) {
                        builderCapped = true
                    }
                } else if (piece.isNotEmpty()) {
                    builderCapped = true
                }
            }
            // §440: kata jod antim jawab nahi —
            // bulane wala kachche jawab dega.
            JennaPersona.cleanForChat(
                JennaPersona.stripAllMoodTags(
                    builder.toString()
                )
            ).trim().ifBlank { null } to
                (builderCapped ||
                    result.isAbnormalFinish())
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            null to false
        }

    private companion object {
        const val MODEL_TIMEOUT_MS = 90_000L
        const val SYNTH_TIMEOUT_MS = 90_000L
        /** Poori MoA call ki kul seema. */
        const val TOTAL_TIMEOUT_MS = 180_000L
        const val MAX_ANSWER_CHARS = 6_000
        const val MAX_JOINED_CHARS = 16_000
        const val MAX_QUESTION_CHARS = 8_000
        const val MAX_RAW_CHARS = 64_000
    }
}
