package com.radhe.assistant.tools

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.PromptFence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * ask_user (Hermes clarify ka roop): agent atke toh andaza
 * lagane ke bajaye user se sawaal-dabbe me puche — 2-4 chune
 * hue jawab, tap karke chunav. Dabba band karna / samay khatam
 * = koi jawab nahi, agent imaandari se aage badhega ya rukega.
 *
 * Screen saamne na ho (cron/Telegram/peeche ka kaam) toh dabba
 * khulta hi nahi — jawab "user saamne nahi" milta hai, kaam
 * atka nahi rehta.
 */
class AskUserTool : Tool {
    override val name = "ask_user"
    override val description =
        "User se sawaal pucho jab do-teen saaf raaste hon aur " +
            "galat chunav se kaam bigad sakta ho (jaise konsi " +
            "file, konsa andaaz). Sawaal chhota rakho, 2-4 chune " +
            "hue jawab do. Yeh chat me form card ban kar aata " +
            "hai. Kai jawab ek saath chunne hon toh multi=true " +
            "rakho. Har chhoti baat par mat pucho — " +
            "saaf kaam seedha karo. User jawab na de toh andaza " +
            "mat lagao; ruk kar batao kya atka hai."
    override val parametersJson: String =
        "{\"type\":\"object\",\"properties\":{" +
            "\"question\":{\"type\":\"string\",\"description\":" +
            "\"Chhota sawaal, user ki boli me\"}," +
            "\"options\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}," +
            "\"description\":\"2 se 4 chune hue jawab, har ek chhota\"}," +
            "\"multi\":{\"type\":\"boolean\",\"description\":" +
            "\"true = kai jawab tick kar sakta hai, false = ek hi\"}}," +
            "\"required\":[\"question\",\"options\"]}"

    // Sawaal-dabba sirf saamne wale turn me: peeche
    // wala kaam user ke saamne card/dabba nahi
    // kholega (ApprovalUi handler na ho toh jawab
    // null milta tha, par peeche wala raasta yahi
    // band hai).
    override val backgroundAllowed = false

    override suspend fun run(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val questionRaw =
            ToolArgs.string(args, "question").trim()
        // Kata hua sawaal/option user ko dikhana
        // galat chunav kara sakta hai — seema paar
        // ho toh saaf galti, chup-chaap kataav nahi.
        if (questionRaw.length > MAX_QUESTION_CHARS) {
            return "Sawaal bahut lamba hai " +
                "($MAX_QUESTION_CHARS akshar seema) — " +
                "chhota karke phir pucho. Kata hua " +
                "sawaal user ko nahi dikhaya."
        }
        val question = questionRaw
        val options = parseOptions(args["options"])
            ?: return "Jawab ke option bahut lambe " +
                "ya $MAX_OPTIONS se zyada hain — har " +
                "option $MAX_OPTION_CHARS akshar ke " +
                "andar aur kul $MAX_OPTIONS tak rakho. " +
                "Kate hue option user ko nahi dikhaye."
        if (question.isBlank() || options.size < 2) {
            return "Sawaal adhoora hai — sawaal aur kam se kam " +
                "2 jawab chahiye. Andaza lagane ke bajaye chat " +
                "me saaf puch lo."
        }
        // ToolArgs.bool "True"/1 bhi samajhta hai (v137 wala
        // niyam) — pehle sirf "true" par multi chalta tha.
        val multi = ToolArgs.bool(args, "multi")
        val chosen = AskUserGate.request(question, options, multi)
            ?: return "User ne jawab nahi diya (dabba band hua, " +
                "samay khatam, ya user screen ke saamne nahi " +
                "hai). Andaza mat lagao — chat me batao kya " +
                "atka hai aur ruk jao."
        return "User ne chuna: " +
            PromptFence.strip(BoundedRead.takeSafe(chosen, 1_000))
    }

    /**
     * Options ke ajeeb roop: asal array, ya kuch modelon ka
     * JSON-text bana array ("[\"a\",\"b\"]"). Har hissa alag
     * jaal me — ek ajnabi hissa (object aadi) poori suchi
     * nahi girayega, pehle jsonPrimitive ki galti par saare
     * options khaali ho jate the.
     */
    /**
     * null = option seema se bahar (bahut lamba /
     * $MAX_OPTIONS se zyada) — kataav ke bajaye
     * upar saaf galti jayegi. Khaali suchi = asal
     * me option mile hi nahi.
     */
    private fun parseOptions(
        raw: JsonElement?
    ): List<String>? {
        // JSON-text roop seema se bada ho toh woh
        // kataav nahi, galti hai.
        if (raw is JsonPrimitive) {
            val text = raw.contentOrNull?.trim().orEmpty()
            if (text.startsWith("[") && text.length > 10_000) {
                return null
            }
        }
        val array = try {
            when (raw) {
                is JsonArray -> raw
                is JsonPrimitive -> raw.contentOrNull?.trim()
                    ?.takeIf { it.startsWith("[") }
                    ?.let { Json.parseToJsonElement(it) as? JsonArray }
                else -> null
            }
        } catch (ignored: Throwable) {
            null
        } ?: return emptyList()
        // Sirf pehle 100 hisse jaancho — lakhon hisso wali
        // suchi poori ghumana memory/time ki barbaadi hai,
        // chahiye sirf 4 jawab hain. 100 se zyada hisse
        // matlab $MAX_OPTIONS se zyada option pakke —
        // kataav ke bajaye galti.
        if (array.size > 100) return null
        val cleaned = array.mapNotNull { element ->
            try {
                (element as? JsonPrimitive)?.contentOrNull?.trim()
            } catch (ignored: Throwable) {
                null
            }
        }.filter { it.isNotBlank() }
            .distinct()
        if (cleaned.size > MAX_OPTIONS ||
            cleaned.any { it.length > MAX_OPTION_CHARS }
        ) {
            return null
        }
        return cleaned
    }

    companion object {
        private const val MAX_QUESTION_CHARS = 300
        private const val MAX_OPTION_CHARS = 80
        private const val MAX_OPTIONS = 4
    }
}
