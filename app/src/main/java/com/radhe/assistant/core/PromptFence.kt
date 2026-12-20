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

    /**
     * Saare bandhi-nishan hatao, ghusai likhai samet.
     *
     * §437: pehle poora text baar-baar regex se
     * saaf hota tha — ajnabi page ki ghusai likhai
     * ("SKILL-" x2000 + "DATA" x2000) par har daur
     * sirf ek nishan hat-ta tha, 20k akshar par
     * secondon CPU phansta tha. Ab ek-pass stack:
     * akshar jodo, aakhir me nishan bane toh hatao.
     * Ghusai likhai bhi waisi hi saaf hoti hai
     * (random jaanch me purane tareeke se barabar),
     * kaam text ke aakar ke saath seedha badhta hai.
     */
    fun strip(text: String): String {
        if (!hasMarker(text)) return text
        val out = StringBuilder(text.length)
        for (ch in text) {
            out.append(ch)
            // Nishan "-DATA" par khatam hota hai,
            // sabse chhota MCP-DATA (8), sabse
            // lamba CLIPBOARD-DATA (14) — §438:
            // pehle seema 13 thi, clipboard wala
            // nishan kabhi strip hi nahi hota tha.
            if ((ch == 'a' || ch == 'A') &&
                out.length >= 8
            ) {
                val maxLen = minOf(14, out.length)
                for (len in maxLen downTo 8) {
                    val tail = out.substring(
                        out.length - len
                    )
                    if (MARKER.matches(tail)) {
                        out.setLength(out.length - len)
                        break
                    }
                }
            }
        }
        return out.toString()
    }
}
