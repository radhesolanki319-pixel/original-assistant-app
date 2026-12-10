package com.radhe.assistant.memory

/**
 * Lambi baatcheet ka bojh halka karna.
 *
 * Tier 1 (bina model call, kabhi fail nahi): kul akshar seema
 * se zyada hon toh purane turns ki pehli saaf linein ek system
 * note ban jati hain aur taaza turns poore rehte hain. Ek akela
 * bahut lamba turn bhi kata jata hai.
 *
 * Tier 2 (agent chalata hai): split() se purane turns alag karke
 * chhote (auxiliary) model se asal saar banwaya jata hai; woh
 * fail ho toh Tier 1 ka saar hi lagta hai — jawab kabhi nahi
 * rukta.
 */
object ContextCompressor {

    data class Turn(val role: String, val content: String)

    /** Purane (saar wale) aur taaza (poore) turns. */
    data class Split(val older: List<Turn>, val recent: List<Turn>)

    /**
     * Baatcheet seema se lambi ho toh baanto, warna null
     * (sab poora jayega). Akela lamba turn yahi kat jata hai.
     */
    fun split(
        turns: List<Turn>,
        maxChars: Int = MAX_TOTAL_CHARS,
        keepRecent: Int = KEEP_RECENT
    ): Split? {
        if (turns.isEmpty()) return null
        val capped = cap(turns)
        val total = capped.sumOf { it.content.length }
        if (total <= maxChars || capped.size <= keepRecent) return null
        return Split(capped.dropLast(keepRecent), capped.takeLast(keepRecent))
    }

    /** Tier 1 saar — har purane turn ki pehli saaf line. */
    fun tier1Summary(older: List<Turn>): String {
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
        return summary.toString()
    }

    fun fit(
        turns: List<Turn>,
        maxChars: Int = MAX_TOTAL_CHARS,
        keepRecent: Int = KEEP_RECENT
    ): List<Turn> {
        val parts = split(turns, maxChars, keepRecent)
            ?: return cap(turns)
        return listOf(Turn("system", tier1Summary(parts.older))) + parts.recent
    }

    private fun cap(turns: List<Turn>): List<Turn> = turns.map { turn ->
        if (turn.content.length > MAX_SINGLE_CHARS) {
            turn.copy(
                content = turn.content.take(MAX_SINGLE_CHARS) +
                    "\n... [lamba tha, kata gaya]"
            )
        } else {
            turn
        }
    }

    private const val MAX_TOTAL_CHARS = 48_000
    private const val MAX_SINGLE_CHARS = 8_000
    private const val MAX_SUMMARY_CHARS = 6_000
    private const val SUMMARY_LINE_CHARS = 160
    private const val KEEP_RECENT = 16
}
