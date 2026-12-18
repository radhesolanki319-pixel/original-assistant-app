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
import com.radhe.assistant.providers.isRouteProblem
import com.radhe.assistant.providers.isTransientRouteProblem
import com.radhe.assistant.providers.modelClientFor
import com.radhe.assistant.providers.streamWithKeyPool
import com.radhe.assistant.tools.Tool
import com.radhe.assistant.tools.ToolArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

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
        if (snap.url.isBlank() || snap.model.isBlank() ||
            snap.apiKey.isBlank()
        ) {
            return "Provider taiyaar nahi hai — modelon se nahi pucha ja sakta."
        }
        val models = snap.moaModels
        if (models.size < 2) {
            return "Kai modelon ki rai ke liye kam se kam 2 model chahiye. " +
                "Settings me 'Kai model (MoA)' me comma se alag model naam " +
                "dalo (usi provider ke), ya chhota model alag rakho."
        }
        val collected = try {
            collectAnswers(snap, models, question)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return "Modelon se puchna fail hua: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
        }
        var answers = collected.answers
        var fallbackUsed = false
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
                askFallbackOnce(snap, question)
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                null
            }
            if (fallbackAnswer != null &&
                fallbackAnswer.second.isNotBlank()
            ) {
                answers = answers + fallbackAnswer
                fallbackUsed = true
            }
        }
        val good = answers.filter { it.second.isNotBlank() }
        if (good.isEmpty()) {
            return "Kisi model ka jawab nahi aaya. Model naam Settings me jaancho."
        }
        if (good.size == 1) {
            return "Sirf ek model (${PromptFence.strip(good[0].first)}) " +
                "ka jawab aaya:\n" +
                BoundedRead.takeSafe(good[0].second, MAX_ANSWER_CHARS)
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
        val joined = good.joinToString("\n\n") { (model, text) ->
            "--- Model: ${PromptFence.strip(model)} ---\n" +
                BoundedRead.takeSafe(text, perModelCap)
        }
        val synthesis = synthesize(snap, question, joined)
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
                partialNote
        } else {
            BoundedRead.takeSafe(synthesis, MAX_ANSWER_CHARS) +
                partialNote
        }
    }

    private class CollectResult(
        val answers: List<Pair<String, String>>,
        /** Koi call quota/key/login par atki thi —
         *  dusre dimag se ek jawab laana banta hai. */
        val routeProblem: Boolean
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
        question: String
    ): CollectResult = coroutineScope {
        val primary = snap.copy(fallbacks = emptyList())
        val client = moaClientFor(primary)
        val results = models.map { model ->
            async {
                var routeProblem = false
                val text = try {
                    askOne(
                        client, primary, model, question,
                        retryRateLimit =
                            snap.fallbacks.isEmpty()
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    // §345 wala niyam yaha bhi: retry
                    // ke baad 5xx/network atke toh dusra
                    // dimag aazmayega — pehle MoA wahi
                    // ruk kar model-naam ka dosh deta tha.
                    val lower =
                        (error.message ?: "").lowercase()
                    routeProblem = isRouteProblem(lower) ||
                        isTransientRouteProblem(lower)
                    ""
                }
                // Khaali jawab (timeout/khaali stream)
                // bhi dusre dimag layak hai —
                // §345 me chat/aux par yahi niyam hai.
                Triple(
                    model, text,
                    routeProblem || text.isBlank()
                )
            }
        }.map { it.await() }
        CollectResult(
            results.map { it.first to it.second },
            results.any { it.third }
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
        question: String
    ): Pair<String, String>? {
        for ((index, route) in snap.fallbacks.withIndex()) {
            val single = route.copy(fallbacks = emptyList())
            try {
                val text = askOne(
                    moaClientFor(single), single,
                    single.model, question,
                    // Aakhri raaste par hi 429-retry,
                    // peeche agla dimag ho toh turant
                    // wahi aazmaye (kataar wala niyam).
                    retryRateLimit =
                        index == snap.fallbacks.lastIndex
                )
                if (text.isNotBlank()) {
                    return single.model to text
                }
                // Khaali jawab par agla dimag (§345) —
                // pehle yahi ruk jata tha, kataar ke
                // bache dimag aazmaye hi nahi jate the.
                continue
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelCallException) {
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
     *  pehchan sake. Samay khatam ho toh khaali. */
    private suspend fun askOne(
        client: ModelClient,
        snap: ProviderSnapshot,
        model: String,
        question: String,
        retryRateLimit: Boolean
    ): String =
        withTimeoutOrNull(MODEL_TIMEOUT_MS) {
            val builder = StringBuilder()
            streamWithKeyPool(
                client, snap, model,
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
                retryRateLimit = retryRateLimit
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
                }
            }
            // Raw jawab (soch/mood tag) jod wale
            // aur main model ko nahi jayega.
            JennaPersona.cleanForChat(
                JennaPersona.stripAllMoodTags(
                    builder.toString()
                )
            ).trim()
        } ?: ""

    /** Asal model sab rai tolkar ek antim jawab banaye. */
    private suspend fun synthesize(
        snap: ProviderSnapshot,
        question: String,
        joined: String
    ): String? =
        try {
            withTimeoutOrNull(SYNTH_TIMEOUT_MS) {
                val builder = StringBuilder()
                streamWithKeyPool(
                    moaClientFor(snap), snap, snap.model,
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
                                BoundedRead.takeSafe(SecretGuard.scrub(question), 2_000) + "\n\nJawab:\n" +
                                BoundedRead.takeSafe(joined, MAX_JOINED_CHARS)
                        )
                    ),
                    emptyList()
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
                            }
                        }
                JennaPersona.cleanForChat(
                    JennaPersona.stripAllMoodTags(
                        builder.toString()
                    )
                ).trim().ifBlank { null }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            null
        }

    private companion object {
        const val MODEL_TIMEOUT_MS = 90_000L
        const val SYNTH_TIMEOUT_MS = 90_000L
        const val MAX_ANSWER_CHARS = 6_000
        const val MAX_JOINED_CHARS = 16_000
        const val MAX_QUESTION_CHARS = 8_000
        const val MAX_RAW_CHARS = 64_000
    }
}
