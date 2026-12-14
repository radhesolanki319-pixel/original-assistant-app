package com.radhe.assistant.providers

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
            "FreeLLMAPI (apna)", ProviderKind.OPENAI_COMPAT,
            "https://freellmapi-backup.onrender.com/v1", "claude-sonnet-5.5"
        ),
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
