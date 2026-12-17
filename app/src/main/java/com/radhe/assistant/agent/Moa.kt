package com.radhe.assistant.agent

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.ProviderSnapshot
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.providers.AnthropicClient
import com.radhe.assistant.providers.ChatMessage
import com.radhe.assistant.providers.GeminiClient
import com.radhe.assistant.providers.ModelClient
import com.radhe.assistant.providers.OpenAiClient
import com.radhe.assistant.providers.ProviderKind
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
    when (snap.kind) {
        ProviderKind.OPENAI_COMPAT -> OpenAiClient()
        ProviderKind.ANTHROPIC -> AnthropicClient()
        ProviderKind.GEMINI -> GeminiClient()
        ProviderKind.GOOGLE_LOGIN ->
            GeminiClient(loginMode = true)
    }

class AskModelsTool(private val settings: SettingsStore) : Tool {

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
        val answers = try {
            collectAnswers(snap, models, question)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return "Modelon se puchna fail hua: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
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
        // hui rai mat batao — ginati saaf bolo.
        val partialNote = if (good.size < models.size) {
            "\n\n(${models.size} me se ${models.size - good.size} " +
                "model jawab nahi de paye; upar wali rai bache " +
                "${good.size} modelon ki hai.)"
        } else {
            ""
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

    /** Har model se ek saath jawab; ek fail ho toh baaki bachein. */
    private suspend fun collectAnswers(
        snap: ProviderSnapshot,
        models: List<String>,
        question: String
    ): List<Pair<String, String>> = coroutineScope {
        val client = moaClientFor(snap)
        models.map { model ->
            async {
                val text = try {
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
                        // Raw jawab (soch/mood tag) jod wale
                        // aur main model ko nahi jayega.
                        JennaPersona.cleanForChat(
                            JennaPersona.stripAllMoodTags(
                                builder.toString()
                            )
                        ).trim()
                    } ?: ""
                } catch (error: CancellationException) {
                    throw error
                } catch (ignored: Throwable) {
                    ""
                }
                model to text
            }
        }.map { it.await() }
    }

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
