package com.radhe.assistant.gateway

import com.radhe.assistant.core.BoundedRead
import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * WhatsApp darwaza (Phase 6 bacha hissa) — Cloud API webhook.
 *
 * Imaandar seema: Meta ka webhook seedha phone tak nahi aata.
 * Yeh receiver gateway (127.0.0.1:8643/whatsapp/webhook) par
 * hai; beech me ek HTTPS tunnel/relay lagega jo Meta ki request
 * yaha bheje. Tunnel user apni pasand se lagayega — app khud
 * bahar ka darwaza nahi kholti.
 *
 * Suraksha niyam (baaki darwazon wale hi):
 * - Verify token mile tabhi Meta ki jaanch (hub.challenge) pass.
 * - App secret dala ho toh X-Hub-Signature-256 jaanch lazmi;
 *   signature na mile/galat ho toh request radd.
 * - Sirf malik ka number (Settings me dala hua). Baaki sab
 *   chup-chaap ignore — ajnabi ko jawab hi nahi.
 * - Message id se dohra rok (Meta dohra bhej sakta hai).
 * - Meta ko turant 200; agent turn peeche chalta hai.
 * - Khatarnak tool peeche anumati handler na hone se mana.
 * - Token sirf Authorization header me, URL me kabhi nahi.
 */
object WhatsAppGateway {

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            settings.whatsappToken.isBlank() ->
                "WhatsApp: band (token Settings me dalo)"
            settings.whatsappOwnerNumber.isBlank() ->
                "WhatsApp: malik ka number baki hai"
            settings.whatsappPhoneNumberId.isBlank() ->
                "WhatsApp: phone number id baki hai"
            else -> "WhatsApp: taiyaar (tunnel se webhook jodo)"
        }
    } catch (ignored: Throwable) {
        "WhatsApp: haal nahi mila"
    }

    /**
     * Meta ki pehli jaanch: GET ?hub.mode=subscribe&
     * hub.verify_token=...&hub.challenge=...
     * Sahi ho toh challenge wapas, warna null.
     */
    fun verifyChallenge(context: Context, query: String): String? {
        return try {
            val params = parseQuery(query)
            if (params["hub.mode"] != "subscribe") return null
            val expected = AssistantApp.from(context)
                .settings.whatsappVerifyToken()
            if (params["hub.verify_token"] != expected) return null
            params["hub.challenge"]?.takeIf { it.isNotBlank() }
        } catch (ignored: Throwable) {
            null
        }
    }

    /**
     * Webhook POST. Turant lautta hai (Meta ko 200), asal kaam
     * peeche ke thread par. Signature galat ho toh false —
     * bulane wala 403 dega.
     */
    fun onWebhook(
        context: Context,
        body: String,
        signatureHeader: String
    ): Boolean {
        val appContext = context.applicationContext
        return try {
            val settings = AssistantApp.from(appContext).settings
            val secret = settings.whatsappAppSecret
            if (secret.isNotBlank() &&
                !signatureOk(secret, body, signatureHeader)
            ) {
                return false
            }
            val incoming = parseIncoming(body) ?: return true
            val owner = settings.whatsappOwnerNumber
            if (owner.isBlank() || incoming.from != owner) {
                return true // ajnabi: chup-chaap ignore
            }
            if (incoming.id.isNotBlank() &&
                incoming.id == settings.whatsappLastMessageId
            ) {
                return true // dohra webhook, dohra jawab nahi
            }
            settings.whatsappLastMessageId = incoming.id
            Thread {
                try {
                    handleMessage(appContext, incoming.text)
                } catch (error: Throwable) {
                    CrashRecorder.record(
                        appContext, "WhatsAppGateway.handle", error
                    )
                }
            }.apply { isDaemon = true; start() }
            true
        } catch (ignored: Throwable) {
            true // kharab body par bhi Meta ko atkao mat
        }
    }

    private data class Incoming(
        val id: String,
        val from: String,
        val text: String
    )

    private fun parseIncoming(body: String): Incoming? {
        val root = JSONObject(body)
        val entries = root.optJSONArray("entry") ?: return null
        for (i in 0 until minOf(entries.length(), 20)) {
            val changes = entries.optJSONObject(i)
                ?.optJSONArray("changes") ?: continue
            for (j in 0 until minOf(changes.length(), 20)) {
                val value = changes.optJSONObject(j)
                    ?.optJSONObject("value") ?: continue
                val messages = value.optJSONArray("messages") ?: continue
                for (k in 0 until minOf(messages.length(), 20)) {
                    val message = messages.optJSONObject(k) ?: continue
                    if (message.optString("type") != "text") continue
                    val text = message.optJSONObject("text")
                        ?.optString("body")?.trim().orEmpty()
                    if (text.isBlank()) continue
                    return Incoming(
                        id = message.optString("id"),
                        from = message.optString("from")
                            .filter { it.isDigit() },
                        text = text.take(32_000)
                    )
                }
            }
        }
        return null
    }

    private fun handleMessage(context: Context, text: String) {
        val app = AssistantApp.from(context)
        val answer = try {
            runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    app.agent.reply(text) { }
                }
            }
        } catch (error: CancellationException) {
            null
        } catch (error: Throwable) {
            CrashRecorder.record(context, "WhatsAppGateway.turn", error)
            null
        }
        val reply = answer?.trim().takeUnless { it.isNullOrBlank() }
            ?: "Jawab nahi ban paya — app khol kar dekho."
        sendReply(context, reply)
    }

    private fun sendReply(context: Context, reply: String) {
        val settings = AssistantApp.from(context).settings
        val token = settings.whatsappToken
        val phoneId = settings.whatsappPhoneNumberId
        val owner = settings.whatsappOwnerNumber
        // Phone-number id sirf ank: seedha Graph pate me
        // judta hai, "../" wala id token ko dusre raaste
        // par le ja sakta tha.
        if (token.isBlank() || owner.isBlank() ||
            !phoneId.matches(Regex("[0-9]{5,20}"))
        ) return
        var rest = BoundedRead.gatewayText(reply)
        while (rest.isNotEmpty()) {
            val chunk = if (rest.length <= MAX_CHUNK) {
                rest
            } else {
                val cut = rest.lastIndexOf('\n', MAX_CHUNK)
                    .takeIf { it > MAX_CHUNK / 2 }
                    ?: rest.lastIndexOf(' ', MAX_CHUNK)
                        .takeIf { it > MAX_CHUNK / 2 }
                    ?: MAX_CHUNK
                rest.substring(0, cut)
            }
            rest = rest.substring(chunk.length).trimStart()
            postMessage(token, phoneId, owner, chunk)
        }
    }

    private fun postMessage(
        token: String,
        phoneId: String,
        to: String,
        text: String
    ) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(
                "https://graph.facebook.com/$GRAPH_VERSION/$phoneId/messages"
            )
            connection = (url.openConnection() as HttpURLConnection).apply {
                // Redirect band: token wala header ghuma
                // kar dusre host par nahi jayega.
                instanceFollowRedirects = false
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            val payload = JSONObject()
                .put("messaging_product", "whatsapp")
                .put("to", to)
                .put("type", "text")
                .put("text", JSONObject().put("body", text))
            connection.outputStream.use { out ->
                out.write(payload.toString().toByteArray(StandardCharsets.UTF_8))
            }
            // Natija padh kar band karo; galti par chup (jawab
            // chat history me hai hi, dohra bhejna nahi hai).
            try {
                connection.inputStream.use { BoundedRead.drain(it, 65_536) }
            } catch (ignored: Throwable) {
                try {
                    connection.errorStream?.use { BoundedRead.drain(it, 65_536) }
                } catch (ignoredAgain: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
        } finally {
            try {
                connection?.disconnect()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** X-Hub-Signature-256: sha256=<hex HMAC of raw body>. */
    fun signatureOk(secret: String, body: String, header: String): Boolean {
        return try {
            val given = header.trim().removePrefix("sha256=")
            if (given.isBlank()) return false
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(
                SecretKeySpec(
                    secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"
                )
            )
            val expected = mac.doFinal(body.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            // Samay-barabar tulna — aadha milan pehle pata na chale.
            java.security.MessageDigest.isEqual(
                expected.toByteArray(StandardCharsets.UTF_8),
                given.lowercase().toByteArray(StandardCharsets.UTF_8)
            )
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue
            val key = pair.substringBefore("=")
            val value = pair.substringAfter("=", "")
            result[URLDecoder.decode(key, "UTF-8")] =
                URLDecoder.decode(value, "UTF-8")
        }
        return result
    }

    private const val GRAPH_VERSION = "v21.0"
    private const val MAX_CHUNK = 4000
    private const val TURN_TIMEOUT_MS = 10 * 60 * 1000L
}
