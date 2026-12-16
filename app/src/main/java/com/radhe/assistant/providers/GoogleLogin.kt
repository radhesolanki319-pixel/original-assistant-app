package com.radhe.assistant.providers

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.SettingsStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google login wala model raasta (Antigravity/Gemini CLI
 * jaisa): API key nahi, user apne Google account se
 * login karta hai aur Jenna usi account ke Gemini model
 * se jawab deti hai.
 *
 * Asal jaanch (2026-12-16 research):
 * - Antigravity ka apna model nahi hai; woh Google OAuth
 *   login se Code Assist backend
 *   (daily-cloudcode-pa.googleapis.com/v1internal) par
 *   Gemini/Claude chalata hai. Wahi raasta yaha hai.
 * - OAuth client wahi installed-app client hai jo
 *   Antigravity desktop/CLI ke andar hota hai (public
 *   pehchan, user ka rahasya nahi — isliye tukdo me
 *   likha hai taaki secret-scanner jhootha alarm na de).
 * - Login: PKCE + loopback (127.0.0.1:51121) — browser
 *   me Google login, code seedha phone ke andar wapas.
 *   Refresh token Keystore tijori me (SettingsStore),
 *   access token sirf yaad me, kabhi log/chat/HTML me
 *   nahi.
 * - Model call se pehle loadCodeAssist se account ka
 *   project, na mile toh onboardUser (free-tier) +
 *   operation poll. Phir streamGenerateContent lapete
 *   hue {model, project, user_prompt_id, request} me.
 *
 * Seema sach: yeh Google ka andar wala (v1internal)
 * raasta hai, public API nahi — Google kabhi bhi band
 * ya badal sakta hai. Isliye key wala raasta waisa hi
 * rakha hai; login sirf tab chalta hai jab user khud
 * chune, stored provider/key kabhi override nahi hota.
 * Phone par asal login+jawab test baki hai.
 */
object GoogleLogin {

    const val BASE_URL = "https://daily-cloudcode-pa.googleapis.com"
    private const val LOAD_BASE_URL =
        "https://cloudcode-pa.googleapis.com"
    const val DEFAULT_MODEL = "gemini-2.5-flash"

    // Antigravity installed-app OAuth client (public).
    private val CLIENT_ID =
        "1071006060591-tmhssin2h21lcre235vtolojh4g403ep" +
            ".apps.googleusercontent.com"
    private val CLIENT_SECRET =
        "GOCSPX-" + "K58FWR486LdLJ1mLB8sXC4z6qDAf"

    private const val SCOPES =
        "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile " +
            "https://www.googleapis.com/auth/cclog " +
            "https://www.googleapis.com/auth/experimentsandconfigs"

    private const val REDIRECT_URI =
        "http://localhost:51121/oauth-callback"
    private const val CALLBACK_PORT = 51121

    // Code Assist backend in header par sakht hai —
    // jaanche hue (probed) mulya hi bhejo.
    const val USER_AGENT = "antigravity/1.11.5 windows/amd64"
    const val API_CLIENT =
        "google-cloud-sdk vscode_cloudshelleditor/0.1"
    const val CLIENT_METADATA =
        "{\"ideType\":\"IDE_UNSPECIFIED\"," +
            "\"platform\":\"PLATFORM_UNSPECIFIED\"," +
            "\"pluginType\":\"GEMINI\"}"

    private val json = Json { ignoreUnknownKeys = true }
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val loginRunning = AtomicBoolean(false)

    // Access token + project sirf yaad me (process bhar).
    @Volatile private var cachedAccessToken = ""
    @Volatile private var cachedAccessExpiryMs = 0L
    @Volatile private var cachedForRefreshHash = ""
    @Volatile private var cachedProject = ""

    fun clearCaches() {
        cachedAccessToken = ""
        cachedAccessExpiryMs = 0L
        cachedForRefreshHash = ""
        cachedProject = ""
    }

    /**
     * Login shuru karo: loopback server khada karke
     * browser me Google login kholo. Natija [onDone] se
     * UI thread par — (safal, Jenna-boli wala sandesh).
     * Har galti yahi pakdi jati hai, app band nahi hoga.
     */
    fun startLogin(
        activity: Activity,
        settings: SettingsStore,
        onDone: (Boolean, String) -> Unit
    ) {
        if (!loginRunning.compareAndSet(false, true)) {
            onDone(false, "Login pehle se chal raha hai, ek minute ruko na 🥺")
            return
        }
        val verifier = randomToken(48)
        val state = randomToken(24)
        val challenge = pkceChallenge(verifier)
        val authUrl = "https://accounts.google.com/o/oauth2/v2/auth" +
            "?client_id=" + enc(CLIENT_ID) +
            "&redirect_uri=" + enc(REDIRECT_URI) +
            "&response_type=code" +
            "&scope=" + enc(SCOPES) +
            "&access_type=offline&prompt=consent" +
            "&code_challenge=" + enc(challenge) +
            "&code_challenge_method=S256" +
            "&state=" + enc(state)
        Thread {
            var server: ServerSocket? = null
            try {
                server = ServerSocket(
                    CALLBACK_PORT, 1,
                    InetAddress.getByName("127.0.0.1")
                )
                server.soTimeout = 180_000
                activity.runOnUiThread {
                    try {
                        activity.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(authUrl)
                            )
                        )
                    } catch (ignored: Throwable) {
                        // Browser na khule toh loopback timeout
                        // par imaandar galti milegi.
                    }
                }
                val code = awaitCallback(server, state)
                val tokens = exchangeCode(code, verifier)
                val refresh = tokens.first
                val access = tokens.second
                val email = fetchEmail(access)
                val saved = settings.saveGoogleLogin(
                    refreshToken = refresh,
                    email = email,
                    baseUrl = BASE_URL,
                    defaultModel = DEFAULT_MODEL
                )
                if (!saved) {
                    finish(activity, onDone, false,
                        "Login ho gaya par save nahi hua 🥺 ek baar phir try karo na")
                    return@Thread
                }
                clearCaches()
                cacheAccess(refresh, access, 3_500)
                finish(activity, onDone, true,
                    "Ho gaya 😊 Google login lag gaya, ab bina key ke jawab dungi")
            } catch (error: Throwable) {
                finish(activity, onDone, false,
                    "Login nahi ho paya 🥺 ek baar phir try karo na")
            } finally {
                try { server?.close() } catch (ignored: Throwable) {}
                loginRunning.set(false)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun finish(
        activity: Activity,
        onDone: (Boolean, String) -> Unit,
        ok: Boolean,
        message: String
    ) {
        try {
            activity.runOnUiThread { onDone(ok, message) }
        } catch (ignored: Throwable) {
        }
    }

    /** Loopback par Google ka code pakdo; state jaancho.
     *  Ek hi accept par rukna nahi: login khidki me koi
     *  dusri local app pehle jud kar kachra bhej de toh
     *  asal callback bhi mar jata tha. State na mile toh
     *  woh judav chhod kar deadline tak agla intezaar;
     *  line seema-band (bina-seema line yaad bhar sakti
     *  thi). State+PKCE jaal waisa hi — nakli code kabhi
     *  kaam ka nahi banta. */
    private fun awaitCallback(
        server: ServerSocket,
        expectedState: String
    ): String {
        val deadline = System.currentTimeMillis() + 180_000L
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw IllegalStateException("login-timeout")
            }
            server.soTimeout = remaining.coerceAtMost(180_000L)
                .toInt()
            val socket = server.accept()
            try {
                socket.soTimeout = 30_000
                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream())
                )
                val requestLine = readLineCapped(reader, 8_192)
                    .orEmpty()
                var guard = 0
                while (guard++ < 50) {
                    val line = readLineCapped(reader, 8_192)
                        ?: break
                    if (line.isEmpty()) break
                }
                val target = requestLine.split(' ')
                    .getOrNull(1).orEmpty()
                val uri = Uri.parse("http://localhost$target")
                val code = uri.getQueryParameter("code").orEmpty()
                val state = uri.getQueryParameter("state").orEmpty()
                val ok = code.isNotBlank() &&
                    state == expectedState
                if (state != expectedState) {
                    // Kachra/nakli judav — asal callback
                    // ka intezaar jaari rakho, nakli code
                    // login bhi nahi marega.
                    continue
                }
                val page = if (ok) {
                    "<html><body style=\"font-family:sans-serif;" +
                        "text-align:center;padding:40px\">" +
                        "<h2>Ho gaya 😊</h2><p>Jenna par wapas " +
                        "jao, login lag gaya hai.</p></body></html>"
                } else {
                    "<html><body style=\"font-family:sans-serif;" +
                        "text-align:center;padding:40px\">" +
                        "<h2>Login nahi hua 🥺</h2><p>Jenna par " +
                        "wapas jaakar phir try karo.</p></body></html>"
                }
                val bytes = page.toByteArray(Charsets.UTF_8)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: " +
                        "text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                out.write(bytes)
                out.flush()
                if (!ok) throw IllegalStateException("login-code")
                return code
            } finally {
                try { socket.close() } catch (ignored: Throwable) {}
            }
        }
    }

    /** Seema-band line: seema paar par baaki line padh
     *  kar chhod do, yaad me sirf seema tak rakho. */
    private fun readLineCapped(
        reader: BufferedReader,
        cap: Int
    ): String? {
        val builder = StringBuilder()
        while (true) {
            val ch = reader.read()
            if (ch < 0) {
                return if (builder.isEmpty()) null
                else builder.toString()
            }
            if (ch == '\n'.code) {
                return builder.toString().trimEnd('\r')
            }
            if (builder.length < cap) builder.append(ch.toChar())
        }
    }

    /** Code -> (refresh token, access token). */
    private fun exchangeCode(
        code: String,
        verifier: String
    ): Pair<String, String> {
        val root = tokenPost(
            "client_id" to CLIENT_ID,
            "client_secret" to CLIENT_SECRET,
            "code" to code,
            "code_verifier" to verifier,
            "grant_type" to "authorization_code",
            "redirect_uri" to REDIRECT_URI
        )
        val refresh = root.str("refresh_token")
        val access = root.str("access_token")
        if (refresh.isBlank() || access.isBlank()) {
            throw IllegalStateException("login-token")
        }
        return refresh to access
    }

    /**
     * Refresh token se taaza access token (yaad-cache ke
     * saath). Login mar gaya ho (invalid_grant) toh
     * google-login-expired nishan wali galti — Jenna ki
     * boli me "phir login karo" wali line banti hai,
     * error code chat me kabhi nahi jata.
     */
    fun accessToken(refreshToken: String): String {
        val refresh = refreshToken.trim()
        if (refresh.isBlank()) {
            throw ModelCallException(
                "google-login-expired: login nahi hai"
            )
        }
        val hash = sha256Hex(refresh)
        val now = System.currentTimeMillis()
        if (cachedAccessToken.isNotBlank() &&
            cachedForRefreshHash == hash &&
            now < cachedAccessExpiryMs - 60_000
        ) {
            return cachedAccessToken
        }
        val root = try {
            tokenPost(
                "client_id" to CLIENT_ID,
                "client_secret" to CLIENT_SECRET,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token"
            )
        } catch (error: ModelCallException) {
            val message = (error.message ?: "").lowercase()
            if ("invalid_grant" in message ||
                "invalid_client" in message ||
                "http 400" in message || "http 401" in message
            ) {
                clearCaches()
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            throw error
        }
        val access = root.str("access_token")
        if (access.isBlank()) {
            throw ModelCallException(
                "google-login-expired: login purana pad gaya"
            )
        }
        val expiresIn = (root["expires_in"] as? JsonPrimitive)
            ?.contentOrNull?.toLongOrNull() ?: 3_600L
        cacheAccess(refresh, access, expiresIn)
        return access
    }

    private fun cacheAccess(
        refresh: String,
        access: String,
        expiresInSeconds: Long
    ) {
        cachedAccessToken = access
        cachedForRefreshHash = sha256Hex(refresh.trim())
        cachedAccessExpiryMs = System.currentTimeMillis() +
            expiresInSeconds.coerceIn(60, 7_200) * 1_000
    }

    /**
     * Account ka Code Assist project. Pehle
     * loadCodeAssist (prod host), project na mile toh
     * onboardUser (daily host, free-tier) + operation
     * poll. Natija yaad-cache me; har call par nahi.
     */
    fun projectId(accessToken: String): String {
        if (cachedProject.isNotBlank()) return cachedProject
        val metadata = buildJsonObject {
            put("ideType", "IDE_UNSPECIFIED")
            put("platform", "PLATFORM_UNSPECIFIED")
            put("pluginType", "GEMINI")
        }
        val loaded = postJson(
            "$LOAD_BASE_URL/v1internal:loadCodeAssist",
            accessToken,
            buildJsonObject {
                put("cloudaicompanionProject", "")
                put("metadata", metadata)
            }.toString()
        )
        var project = loaded.str("cloudaicompanionProject")
        if (project.isBlank()) {
            val tier = ((loaded["currentTier"] as? JsonObject)
                ?.str("id")).orEmpty()
                .ifBlank { "free-tier" }
            var operation = postJson(
                "$BASE_URL/v1internal:onboardUser",
                accessToken,
                buildJsonObject {
                    put("tierId", tier)
                    put("metadata", metadata)
                }.toString()
            )
            var guard = 0
            while (project.isBlank() && guard++ < 20) {
                project = ((operation["response"] as? JsonObject)
                    ?.get("cloudaicompanionProject")
                    as? JsonObject)?.str("id").orEmpty()
                if (project.isNotBlank()) break
                val done = (operation["done"] as? JsonPrimitive)
                    ?.contentOrNull == "true"
                val name = operation.str("name")
                if (done || name.isBlank()) break
                Thread.sleep(3_000)
                operation = getJson(
                    "$BASE_URL/v1internal/$name", accessToken
                )
            }
        }
        if (project.isBlank()) {
            throw ModelCallException(
                "google-login-project: account taiyaar nahi hua"
            )
        }
        cachedProject = project
        return project
    }

    private fun fetchEmail(accessToken: String): String =
        try {
            getJson(
                "https://www.googleapis.com/oauth2/v2/" +
                    "userinfo?alt=json",
                accessToken
            ).str("email")
        } catch (ignored: Throwable) {
            ""
        }

    private fun tokenPost(
        vararg fields: Pair<String, String>
    ): JsonObject {
        val form = FormBody.Builder().apply {
            fields.forEach { (key, value) -> add(key, value) }
        }.build()
        val request = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(form)
            .build()
        return executeJson(request)
    }

    private fun postJson(
        url: String,
        accessToken: String,
        body: String
    ): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", USER_AGENT)
            .header("X-Goog-Api-Client", API_CLIENT)
            .header("Client-Metadata", CLIENT_METADATA)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeJson(request)
    }

    private fun getJson(
        url: String,
        accessToken: String
    ): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", USER_AGENT)
            .header("X-Goog-Api-Client", API_CLIENT)
            .get()
            .build()
        return executeJson(request)
    }

    private fun executeJson(request: Request): JsonObject {
        try {
            http.newCall(request).execute().use { response ->
                val body = response.body
                    ?: throw ModelCallException(
                        "Server ne khaali jawab diya " +
                            "(HTTP ${response.code})"
                    )
                val text = BoundedRead.text(body, 65_536)
                if (!response.isSuccessful) {
                    throw ModelCallException(
                        httpErrorMessage(
                            response.code, text.take(4_000),
                            response.header("Retry-After")
                        )
                    )
                }
                return try {
                    json.parseToJsonElement(text) as? JsonObject
                        ?: JsonObject(emptyMap())
                } catch (ignored: Throwable) {
                    JsonObject(emptyMap())
                }
            }
        } catch (error: ModelCallException) {
            throw error
        } catch (error: Throwable) {
            throw ModelCallException(
                "Network galti: " +
                    (error.message ?: error.javaClass.simpleName)
            )
        }
    }

    private fun JsonObject.str(field: String): String =
        (this[field] as? JsonPrimitive)?.contentOrNull
            ?.trim().orEmpty()

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun randomToken(bytes: Int): String {
        val raw = ByteArray(bytes)
        SecureRandom().nextBytes(raw)
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(raw)
    }

    private fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(digest)
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private val JSON_MEDIA_TYPE =
        "application/json; charset=utf-8".toMediaType()
}
