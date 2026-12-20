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
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * ChatGPT login wala model raasta (Rin/AndroidHarness
 * wala andaaz): API key nahi, user apne ChatGPT account
 * se login karta hai aur Jenna usi account ke plan wale
 * model se jawab deti hai.
 *
 * Asal jaanch (Rin namuna, 2026-12-17):
 * - OAuth auth.openai.com par: pehle login par
 *   client_id "dynamic_agent_client" jata hai aur
 *   callback asal client_id wapas deta hai (dynamic
 *   registration); baad ke login par wahi stored
 *   client_id jata hai aur callback me alag aaye toh
 *   mana. ext_agent_host_id har baar wahi stable
 *   urn:uuid (SettingsStore rakhta hai).
 * - Login: PKCE S256 + state/nonce + loopback
 *   (127.0.0.1 random port /auth/callback) — browser
 *   me ChatGPT login, code seedha phone ke andar
 *   wapas. Refresh token Keystore tijori me
 *   (SettingsStore), access token sirf yaad me,
 *   kabhi disk/log/chat/HTML me nahi.
 * - ID token RS256 JWKS se jaancha jata hai
 *   (discovery se jwks_uri, sirf auth.openai.com
 *   host par bharosa), scope me
 *   chatgpt.tokens.use.direct lazmi hai — na mile
 *   toh plan wala access nahi mila, save nahi hota.
 * - Model suchi login ke baad /v1/models se aati hai
 *   (visibility "list" wala pehla slug); suchi fail
 *   ya khaali ho toh DEFAULT_MODEL, login phir bhi
 *   save hota hai.
 *
 * Seema sach: yeh ChatGPT plan wala andar ka raasta
 * hai, public API key wala nahi — OpenAI kabhi bhi
 * band ya badal sakta hai. Isliye key/Google-login
 * wale raaste waise hi rakhe hain; yeh login sirf
 * tab chalta hai jab user khud chune, stored
 * provider/key kabhi override nahi hota.
 * Phone par asal login+jawab test baki hai.
 */
object ChatGptLogin {

    const val BASE_URL = "https://api.openai.com/v1"
    const val DEFAULT_MODEL = "gpt-5.5"

    private const val ISSUER = "https://auth.openai.com"
    private const val AUTHORIZE_URL =
        "$ISSUER/api/accounts/authorize"
    private const val TOKEN_URL =
        "$ISSUER/api/accounts/oauth/token"
    private const val DISCOVERY_URL =
        "$ISSUER/.well-known/openid-configuration"
    private const val DYNAMIC_CLIENT_ID =
        "dynamic_agent_client"
    private const val PLAN_SCOPE =
        "chatgpt.tokens.use.direct"
    private const val SCOPES =
        "openid profile email offline_access " +
            "resource.invoke $PLAN_SCOPE"

    // Form ke woh khane jinki value galti-preview me
    // kabhi nahi jani chahiye (executeJson scrub).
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
            // hain (token/discovery/model suchi), stream
            // nahi. Slow-drip jawab har tukde par
            // readTimeout taaza karke call bina seema
            // phansa sakta tha — login thread ke paas
            // coroutine cancel bhi nahi hai, isliye
            // loginRunning atka rehta aur onDone kabhi
            // aata hi nahi tha (GoogleLogin wala jaal).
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

    // Callback ke baad wala network (token exchange +
    // jaanch + model suchi) is Job se bandha hai —
    // pehle koi Job tha hi nahi, cancel ke baad bhi
    // callen ~4 minute tak chalti rehti thi aur
    // loginRunning atka rehta tha (GoogleLogin wala
    // jaal, §346).
    @Volatile private var loginJob: Job? = null
    @Volatile private var loginServer: ServerSocket? = null
    @Volatile private var loginClientSocket: Socket? = null

    // Access token sirf yaad me (process bhar).
    // Refresh-token + clientId hash se bandha hai —
    // dusre account/registration ka cache kabhi nahi
    // ghumega. cacheLock ke andar hi padho/likho taaki
    // aadha-badla cache (naya token, purana hash)
    // kabhi na dikhe.
    private val cacheLock = Any()
    private val cacheGeneration = AtomicLong(0)
    @Volatile private var cachedAccessToken = ""
    @Volatile private var cachedAccessExpiryMs = 0L
    @Volatile private var cachedForHash = ""

    // Refresh token ghumne ki vansh-soochi, sirf yaad
    // me: purane token ke hash -> naya token. Turn ki
    // tasveer (snapshot) me purana refresh token bandha
    // rehta hai; pehla round use ghuma de toh dusra
    // round / saath chalta aux call wahi purana (server
    // par mara hua) token phir bhejta tha — invalid_
    // grant, cache saaf, "login purana" jabki login
    // bilkul sahi tha, aur kuch server purane token ke
    // dobara istemal par poora parivaar hi band kar
    // dete hain. Is soochi se purana naam naye token
    // par sulajh jata hai. Logout/login par saaf hoti
    // hai (clearCaches), disk par kabhi nahi jati.
    private val rotationLineage =
        LinkedHashMap<String, String>()

    // Ek saath kai turn taaza token maangein toh ek hi
    // refresh call jaye, baaki cache se lein.
    private val tokenMutex = Mutex()

    /** Cache saaf + peedhi badhao: peeche chal rahi
     *  purani fetch natija cache me wapas nahi bharegi. */
    fun clearCaches() {
        synchronized(cacheLock) {
            cacheGeneration.incrementAndGet()
            cachedAccessToken = ""
            cachedAccessExpiryMs = 0L
            cachedForHash = ""
            rotationLineage.clear()
        }
    }

    /** Purana refresh token ghum chuka ho toh uska
     *  taaza roop, warna wahi. Chakkar par ruk jao. */
    private fun resolveRotated(
        refresh: String,
        clientId: String
    ): String = synchronized(cacheLock) {
        var current = refresh
        val seen = mutableSetOf<String>()
        while (seen.add(current)) {
            val next = rotationLineage[
                cacheKey(current, clientId)
            ] ?: break
            if (next.isBlank() || next == current) break
            current = next
        }
        current
    }

    /**
     * Mara login sirf apna cache saaf kare: purane
     * snapshot ka mara token invalid_grant de aur
     * cache me naye login ka sahi token ho toh woh
     * saaf nahi hoga (pehle har invalid_grant poora
     * cache uda deta tha). Vansh-soochi me mare token
     * ki kadiyaan bhi kat jati hain taaki purana naam
     * phir wahi mara token na suljhaye.
     */
    private fun clearCachesForDead(
        hash: String,
        deadRefresh: String
    ) {
        synchronized(cacheLock) {
            val iterator = rotationLineage.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key == hash ||
                    entry.value == deadRefresh
                ) {
                    iterator.remove()
                }
            }
            if (cachedForHash == hash ||
                cachedAccessToken.isBlank()
            ) {
                cacheGeneration.incrementAndGet()
                cachedAccessToken = ""
                cachedAccessExpiryMs = 0L
                cachedForHash = ""
            }
        }
    }

    /**
     * 401 khaya token cache se hatao: refresh fail ho
     * jaye toh wahi mara token cache me pada rehta tha
     * aur har nayi (bina-force) call pehle wahi lekar
     * phir 401 khati thi. Peedhi nahi badhti — chal
     * rahi login-fetch ka cache-adhikar achhuta hai;
     * sirf wahi token hate jo fail hua tha.
     */
    private fun evictStaleAccess(
        hash: String,
        staleAccessToken: String
    ) {
        if (staleAccessToken.isBlank()) return
        synchronized(cacheLock) {
            if (cachedForHash == hash &&
                cachedAccessToken == staleAccessToken
            ) {
                cachedAccessToken = ""
                cachedAccessExpiryMs = 0L
                cachedForHash = ""
            }
        }
    }

    /**
     * Chal raha login roko (logout ke samay, stored
     * token mitane se PEHLE bulao): peedhi badhao aur
     * loopback socket band karo taaki intezaar turant
     * toote. Uske baad woh login save nahi kar payega
     * aur uska onDone bhi nahi aayega.
     */
    fun cancelLogin() {
        synchronized(loginStateLock) {
            loginGeneration.incrementAndGet()
        }
        try { loginJob?.cancel() } catch (ignored: Throwable) {}
        try { loginServer?.close() } catch (ignored: Throwable) {}
        try {
            loginClientSocket?.close()
        } catch (ignored: Throwable) {}
    }

    /**
     * Logout ke baad server par bhi refresh token
     * band karo (best-effort, peeche thread me) —
     * pehle sirf phone se mit-ta tha, token ki copy
     * kahin bachi ho toh woh server par zinda rehta
     * tha. Pata discovery ke revocation_endpoint se
     * hi aayega aur sirf https://auth.openai.com par
     * hoga toh hi token bheja jayega; endpoint na
     * mile ya koi galti ho toh chup-chaap chhod do —
     * local logout pehle hi ho chuka hai, user ko
     * intezaar ya galti nahi dikhegi. Bulane wala
     * token/clientId mitane se PEHLE pakde aur local
     * mitna safal ho tabhi bulaye.
     */
    /** Logout par revoke ke liye aakhri zinda naam:
     *  clearCaches se PEHLE pakdo, warna vansh-
     *  soochi saaf hokar ghuma token anaath reh
     *  jayega. */
    fun latestRefreshToken(
        refreshToken: String,
        clientId: String
    ): String = resolveRotated(
        refreshToken.trim(), clientId.trim()
    )

    fun revokeAsync(
        refreshToken: String,
        clientId: String,
        settings: SettingsStore? = null
    ) {
        val client = clientId.trim()
        // Ghuma hua token: tasveer wala purana naam
        // server par mara hua hai, asal zinda token
        // uska aakhri vanshaj hai — revoke use hi
        // karega, warna woh anaath zinda reh jata
        // tha. Suljhana yahi (bulane wale ke thread
        // par) hai, kyunki logout ka clearCaches
        // vansh-soochi saaf kar deta hai; bulane
        // wala clearCaches se pehle yeh bulaye.
        val refresh = resolveRotated(
            refreshToken.trim(), client
        )
        if (refresh.isBlank() || client.isBlank() ||
            client == DYNAMIC_CLIENT_ID
        ) {
            return
        }
        Thread {
            try {
                runBlocking {
                    val discovery = getJson(DISCOVERY_URL)
                    if (discovery["issuer"]
                            .primitiveContent() != ISSUER
                    ) {
                        return@runBlocking
                    }
                    val endpoint = discovery[
                        "revocation_endpoint"
                    ].primitiveContent()?.trim().orEmpty()
                    val parsed = endpoint.toHttpUrlOrNull()
                    if (parsed == null ||
                        parsed.scheme != "https" ||
                        parsed.host != "auth.openai.com" ||
                        parsed.username.isNotEmpty() ||
                        parsed.password.isNotEmpty() ||
                        parsed.port != 443
                    ) {
                        return@runBlocking
                    }
                    val form = FormBody.Builder()
                        .add("token", refresh)
                        .add(
                            "token_type_hint",
                            "refresh_token"
                        )
                        .add("client_id", client)
                        .build()
                    val request = Request.Builder()
                        .url(parsed)
                        .header("Accept", "application/json")
                        .post(form)
                        .build()
                    // Ek phir-koshish (Rin namuna): pehli
                    // call network par atke toh token
                    // server par zinda na reh jaye.
                    var attempt = 0
                    while (true) {
                        // Beech me dobara login hokar
                        // wahi token wapas stored ho
                        // gaya ho toh revoke use hi
                        // maar dega — ruk jao
                        // (GoogleLogin wala hi jaal).
                        if (settings != null &&
                            settings.chatGptRefreshToken()
                                .trim() == refresh
                        ) {
                            return@runBlocking
                        }
                        try {
                            executeJson(request, 65_536)
                            break
                        } catch (error: Throwable) {
                            attempt++
                            if (attempt >= 2) throw error
                            Thread.sleep(1_000)
                        }
                    }
                }
            } catch (ignored: Throwable) {
                // Best-effort hai; local logout asal hai.
            }
        }.apply { isDaemon = true }.start()
    }

    /** User ne browser me login mana kar diya. */
    private class LoginDeniedException : Exception()

    /**
     * Login shuru karo: loopback server khada karke
     * browser me ChatGPT login kholo. Natija [onDone]
     * se UI thread par — (safal, Jenna-boli wala
     * sandesh). Har galti yahi pakdi jati hai, app
     * band nahi hoga. Pehle se login chal raha ho toh
     * false laut-ta hai (onDone phir bhi UI thread se
     * aayega) — bulane wala "browser me login karo"
     * wala jhootha sandesh na dikhaye. Cancel (logout)
     * hue login ka onDone nahi aata, logout ka apna
     * sandesh hi sach hai.
     */
    fun startLogin(
        activity: Activity,
        settings: SettingsStore,
        onDone: (Boolean, String) -> Unit
    ): Boolean {
        // Peedhi CAS se PEHLE pakdo (GoogleLogin wala
        // jaal): beech me logout/cancel aa jaye toh
        // peedhi badal chuki hogi aur yeh login save
        // nahi kar payega. Pehle peedhi CAS ke baad
        // pakdi jati thi — cancel usi chhoti khidki me
        // aaye toh login nayi peedhi ka bankar logout
        // ko paar karke token save kar deta tha.
        val generation = loginGeneration.get()
        if (!loginRunning.compareAndSet(false, true)) {
            finish(activity, onDone, false,
                "Login pehle se chal raha hai, ek minute ruko na 🥺")
            return false
        }
        try {
            val storedClientId = settings.chatGptClientId()
                .trim()
            // Stored pehchan na ho (ya galti se dynamic
            // wala naam hi stored ho) toh dynamic
            // registration: callback asal client_id dega.
            val dynamic = storedClientId.isBlank() ||
                storedClientId == DYNAMIC_CLIENT_ID
            val hostId = settings.chatGptHostId().trim()
                .ifBlank { "urn:uuid:" + UUID.randomUUID() }
            val verifier = randomToken(32)
            val state = randomToken(32)
            val nonce = randomToken(32)
            val challenge = pkceChallenge(verifier)
            Thread {
                var server: ServerSocket? = null
                var ok = false
                var message =
                    "Login nahi ho paya 🥺 ek baar phir try karo na"
                val browserFailed = AtomicBoolean(false)
                try {
                    // Random port: dusri app pehle se kisi
                    // pakke port par baithi ho toh login
                    // wahi nahi marega.
                    server = ServerSocket(
                        0, 4,
                        InetAddress.getByName("127.0.0.1")
                    )
                    loginServer = server
                    if (generation != loginGeneration.get()) {
                        throw IllegalStateException(
                            "login-cancelled"
                        )
                    }
                    val redirectUri = "http://127.0.0.1:" +
                        server.localPort + "/auth/callback"
                    val authUrl = AUTHORIZE_URL +
                        "?client_id=" + enc(
                            if (dynamic) {
                                DYNAMIC_CLIENT_ID
                            } else {
                                storedClientId
                            }
                        ) +
                        // Agent ka naam sirf dynamic
                        // registration par — stored pehchan
                        // par server use pehle se janta hai.
                        (if (dynamic) {
                            "&agent_name_hint=" + enc("Jenna")
                        } else {
                            ""
                        }) +
                        "&ext_agent_host_id=" + enc(hostId) +
                        "&response_type=code" +
                        "&redirect_uri=" + enc(redirectUri) +
                        "&scope=" + enc(SCOPES) +
                        "&resource=" + enc(BASE_URL) +
                        "&state=" + enc(state) +
                        "&nonce=" + enc(nonce) +
                        "&code_challenge_method=S256" +
                        "&code_challenge=" + enc(challenge)
                    // Browser server khada hone ke BAAD hi
                    // khulega — pehle khul jaye toh callback
                    // sunne wala hi na ho aur code kho jaye.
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
                        }
                    }
                    val callback = awaitCallback(
                        server, state, generation
                    )
                    if (generation != loginGeneration.get()) {
                        throw IllegalStateException(
                            "login-cancelled"
                        )
                    }
                    // Asal client_id: dynamic par callback
                    // wala hi registration hai; stored ho
                    // toh callback me wahi aana chahiye,
                    // alag aaye toh mana (dusri pehchan ka
                    // token stored pehchan par nahi lagega).
                    val callbackClientId = callback.second
                        .trim()
                    val clientId = if (dynamic) {
                        if (callbackClientId.isBlank() ||
                            callbackClientId ==
                            DYNAMIC_CLIENT_ID
                        ) {
                            throw IllegalStateException(
                                "login-client-missing"
                            )
                        }
                        callbackClientId
                    } else {
                        if (callbackClientId.isNotBlank() &&
                            callbackClientId != storedClientId
                        ) {
                            throw IllegalStateException(
                                "login-client-mismatch"
                            )
                        }
                        storedClientId
                    }
                    // Token exchange + jaanch + model
                    // suchi EK hi runBlocking me, Job
                    // bandha hua — cancel asal me network
                    // bhi kaatega. Job lagte hi peedhi
                    // jaanch us khidki ko bhi band karti
                    // hai jisme cancel Job lagne se pehle
                    // aa gaya ho.
                    var exchangeStartMs =
                        System.currentTimeMillis()
                    val (grant, fetchedModel) = runBlocking {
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
                        exchangeStartMs =
                            System.currentTimeMillis()
                        val root = tokenPost(
                            "grant_type" to
                                "authorization_code",
                            "client_id" to clientId,
                            "code" to callback.first,
                            "code_verifier" to verifier,
                            "redirect_uri" to redirectUri,
                            "resource" to BASE_URL
                        )
                        val validated = validateGrant(
                            root = root,
                            clientId = clientId,
                            nonce = nonce,
                            requireIdToken = true,
                            requirePlanScope = true,
                            expectedSubject = ""
                        )
                        // Stored model kabhi kuchla nahi
                        // jayega: suchi ka pehla slug har
                        // phir-login par user ka chuna
                        // model badal deta tha. Suchi sirf
                        // tab jab stored khaali ho.
                        validated to if (
                            settings.chatGptModel()
                                .trim().isBlank()
                        ) {
                            fetchFirstModel(
                                validated.accessToken
                            )
                        } else {
                            null
                        }
                        } finally {
                            if (loginJob === job) {
                                loginJob = null
                            }
                        }
                    }
                    val refresh = grant.refreshToken
                    if (refresh.isNullOrBlank()) {
                        throw IllegalStateException(
                            "login-token"
                        )
                    }
                    val identity = grant.identity
                        ?: throw IllegalStateException(
                            "login-token"
                        )
                    // Model suchi fail/khaali ho toh bhi
                    // login save hoga. Par suchi ki
                    // asthaayi galti par pehle se stored
                    // model DEFAULT_MODEL se kuchla nahi
                    // jayega — saveChatGptLogin model
                    // hamesha likhta hai, isliye phir-login
                    // par /models ek baar atke toh chalta
                    // model khokar taiyaar naam lag jata
                    // tha, jo account par ho hi na.
                    val model = settings.chatGptModel()
                        .trim().ifBlank {
                            fetchedModel ?: DEFAULT_MODEL
                        }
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
                            // Peedhi save se PEHLE badhao
                            // (GoogleLogin wala hi jaal):
                            // purani tasveer ki chal rahi
                            // fetch naye login ke beech
                            // purana token cache/jawab
                            // me wapas na laaye.
                            clearCaches()
                            settings.saveChatGptLogin(
                                refreshToken = refresh,
                                email = identity.email,
                                clientId = clientId,
                                hostId = hostId,
                                model = model,
                                subject = identity.subject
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
                                // Expiry code-badli ke
                                // samay se ginno: jaanch/
                                // suchi ki der cache ki
                                // umar utni hi badha deti
                                // thi aur mara token
                                // cache se nikal sakta
                                // tha (GoogleLogin wala
                                // hi jaal).
                                val elapsedSeconds =
                                    (System.currentTimeMillis() -
                                        exchangeStartMs) / 1_000
                                cacheAccess(
                                    refresh, clientId,
                                    grant.accessToken,
                                    (grant.expiresInSeconds -
                                        elapsedSeconds)
                                        .coerceAtLeast(0),
                                    cacheGeneration.get()
                                )
                            }
                        }
                        ok = true
                        message = "Ho gaya 😊 ChatGPT login " +
                            "lag gaya, ab usi se jawab dungi"
                    }
                } catch (error: Throwable) {
                    if (generation == loginGeneration.get()) {
                        message = when {
                            browserFailed.get() ->
                                "Browser nahi khula 🥺 " +
                                    "ek baar phir try karo na"
                            error is LoginDeniedException ->
                                "Koi baat nahi 🥺 login mana " +
                                    "kar diya gaya, jab man " +
                                    "kare phir try kar lena"
                            error is ModelCallException &&
                                (error.message ?: "")
                                    .startsWith(
                                        "chatgpt-login-plan"
                                    ) ->
                                "Login ho gaya par tumhare " +
                                    "plan se yaha jawab wala " +
                                    "access nahi mila 🥺 " +
                                    "ChatGPT plan jaanch kar " +
                                    "phir try karo na"
                            error.message == "login-timeout" ->
                                "Login ka samay khatm ho " +
                                    "gaya 🥺 ek baar phir " +
                                    "try karo na"
                            else -> message
                        }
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

    /** Loopback par ChatGPT ka code pakdo; state jaancho.
     *  Ek hi accept par rukna nahi: login khidki me koi
     *  dusri local app pehle jud kar kachra bhej de toh
     *  asal callback bhi mar jata tha. State na mile toh
     *  woh judav chhod kar deadline tak agla intezaar;
     *  line seema-band, ek judav par kul padhai bhi
     *  seema-band (bina-seema kachra yaad/waqt kha sakta
     *  tha). State+PKCE jaal waisa hi — nakli code kabhi
     *  kaam ka nahi banta.
     *  Lautta hai (code, callback wala client_id). */
    private fun awaitCallback(
        server: ServerSocket,
        expectedState: String,
        generation: Long
    ): Pair<String, String> {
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
                // Ek judav ki kul seema ~10 second
                // (GoogleLogin wala jaal): har akshar
                // par timeout taaza hone se dheere
                // tapakta kachra poori khidki rok deta
                // tha. Asal callback ek maang me pura
                // aata hai.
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
                    // rakho (GoogleLogin wala jaal) —
                    // pehle ek khaamosh local judav 30
                    // second me poora login maar deta tha,
                    // browser ka asal callback baad me
                    // aakar band darwaze se takrata tha.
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
                    // header padhai ki galti (timeout/
                    // reset) use nahi maregi.
                }
                val parts = requestLine.split(' ')
                val target = parts.getOrNull(1).orEmpty()
                // §457: kachra target par Uri.parse/
                // getQueryParameters phenk sakta hai
                // (jaise ?state=%zz) — woh bhi kachra
                // judav hi hai, asal callback ka
                // intezaar jaari rakho (GoogleLogin wala
                // jaal). Pehle yahi galti poora login
                // maar deti thi.
                val uri: Uri
                val states: List<String>
                val codes: List<String>
                val clients: List<String>
                val errors: List<String>
                val error: String
                try {
                    uri = Uri.parse("http://127.0.0.1$target")
                    // Ek hi state/code/client_id aana
                    // chahiye; dohre khane wala callback
                    // bharosemand nahi, woh bhi kachra
                    // hi maano.
                    states = uri.getQueryParameters("state")
                    codes = uri.getQueryParameters("code")
                    clients =
                        uri.getQueryParameters("client_id")
                    errors = uri.getQueryParameters("error")
                    error = uri.getQueryParameter("error")
                        .orEmpty()
                } catch (ignored: Throwable) {
                    continue
                }
                if (parts.getOrNull(0) != "GET" ||
                    uri.path != "/auth/callback"
                ) {
                    // Kachra/nakli judav — asal callback
                    // ka intezaar jaari rakho.
                    continue
                }
                val state = states.firstOrNull().orEmpty()
                if (states.size != 1 ||
                    !MessageDigest.isEqual(
                        state.toByteArray(Charsets.UTF_8),
                        expectedState.toByteArray(
                            Charsets.UTF_8
                        )
                    ) ||
                    codes.size > 1 || clients.size > 1 ||
                    errors.size > 1
                ) {
                    continue
                }
                val code = codes.firstOrNull().orEmpty()
                val ok = error.isEmpty() && code.isNotBlank()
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
                try {
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: " +
                            "text/html; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Referrer-Policy: no-referrer\r\n" +
                            "Connection: close\r\n\r\n")
                            .toByteArray(Charsets.UTF_8)
                    )
                    out.write(bytes)
                    out.flush()
                } catch (ignored: java.io.IOException) {
                    // §457: browser page liye bina band ho
                    // gaya ho toh bhi mila code asal hai —
                    // page na dikhna login nahi marega,
                    // token-badli aage chalegi (GoogleLogin
                    // wala jaal).
                }
                if (error == "access_denied") {
                    throw LoginDeniedException()
                }
                if (!ok) {
                    throw IllegalStateException("login-code")
                }
                return code to clients.firstOrNull().orEmpty()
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
            // Yaha deadline is judav ki kul seema hai:
            // paar ho toh sirf yeh judav kachra hai,
            // poora login nahi. Har read se pehle
            // timeout bachi seema se bandho, warna
            // akhiri akshar ke baad read seema ke
            // paar phans sakti thi.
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
            // Deadline har akshar par (GoogleLogin wala
            // jaal): pehle har 64 akshar par jaanch hoti
            // thi, isliye dheere tapakta kachra judav
            // (har read par socket timeout taaza)
            // deadline ke bohot baad tak login phansa
            // sakta tha aur dobara login bhi "pehle se
            // chal raha hai" par rukta tha.
            if (System.currentTimeMillis() > deadline) {
                throw LoginJunkException()
            }
            if (ch == '\n'.code) {
                return builder.toString().trimEnd('\r')
            }
            if (ch != '\r'.code && builder.length < cap) {
                builder.append(ch.toChar())
            }
        }
    }

    private data class Identity(
        val subject: String,
        val email: String
    )

    private data class TokenGrant(
        val accessToken: String,
        val refreshToken: String?,
        val expiresInSeconds: Long,
        val identity: Identity?
    )

    /**
     * Token jawab ki poori jaanch — login aur refresh
     * dono par ek hi jaal: token_type Bearer, access
     * token maujud, expires_in seema ke andar, plan
     * scope (login par lazmi; refresh par scope aaya
     * ho toh usme plan hona chahiye, na aaya ho toh
     * purana grant hi chalta hai), aur ID token aaya
     * ho toh RS256 JWKS jaanch ke saath pehchan.
     * Galti sandesh me token kabhi nahi — sirf nishan
     * wala chhota saar, Jenna ki boli upar banti hai.
     */
    private suspend fun validateGrant(
        root: JsonObject,
        clientId: String,
        nonce: String?,
        requireIdToken: Boolean,
        requirePlanScope: Boolean,
        expectedSubject: String
    ): TokenGrant {
        val tokenType = root["token_type"].primitiveContent()
        if (!tokenType.equals("Bearer", ignoreCase = true)) {
            throw ModelCallException(
                "chatgpt-login-invalid: login ka jawab " +
                    "sahi nahi aaya"
            )
        }
        val access = root["access_token"].primitiveContent()
            ?.trim().orEmpty()
        if (access.isBlank()) {
            throw ModelCallException(
                "chatgpt-login-invalid: login ka jawab " +
                    "sahi nahi aaya"
            )
        }
        // expires_in gayab/shabd-roop/aseem aaye toh
        // poora login nahi marega: ank ho toh seema me
        // bandho, na ho toh taiyaar 3600 (GoogleLogin
        // wala bartav). Asal expiry isse chhoti ho toh
        // 401 par forceRefresh khud sudhaar leta hai;
        // pehle 86400 se bada ya gayab expires_in sahi
        // login ko bhi mana kar deta tha.
        val expiresIn = ((root["expires_in"]
            as? JsonPrimitive)?.longOrNull
            ?: root["expires_in"].primitiveContent()
                ?.trim()?.toLongOrNull()
            ?: 3_600L).coerceIn(1, 86_400)
        val scopeText = root["scope"].primitiveContent()
        val scopes = scopeText?.split(Regex("\\s+"))
            ?.filter { it.isNotBlank() }?.toSet()
        if (requirePlanScope || scopes != null) {
            if (scopes == null || PLAN_SCOPE !in scopes) {
                // Nishan "chatgpt-login" se shuru: wahi
                // shabd fallback (isRouteProblem) aur
                // Jenna ki wajah-line pehchanti hai.
                // Pehle "chatgpt-plan" tha — refresh par
                // plan-access band ho toh dusra dimag
                // aazmaya hi nahi jata tha aur wajah
                // aam "jawab atak gaya" me girti thi.
                throw ModelCallException(
                    "chatgpt-login-plan: plan wala " +
                        "access nahi mila"
                )
            }
        }
        val idToken = root["id_token"].primitiveContent()
            ?.trim().orEmpty()
        val identity = when {
            idToken.isNotBlank() -> try {
                validateIdToken(idToken, clientId, nonce)
            } catch (error: ModelCallException) {
                // Faisla (refresh par): discovery/JWKS
                // network ya server galti se atke toh
                // sahi refresh ka access token nahi
                // marega — woh token pate se seedha TLS
                // par aaya hai, pehchan jaanch yaha
                // dusri parat hai. Pehle JWKS ek baar
                // atke toh poora turn "login sahi nahi"
                // bankar girta tha (aur ghuma refresh
                // token bhi kho sakta tha). Par asal
                // nakli pehchan (chatgpt-login-invalid:
                // signature/iss/aud/exp/host galat) aur
                // pehle login par har galti waise hi
                // rukegi — waha pehchan lazmi hai.
                if (requireIdToken ||
                    (error.message ?: "").startsWith(
                        "chatgpt-login-invalid"
                    )
                ) {
                    throw error
                }
                null
            }
            requireIdToken -> throw ModelCallException(
                "chatgpt-login-invalid: pehchan jaanch " +
                    "nahi hui"
            )
            else -> null
        }
        if (identity != null &&
            expectedSubject.isNotBlank() &&
            identity.subject != expectedSubject
        ) {
            // Refresh par dusre account ki pehchan —
            // stored login se milan nahi, woh login
            // purana/mara hi maano.
            throw ModelCallException(
                "chatgpt-login-expired: login purana " +
                    "pad gaya"
            )
        }
        return TokenGrant(
            accessToken = access,
            refreshToken = root["refresh_token"]
                .primitiveContent()?.trim()
                ?.takeIf { it.isNotBlank() },
            expiresInSeconds = expiresIn,
            identity = identity
        )
    }

    /**
     * ID token ki RS256 jaanch: discovery se issuer
     * pakka aur jwks_uri sirf https://auth.openai.com
     * host par; phir kid wali RSA chaabi se signature,
     * iss, aud/azp, exp, nbf, nonce, sub, email.
     * Koi bhi jaanch fail toh pehchan nahi mani jayegi.
     */
    private suspend fun validateIdToken(
        token: String,
        clientId: String,
        nonce: String?
    ): Identity {
        fun invalid(): Nothing = throw ModelCallException(
            "chatgpt-login-invalid: pehchan jaanch nahi hui"
        )
        val discovery = getJson(DISCOVERY_URL)
        if (discovery["issuer"].primitiveContent() != ISSUER) {
            invalid()
        }
        val jwksUrl = discovery["jwks_uri"]
            .primitiveContent()?.trim().orEmpty()
        val jwks = getJson(jwksUrl)
        val parts = token.split('.')
        if (parts.size != 3) invalid()
        val decoder = Base64.getUrlDecoder()
        fun decodeJson(part: String): JsonObject = try {
            val decoded = String(
                decoder.decode(part), Charsets.UTF_8
            )
            if (jsonTooDeep(decoded)) invalid()
            json.parseToJsonElement(decoded)
                as? JsonObject ?: invalid()
        } catch (error: ModelCallException) {
            throw error
        } catch (ignored: Throwable) {
            invalid()
        }
        val header = decodeJson(parts[0])
        if (header["alg"].primitiveContent() != "RS256") {
            invalid()
        }
        // typ aaya ho toh JWT hi ho; crit (critical
        // extension) hum samajhte nahi, aaya ho toh
        // mana — JWS niyam hai, andekha crit wala
        // token bharosemand nahi.
        val typ = header["typ"].primitiveContent()
        if (typ != null &&
            !typ.equals("JWT", ignoreCase = true)
        ) {
            invalid()
        }
        if (header["crit"] != null) invalid()
        val kid = header["kid"].primitiveContent()
            ?.takeIf { it.isNotBlank() } ?: invalid()
        val keys = (jwks["keys"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val key = keys.singleOrNull { candidate ->
            candidate["kid"].primitiveContent() == kid &&
                candidate["kty"].primitiveContent() == "RSA" &&
                (candidate["use"] == null ||
                    candidate["use"].primitiveContent() ==
                    "sig") &&
                (candidate["alg"] == null ||
                    candidate["alg"].primitiveContent() ==
                    "RS256")
        } ?: invalid()
        val modulus = key["n"].primitiveContent() ?: invalid()
        val exponent = key["e"].primitiveContent() ?: invalid()
        val verified = try {
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(
                    RSAPublicKeySpec(
                        BigInteger(1, decoder.decode(modulus)),
                        BigInteger(1, decoder.decode(exponent))
                    )
                )
            Signature.getInstance("SHA256withRSA").run {
                initVerify(publicKey)
                update(
                    (parts[0] + "." + parts[1])
                        .toByteArray(Charsets.US_ASCII)
                )
                verify(decoder.decode(parts[2]))
            }
        } catch (ignored: Throwable) {
            false
        }
        if (!verified) invalid()
        val claims = decodeJson(parts[1])
        if (claims["iss"].primitiveContent() != ISSUER) {
            invalid()
        }
        val audiences = when (val aud = claims["aud"]) {
            is JsonArray -> aud.mapNotNull {
                it.primitiveContent()
            }
            is JsonPrimitive ->
                listOfNotNull(aud.contentOrNull)
            else -> emptyList()
        }
        // azp aaya ho toh wahi client ho — ek hi aud
        // ke saath galat azp pehle paar ho jata tha
        // (OIDC niyam: azp maujud ho toh client_id se
        // milna lazmi, aud ek ho ya kai).
        val azp = claims["azp"].primitiveContent()
        if (clientId !in audiences ||
            (audiences.size != 1 && azp != clientId) ||
            (azp != null && azp != clientId)
        ) {
            invalid()
        }
        val nowSeconds = System.currentTimeMillis() / 1_000
        val exp = (claims["exp"] as? JsonPrimitive)?.longOrNull
        if (exp == null || exp <= nowSeconds) invalid()
        // iat OIDC me lazmi hai; bhavishya ka iat
        // (ghadi-skew se aage) bharosemand nahi.
        val iat = (claims["iat"] as? JsonPrimitive)?.longOrNull
        if (iat == null || iat > nowSeconds + 300) invalid()
        val nbf = (claims["nbf"] as? JsonPrimitive)?.longOrNull
        if (nbf != null && nbf > nowSeconds + 30) invalid()
        if (nonce != null &&
            claims["nonce"].primitiveContent() != nonce
        ) {
            invalid()
        }
        val subject = claims["sub"].primitiveContent()
            ?.trim().orEmpty()
        if (subject.isBlank()) invalid()
        return Identity(
            subject = subject,
            email = claims["email"].primitiveContent()
                ?.trim().orEmpty()
        )
    }

    /**
     * Account ko mili model suchi ka pehla model
     * (visibility "list" wala slug). Suchi fail, khaali
     * ya aakar ajnabi ho toh null — bulane wala
     * DEFAULT_MODEL rakhega, login nahi marega.
     */
    private suspend fun fetchFirstModel(
        accessToken: String
    ): String? = try {
        val request = Request.Builder()
            .url("$BASE_URL/models")
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .get()
            .build()
        val root = executeJson(request, 1_000_000)
        (root["models"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { model ->
                model["visibility"].primitiveContent() ==
                    "list" &&
                    !model["slug"].primitiveContent()
                        .isNullOrBlank()
            }
            ?.get("slug").primitiveContent()?.trim()
            ?.takeIf { it.isNotBlank() }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        null
    }

    private fun cacheKey(refresh: String, clientId: String) =
        sha256Hex(clientId.trim() + "\n" + refresh.trim())

    private fun cachedAccessIfValid(hash: String): String? =
        synchronized(cacheLock) {
            if (cachedAccessToken.isNotBlank() &&
                cachedForHash == hash &&
                System.currentTimeMillis() <
                cachedAccessExpiryMs - 60_000
            ) {
                cachedAccessToken
            } else {
                null
            }
        }

    /**
     * Refresh token se taaza access token (yaad-cache
     * ke saath, ek hi refresh call taale ke andar).
     * [forceRefresh] par cache chhod kar taaza lao
     * (401 ke baad wala jaal). Server naya refresh
     * token de toh [onRefreshRotated] (purana, naya)
     * bulaya jata hai aur cache naye hash par chala
     * jata hai — tijori me pakka karna bulane wale ka
     * kaam hai. Login mar gaya ho
     * (invalid_grant/invalid_client/401) toh
     * chatgpt-login-expired nishan wali galti — Jenna
     * ki boli me "phir login karo" wali line banti
     * hai, error code chat me kabhi nahi jata.
     * [subject] diya ho aur refresh ke saath ID token
     * aaye toh pehchan ka milan lazmi hai.
     * [staleAccessToken] woh token hai jis par 401
     * aaya tha: forceRefresh ki kataar me khade kai
     * caller (MoA/aux/chat ek saath) pehle wale ke
     * taaza token ko hi le lenge — har ek alag
     * refresh POST karke refresh token baar-baar
     * ghumana (thundering herd) band. Cache wala
     * token stale se alag aur zinda ho tabhi; wahi
     * token pada ho toh asal refresh hoga.
     * Rukna (cancel) asal me network call bhi band
     * karta hai aur CancellationException waisa hi
     * upar jata hai, "Network galti" bankar nahi.
     */
    /** Tasveer wala token abhi bhi stored account
     *  ka hai kya: stored hash tasveer wale token
     *  ya uske kisi vanshaj (ghumav ki kadi) se
     *  mile tabhi haan — ghumav tijori me pakka ho
     *  chuka ho toh stored vanshaj hi hoga, likhai
     *  fail hui ho toh stored purana naam hoga.
     *  Callback na ho toh jaanch nahi. */
    private fun isStillStored(
        refresh: String,
        client: String,
        storedLoginHash: (() -> String)?
    ): Boolean {
        if (storedLoginHash == null) return true
        val stored = try {
            storedLoginHash().trim()
        } catch (ignored: Throwable) {
            ""
        }
        if (stored.isBlank()) return false
        return synchronized(cacheLock) {
            var current = refresh
            val seen = mutableSetOf<String>()
            var found = false
            while (seen.add(current)) {
                if (sha256Hex(current) == stored) {
                    found = true
                    break
                }
                val next = rotationLineage[
                    cacheKey(current, client)
                ] ?: break
                if (next.isBlank() || next == current) {
                    break
                }
                current = next
            }
            found
        }
    }

    suspend fun accessToken(
        refreshToken: String,
        clientId: String,
        forceRefresh: Boolean = false,
        onRefreshRotated:
            ((String, String) -> Boolean)? = null,
        subject: String = "",
        staleAccessToken: String = "",
        storedLoginHash: (() -> String)? = null
    ): String {
        val refresh = refreshToken.trim()
        val client = clientId.trim()
        if (refresh.isBlank() || client.isBlank() ||
            client == DYNAMIC_CLIENT_ID
        ) {
            throw ModelCallException(
                "chatgpt-login-expired: login nahi hai"
            )
        }
        // Purani tasveer (logout/account badal chuka
        // hai) ka token cache/POST/jawab me wapas
        // nahi jayega — peedhi-jaanch sirf beech me
        // badlav pakadti thi, badlav ke BAAD shuru
        // hui call purana account zinda kar deti thi
        // (GoogleLogin wala hi jaal).
        if (!isStillStored(refresh, client, storedLoginHash)) {
            throw ModelCallException(
                "chatgpt-login-expired: login purana pad gaya"
            )
        }
        // Tasveer wala token ghum chuka ho toh taaza
        // roop hi chalega — purana server par mara hua
        // hai, use phir bhejna login ko jhootha mara
        // dikhata tha (vansh-soochi upar dekho).
        var current = resolveRotated(refresh, client)
        // Pichli ghumav-likhai fail hui ho toh tijori me
        // ab bhi purana (mara) token pada hoga — har
        // call par ek baar phir pakka karne ki koshish.
        // CAS jaanch hai: pakka ho chuka ho ya logout
        // ho gaya ho toh yeh kuch nahi badlega. Pehle
        // likhai fail ho toh naya token sirf yaad me
        // rehta tha aur app band hote hi login mar
        // jata tha, koi phir-koshish thi hi nahi.
        retryPersistRotated(
            refresh, current, client, onRefreshRotated
        )
        if (!forceRefresh) {
            cachedAccessIfValid(cacheKey(current, client))
                ?.let { return it }
        } else if (staleAccessToken.isNotBlank()) {
            // Taaza token pehle se cache me hai toh
            // taale ki kataar me khada hona bhi bekaar.
            cachedAccessIfValid(cacheKey(current, client))
                ?.let { cached ->
                    if (cached != staleAccessToken) {
                        return cached
                    }
                }
        }
        return tokenMutex.withLock {
            // Taale ke andar phir suljhao + jaancho —
            // intezaar ke beech dusra turn token ghuma/
            // taaza la chuka hoga.
            if (!isStillStored(
                    refresh, client, storedLoginHash
                )
            ) {
                throw ModelCallException(
                    "chatgpt-login-expired: login purana pad gaya"
                )
            }
            current = resolveRotated(refresh, client)
            retryPersistRotated(
                refresh, current, client,
                onRefreshRotated
            )
            val hash = cacheKey(current, client)
            if (!forceRefresh) {
                cachedAccessIfValid(hash)?.let {
                    return@withLock it
                }
            } else if (staleAccessToken.isNotBlank()) {
                // Kataar me intezaar ke beech koi aur
                // taaza token la chuka hai aur woh
                // fail hue token se alag hai — wahi
                // chalega, dusra refresh POST nahi.
                cachedAccessIfValid(hash)?.let { cached ->
                    if (cached != staleAccessToken) {
                        return@withLock cached
                    }
                }
            }
            // Refresh par ja rahe hain matlab cache wala
            // token ya toh hai hi nahi ya wahi fail hua
            // hai — fail wala hata do taaki refresh
            // atke toh mara token phir na bante.
            evictStaleAccess(hash, staleAccessToken)
            currentCoroutineContext().ensureActive()
            val generation = cacheGeneration.get()
            // Mara-login pehchan sirf token call par:
            // pehle validateGrant ki galtiyaan (JWKS
            // HTTP 401 aadi) bhi yahi badal jati thi aur
            // sahi cache saaf ho jata tha. Token pate
            // ka HTTP 400 bhi mara login hi hai
            // (invalid_grant/invalid_client wahi aata
            // hai; GoogleLogin wala bartav) — warna
            // khaali/opaque 400 par dusra dimag aazmaya
            // hi nahi jata tha.
            val root = try {
                // NonCancellable (§384): server refresh
                // par token ghuma deta hai. Jawab aane
                // se pehle turn cancel ho (naya
                // message) toh OkHttp call band ho
                // jati thi, naya token kabhi milta hi
                // nahi, tijori wala purana mara token
                // login hamesha ke liye maar deta tha.
                // Call chhoti hai (60s callTimeout
                // bandha hai) — jawab aakar ghumav
                // pakka ho, cancel uske baad lage.
                withContext(NonCancellable) {
                    tokenPost(
                        "grant_type" to "refresh_token",
                        "client_id" to client,
                        "refresh_token" to current,
                        "resource" to BASE_URL
                    )
                }
            } catch (error: ModelCallException) {
                // Sirf asal HTTP code, sandesh ke shuru
                // se bandha (GoogleLogin wala jaal):
                // pehle poore sandesh me shabd khoja
                // jata tha, isliye 429/5xx galti ke
                // shabdon me "invalid_grant"/"http 400"
                // aa jaye toh sahi cache/vansh bhi ud
                // jata tha. Token pate ka asal 400/401
                // hi mara login hai.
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
                    clearCachesForDead(hash, current)
                    throw ModelCallException(
                        "chatgpt-login-expired: login " +
                            "purana pad gaya"
                    )
                }
                throw error
            }
            val grant = try {
                validateGrant(
                    root = root,
                    clientId = client,
                    nonce = null,
                    requireIdToken = false,
                    requirePlanScope = false,
                    expectedSubject = subject.trim()
                )
            } catch (error: Throwable) {
                // Token call safal ho chuki hai aur
                // server refresh token ghuma chuka ho
                // sakta hai — jaanch fail ho (plan
                // band, pehchan atki) ya turn beech me
                // ruke (cancel) toh naya token yahi kho
                // jata tha aur tijori wala purana mara
                // token login ko hamesha ke liye maar
                // deta tha. Isliye galti upar bhejne se
                // pehle ghumav pakka karo. Sirf pehchan-
                // milan fail (dusra account) par nahi —
                // woh token bharose ka nahi, phir login
                // hi raasta hai.
                val rotatedEarly = root["refresh_token"]
                    .primitiveContent()?.trim()
                    ?.takeIf {
                        it.isNotBlank() && it != current
                    }
                val subjectMismatch =
                    error is ModelCallException &&
                        (error.message ?: "").startsWith(
                            "chatgpt-login-expired"
                        )
                if (rotatedEarly != null &&
                    !subjectMismatch
                ) {
                    recordRotation(
                        refresh, current, client,
                        rotatedEarly, generation,
                        onRefreshRotated
                    )
                }
                throw error
            }
            val rotated = grant.refreshToken
                ?.takeIf { it != current }
            if (rotated != null) {
                recordRotation(
                    refresh, current, client,
                    rotated, generation, onRefreshRotated
                )
            }
            cacheAccess(
                rotated ?: current, client,
                grant.accessToken, grant.expiresInSeconds,
                generation
            )
            // Refresh ke beech logout/account badal gaya
            // ho toh purane account ka token wapas nahi
            // jayega — warna agli POST purane account
            // par jaati thi, cache saaf hone ke bawjood.
            if (generation != cacheGeneration.get() ||
                !isStillStored(
                    refresh, client, storedLoginHash
                )
            ) {
                throw ModelCallException(
                    "chatgpt-login-expired: login " +
                        "purana pad gaya"
                )
            }
            grant.accessToken
        }
    }

    /**
     * Ghuma refresh token pakka karo: vansh-soochi
     * pehle (purani tasveer wala har call naye token
     * par suljhega; fetch ke beech logout/cache saaf
     * ho gaya ho toh kadi wapas nahi lagegi), phir
     * tijori likhai dono purane naamon se — tijori me
     * tasveer wala ya suljha hua, jo bhi pada ho
     * (pichli likhai fail hui ho sakti hai), CAS
     * jaanch galat naam ko rok deti hai aur logout
     * ke baad token zinda nahi hoga. Likhai fail ho
     * toh bhi turn nahi marega; agli call par
     * [retryPersistRotated] phir koshish karega.
     */
    private fun recordRotation(
        refresh: String,
        current: String,
        client: String,
        rotated: String,
        generation: Long,
        onRefreshRotated: ((String, String) -> Boolean)?
    ) {
        synchronized(cacheLock) {
            if (generation == cacheGeneration.get()) {
                // Taaza kadi peeche rakho (remove+phir
                // daalo): pehle purani kadi jagah par
                // rehti thi aur seema par sabse purani
                // — aksar jad (root) wali, jispar
                // purani tasveer sulajhti hai — pehle
                // ud jati thi.
                rotationLineage.remove(
                    cacheKey(current, client)
                )
                rotationLineage[cacheKey(current, client)] =
                    rotated
                // §454: jad->taaza shortcut NAHI.
                // Shortcut beech wali kadi (refresh->
                // current) mita deta tha; tijori me
                // beech wala token pada ho aur likhai
                // fail ho jaye toh retryPersistRotated
                // ko beech wala naam milta hi nahi tha,
                // CAS hamesha fail, taaza token kabhi
                // pakka nahi — process mare toh login
                // gaya. resolveRotated poori kadi chal
                // kar waise hi suljha deta hai.
                while (rotationLineage.size > 8) {
                    // Beech wali kadi pehle, jad baad
                    // me: jad = woh kadi jiska token
                    // kisi aur kadi ka natija nahi
                    // hai; purani tasveer wahi se
                    // sulajhti hai.
                    val valueHashes = rotationLineage
                        .values.map {
                            cacheKey(it, client)
                        }.toSet()
                    val victim = rotationLineage.keys
                        .firstOrNull { it in valueHashes }
                        ?: rotationLineage.keys.first()
                    // §454: beech wali kadi udaye toh
                    // uske peeche wali kadi ko seedha
                    // victim ke natije se jod do, warna
                    // jad se suljhna wahi ruk jata tha.
                    // (Shortcut sirf yaha, seema par —
                    // beech wala naam tabhi khota hai
                    // jab 8 se zyada ghumav jama hon.)
                    val victimValue =
                        rotationLineage[victim]
                    rotationLineage.remove(victim)
                    if (victimValue != null) {
                        for (entry in
                            rotationLineage.entries) {
                            if (cacheKey(
                                    entry.value, client
                                ) == victim
                            ) {
                                entry.setValue(victimValue)
                            }
                        }
                    }
                }
            }
        }
        // Tasveer, beech wale, aur suljha naam —
        // tijori me inme se jo pada ho, CAS wahi
        // pakdega.
        for (expected in (lineageChain(
            refresh, client, current
        ) + current).distinct()) {
            val persisted = try {
                onRefreshRotated?.invoke(expected, rotated)
                    ?: false
            } catch (ignored: Throwable) {
                false
            }
            if (persisted) break
        }
    }

    /**
     * Tasveer wala token ghum chuka hai par tijori
     * likhai pehle fail hui ho sakti hai — ek baar
     * phir pakka karo. Pakka ho chuka ho (tijori me
     * naya hai) ya logout ho gaya ho toh CAS kuch
     * nahi badlega.
     */
    private fun retryPersistRotated(
        refresh: String,
        current: String,
        client: String,
        onRefreshRotated: ((String, String) -> Boolean)?
    ) {
        if (refresh == current ||
            onRefreshRotated == null
        ) {
            return
        }
        // Sirf tasveer->taaza CAS nahi: tijori me
        // beech wala token pada ho (pehli likhai
        // aadhi pakki hui thi) toh tasveer wala CAS
        // hamesha fail hota tha aur taaza token
        // kabhi pakka hi nahi hota tha. Kadi ke har
        // beech wale naam se koshish karo.
        for (expected in lineageChain(
            refresh, client, current
        )) {
            val persisted = try {
                onRefreshRotated.invoke(expected, current)
            } catch (ignored: Throwable) {
                false
            }
            if (persisted) break
        }
    }

    /** Tasveer se [end] tak ki kadi ke naam kram
     *  me (tasveer, beech wale..., end se pehle
     *  wala aakhri). Chakkar par ruk jao. */
    private fun lineageChain(
        refresh: String,
        client: String,
        end: String
    ): List<String> = synchronized(cacheLock) {
        val chain = mutableListOf<String>()
        var token = refresh
        val seen = mutableSetOf<String>()
        while (seen.add(token)) {
            if (token != end) chain.add(token)
            if (token == end) break
            val next = rotationLineage[
                cacheKey(token, client)
            ] ?: break
            if (next.isBlank() || next == token) break
            token = next
        }
        // End khud expected nahi banta: tijori me
        // wahi pada ho toh likhai ho chuki hai.
        chain.distinct()
    }

    /** Cache me rakho — par fetch ke beech cache saaf
     *  (logout/401) ho gaya ho toh purani fetch cache
     *  wapas nahi bharegi. */
    private fun cacheAccess(
        refresh: String,
        clientId: String,
        access: String,
        expiresInSeconds: Long,
        generation: Long
    ) {
        synchronized(cacheLock) {
            if (generation != cacheGeneration.get()) return
            cachedAccessToken = access
            cachedForHash = cacheKey(refresh, clientId)
            cachedAccessExpiryMs = System.currentTimeMillis() +
                expiresInSeconds.coerceIn(60, 86_400) * 1_000
        }
    }

    private suspend fun tokenPost(
        vararg fields: Pair<String, String>
    ): JsonObject {
        val form = FormBody.Builder().apply {
            fields.forEach { (key, value) -> add(key, value) }
        }.build()
        val request = Request.Builder()
            .url(TOKEN_URL)
            .header("Accept", "application/json")
            .post(form)
            .build()
        return executeJson(request, 65_536)
    }

    /** Bharose wala auth pata: sirf https aur sirf
     *  auth.openai.com host — discovery se aaya
     *  jwks_uri kisi aur host par le jaye toh mana,
     *  warna nakli chaabi se pehchan jaanch ho jati. */
    private suspend fun getJson(url: String): JsonObject {
        // Jaanch usi parser se jo asal me call karega
        // (OkHttp HttpUrl): pehle android.net.Uri se
        // jaanch hoti thi aur OkHttp pata dobara
        // padhta tha — dono parser kisi ajnabi aakar
        // (backslash/tab/userinfo) par alag host samajh
        // lein toh jaanch ek pate ki, call dusre par
        // ja sakti thi.
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || parsed.scheme != "https" ||
            parsed.host != "auth.openai.com" ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            parsed.port != 443
        ) {
            throw ModelCallException(
                "chatgpt-login-invalid: pehchan jaanch " +
                    "nahi hui"
            )
        }
        val request = Request.Builder()
            .url(parsed)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeJson(request, 262_144)
    }

    /** JSON call, cancel-bandhi: coroutine ruke toh
     *  OkHttp call bhi band, aur CancellationException
     *  waisa hi upar — "Network galti" bankar nahi.
     *  Redirect follow band hai (http client par),
     *  3xx imaandar galti banega. */
    private suspend fun executeJson(
        request: Request,
        maxBytes: Int
    ): JsonObject {
        currentCoroutineContext().ensureActive()
        // Isi call ke rahasya (Authorization header +
        // form ke token/code wale khane): server galti
        // ke shabdon me inhe ghuma kar bhej de toh
        // preview/network galti-sandesh me woh waisi hi
        // nahi jayengi — kataav se PEHLE scrub, warna
        // aadha kata rahasya jaal se bach jata tha.
        val secrets = mutableListOf<String>()
        try {
            request.header("Authorization")
                ?.removePrefix("Bearer ")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { secrets.add(it) }
            (request.body as? okhttp3.FormBody)?.let { form ->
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
                        body, maxBytes
                    )
                if (!response.isSuccessful) {
                    // Extract/decode ke BAAD bhi scrub:
                    // JSON-escaped roop pehli khoj se
                    // bach kar extract me asal roop me
                    // khul sakta tha.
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
                // khaali JsonObject bankar "login sahi
                // nahi/mara" wala faisla de deta tha —
                // beech wala proxy HTML 200 de de toh
                // bhi. Ab yeh asthaayi network galti hai
                // ("Network galti" nishan: retry wala
                // jaal pehchanta hai, login-mara wala
                // nahi); mara login sirf asal padhe hue
                // jawab par hoga jisme token sach me
                // na ho.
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
}
