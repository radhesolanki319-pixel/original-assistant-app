package com.radhe.assistant.providers

import com.radhe.assistant.core.ProviderSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Peeche wali model call (subagent/MoA/plan/aux) ke liye wahi
 * jaal jo asal chat turn par hai: asal key atke (401/403/429/
 * quota/invalid) toh backup key ek-ek karke, server bheed/
 * network par dobara koshish. Pehle yeh raaste seedha asal key
 * par chalte the — chat backup se jawab de deti thi, par usi
 * turn ka delegate/ask_models mari key par fail ho jata tha.
 *
 * Text ek akshar bhi aa chuka ho toh dobara koshish kabhi
 * nahi — dohra jawab nahi banta. Rukna (cancel) aage jata hai.
 */
suspend fun streamWithKeyPool(
    client: ModelClient,
    snap: ProviderSnapshot,
    model: String,
    messages: List<ChatMessage>,
    tools: List<ToolSpec> = emptyList(),
    onDelta: (String) -> Unit = {}
): ChatResult {
    val keys = (listOf(snap.apiKey) + snap.backupKeys)
        .filter { it.isNotBlank() }
        .distinct()
    var lastError: ModelCallException? = null
    for ((keyIndex, key) in keys.withIndex()) {
        var attempt = 0
        while (true) {
            attempt++
            var streamedAny = false
            try {
                return client.streamChat(
                    snap.url, key, model, messages, tools
                ) { piece ->
                    streamedAny = true
                    onDelta(piece)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelCallException) {
                if (streamedAny) throw error
                lastError = error
                val message = (error.message ?: "").lowercase()
                // Key ki galti: agli backup key, isi par
                // dobara koshish bekaar hai.
                if (isKeyProblem(message)) break
                // Server bheed/network: isi key par 2 baar
                // aur, phir haar (backup key server ki
                // gadbad ka ilaaj nahi hai).
                val retryable = attempt <= 2 && listOf(
                    "network galti", "stream beech me kat",
                    "http 408", "http 500", "http 502",
                    "http 503", "http 504", "http 529",
                    "overloaded", "unavailable",
                    "deadline_exceeded", "internal_error",
                    "internal error"
                ).any { it in message }
                if (!retryable) throw error
                delay(if (attempt == 1) 2_000L else 5_000L)
            }
        }
        // Agli key hai hi nahi toh aakhri galti hi jawab hai.
        if (keyIndex == keys.lastIndex) {
            throw lastError
                ?: ModelCallException("Model jawab nahi aaya.")
        }
    }
    throw lastError ?: ModelCallException("Model jawab nahi aaya.")
}

private fun isKeyProblem(lowerMessage: String): Boolean =
    listOf(
        "http 401", "http 403", "http 429", "http 402",
        "api key not valid", "api_key_invalid",
        "invalid api key", "api key expired",
        "api_key_expired", "permission_denied",
        "permission denied", "authentication_error",
        "insufficient_quota", "billing",
        "resource_exhausted", "quota"
    ).any { it in lowerMessage }
