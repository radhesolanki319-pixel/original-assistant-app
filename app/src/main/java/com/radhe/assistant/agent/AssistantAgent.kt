package com.radhe.assistant.agent

import com.radhe.assistant.core.SettingsStore
import com.radhe.assistant.memory.ContextCompressor
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SessionStore
import com.radhe.assistant.providers.AnthropicClient
import com.radhe.assistant.providers.ChatMessage
import com.radhe.assistant.providers.ChatResult
import com.radhe.assistant.providers.GeminiClient
import com.radhe.assistant.providers.ModelCallException
import com.radhe.assistant.providers.ModelClient
import com.radhe.assistant.providers.OpenAiClient
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.ToolSpec
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.EmptyToolRegistry
import com.radhe.assistant.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Agent dimag ka jad — Phase 1 chat, Phase 2 tools.
 *
 * Kaam: pehchan (system prompt) + purani baatcheet + naya message
 * model ko bhejo, jawab stream karke chat tak pahunchao, tool
 * maang aaye toh registry se chalakar natija wapas bhejo.
 * Khatarnak tool se pehle user ki anumati (ApprovalGate);
 * mana ho toh model ko imaandar wajah jati hai, kaam nahi hota.
 * Tool chalte samay onStatus se chat ko saaf ek-line khabar.
 *
 * Pakke niyam:
 * - Database fail ho toh bhi turn chalega aur jawab aayega.
 * - Settings adhuri hon toh saaf batao, model call mat karo.
 * - Naya message purane turn ko rok deta hai (cancelCurrent).
 */
class AssistantAgent(
    private val settings: SettingsStore,
    private val sessions: SessionStore,
    private val tools: ToolRegistry = EmptyToolRegistry(),
    private val memory: MemoryFiles? = null
) : AgentEngine {

    @Volatile
    private var currentJob: Job? = null

    // Har prakar ka client lazy — jo lagega wahi banega.
    private val openAiClient: ModelClient by lazy { OpenAiClient() }
    private val anthropicClient: ModelClient by lazy { AnthropicClient() }
    private val geminiClient: ModelClient by lazy { GeminiClient() }

    private fun clientFor(kind: ProviderKind): ModelClient = when (kind) {
        ProviderKind.OPENAI_COMPAT -> openAiClient
        ProviderKind.ANTHROPIC -> anthropicClient
        ProviderKind.GEMINI -> geminiClient
    }

    /** Ek samay par ek hi turn — chat, cron aur gateway takrayein nahi. */
    private val turnMutex = Mutex()

    override fun cancelCurrent() {
        try {
            currentJob?.cancel()
        } catch (ignored: Throwable) {
        }
    }

    override suspend fun reply(
        userText: String,
        onStatus: (String) -> Unit,
        onDelta: (String) -> Unit
    ): String {
        currentJob = currentCoroutineContext()[Job]
        try {
            return turnMutex.withLock { runTurn(userText, onDelta, onStatus) }
        } finally {
            if (currentJob === currentCoroutineContext()[Job]) {
                currentJob = null
            }
        }
    }

    private suspend fun runTurn(
        userText: String,
        onDelta: (String) -> Unit,
        onStatus: (String) -> Unit
    ): String {
        val baseUrl = settings.providerUrl
        val model = settings.model
        val apiKey = settings.apiKey
        if (baseUrl.isBlank() || model.isBlank() || apiKey.isBlank()) {
            val hint = "Abhi main taiyaar nahi hu. Settings me apna provider, " +
                "model aur key daal do — phir asal jawab dunga."
            onDelta(hint)
            return hint
        }

        val sessionId = sessions.currentSessionId()
        val history = sessions.recentMessages(sessionId, HISTORY_LIMIT)
        sessions.ensureTitle(sessionId, userText)
        sessions.saveMessage(sessionId, ROLE_USER, userText)

        val messages = mutableListOf<ChatMessage>()
        val memoryBlock = try {
            memory?.promptBlock() ?: ""
        } catch (ignored: Throwable) {
            ""
        }
        messages.add(
            ChatMessage(role = "system", content = SYSTEM_PROMPT + memoryBlock)
        )
        // Lambi baatcheet: Tier 1 compression — purana saar ban
        // jata hai, taaza turns poore rehte hain.
        val turns = ContextCompressor.fit(
            history
                .filter { it.role == ROLE_USER || it.role == ROLE_ASSISTANT }
                .map { ContextCompressor.Turn(it.role, it.content) }
        )
        for (turn in turns) {
            messages.add(ChatMessage(role = turn.role, content = turn.content))
        }
        messages.add(ChatMessage(role = ROLE_USER, content = userText))

        val toolSpecs = tools.all().map { tool ->
            ToolSpec(tool.name, tool.description, tool.parametersJson)
        }

        val fullText = StringBuilder()
        var round = 0
        while (true) {
            round++
            val result = streamWithBackupKey(
                baseUrl, apiKey, model, messages, toolSpecs, onStatus
            ) { piece ->
                fullText.append(piece)
                onDelta(piece)
            }

            if (result.toolCalls.isEmpty() || round >= MAX_TOOL_ROUNDS) {
                val answer = fullText.toString().trim()
                val finalText = if (answer.isEmpty()) {
                    "Model ne khaali jawab diya. Ek baar phir koshish karo, " +
                        "ya Settings me model jaancho."
                } else {
                    answer
                }
                sessions.saveMessage(sessionId, ROLE_ASSISTANT, finalText)
                return finalText
            }

            // Tool round: model ki maang aur har tool ka natija
            // baatcheet me jodkar agla round chalao.
            messages.add(
                ChatMessage(
                    role = ROLE_ASSISTANT,
                    content = result.text,
                    toolCalls = result.toolCalls
                )
            )
            for (toolCall in result.toolCalls) {
                val toolResult = runToolQuietly(toolCall.name, toolCall.argumentsJson, onStatus)
                messages.add(
                    ChatMessage(
                        role = "tool",
                        content = toolResult,
                        toolCallId = toolCall.id
                    )
                )
            }
        }
    }

    /**
     * Ek model round. Asal key 401/403/429 par atke, jawab ka
     * ek akshar bhi na aaya ho aur backup key rakhi ho toh ek
     * baar backup se koshish — text dohra kabhi nahi hoga,
     * kyunki doosri koshish sirf khaali haal me hoti hai.
     */
    private suspend fun streamWithBackupKey(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        toolSpecs: List<ToolSpec>,
        onStatus: (String) -> Unit,
        onDelta: (String) -> Unit
    ): ChatResult {
        val client = clientFor(settings.providerKind())
        var streamedAny = false
        try {
            return client.streamChat(baseUrl, apiKey, model, messages, toolSpecs) { piece ->
                streamedAny = true
                onDelta(piece)
            }
        } catch (error: ModelCallException) {
            val backupKey = try {
                settings.backupApiKey
            } catch (ignored: Throwable) {
                ""
            }
            val keyProblem = listOf("HTTP 401", "HTTP 403", "HTTP 429")
                .any { it in (error.message ?: "") }
            if (streamedAny || !keyProblem || backupKey.isBlank() ||
                backupKey == apiKey
            ) {
                throw error
            }
            onStatus("Asal key atki, backup key se koshish kar raha hu…")
            try {
                return client.streamChat(
                    baseUrl, backupKey, model, messages, toolSpecs, onDelta
                )
            } finally {
                try {
                    onStatus("")
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    /** Tool chalao jaal ke saath — galti imaandar text banegi. */
    private suspend fun runToolQuietly(
        name: String,
        argsJson: String,
        onStatus: (String) -> Unit
    ): String {
        val tool = try {
            tools.find(name)
        } catch (ignored: Throwable) {
            null
        } ?: return "Tool '$name' abhi uplabdh nahi hai."
        try {
            if (tool.needsApproval) {
                val summary = try {
                    tool.approvalSummary(argsJson)
                } catch (ignored: Throwable) {
                    name
                }
                onStatus("Anumati ka intezaar hai…")
                val allowed = ApprovalGate.request("Anumati chahiye", summary)
                if (!allowed) {
                    return "User ne anumati nahi di, isliye yeh kaam nahi hua: $summary"
                }
            }
            onStatus(statusLine(name))
            val result = tool.run(argsJson)
            return if (result.length > MAX_TOOL_RESULT_CHARS) {
                result.take(MAX_TOOL_RESULT_CHARS) +
                    "\n... [natija lamba tha, kata gaya]"
            } else {
                result
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return "Tool '$name' fail hua: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            try {
                onStatus("")
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Chat me dikhne wali saaf sthiti — code/terminal bhasha nahi. */
    private fun statusLine(toolName: String): String = when (toolName) {
        "list_files" -> "Files dekh raha hu…"
        "read_file" -> "File padh raha hu…"
        "write_file" -> "File likh raha hu…"
        "delete_file" -> "File mita raha hu…"
        "web_search" -> "Internet par khoj raha hu…"
        "web_fetch" -> "Page padh raha hu…"
        "device_info" -> "Phone ki jaankari le raha hu…"
        "open_url" -> "Link khol raha hu…"
        "open_app" -> "App khol raha hu…"
        "clipboard" -> "Clipboard ka kaam kar raha hu…"
        "memory_save" -> "Yaad me rakh raha hu…"
        "memory_search" -> "Purani baat khoj raha hu…"
        "skill_list", "skill_read" -> "Kaam ka tareeka dekh raha hu…"
        "cron_create" -> "Samay wala kaam laga raha hu…"
        "cron_list" -> "Samay wale kaam dekh raha hu…"
        "cron_delete" -> "Samay wala kaam hata raha hu…"
        else -> "Kaam kar raha hu…"
    }

    companion object {
        private const val ROLE_USER = "user"
        private const val ROLE_ASSISTANT = "assistant"
        private const val HISTORY_LIMIT = 40
        private const val MAX_TOOL_ROUNDS = 8
        private const val MAX_TOOL_RESULT_CHARS = 12_000

        /**
         * Apni original pehchan. Naam abhi placeholder hai —
         * user naam tay karega, tab yahi badlega.
         */
        private const val SYSTEM_PROMPT =
            "Tum user ke apne personal AI assistant ho — ek agent jo sirf " +
                "jawab nahi deta, kaam karke deta hai. Seedhi, saaf baat " +
                "karo. User Hinglish me bole toh Hinglish me jawab do; " +
                "Hindi me bole toh Hindi me; English me bole toh English me. " +
                "Bina matlab ki lambi baat aur nakli vinamrata mat karo. " +
                "Jo sach hai wahi bolo — na pata ho toh saaf bolo ki nahi " +
                "pata. Chat me sirf saaf text rakho; code ya terminal ki " +
                "bhasha chat me mat ghusao jab tak user khud na mange. " +
                "Tumhare paas asal auzaar hain: workspace files padhna/" +
                "likhna, internet khoj aur page padhna, phone ki jaankari, " +
                "app/link kholna, clipboard. Kaam in se ho sakta ho toh " +
                "khud karke do, sirf tareeka mat batao. Taaza jaankari, " +
                "samay ya tareekh par andaza kabhi mat lagao — auzaar se " +
                "jaancho. Auzaar ka kachcha natija chat me mat chipkao; " +
                "use samajhkar saaf jawab do. Anumati na mile toh zabardasti " +
                "mat karo, saaf bata do ki kaam nahi hua. Pakki baat mile " +
                "toh memory_save se yaad rakho; purani baat puche toh " +
                "memory_search chalao. Naya tarah ka kaam ho toh " +
                "skill_list dekhkar sahi skill padho. Samay wala kaam " +
                "bole toh cron_create se lagao (delay minute me, " +
                "dohrana ho toh interval; roz wala interval 1440)."
    }
}
