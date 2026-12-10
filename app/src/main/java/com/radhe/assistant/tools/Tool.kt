package com.radhe.assistant.tools

import kotlinx.coroutines.CancellationException

/**
 * Auzaar (tool) ka aakar. Har tool lazy banta hai aur uski galti
 * agent loop pakadta hai — tool kabhi app nahi girayega.
 *
 * Khatarnak tool (file likhna/mitana, app kholna) pehle user se
 * anumati mangta hai — ApprovalGate dekho. Padhne wale tool
 * (file padhna, web dekhna) bina anumati chalte hain.
 */
interface Tool {
    val name: String
    val description: String

    /** Model ko bataya jaane wala parameter naksha (JSON schema text). */
    val parametersJson: String
        get() = "{\"type\":\"object\",\"properties\":{}}"

    /** Sach ho toh chalane se pehle user ki anumati lagegi. */
    val needsApproval: Boolean
        get() = false

    /** Anumati dabbe me dikhne wali saaf ek-line baat. */
    fun approvalSummary(argsJson: String): String = name

    /**
     * Tool chalao. args model ka diya JSON text hai.
     * Natija saaf text; galti par imaandar wajah text me hi.
     */
    suspend fun run(argsJson: String): String
}

/** Tools ki suchi — agent loop sirf isse baat karta hai. */
interface ToolRegistry {
    fun all(): List<Tool>
    fun find(name: String): Tool?
}

/** Saadi suchi wali registry. */
class ListToolRegistry(private val tools: List<Tool>) : ToolRegistry {
    override fun all(): List<Tool> = tools
    override fun find(name: String): Tool? = tools.firstOrNull { it.name == name }
}

/** Khaali registry — test/stub ke liye. */
class EmptyToolRegistry : ToolRegistry {
    override fun all(): List<Tool> = emptyList()
    override fun find(name: String): Tool? = null
}

/**
 * Anumati darwaza. Chat screen apna handler lagati hai (dabba
 * dikhakar haan/na leti hai). Handler na ho — jaise app peeche
 * ho — toh jawab NA hai: bina user ke dekhe khatarnak kaam
 * kabhi nahi hoga. Yeh jaan-bujh kar surakshit default hai.
 */
object ApprovalGate {

    @Volatile
    var handler: (suspend (title: String, detail: String) -> Boolean)? = null

    suspend fun request(title: String, detail: String): Boolean {
        val current = handler ?: return false
        return try {
            current(title, detail)
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            false
        }
    }
}
