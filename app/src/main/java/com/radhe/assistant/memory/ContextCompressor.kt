package com.radhe.assistant.memory

/**
 * Lambi baatcheet ka bojh halka karna — Tier 1 (bina model call).
 *
 * Kul akshar seema se zyada hon toh purane turns ka saar (har
 * turn ki pehli saaf line) ek system note ban jata hai aur
 * taaza turns poore rehte hain. Ek akela bahut lamba turn bhi
 * kata jata hai. Isse lambi chat model ke context me atakti
 * nahi aur jawab ki raftaar bachi rehti hai.
 *
 * Tier 2 (model se asal saar) aage ke phase me aayega; yeh
 * Tier 1 kabhi fail nahi hota aur koi kharcha nahi karta.
 */
object ContextCompressor {

    data class Turn(val role: String, val content: String)

    fun fit(
        turns: List<Turn>,
        maxChars: Int = MAX_TOTAL_CHARS,
        keepRecent: Int = KEEP_RECENT
    ): List<Turn> {
        if (turns.isEmpty()) return turns
        val capped = turns.map { turn ->
            if (turn.content.length > MAX_SINGLE_CHARS) {
                turn.copy(
                    content = turn.content.take(MAX_SINGLE_CHARS) +
                        "\n... [lamba tha, kata gaya]"
                )
            } else {
                turn
            }
        }
        val total = capped.sumOf { it.content.length }
        if (total <= maxChars || capped.size <= keepRecent) return capped

        val recent = capped.takeLast(keepRecent)
        val older = capped.dropLast(keepRecent)
        val summary = StringBuilder()
        summary.append(
            "Purani baatcheet ka saar (poori baat yaad-db me hai, " +
                "zaroorat pade toh memory_search se khojo):"
        )
        for (turn in older) {
            if (summary.length >= MAX_SUMMARY_CHARS) break
            val who = if (turn.role == "user") "User" else "Assistant"
            val line = turn.content.replace(Regex("\\s+"), " ")
                .trim().take(SUMMARY_LINE_CHARS)
            if (line.isNotBlank()) summary.append("\n- ").append(who)
                .append(": ").append(line)
        }
        return listOf(Turn("system", summary.toString())) + recent
    }

    private const val MAX_TOTAL_CHARS = 48_000
    private const val MAX_SINGLE_CHARS = 8_000
    private const val MAX_SUMMARY_CHARS = 6_000
    private const val SUMMARY_LINE_CHARS = 160
    private const val KEEP_RECENT = 16
}
