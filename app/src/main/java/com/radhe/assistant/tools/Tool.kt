package com.radhe.assistant.tools

/**
 * Auzaar (tool) ka aakar. Phase 2 me asal tools aayenge
 * (file, web, Android). Har tool lazy banta hai aur uski galti
 * agent loop pakadta hai — tool kabhi app nahi girayega.
 */
interface Tool {
    val name: String
    val description: String

    /** Model ko bataya jaane wala parameter naksha (JSON schema text). */
    val parametersJson: String
        get() = "{\"type\":\"object\",\"properties\":{}}"

    /**
     * Tool chalao. args model ka diya JSON text hai.
     * Natija saaf text; galti par imaandar wajah text me hi.
     */
    suspend fun run(argsJson: String): String
}

/**
 * Tools ki suchi — agent loop sirf isse baat karta hai.
 * Phase 1 me suchi khaali hai (plumbing taiyaar, tools Phase 2 me).
 */
interface ToolRegistry {
    fun all(): List<Tool>
    fun find(name: String): Tool?
}

/** Khaali registry — Phase 2 tak koi tool nahi. */
class EmptyToolRegistry : ToolRegistry {
    override fun all(): List<Tool> = emptyList()
    override fun find(name: String): Tool? = null
}
