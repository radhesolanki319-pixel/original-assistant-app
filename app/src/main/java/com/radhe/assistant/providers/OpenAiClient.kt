package com.radhe.assistant.providers

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Ek chat message — model ko bhejne ke liye. */
data class ChatMessage(
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null
)

/** Model ki tool maang. */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String
)

/** Model ko bataya jaane wala tool. */
data class ToolSpec(
    val name: String,
    val description: String,
    val parametersJson: String
)

/** Ek model jawab ka poora natija. */
data class ChatResult(
    val text: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?
)

/** Model call ki imaandar galti — wajah ke saath. */
class ModelCallException(message: String) : Exception(message)

/**
 * OpenAI-compatible chat client — SSE streaming ke saath.
 *
 * Niyam jo Hermes se seekhe:
 * - Key sirf Authorization header me jayegi, URL me kabhi nahi.
 * - Server so raha ho toh pehla jawab der se aata hai; timeout lamba rakha hai.
 * - Streaming beech me kate toh jo text aa chuka hai wohi imaandar
 *   natija hai; chup-chaap dobara bhejkar text dohra nahi karte.
 * - Cancellation par network call bhi band hoti hai.
 */
class OpenAiClient : ModelClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Ek chat turn stream karo. Har text tukda onDelta se milega.
     * Galti par ModelCallException — bulane wala Throwable jaal rakhe.
     */
    override suspend fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
        onDelta: (String) -> Unit
    ): ChatResult = withContext(Dispatchers.IO) {
        val url = baseUrl.trim().trimEnd('/') + "/chat/completions"
        val body = buildRequestBody(model, messages, tools)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = http.newCall(request)
        try {
            call.execute().use { response ->
                val responseBody = response.body
                    ?: throw ModelCallException("Server ne khaali jawab diya (HTTP ${response.code})")
                if (!response.isSuccessful) {
                    val preview = try {
                        responseBody.string().take(500)
                    } catch (ignored: Throwable) {
                        ""
                    }
                    throw ModelCallException(
                        "Server galti HTTP ${response.code}: ${extractErrorMessage(preview)}"
                    )
                }
                readStream(responseBody, onDelta)
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            throw error
        } catch (error: IOException) {
            throw ModelCallException("Network galti: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private suspend fun readStream(
        body: okhttp3.ResponseBody,
        onDelta: (String) -> Unit
    ): ChatResult {
        val text = StringBuilder()
        val toolCalls = linkedMapOf<Int, ToolCallBuilder>()
        var finishReason: String? = null
        var sawAnyData = false

        val source = body.source()
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = try {
                source.readUtf8Line()
            } catch (error: IOException) {
                // Beech me kata stream: jo text aa chuka hai wohi natija.
                if (text.isNotEmpty() || toolCalls.isNotEmpty()) break
                throw ModelCallException(
                    "Stream beech me kat gaya: ${error.message ?: "network"}"
                )
            } ?: break

            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            if (data == "[DONE]") break
            sawAnyData = true

            val root = try {
                json.parseToJsonElement(data).jsonObject
            } catch (ignored: Throwable) {
                continue
            }

            // Kuch server stream ke beech me error object bhejte hain.
            root["error"]?.let { errorElement ->
                val message = (errorElement as? JsonObject)
                    ?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: errorElement.toString().take(300)
                if (text.isEmpty() && toolCalls.isEmpty()) {
                    throw ModelCallException("Server galti: $message")
                }
            }

            val choice = (root["choices"] as? JsonArray)
                ?.firstOrNull() as? JsonObject ?: continue
            choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let {
                finishReason = it
            }
            val delta = choice["delta"] as? JsonObject ?: continue

            delta["content"]?.jsonPrimitive?.contentOrNull?.let { piece ->
                if (piece.isNotEmpty()) {
                    text.append(piece)
                    onDelta(piece)
                }
            }

            (delta["tool_calls"] as? JsonArray)?.forEach { element ->
                val callObject = element as? JsonObject ?: return@forEach
                val index = callObject["index"]?.jsonPrimitive?.intOrNull ?: 0
                val builder = toolCalls.getOrPut(index) { ToolCallBuilder() }
                callObject["id"]?.jsonPrimitive?.contentOrNull?.let { builder.id = it }
                val function = callObject["function"] as? JsonObject
                function?.get("name")?.jsonPrimitive?.contentOrNull?.let {
                    builder.name.append(it)
                }
                function?.get("arguments")?.jsonPrimitive?.contentOrNull?.let {
                    builder.arguments.append(it)
                }
            }
        }

        if (!sawAnyData && text.isEmpty() && toolCalls.isEmpty()) {
            throw ModelCallException("Server se koi jawab nahi aaya — model ya URL jaancho")
        }

        return ChatResult(
            text = text.toString(),
            toolCalls = toolCalls.values.mapIndexed { index, builder ->
                ToolCall(
                    id = builder.id.ifBlank { "call_$index" },
                    name = builder.name.toString(),
                    argumentsJson = builder.arguments.toString().ifBlank { "{}" }
                )
            }.filter { it.name.isNotBlank() },
            finishReason = finishReason
        )
    }

    private fun buildRequestBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec>
    ): String {
        val root = buildJsonObject {
            put("model", model)
            put("stream", true)
            putJsonArray("messages") {
                for (message in messages) {
                    addJsonObject {
                        put("role", message.role)
                        if (message.content.isNotEmpty() || message.toolCalls.isEmpty()) {
                            put("content", message.content)
                        }
                        if (message.toolCallId != null) {
                            put("tool_call_id", message.toolCallId)
                        }
                        if (message.toolCalls.isNotEmpty()) {
                            putJsonArray("tool_calls") {
                                for (toolCall in message.toolCalls) {
                                    addJsonObject {
                                        put("id", toolCall.id)
                                        put("type", "function")
                                        putJsonObject("function") {
                                            put("name", toolCall.name)
                                            put("arguments", toolCall.argumentsJson)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in tools) {
                        addJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    try {
                                        json.parseToJsonElement(tool.parametersJson)
                                    } catch (ignored: Throwable) {
                                        buildJsonObject { put("type", "object") }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
        return root.toString()
    }

    private fun extractErrorMessage(raw: String): String {
        if (raw.isBlank()) return "koi wajah nahi mili"
        return try {
            val root = json.parseToJsonElement(raw).jsonObject
            val error = root["error"]
            when (error) {
                is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
                    ?: raw.take(300)
                is JsonPrimitive -> error.contentOrNull ?: raw.take(300)
                else -> root["message"]?.jsonPrimitive?.contentOrNull ?: raw.take(300)
            }
        } catch (ignored: Throwable) {
            raw.take(300)
        }
    }

    private class ToolCallBuilder {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
