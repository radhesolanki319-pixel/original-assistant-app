package com.radhe.assistant.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Har model company ka ek hi darwaza — agent ko farak nahi padta
 * peeche OpenAI-compatible hai, Anthropic hai ya Gemini.
 * Sab lazy bante hain; startup par kuch nahi khada hota.
 */
interface ModelClient {
    suspend fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec> = emptyList(),
        onDelta: (String) -> Unit
    ): ChatResult
}

/**
 * Slow-drip jaal: readTimeout har tukde par taaza ho jata hai,
 * isliye server sirf keepalive/ping bhejta rahe toh stream
 * kabhi nahi rukti aur turn (agent taala samet) phansa rehta
 * hai. Yeh jaal asal pragati (jawab/tool/soch ka tukda) ginata
 * hai — seema tak koi pragati na ho toh stream kata maana
 * jayega. Seema wahi hai jo khaamoshi par readTimeout deta
 * hai, isliye asal lambi soch par naya nuksan nahi.
 */
class StreamStallGuard(
    private val stallLimitMs: Long = STALL_LIMIT_MS
) {
    private var lastProgressMs = System.currentTimeMillis()

    fun progressed() {
        lastProgressMs = System.currentTimeMillis()
    }

    fun stalled(): Boolean =
        System.currentTimeMillis() - lastProgressMs > stallLimitMs

    companion object {
        const val STALL_LIMIT_MS = 300_000L
    }
}

/** Provider ka prakar — taar (wire) ka andaaz tay karta hai. */
enum class ProviderKind(val id: String, val label: String) {
    OPENAI_COMPAT("openai", "OpenAI-compatible"),
    ANTHROPIC("anthropic", "Anthropic (Claude)"),
    GEMINI("gemini", "Google Gemini");

    companion object {
        fun fromId(id: String): ProviderKind? =
            entries.firstOrNull { it.id == id.trim().lowercase() }

        /**
         * URL se prakar pehchano — sirf tab jab user ne khud
         * prakar na chuna ho. Stored chunav hamesha jeetega.
         */
        fun detect(baseUrl: String): ProviderKind {
            // Sirf asal host dekho — raaste/query me "anthropic.com"
            // likha hone se (proxy pata, nakli sub-domain jaise
            // anthropic.com.evil.com) galat wire chun liya jata tha
            // aur chat bina wajah toot-ti thi.
            val host = hostOf(baseUrl)
            return when {
                host == "anthropic.com" ||
                    host.endsWith(".anthropic.com") -> ANTHROPIC
                host == "generativelanguage.googleapis.com" -> GEMINI
                else -> OPENAI_COMPAT
            }
        }

        private fun hostOf(baseUrl: String): String {
            val trimmed = baseUrl.trim().lowercase()
            val afterScheme = trimmed.substringAfter("://", trimmed)
            // userinfo (naam@) aur port/raasta/query hatao.
            val authority = afterScheme
                .substringBefore('/').substringBefore('?')
                .substringBefore('#').substringAfterLast('@')
            return authority.substringBefore(':').trimEnd('.')
        }
    }
}

/**
 * Server ki galti ka saar — sirf message nahi, wajah ke
 * code bhi. Pehle teeno client sirf `error.message` rakhte
 * the; asal pehchan wale code kat jate the:
 * Gemini ka `status`/`details[].reason`
 * (PERMISSION_DENIED, API_KEY_INVALID, RESOURCE_EXHAUSTED),
 * OpenAI ka `type`/`code` (insufficient_quota),
 * Anthropic ka `type` (overloaded_error, authentication_error).
 * Unhi code par aage ke jaal chalte hain — backup key,
 * dobara koshish, aur chat me wajah-wali line. Code sirf
 * surakshit aakar (akshar/ank/_.-) me, seema-band judte hain;
 * message bhi 300 akshar par kata rehta hai. Yeh saar chat
 * me seedha kabhi nahi jata — errorLine use saaf boli me
 * badal deta hai.
 */
object ProviderErrorText {

    private val json = Json { ignoreUnknownKeys = true }

    fun extract(raw: String): String {
        if (raw.isBlank()) return "koi wajah nahi mili"
        return try {
            val root = json.parseToJsonElement(raw).jsonObject
            val error = root["error"]
            val errorObject = error as? JsonObject
            val message = (errorObject?.get("message")
                as? JsonPrimitive)?.contentOrNull
                ?: (error as? JsonPrimitive)?.contentOrNull
                ?: (root["message"] as? JsonPrimitive)
                    ?.contentOrNull
                ?: raw.take(300)
            val tags = mutableListOf<String>()
            fun tag(value: String?) {
                val clean = value?.trim().orEmpty()
                if (clean.length in 2..64 &&
                    clean.all {
                        it.isLetterOrDigit() || it == '_' ||
                            it == '-' || it == '.'
                    } &&
                    clean !in tags && tags.size < 4
                ) {
                    tags.add(clean)
                }
            }
            for (source in listOfNotNull(errorObject, root)) {
                for (field in listOf("status", "type", "code", "reason")) {
                    tag(
                        (source[field] as? JsonPrimitive)
                            ?.contentOrNull
                    )
                }
            }
            // Gemini: asal reason details ke andar hota hai.
            (errorObject?.get("details") as? JsonArray)
                ?.forEach { detail ->
                    tag(
                        ((detail as? JsonObject)?.get("reason")
                            as? JsonPrimitive)?.contentOrNull
                    )
                }
            val base = message.take(300)
            if (tags.isEmpty()) {
                base
            } else {
                base + " [" + tags.joinToString(" ") + "]"
            }
        } catch (ignored: Throwable) {
            raw.take(300)
        }
    }
}

/** Taiyaar provider profile — Settings me ek tap me bharne ke liye. */
data class ProviderProfile(
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val exampleModel: String
)

object ProviderProfiles {
    val all: List<ProviderProfile> = listOf(
        ProviderProfile(
            "OpenRouter", ProviderKind.OPENAI_COMPAT,
            "https://openrouter.ai/api/v1", "openrouter/auto"
        ),
        ProviderProfile(
            "OpenAI", ProviderKind.OPENAI_COMPAT,
            "https://api.openai.com/v1", "gpt-4o-mini"
        ),
        ProviderProfile(
            "Anthropic", ProviderKind.ANTHROPIC,
            "https://api.anthropic.com/v1", "claude-sonnet-4-5"
        ),
        ProviderProfile(
            "Google Gemini", ProviderKind.GEMINI,
            "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"
        ),
        ProviderProfile(
            "Groq", ProviderKind.OPENAI_COMPAT,
            "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"
        )
    )
}
