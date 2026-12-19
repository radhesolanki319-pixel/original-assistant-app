package com.radhe.assistant.core

/**
 * Prompt bandhi (fence) ke nishan — ek hi jagah.
 *
 * Yaad/seekh/goal/plugin/skill/cron/kanban/mcp/todo/screen/
 * terminal/aawaz/web/clipboard ka data system prompt ya
 * tool natije me bandhi ke andar jata hai taaki model use
 * hidayat na maane. Data ke andar wahi nishan likha ho toh
 * woh bandhi ka jhootha ant/shuru bana sakta hai, isliye
 * data ghusane se pehle saare nishan hate hain.
 *
 * Pehle har jagah apni-apni replace suchi thi aur kuch
 * jagah SKILL-DATA chhoota hua tha (Goals/Learning/
 * MemoryFiles/Plugins prompt bandhi) — ab suchi yahi ek
 * hai, nayi bandhi bane toh nishan yahi judega.
 *
 * Do jaal aur band hain:
 * - Chhote akshar wala nishan ("[skill-data khatam]") bhi
 *   model ko wahi bandhi lag sakta hai — jaanch akshar-
 *   aakar nahi dekhti.
 * - Ghusai hui likhai ("SKILL-SKILL-DATADATA") ek baar
 *   saaf karne par wapas asal nishan ban jati thi —
 *   isliye saaf tab tak dohrata hai jab tak nishan bache
 *   hi nahi. Har daur me text chhota hota hai, isliye
 *   chakkar hamesha rukta hai.
 */
object PromptFence {

    private val MARKER = Regex(
        "(?i)(YAAD|SEEKH|GOAL|PLUGIN|SKILL|CRON|KANBAN|MCP|TODO|" +
            "SCREEN|TERMINAL|AAWAZ|WEB|CLIPBOARD|SUBAGENT|FILE|CONTEXT)-DATA"
    )

    /** Text me bandhi ka koi nishan hai kya? */
    fun hasMarker(text: String): Boolean =
        MARKER.containsMatchIn(text)

    /** Saare bandhi-nishan hatao, ghusai likhai samet. */
    fun strip(text: String): String {
        var out = text
        while (true) {
            val next = MARKER.replace(out, "")
            if (next == out) return out
            out = next
        }
    }
}
