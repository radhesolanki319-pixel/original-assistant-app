package com.radhe.assistant.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Model ke diye JSON args ko surakshit padhne ke chhote helper. */
object ToolArgs {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(argsJson: String): JsonObject = try {
        json.parseToJsonElement(argsJson.ifBlank { "{}" }).jsonObject
    } catch (ignored: Throwable) {
        JsonObject(emptyMap())
    }

    fun string(args: JsonObject, key: String): String =
        try {
            args[key]?.jsonPrimitive?.contentOrNull ?: ""
        } catch (ignored: Throwable) {
            ""
        }

    fun bool(args: JsonObject, key: String, default: Boolean = false): Boolean =
        try {
            args[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: default
        } catch (ignored: Throwable) {
            default
        }
}
