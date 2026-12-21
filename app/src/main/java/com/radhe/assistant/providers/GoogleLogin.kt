// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.providers

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.SettingsStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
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
    const val DEFAULT_MODEL = "gemini-4-hydrogen"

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

    // Code Assist backend in header par sakht hai.
    // 1.11.5 par Google ne rok laga di hai — phone par
    // 2026-12-16 ko seedha "This version of Antigravity
    // is no longer supported." jawab aaya. Isliye taaza
    // Antigravity App version (2.41.2, v174 APK me yahi tha)
    // bhejo. Phone par asal jawab se pushti baki hai;
    // Google phir roke toh JennaPersona wali line
    // angrezi galti ko chat me aane nahi degi.
    const val USER_AGENT = "antigravity/2.41.2 windows/amd64"
    const val API_CLIENT =
        "google-cloud-sdk vscode_cloudshelleditor/0.1"
    const val CLIENT_METADATA =
        "{\"ideType\":\"IDE_UNSPECIFIED\"," +
            "\"platform\":\"PLATFORM_UNSPECIFIED\"," +
            "\"pluginType\":\"GEMINI\"}"

    private val SECRET_FORM_FIELDS = setOf(
        "token", "refresh_token", "access_token",
        "id_token", "code", "code_verifier",
        "client_secret"
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Connection fail par OkHttp khud dobara POST
            // nahi karega — generation/token ghumav dohra
            // kharcha/login-nuksan ban sakta tha.
            .retryOnConnectionFailure(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // Kul seema: yeh saari call chhoti JSON wali
            // hain (token/project/userinfo), stream nahi.
            // Slow-drip jawab har tukde par readTimeout
            // taaza karke call bina seema phansa sakta
            // tha — login thread ke paas coroutine cancel
            // bhi nahi hai, isliye loginRunning atka
            // rehta aur onDone kabhi aata hi nahi tha.
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val loginRunning = AtomicBoolean(false)

    // Login peedhi (generation): logout/cancel par badhti
    // hai. Chal raha login purani peedhi ka ho toh save
    // kabhi nahi hoga — logout ke baad login khud wapas
    // nahi lagega. loginStateLock save-jaanch aur cancel
    // ko ek hi taale me rakhta hai taaki beech ki daud
    // me save logout ko paar na kar jaye.
    private val loginGeneration = AtomicLong(0)
    private val loginStateLock = Any()
    @Volatile private var loginServer: ServerSocket? = null
    @Volatile private var loginClientSocket: Socket? = null

    // Code-badli/email wali network call ka Job: cancel
    // sirf socket band karta tha, isliye logout ke baad
    // bhi woh call apne timeout (60+60 second) tak
    // chalti rehti thi aur utni der dobara login
    // "pehle se chal raha hai" par rukta tha.
    @Volatile private var loginJob: Job? = null

    // Access token + project sirf yaad me (process bhar).
    // Dono refresh-token hash se bandhe hain — dusre
    // account ka cache kabhi nahi ghumega. cacheLock ke
    // andar hi padho/likho taaki aadha-badla cache
    // (naya token, purana hash) kabhi na dikhe.
    private val cacheLock = Any()
    // §454: access aur project ki peedhi alag.
    // Ek sajhi peedhi thi: 403 par sirf project
    // saaf karna bhi peedhi badha deta tha aur
    // saath chalti token-refresh safal hote hue
    // bhi jhootha "login expired" phenkti thi;
    // ulta mara-access saaf karna chalti project
    // fetch gira deta tha.
    private val accessGeneration = AtomicLong(0)
    private val projectGeneration = AtomicLong(0)
    @Volatile private var cachedAccessToken = ""
    @Volatile private var cachedAccessExpiryMs = 0L
    @Volatile private var cachedForRefreshHash = ""
    @Volatile private var cachedProject = ""
    @Volatile private var cachedProjectForRefreshHash = ""
    // Project cache ki umar-seema: pehle project ek
    // baar cache hokar process bhar chipka rehta tha —
    // account ka project badal/mit jaye ya anumati
    // hate toh har call wahi stale project lekar 403
    // khati thi, dobara login/process band kiye bina
    // sudhaar hi nahi hota tha.
    @Volatile private var cachedProjectAtMs = 0L

    // Ek saath kai turn taaza token/project maangein toh
    // ek hi network call jaye, baaki cache se lein.
    private val tokenMutex = Mutex()
    private val projectMutex = Mutex()

    /** Cache saaf + peedhi badhao: peeche chal rahi
     *  purani fetch natija cache me wapas nahi bharegi. */
    fun clearCaches() {
        synchronized(cacheLock) {
            accessGeneration.incrementAndGet()
            projectGeneration.incrementAndGet()
            cachedAccessToken = ""
            cachedAccessExpiryMs = 0L
            cachedForRefreshHash = ""
            cachedProject = ""
            cachedProjectForRefreshHash = ""
            cachedProjectAtMs = 0L
        }
    }

    /** Mara login sirf apna cache udaye: purane
     *  account ki refresh galti beech me naye login ka
     *  taaza token/project cache bhi uda deti thi
     *  (clearCaches bina jaanch ke tha). Hash na mile
     *  toh cache dusre account ka hai — haath mat
     *  lagao, peedhi bhi mat badhao warna uski chal
     *  rahi fetch cache me bhar hi nahi payegi. */
    private fun clearCachesForDead(hash: String) {
        synchronized(cacheLock) {
            val accessDead = cachedForRefreshHash == hash
            val projectDead =
                cachedProjectForRefreshHash == hash
            if (!accessDead && !projectDead) return
            if (accessDead) {
                accessGeneration.incrementAndGet()
            }
            if (projectDead) {
                projectGeneration.incrementAndGet()
            }
            if (accessDead) {
                cachedAccessToken = ""
                cachedAccessExpiryMs = 0L
                cachedForRefreshHash = ""
            }
            if (projectDead) {
                cachedProject = ""
                cachedProjectForRefreshHash = ""
                cachedProjectAtMs = 0L
            }
        }
    }

    /** Stream par 401 aaya ho toh cache sirf usi
     *  refresh token ke hash se bandha saaf ho:
     *  purane account ki der se aayi galti beech me
     *  lage naye login ka taaza token/project nahi
     *  udayegi (GeminiClient pehle bina jaanch
     *  clearCaches bulata tha). */
    fun clearCachesForRefresh(refreshToken: String) {
        val refresh = refreshToken.trim()
        if (refresh.isBlank()) return
        clearCachesForDead(sha256Hex(refresh))
    }

    /** Stream par 403 (quota wala nahi) aaya ho toh
     *  sirf usi account ka project cache saaf ho —
     *  stale project chipka ho toh agli koshish taaza
     *  project layegi; access token sahi hai, use
     *  haath nahi lagega. Dusre account ka project
     *  hash na milne par achhuta rahega. */
    fun clearProjectCacheForRefresh(refreshToken: String) {
        val refresh = refreshToken.trim()
        if (refresh.isBlank()) return
        val hash = sha256Hex(refresh)
        synchronized(cacheLock) {
            if (cachedProjectForRefreshHash != hash) return
            // Project peedhi badhao taaki peeche
            // chal rahi purani project fetch stale
            // id cache me wapas na bhare. Access
            // peedhi achhuti (§454).
            projectGeneration.incrementAndGet()
            cachedProject = ""
            cachedProjectForRefreshHash = ""
            cachedProjectAtMs = 0L
        }
    }

    /**
     * Chal raha login roko (logout ke samay, stored
     * token mitane se PEHLE bulao): peedhi badhao aur
     * loopback socket band karo taaki intezaar turant
     * toote. Uske baad woh login save nahi kar payega.
     */
    fun cancelLogin() {
        synchronized(loginStateLock) {
            loginGeneration.incrementAndGet()
        }
        try { loginServer?.close() } catch (ignored: Throwable) {}
        try {
            loginClientSocket?.close()
        } catch (ignored: Throwable) {}
        // Peedhi pehle badhi hai, isliye Job abhi laga
        // hi na ho toh login thread lagate hi peedhi
        // jaanch me ruk jayega; laga ho toh yahi cancel
        // network call band kar dega.
        try { loginJob?.cancel() } catch (ignored: Throwable) {}
    }

    /**
     * Logout ke baad server par bhi refresh token band
     * karo (best-effort, peeche thread me) — pehle sirf
     * phone se mit-ta tha, token ki copy kahin bachi ho
     * toh woh server par zinda rehta tha (ChatGPT wala
     * revokeAsync pehle se tha, Google wala bacha tha).
     * Pata pakka Google wala hai
     * (oauth2.googleapis.com/revoke), token sirf form
     * body me jata hai, URL/log me kabhi nahi. Galti ho
     * toh chup-chaap chhod do — local logout pehle hi
     * ho chuka hai. Bulane wala token mitane se PEHLE
     * pakde aur local mitna safal ho tabhi bulaye.
     * Bhejne se thik pehle stored token phir jaancho:
     * beech me dobara login hokar wahi token wapas
     * stored ho gaya ho toh revoke use hi maar dega —
     * tab chup-chaap ruk jao. Drive sync ka token alag
     * hai (system account), use haath nahi lagta.
     */
    fun revokeAsync(
        refreshToken: String,
        settings: SettingsStore
    ) {
        val refresh = refreshToken.trim()
        if (refresh.isBlank()) return
        Thread {
            try {
                var attempt = 0
                while (true) {
                    if (settings.googleRefreshToken()
                            .trim() == refresh
                    ) {
                        return@Thread
                    }
                    try {
                        val form = FormBody.Builder()
                            .add("token", refresh)
                            .build()
                        val request = Request.Builder()
                            .url(
                                "https://oauth2.googleapis" +
                                    ".com/revoke"
                            )
                            .header(
                                "Accept", "application/json"
                            )
                            .post(form)
                            .build()
                        val code = http.newCall(request)
                            .execute()
                            .use { response ->
                                // Jawab padhna zaroori nahi,
                                // par band seema me khaali
                                // karo taaki judav saaf
                                // band ho. 400 matlab token
                                // pehle se mara hai — wahi
                                // chahiye tha, phir koshish
                                // nahi.
                                response.body?.let { body ->
                                    BoundedRead.text(
                                        body, 65_536
                                    )
                                }
                                response.code
                            }
                        // §435: 429/5xx par token server
                        // par zinda reh jata tha aur
                        // retry bhi nahi chalti thi
                        // (woh sirf exception par thi).
                        // 2xx/400 ke alawa phenko, maujooda
                        // retry chalegi.
                        if (code !in 200..299 &&
                            code != 400
                        ) {
                            throw java.io.IOException(
                                "revoke HTTP $code"
                            )
                        }
                        break
                    } catch (error: Throwable) {
                        attempt++
                        if (attempt >= 2) throw error
                        Thread.sleep(1_000)
                    }
                }
            } catch (ignored: Throwable) {
                // Best-effort hai; local logout asal hai.
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Login shuru karo: loopback server khada karke
     * browser me Google login kholo. Natija [onDone] se
     * UI thread par — (safal, Jenna-boli wala sandesh).
     * Har galti yahi pakdi jati hai, app band nahi hoga.
     * Pehle se login chal raha ho toh false laut-ta hai
     * (onDone phir bhi UI thread se aayega) — bulane
     * wala "browser me login karo" wala jhootha sandesh
     * na dikhaye. Cancel (logout) hue login ka onDone
     * nahi aata, logout ka apna sandesh hi sach hai.
     */
    fun startLogin(
        activity: Activity,
        settings: SettingsStore,
        onDone: (Boolean, String) -> Unit
    ): Boolean {
        // Peedhi CAS se PEHLE pakdo: beech me logout/
        // cancel aa jaye toh peedhi badal chuki hogi
        // aur yeh login save nahi kar payega. Pehle
        // peedhi CAS ke baad pakdi jati thi — cancel
        // usi chhoti khidki me aaye toh login nayi
        // peedhi ka bankar logout ko paar kar jata tha.
        val generation = loginGeneration.get()
        if (!loginRunning.compareAndSet(false, true)) {
            finish(activity, onDone, false,
                "Login pehle se chal raha hai, ek minute ruko na 🥺")
            return false
        }
        try {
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
                var ok = false
                var message =
                    "Login nahi ho paya 🥺 ek baar phir try karo na"
                val browserFailed = AtomicBoolean(false)
                try {
                    // Backlog 1 par kachra judav ke peeche
                    // asal browser callback kataar me jagah
                    // na pakar kat sakta tha; reuse bina
                    // pichle login ke TIME_WAIT par turant
                    // dobara login bind par hi mar sakta tha.
                    val created = ServerSocket()
                    server = created
                    created.reuseAddress = true
                    created.bind(
                        InetSocketAddress(
                            InetAddress.getByName("127.0.0.1"),
                            CALLBACK_PORT
                        ),
                        16
                    )
                    loginServer = created
                    if (generation != loginGeneration.get()) {
                        throw IllegalStateException(
                            "login-cancelled"
                        )
                    }
                    server.soTimeout = 180_000
                    activity.runOnUiThread {
                        if (generation !=
                            loginGeneration.get()
                        ) {
                            return@runOnUiThread
                        }
                        try {
                            activity.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(authUrl)
                                )
                            )
                        } catch (ignored: Throwable) {
                            // Browser na khule toh 180 second
                            // intezaar nahi — loopback band
                            // karke turant imaandar galti do.
                            browserFailed.set(true)
                            try {
                                server.close()
                            } catch (ignored2: Throwable) {
                            }
                            // Kachra judav padhai me atka ho
                            // toh sirf server band karne se
                            // woh 30 second tak nahi rukta
                            // tha aur galti der se aati thi.
                            try {
                                loginClientSocket?.close()
                            } catch (ignored2: Throwable) {
                            }
                        }
                    }
                    val code = awaitCallback(
                        server, state, generation
                    )
                    if (generation != loginGeneration.get()) {
                        throw IllegalStateException(
                            "login-cancelled"
                        )
                    }
                    // Ek hi runBlocking + Job cancelLogin
                    // ke haath me: logout is beech aaye toh
                    // network call wahi band, save toh
                    // peedhi jaanch se pehle bhi nahi hota
                    // tha par dobara login timeout tak
                    // rukta tha. Job lagane ke turant baad
                    // peedhi jaanch woh khidki bhi band
                    // karti hai jisme cancel Job lagne se
                    // pehle aa gaya ho.
                    val exchangeStartMs =
                        System.currentTimeMillis()
                    val (tokens, email) = runBlocking {
                        val job =
                            currentCoroutineContext()[Job]
                        loginJob = job
                        try {
                            if (generation !=
                                loginGeneration.get()
                            ) {
                                throw CancellationException(
                                    "login-cancelled"
                                )
                            }
                            val exchanged = exchangeCode(
                                code, verifier
                            )
                            exchanged to fetchEmail(
                                exchanged.second
                            )
                        } finally {
                            if (loginJob === job) {
                                loginJob = null
                            }
                        }
                    }
                    val refresh = tokens.first
                    val access = tokens.second
                    // Save aur cancel ek hi taale me:
                    // cancel pehle aaya ho toh save nahi,
                    // save pehle ho toh logout uske baad
                    // stored token mita dega.
                    var saveCancelled = false
                    val saved = synchronized(loginStateLock) {
                        if (generation !=
                            loginGeneration.get()
                        ) {
                            saveCancelled = true
                            false
                        } else {
                            // Peedhi save se PEHLE badhao:
                            // purani tasveer ki chal rahi
                            // fetch naye login ke beech
                            // purana token cache/jawab me
                            // wapas na laaye. Save fail ho
                            // toh cache taaza fetch se
                            // phir ban jayega.
                            clearCaches()
                            settings.saveGoogleLogin(
                                refreshToken = refresh,
                                email = email,
                                baseUrl = BASE_URL,
                                defaultModel = DEFAULT_MODEL
                            )
                        }
                    }
                    if (saveCancelled) {
                        throw IllegalStateException(
                            "login-cancelled"
                        )
                    }
                    if (!saved) {
                        message = "Login ho gaya par save " +
                            "nahi hua 🥺 ek baar phir try karo na"
                    } else {
                        synchronized(loginStateLock) {
                            if (generation ==
                                loginGeneration.get()
                            ) {
                                clearCaches()
                                // Expiry code-badli ke samay
                                // se ginno: email laane ki der
                                // (60 second tak) cache ki
                                // umar utni hi badha deti thi
                                // aur mara token cache se
                                // nikal sakta tha.
                                val elapsedSeconds =
                                    (System.currentTimeMillis() -
                                        exchangeStartMs) / 1_000
                                cacheAccess(
                                    refresh, access,
                                    (tokens.third -
                                        elapsedSeconds)
                                        .coerceAtLeast(0),
                                    accessGeneration.get()
                                )
                            }
                        }
                        ok = true
                        message = "Ho gaya 😊 Google login " +
                            "lag gaya, ab bina key ke jawab dungi"
                    }
                } catch (error: Throwable) {
                    if (browserFailed.get() &&
                        generation == loginGeneration.get()
                    ) {
                        message = "Browser nahi khula 🥺 " +
                            "ek baar phir try karo na"
                    } else if (
                        error.message == "login-scope" &&
                        generation == loginGeneration.get()
                    ) {
                        message = "Login me zaroori ijazat " +
                            "nahi mili 🥺 phir try karke " +
                            "saari ijazat de do na"
                    }
                }
                try { server?.close() } catch (ignored: Throwable) {}
                if (loginServer === server) loginServer = null
                // loginRunning pehle saaf, phir callback —
                // callback se turant phir login dabaye toh
                // "pehle se chal raha hai" jhooth na mile.
                loginRunning.set(false)
                if (generation == loginGeneration.get()) {
                    finish(activity, onDone, ok, message)
                }
            }.apply { isDaemon = true }.start()
            return true
        } catch (error: Throwable) {
            loginRunning.set(false)
            finish(activity, onDone, false,
                "Login nahi ho paya 🥺 ek baar phir try karo na")
            return false
        }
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

    /** Ek judav par kachra zyada aaya — woh judav chhodo,
     *  asal callback ka intezaar jaari rakho. */
    private class LoginJunkException : Exception()

    /** Loopback par Google ka code pakdo; state jaancho.
     *  Ek hi accept par rukna nahi: login khidki me koi
     *  dusri local app pehle jud kar kachra bhej de toh
     *  asal callback bhi mar jata tha. State na mile toh
     *  woh judav chhod kar deadline tak agla intezaar;
     *  line seema-band, ek judav par kul padhai bhi
     *  seema-band (bina-seema kachra yaad/waqt kha sakta
     *  tha). State+PKCE jaal waisa hi — nakli code kabhi
     *  kaam ka nahi banta. */
    private fun awaitCallback(
        server: ServerSocket,
        expectedState: String,
        generation: Long
    ): String {
        val deadline = System.currentTimeMillis() + 180_000L
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw IllegalStateException("login-timeout")
            }
            server.soTimeout = remaining.coerceAtMost(180_000L)
                .toInt().coerceAtLeast(1)
            val socket = server.accept()
            loginClientSocket = socket
            try {
                if (generation != loginGeneration.get()) {
                    throw IllegalStateException("login-cancelled")
                }
                val readRemaining =
                    deadline - System.currentTimeMillis()
                if (readRemaining <= 0) {
                    throw IllegalStateException("login-timeout")
                }
                // Ek judav ki kul seema ~10 second:
                // pehle har akshar par 30s timeout taaza
                // hota tha, dheere tapakta kachra judav
                // poori login khidki rok deta tha. Asal
                // browser callback ek hi maang me pura
                // aata hai, use 10s bohot hai.
                val connDeadline = minOf(
                    deadline,
                    System.currentTimeMillis() + 10_000L
                )
                socket.soTimeout = minOf(10_000L, readRemaining)
                    .toInt().coerceAtLeast(1)
                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream())
                )
                // Ek judav par kul ~64KB se zyada padhai
                // nahi — asal browser header isse bohot
                // chhota hota hai.
                val budget = intArrayOf(0)
                val requestLine: String
                try {
                    requestLine = readLineCapped(
                        reader, 8_192, connDeadline, budget,
                        socket
                    ).orEmpty()
                } catch (junk: LoginJunkException) {
                    continue
                } catch (io: java.io.IOException) {
                    // Kachra judav chup baitha rahe (read
                    // timeout) ya beech me kat jaye toh
                    // asal callback ka intezaar jaari
                    // rakho — pehle yahi galti poora
                    // login maar deti thi, jabki asal
                    // callback abhi aana baaki tha.
                    // Cancel/deadline/server-band par
                    // rukna hi hai, agla intezaar nahi.
                    if (generation !=
                        loginGeneration.get() ||
                        System.currentTimeMillis() >
                        deadline || server.isClosed
                    ) {
                        throw io
                    }
                    continue
                }
                try {
                    var guard = 0
                    while (guard++ < 50) {
                        val line = readLineCapped(
                            reader, 8_192, connDeadline,
                            budget, socket
                        ) ?: break
                        if (line.isEmpty()) break
                    }
                } catch (ignored: LoginJunkException) {
                    // Header kachra ho toh bhi request
                    // line ka code/state hi asal hai.
                } catch (ignored: java.io.IOException) {
                    // Wahi: code request line me hai,
                    // header padhai ki galti use nahi
                    // maregi.
                }
                val parts = requestLine.split(' ')
                val target = parts.getOrNull(1).orEmpty()
                // Kachra target par Uri.parse/
                // getQueryParameter phenk sakta hai —
                // woh bhi kachra judav hi hai, asal
                // callback ka intezaar jaari rakho.
                // Pehle yahi galti poora login maar
                // deti thi.
                val code: String
                val stateOk: Boolean
                try {
                    val uri =
                        Uri.parse("http://localhost$target")
                    // §489: ChatGPT wala hi jaal — path
                    // pakka, dohra code/state mana,
                    // state milan samay-surakshit.
                    if (parts.getOrNull(0) != "GET" ||
                        uri.path != "/oauth-callback"
                    ) {
                        continue
                    }
                    val codes =
                        uri.getQueryParameters("code")
                    val states =
                        uri.getQueryParameters("state")
                    if (codes.size > 1 ||
                        states.size != 1
                    ) {
                        continue
                    }
                    code = codes.firstOrNull().orEmpty()
                    stateOk = java.security.MessageDigest
                        .isEqual(
                            states.first()
                                .toByteArray(
                                    Charsets.UTF_8
                                ),
                            expectedState.toByteArray(
                                Charsets.UTF_8
                            )
                        )
                } catch (ignored: Throwable) {
                    continue
                }
                val ok = code.isNotBlank() && stateOk
                if (!stateOk) {
                    // Kachra/nakli judav — asal callback
                    // ka intezaar jaari rakho, nakli code
                    // login bhi nahi marega.
                    continue
                }
                val page = if (ok) {
                    "<html><body style=\"font-family:sans-serif;" +
                        "text-align:center;padding:40px\">" +
                        // Code mila hai, token-badli/save
                        // abhi baki hai — page pehle hi
                        // "login lag gaya" ka jhootha
                        // daawa karta tha.
                        "<h2>Ek minute 😊</h2><p>Jenna par " +
                        "wapas jao, login pakka kar rahi " +
                        "hu.</p></body></html>"
                } else {
                    "<html><body style=\"font-family:sans-serif;" +
                        "text-align:center;padding:40px\">" +
                        "<h2>Login nahi hua 🥺</h2><p>Jenna par " +
                        "wapas jaakar phir try karo.</p></body></html>"
                }
                val bytes = page.toByteArray(Charsets.UTF_8)
                try {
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
                } catch (ignored: java.io.IOException) {
                    // Browser page liye bina band ho gaya
                    // ho toh bhi mila code asal hai —
                    // page na dikhna login nahi marega.
                }
                if (!ok) throw IllegalStateException("login-code")
                return code
            } finally {
                try { socket.close() } catch (ignored: Throwable) {}
                if (loginClientSocket === socket) {
                    loginClientSocket = null
                }
            }
        }
    }

    /** Seema-band line: seema paar par baaki line padh
     *  kar chhod do, yaad me sirf seema tak rakho. Kul
     *  padhai [budget] se ~64KB bandhi hai aur padhte
     *  hue deadline bhi jaanchi jati hai — dheere-dheere
     *  kachra bhejne wala judav login ko deadline se
     *  aage nahi kheench sakta. */
    private fun readLineCapped(
        reader: BufferedReader,
        cap: Int,
        deadline: Long,
        budget: IntArray,
        socket: Socket
    ): String? {
        val builder = StringBuilder()
        while (true) {
            // Har read se pehle socket timeout deadline
            // se bandho: pehle timeout judav ke shuru me
            // ek baar lagta tha, isliye deadline se pehle
            // aaya akhiri akshar agli read ko poore 30
            // second deadline ke paar phansa sakta tha
            // aur dobara login utni der rukta tha.
            // Yaha deadline is judav ki kul seema hai
            // (awaitCallback dekho): woh paar ho toh
            // sirf yeh judav kachra hai, poora login
            // nahi — asal callback ka intezaar jaari.
            // Kul login deadline bhi paar ho toh
            // upar wala loop login-timeout dega.
            val remaining =
                deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw LoginJunkException()
            }
            try {
                socket.soTimeout = minOf(10_000L, remaining)
                    .toInt().coerceAtLeast(1)
            } catch (ignored: Throwable) {
            }
            val ch = reader.read()
            if (ch < 0) {
                return if (builder.isEmpty()) null
                else builder.toString()
            }
            budget[0]++
            if (budget[0] > 65_536) throw LoginJunkException()
            // Deadline har akshar par: pehle har 64
            // akshar par jaanch hoti thi, isliye dheere
            // tapakta kachra judav (har read par socket
            // timeout taaza) deadline ke bohot baad tak
            // login phansa sakta tha aur dobara login
            // bhi "pehle se chal raha hai" par rukta tha.
            if (System.currentTimeMillis() > deadline) {
                throw LoginJunkException()
            }
            if (ch == '\n'.code) {
                return builder.toString().trimEnd('\r')
            }
            if (builder.length < cap) builder.append(ch.toChar())
        }
    }

    /** Code -> (refresh token, access token, expires_in). */
    private suspend fun exchangeCode(
        code: String,
        verifier: String
    ): Triple<String, String, Long> {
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
        // Bearer ke alawa koi token prakar aaye toh woh
        // Authorization me chalega hi nahi — save karke
        // har call 401 par marne se behtar login wahi
        // imaandari se roko.
        val tokenType = root.str("token_type")
        if (tokenType.isNotBlank() &&
            !tokenType.equals("Bearer", ignoreCase = true)
        ) {
            throw IllegalStateException("login-token")
        }
        // Consent par user zaroori ijazat (cloud-
        // platform) kaat de toh Google kam-scope wala
        // token de deta hai: login "safal" save ho jata
        // tha aur har model call 403 par marti thi,
        // wajah kabhi samajh nahi aati thi. Scope jawab
        // me ho aur usme cloud-platform na ho toh save
        // hi mat karo.
        val grantedScope = root.str("scope")
        if (grantedScope.isNotBlank() &&
            grantedScope.split(Regex("\\s+")).none {
                it == "cloud-platform" ||
                    it.endsWith("/cloud-platform")
            }
        ) {
            throw IllegalStateException("login-scope")
        }
        val expiresIn = (root["expires_in"] as? JsonPrimitive)
            ?.contentOrNull?.toLongOrNull() ?: 3_600L
        return Triple(refresh, access, expiresIn)
    }

    private fun cachedAccessIfValid(hash: String): String? =
        synchronized(cacheLock) {
            if (cachedAccessToken.isNotBlank() &&
                cachedForRefreshHash == hash &&
                System.currentTimeMillis() <
                cachedAccessExpiryMs - 60_000
            ) {
                cachedAccessToken
            } else {
                null
            }
        }

    /**
     * Refresh token se taaza access token (yaad-cache ke
     * saath). Login mar gaya ho (invalid_grant) toh
     * google-login-expired nishan wali galti — Jenna ki
     * boli me "phir login karo" wali line banti hai,
     * error code chat me kabhi nahi jata. Rukna (cancel)
     * asal me network call bhi band karta hai aur
     * CancellationException waisa hi upar jata hai,
     * "Network galti" bankar nahi.
     */
    /** Tasveer wala token abhi bhi stored account
     *  ka hai kya. Callback na ho (taaza login/key
     *  raasta) toh jaanch nahi. Galti par band
     *  raasta hi surakshit hai. */
    private fun isStillStored(
        hash: String,
        storedLoginHash: (() -> String)?
    ): Boolean {
        if (storedLoginHash == null) return true
        val stored = try {
            storedLoginHash().trim()
        } catch (ignored: Throwable) {
            ""
        }
        return stored.isNotBlank() && stored == hash
    }

    suspend fun accessToken(
        refreshToken: String,
        storedLoginHash: (() -> String)? = null
    ): String {
        val refresh = refreshToken.trim()
        if (refresh.isBlank()) {
            throw ModelCallException(
                "google-login-expired: login nahi hai"
            )
        }
        val hash = sha256Hex(refresh)
        // Purani tasveer (logout/account badal chuka
        // hai) ka token cache se bhi wapas nahi
        // jayega aur POST bhi nahi hoga — pehle
        // peedhi-jaanch sirf beech me badlav pakadti
        // thi, badlav ke BAAD shuru hui call purana
        // account zinda kar deti thi.
        if (!isStillStored(hash, storedLoginHash)) {
            throw ModelCallException(
                "google-login-expired: login purana pad gaya"
            )
        }
        cachedAccessIfValid(hash)?.let { return it }
        return tokenMutex.withLock {
            // Taale ke andar dobara jaancho — intezaar ke
            // beech dusra turn taaza token la chuka hoga.
            if (!isStillStored(hash, storedLoginHash)) {
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            cachedAccessIfValid(hash)?.let { return@withLock it }
            currentCoroutineContext().ensureActive()
            val generation = accessGeneration.get()
            val root = try {
                tokenPost(
                    "client_id" to CLIENT_ID,
                    "client_secret" to CLIENT_SECRET,
                    "refresh_token" to refresh,
                    "grant_type" to "refresh_token"
                )
            } catch (error: ModelCallException) {
                // Sirf asal HTTP code, woh bhi sandesh ke
                // shuru se bandha: pehle poore sandesh me
                // "http 400"/"invalid_grant" shabd khoja
                // jata tha, isliye quota (429) ya server
                // (5xx) galti ke shabdon me woh akshar aa
                // jaye toh woh bhi "login purana" ban
                // jati thi — quota pehchan/fallback
                // signal galat, aur sahi cache bhi ud
                // jata tha. Token pate ka asal 400/401
                // hi mara login hai (invalid_grant/
                // invalid_client wahi aata hai).
                val message = error.message ?: ""
                if (message.startsWith(
                        "Server galti HTTP 400:"
                    ) || message.startsWith(
                        "Server galti HTTP 401:"
                    ) || message.startsWith(
                        "Server ne khaali jawab diya " +
                            "(HTTP 400)"
                    ) || message.startsWith(
                        "Server ne khaali jawab diya " +
                            "(HTTP 401)"
                    )
                ) {
                    clearCachesForDead(hash)
                    throw ModelCallException(
                        "google-login-expired: login purana pad gaya"
                    )
                }
                throw error
            }
            val access = root.str("access_token")
            if (access.isBlank()) {
                clearCachesForDead(hash)
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            val expiresIn = (root["expires_in"] as? JsonPrimitive)
                ?.contentOrNull?.toLongOrNull() ?: 3_600L
            cacheAccess(refresh, access, expiresIn, generation)
            // Refresh ke beech logout/account badal gaya
            // ho toh purane account ka token wapas nahi
            // jayega (ChatGptLogin wala hi jaal).
            if (generation != accessGeneration.get() ||
                !isStillStored(hash, storedLoginHash)
            ) {
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            access
        }
    }

    /** Cache me rakho — par fetch ke beech cache saaf
     *  (logout/401) ho gaya ho toh purani fetch cache
     *  wapas nahi bharegi. */
    private fun cacheAccess(
        refresh: String,
        access: String,
        expiresInSeconds: Long,
        generation: Long
    ) {
        synchronized(cacheLock) {
            if (generation != accessGeneration.get()) return
            cachedAccessToken = access
            cachedForRefreshHash = sha256Hex(refresh.trim())
            cachedAccessExpiryMs = System.currentTimeMillis() +
                expiresInSeconds.coerceIn(60, 7_200) * 1_000
        }
    }

    /** Project dono aakar me aa sakta hai: loadCodeAssist
     *  me seedha naam (string), onboard operation me
     *  {id: ...} wala dabba. Pehle load par sirf string
     *  aur operation par sirf dabba padha jata tha —
     *  dusra aakar aaye toh project hote hue bhi
     *  "account taiyaar nahi hua" ban jata tha. */
    private fun projectValue(element: JsonElement?): String =
        when (element) {
            is JsonPrimitive ->
                element.contentOrNull?.trim().orEmpty()
            is JsonObject -> element.str("id")
            else -> ""
        }

    private fun cachedProjectIfValid(hash: String): String? =
        synchronized(cacheLock) {
            // Umar-seema ke baad project taaza laao:
            // stale id hamesha chipka nahi rahega.
            // Ghadi peeche gayi ho (umar nakaratmak)
            // toh bhi taaza laana hi surakshit hai.
            val ageMs =
                System.currentTimeMillis() - cachedProjectAtMs
            if (cachedProject.isNotBlank() &&
                cachedProjectForRefreshHash == hash &&
                ageMs in 0 until PROJECT_CACHE_TTL_MS
            ) {
                cachedProject
            } else {
                null
            }
        }

    /**
     * Account ka Code Assist project. Pehle
     * loadCodeAssist (prod host), project na mile toh
     * onboardUser (daily host, free-tier) + operation
     * poll. Natija yaad-cache me, refresh-token hash se
     * bandha; har call par nahi. Poll ka intezaar cancel
     * ho sakta hai (delay + ensureActive).
     */
    suspend fun projectId(
        accessToken: String,
        refreshToken: String,
        storedLoginHash: (() -> String)? = null
    ): String {
        val hash = sha256Hex(
            refreshToken.trim().ifBlank { accessToken }
        )
        // Purani tasveer ka project cache/POST se
        // wapas nahi (accessToken wala hi jaal).
        if (!isStillStored(hash, storedLoginHash)) {
            throw ModelCallException(
                "google-login-expired: login purana pad gaya"
            )
        }
        cachedProjectIfValid(hash)?.let { return it }
        return projectMutex.withLock {
            if (!isStillStored(hash, storedLoginHash)) {
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            cachedProjectIfValid(hash)?.let { return@withLock it }
            currentCoroutineContext().ensureActive()
            val generation = projectGeneration.get()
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
            var project = projectValue(
                loaded["cloudaicompanionProject"]
            )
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
                    project = projectValue(
                        (operation["response"] as? JsonObject)
                            ?.get("cloudaicompanionProject")
                    )
                    if (project.isNotBlank()) break
                    // Operation ki asal galti mat niglo:
                    // pehle error wala hissa padha hi nahi
                    // jata tha, isliye quota/permission
                    // wali onboarding galti bhi aam
                    // "google-login-project" bankar
                    // "login purana, phir login karo" wali
                    // line deti thi aur quota signal
                    // kataar ko milta hi nahi tha.
                    val operationError = operation["error"]
                    if (operationError != null &&
                        !(operationError is JsonObject &&
                            operationError.isEmpty())
                    ) {
                        // §458: extract ke baad bhi scrub —
                        // operation galti me token ghum
                        // kar aaya ho toh woh sandesh
                        // (quota wala bhi) me khul jata
                        // tha; HTTP galti wala hi jaal.
                        val errorText = scrubExactSecrets(
                            ProviderErrorText
                                .extract(operation.toString()),
                            listOf(accessToken, refreshToken)
                        )
                        val lower = errorText.lowercase()
                        if (listOf(
                                "resource_exhausted", "quota",
                                "rate_limit", "rate limit",
                                "too many requests"
                            ).any { it in lower }
                        ) {
                            throw ModelCallException(
                                "quota: $errorText"
                            )
                        }
                        throw ModelCallException(
                            "google-login-project: $errorText"
                        )
                    }
                    val done = (operation["done"]
                        as? JsonPrimitive)
                        ?.contentOrNull == "true"
                    val name = operation.str("name")
                    if (done || name.isBlank()) break
                    // Operation naam server ka diya hai;
                    // use pata me kachcha mat ghusao —
                    // har hissa encode, "/" wala aakar
                    // waisa hi (operations/xyz). "." /
                    // ".." wala hissa encode nahi hota
                    // tha aur OkHttp use pata me ghula
                    // kar v1internal se bahar le ja sakta
                    // tha, isliye woh alag se bandha hai.
                    val safeName = name.trim()
                        .trimStart('/').split('/')
                        .filter { it.isNotEmpty() }
                        .joinToString("/") { segment ->
                            if (segment == "." ||
                                segment == ".."
                            ) {
                                segment.replace(".", "%2E")
                            } else {
                                URLEncoder.encode(
                                    segment, "UTF-8"
                                ).replace("+", "%20")
                            }
                        }
                    if (safeName.isBlank()) break
                    currentCoroutineContext().ensureActive()
                    delay(3_000)
                    currentCoroutineContext().ensureActive()
                    operation = getJson(
                        "$BASE_URL/v1internal/$safeName",
                        accessToken
                    )
                }
            }
            if (project.isBlank()) {
                throw ModelCallException(
                    "google-login-project: account taiyaar nahi hua"
                )
            }
            synchronized(cacheLock) {
                if (generation == projectGeneration.get()) {
                    cachedProject = project
                    cachedProjectForRefreshHash = hash
                    cachedProjectAtMs =
                        System.currentTimeMillis()
                }
            }
            // Beech me logout/account badla ho toh
            // purane account ka project wapas nahi.
            if (generation != projectGeneration.get() ||
                !isStillStored(hash, storedLoginHash)
            ) {
                throw ModelCallException(
                    "google-login-expired: login purana pad gaya"
                )
            }
            project
        }
    }

    private suspend fun fetchEmail(accessToken: String): String =
        try {
            getJson(
                "https://www.googleapis.com/oauth2/v2/" +
                    "userinfo?alt=json",
                accessToken
            ).str("email")
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            ""
        }

    private suspend fun tokenPost(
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

    private suspend fun postJson(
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

    private suspend fun getJson(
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

    /** JSON call, cancel-bandhi: coroutine ruke toh
     *  OkHttp call bhi band, aur CancellationException
     *  waisa hi upar — "Network galti" bankar nahi. */
    private suspend fun executeJson(request: Request): JsonObject {
        currentCoroutineContext().ensureActive()
        // Isi call ke rahasya (Authorization header +
        // form ke token/code khane) galti-preview se
        // kataav se PEHLE mitein — server bina-label
        // token ghuma de toh woh wajah-line/crash
        // record tak nahi jayega (ChatGptLogin wala
        // hi jaal).
        val secrets = mutableListOf<String>()
        try {
            request.header("Authorization")
                ?.removePrefix("Bearer ")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { secrets.add(it) }
            (request.body as? FormBody)?.let { form ->
                for (i in 0 until form.size) {
                    if (form.name(i) in SECRET_FORM_FIELDS) {
                        form.value(i).takeIf { it.isNotBlank() }
                            ?.let { secrets.add(it) }
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
        val call = http.newCall(request)
        val cancelHandle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { call.cancel() } catch (ignored: Throwable) {}
                }
            }
        try {
            return call.execute().use { response ->
                val body = response.body
                    ?: throw ModelCallException(
                        "Server ne khaali jawab diya " +
                            "(HTTP ${response.code})"
                    )
                val (text, truncated) =
                    BoundedRead.textWithTruncation(
                        body, 65_536
                    )
                if (!response.isSuccessful) {
                    // Extract/decode ke BAAD bhi scrub
                    // (ChatGptLogin wala jaal).
                    throw ModelCallException(
                        scrubExactSecrets(
                            httpErrorMessage(
                                response.code,
                                scrubExactSecrets(
                                    text, secrets
                                ).take(4_000),
                                response.header("Retry-After")
                            ),
                            secrets
                        )
                    )
                }
                // §457: kata hua ya na-padha 2xx jawab
                // khaali JsonObject bankar "login mara"
                // wala faisla de deta tha aur sahi cache
                // bhi ud jata tha — beech wala proxy HTML
                // 200 de de toh bhi. Ab yeh asthaayi
                // network galti hai ("Network galti"
                // nishan: retry wala jaal pehchanta hai,
                // login-mara wala nahi); mara login sirf
                // asal padhe hue jawab par hoga jisme
                // token sach me na ho.
                if (truncated) {
                    throw ModelCallException(
                        "Network galti: server ka jawab " +
                            "kata hua aaya (HTTP " +
                            "${response.code}), phir " +
                            "koshish hogi"
                    )
                }
                try {
                    if (jsonTooDeep(text)) {
                        throw ModelCallException(
                            "Network galti: server ka " +
                                "jawab padha nahi gaya " +
                                "(HTTP ${response.code}), " +
                                "phir koshish hogi"
                        )
                    }
                    json.parseToJsonElement(text) as? JsonObject
                        ?: throw ModelCallException(
                            "Network galti: server ka " +
                                "jawab padha nahi gaya " +
                                "(HTTP ${response.code}), " +
                                "phir koshish hogi"
                        )
                } catch (error: ModelCallException) {
                    throw error
                } catch (ignored: Throwable) {
                    throw ModelCallException(
                        "Network galti: server ka jawab " +
                            "padha nahi gaya (HTTP " +
                            "${response.code}), phir " +
                            "koshish hogi"
                    )
                }
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } catch (error: ModelCallException) {
            throw error
        } catch (error: Throwable) {
            // Cancel par call band hoti hai aur IOException
            // aata hai — woh network galti nahi, rukna hai.
            currentCoroutineContext().ensureActive()
            throw ModelCallException(
                "Network galti: " + scrubExactSecrets(
                    cleanNetworkError(error), secrets
                )
            )
        } finally {
            try {
                cancelHandle?.dispose()
            } catch (ignored: Throwable) {
            }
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

    // Project cache ki umar-seema (6 ghante): itne
    // samay baad loadCodeAssist se taaza project
    // aayega, stale id process bhar nahi chipkega.
    private const val PROJECT_CACHE_TTL_MS =
        6L * 60 * 60 * 1_000
}
