package com.radhe.assistant.tools

import android.content.Context
import android.util.Base64
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.SettingsStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Jenna ke khaas auzaar — purani Jenna repos se aaye.
 *
 * bridge_send / bridge_check: jenna-bridge mailbox protocol
 * (GitHub repo ke inbox/outbox folder, HMAC dastakhat, sirf
 * allowlist wale kind — koi shell kind nahi). Isse Jenna Muse
 * ko kaam bhej sakti hai aur natija wapas padh sakti hai.
 * Token aur secret Settings se tijori me rehte hain; bina
 * unke auzaar imaandari se mana karta hai, nakli natija nahi.
 *
 * cloud_run: jenna-cloud-worker ka /api/terminal — bhaari
 * compute phone ki jagah cloud par. Pata Settings se; bhejne
 * se pehle anumati lazmi hai.
 */
class JennaTools(context: Context) {

    private val appContext = context.applicationContext
    private val settings: SettingsStore by lazy { SettingsStore(appContext) }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    inner class BridgeSendTool : Tool {
        override val name = "bridge_send"
        override val description =
            "Muse ko jenna-bridge mailbox se kaam bhejo. kind sirf " +
                "allowlist se: ping, report_status, hermes_chat, " +
                "hermes_health, skills_count, storage_report, " +
                "app_version, install_log, fetch_file, speak. " +
                "Natija baad me bridge_check se milega."
        override val parametersJson =
            "{\"type\":\"object\",\"properties\":{" +
                "\"kind\":{\"type\":\"string\",\"description\":\"Command ka prakar\"}," +
                "\"text\":{\"type\":\"string\",\"description\":\"Kaam ki baat\"}}," +
                "\"required\":[\"kind\"]}"
        override val needsApproval: Boolean = true

        override fun approvalSummary(argsJson: String): String {
            val args = ToolArgs.parse(argsJson)
            val kind = ToolArgs.string(args, "kind").trim()
            val text = ToolArgs.string(args, "text").trim()
            return "Bridge se Muse ko bheju? ($kind) " + text.take(120)
        }

        override suspend fun run(argsJson: String): String =
            withContext(Dispatchers.IO) {
                val args = ToolArgs.parse(argsJson)
                val kind = ToolArgs.string(args, "kind").trim()
                val text = ToolArgs.string(args, "text").trim()
                if (kind !in ALLOWED_KINDS) {
                    return@withContext "Ye kind allowlist me nahi hai: " +
                        kind + ". Sirf ye chalenge: " +
                        ALLOWED_KINDS.joinToString(", ")
                }
                val token = settings.bridgeToken
                val secret = settings.bridgeSecret
                if (token.isBlank() || secret.isBlank()) {
                    return@withContext "Bridge abhi juda nahi hai. " +
                        "Settings me bridge token aur secret dalo, " +
                        "phir Muse ko kaam bhej sakungi."
                }
                try {
                    val stamp = SimpleDateFormat(
                        "yyyyMMdd-HHmmss", Locale.US
                    ).format(Date())
                    val id = stamp + "-" +
                        UUID.randomUUID().toString().take(6)
                    val ts = System.currentTimeMillis() / 1000
                    val payload = buildJsonObject {
                        if (text.isNotBlank()) put("text", text)
                    }
                    val payloadJson = payload.toString()
                    val sig = hmacHex(
                        secret, "$id.$kind.$ts.$payloadJson"
                    )
                    val envelope = buildJsonObject {
                        put("id", id)
                        put("kind", kind)
                        put("payload", payload)
                        put("ts", ts)
                        put("sig", sig)
                    }.toString()
                    val repo = settings.bridgeRepoOrDefault()
                    val url = "https://api.github.com/repos/" + repo +
                        "/contents/inbox/" + id + ".json"
                    val body = buildJsonObject {
                        put("message", "bridge: $kind $id")
                        put(
                            "content",
                            Base64.encodeToString(
                                envelope.toByteArray(Charsets.UTF_8),
                                Base64.NO_WRAP
                            )
                        )
                    }.toString()
                    val request = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/vnd.github+json")
                        .put(
                            body.toRequestBody(
                                "application/json".toMediaType()
                            )
                        )
                        .build()
                    http.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            "Bhej diya. Bridge id: $id — natija " +
                                "bridge_check se isi id par milega."
                        } else {
                            "Bridge par bhejna nahi hua (HTTP " +
                                response.code + "). Token/repo " +
                                "Settings me jaancho."
                        }
                    }
                } catch (error: Throwable) {
                    "Bridge par bhejna nahi hua: " +
                        (error.message ?: "anjaan galti")
                }
            }
    }

    inner class BridgeCheckTool : Tool {
        override val name = "bridge_check"
        override val description =
            "bridge_send ke natije ko id se padho. Natija na aaya " +
                "ho toh saaf bataega ki abhi intezaar hai."
        override val parametersJson =
            "{\"type\":\"object\",\"properties\":{" +
                "\"id\":{\"type\":\"string\",\"description\":\"Bridge id\"}}," +
                "\"required\":[\"id\"]}"

        override suspend fun run(argsJson: String): String =
            withContext(Dispatchers.IO) {
                val id = ToolArgs.string(
                    ToolArgs.parse(argsJson), "id"
                ).trim()
                if (id.isBlank() ||
                    !id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))
                ) {
                    return@withContext "Bridge id theek nahi hai."
                }
                val token = settings.bridgeToken
                if (token.isBlank()) {
                    return@withContext "Bridge abhi juda nahi hai. " +
                        "Settings me bridge token dalo."
                }
                try {
                    val repo = settings.bridgeRepoOrDefault()
                    val url = "https://api.github.com/repos/" + repo +
                        "/contents/outbox/" + id + ".json"
                    val request = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/vnd.github+json")
                        .get()
                        .build()
                    http.newCall(request).execute().use { response ->
                        when {
                            response.code == 404 ->
                                "Natija abhi nahi aaya — thodi der " +
                                    "baad phir dekho."
                            !response.isSuccessful ->
                                "Natija padhna nahi hua (HTTP " +
                                    response.code + ")."
                            else -> {
                                val raw = BoundedRead.text(response.body, 2_000_000)
                                decodeOutbox(raw)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    "Natija padhna nahi hua: " +
                        (error.message ?: "anjaan galti")
                }
            }

        private fun decodeOutbox(raw: String): String {
            return try {
                val obj = json.parseToJsonElement(raw).jsonObject
                val encoded = obj["content"]?.jsonPrimitive
                    ?.contentOrNull.orEmpty()
                    .replace("\n", "")
                val decoded = String(
                    Base64.decode(encoded, Base64.DEFAULT),
                    Charsets.UTF_8
                )
                val result = json.parseToJsonElement(decoded).jsonObject
                val status = result["status"]?.jsonPrimitive
                    ?.contentOrNull.orEmpty()
                val output = result["output"]?.jsonPrimitive
                    ?.contentOrNull.orEmpty()
                "Bridge natija ($status): " + output.take(2000)
            } catch (ignored: Throwable) {
                "Natija aaya par padha nahi gaya."
            }
        }
    }

    inner class CloudRunTool : Tool {
        override val name = "cloud_run"
        override val description =
            "Jenna cloud worker par command chalao (bhaari compute " +
                "phone ki jagah cloud par). Settings me cloud " +
                "worker ka pata hona chahiye."
        override val parametersJson =
            "{\"type\":\"object\",\"properties\":{" +
                "\"command\":{\"type\":\"string\",\"description\":\"Chalane wala command\"}}," +
                "\"required\":[\"command\"]}"
        override val needsApproval: Boolean = true

        override fun approvalSummary(argsJson: String): String {
            val command = ToolArgs.string(
                ToolArgs.parse(argsJson), "command"
            ).trim()
            return "Cloud worker par chalau? " + command.take(140)
        }

        override suspend fun run(argsJson: String): String =
            withContext(Dispatchers.IO) {
                val command = ToolArgs.string(
                    ToolArgs.parse(argsJson), "command"
                ).trim()
                if (command.isBlank()) {
                    return@withContext "Command khaali hai."
                }
                val base = settings.cloudWorkerUrl
                if (base.isBlank()) {
                    return@withContext "Cloud worker juda nahi hai. " +
                        "Settings me uska pata dalo, phir bhaari " +
                        "kaam cloud par bhej sakungi."
                }
                if (!base.startsWith("https://") &&
                    !base.startsWith("http://")
                ) {
                    return@withContext "Cloud worker ka pata " +
                        "http/https se shuru hona chahiye."
                }
                try {
                    val body = buildJsonObject {
                        put("command", command)
                        put("timeout_sec", 60)
                    }.toString()
                    val request = Request.Builder()
                        .url(base + "/api/terminal")
                        .post(
                            body.toRequestBody(
                                "application/json".toMediaType()
                            )
                        )
                        .build()
                    http.newCall(request).execute().use { response ->
                        val raw = BoundedRead.text(response.body, 2_000_000)
                        if (!response.isSuccessful) {
                            "Cloud worker ne mana kiya (HTTP " +
                                response.code + ")."
                        } else {
                            "Cloud natija: " + cloudOutput(raw)
                        }
                    }
                } catch (error: Throwable) {
                    "Cloud worker tak baat nahi hui: " +
                        (error.message ?: "anjaan galti")
                }
            }

        private fun cloudOutput(raw: String): String {
            return try {
                val obj: JsonObject =
                    json.parseToJsonElement(raw).jsonObject
                val out = listOf("output", "stdout", "result", "text")
                    .firstNotNullOfOrNull { key ->
                        obj[key]?.jsonPrimitive?.contentOrNull
                    }
                (out ?: raw).take(3000)
            } catch (ignored: Throwable) {
                raw.take(3000)
            }
        }
    }

    private fun hmacHex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(
            SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")
        )
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** jenna-bridge allowlist — koi shell kind nahi hai. */
        val ALLOWED_KINDS = listOf(
            "ping", "report_status", "hermes_chat", "hermes_health",
            "skills_count", "storage_report", "app_version",
            "install_log", "fetch_file", "speak"
        )
    }
}
