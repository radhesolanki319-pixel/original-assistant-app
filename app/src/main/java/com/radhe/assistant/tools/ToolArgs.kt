package com.radhe.assistant.tools

import com.radhe.assistant.providers.jsonTooDeep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Model ke diye JSON args ko surakshit padhne ke chhote helper. */
object ToolArgs {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(argsJson: String): JsonObject = try {
        // §484: model args gehri teh wale hon toh
        // parse StackOverflow de sakta tha.
        if (jsonTooDeep(argsJson)) {
            JsonObject(emptyMap())
        } else {
            json.parseToJsonElement(
                argsJson.ifBlank { "{}" }
            ).jsonObject
        }
    } catch (ignored: Throwable) {
        JsonObject(emptyMap())
    }

    fun string(args: JsonObject, key: String): String =
        try {
            args[key]?.jsonPrimitive?.contentOrNull ?: ""
        } catch (ignored: Throwable) {
            ""
        }

    fun long(args: JsonObject, key: String, default: Long = 0L): Long =
        try {
            val raw = args[key]?.jsonPrimitive?.contentOrNull?.trim()
            raw?.toLongOrNull()
                ?: raw?.toDoubleOrNull()?.let { value ->
                    // "1e30" / Infinity pehle Long.MAX ban jata
                    // tha, phir .toInt() par -1 — ajeeb samay/
                    // bindu chup-chaap lag sakta tha. Hadd se
                    // bahar = default, andaza nahi.
                    if (value.isFinite() &&
                        value >= -9.223372036854776E18 &&
                        value < 9.223372036854776E18
                    ) {
                        value.toLong()
                    } else {
                        null
                    }
                }
                ?: default
        } catch (ignored: Throwable) {
            default
        }

    /**
     * Int wali sankhya — hadd se bahar ho toh default.
     * Seedha `.toInt()` 4294967303 ko 7 bana deta tha:
     * anumati dabbe me ajeeb samay/bindu dikhta, asal me
     * dusra alarm/tap/process lag jata. Andaza nahi.
     */
    fun int(args: JsonObject, key: String, default: Int = 0): Int {
        val value = long(args, key, Long.MIN_VALUE)
        return if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            value.toInt()
        } else {
            default
        }
    }

    fun bool(args: JsonObject, key: String, default: Boolean = false): Boolean =
        try {
            // Kuch model boolean ko "True" / 1 likh dete hain.
            // Pehle woh default (aksar false) ban jata tha —
            // append wali file upar likh sakti thi, browser
            // submit ruk sakta tha. Ajnabi shabd par default hi.
            when (
                args[key]?.jsonPrimitive?.contentOrNull
                    ?.trim()?.lowercase()
            ) {
                "true", "1" -> true
                "false", "0" -> false
                else -> default
            }
        } catch (ignored: Throwable) {
            default
        }
}
