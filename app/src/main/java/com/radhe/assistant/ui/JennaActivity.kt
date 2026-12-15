package com.radhe.assistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebView
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebViewClient
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.agent.JennaPersona
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.feed.FeedEngine
import com.radhe.assistant.core.LibraryFiles
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.service.ProactiveMessages
import com.radhe.assistant.service.ScreenVision
import com.radhe.assistant.service.ScreenVisionService
import com.radhe.assistant.service.ShizukuControl
import com.radhe.assistant.voice.VoiceEngine
import com.radhe.assistant.voice.WakeWordEngine
import android.content.Intent
import android.speech.RecognizerIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Jenna ka naya chehra (2026-12-13 user order: "Ab yeh pura app
 * me daalo"). Design wahi HTML hai jo user ne step-by-step guide
 * karke banwaya tha — assets/jenna/index.html, ek phone puri
 * screen, 4 theme, saare page (Chat, Feed, Ideas, Goals, Library,
 * Powers, Voice, Memory, Settings, Connectors, Skills, Email).
 *
 * Chat asal dimag se juda hai: aam message JennaBridge se
 * AssistantApp.agent ko jata hai, jawab streaming me wapas aata
 * hai. Card wale kaam (torch, reminder, gaana aadi) HTML ke andar
 * hi chalte hain jaise design me the.
 *
 * Dimag/tools/key peeche waisa hi hai — kuch nahi toda gaya.
 * Provider/model/key stored wala kabhi override nahi hota.
 */
class JennaActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var turnJob: Job? = null
    // Har naye message ki pehchan: purana (roka gaya) turn naye
    // turn ki kataar/jawab ko kabhi nahi chhuega.
    private val turnGeneration = AtomicLong(0)
    private var web: WebView? = null
    private val approvalUi = ApprovalUi(this)
    // Screen saamne hai ya nahi: jawab peeche pura ho toh
    // awaaz achanak peeche se nahi bolegi.
    @Volatile private var resumed = false
    // Renderer marne ke baad naya page khule toh imaandar
    // note ek baar dikhega — chup-chaap taaza page nahi.
    @Volatile private var rendererGoneNote = false
    // Note usi pehchan (generation) ke saath jayega jo renderer
    // marne par bani thi. Beech me user naya message bhej de
    // toh pehchan badal jayegi aur purana note naye turn ki
    // "Soch rahi hu" kataar ko nahi katega.
    @Volatile private var rendererGoneGeneration = -1L
    // Wake word se suna kaam: page taiyaar hote hi chat me
    // jayega. Page pehle se khula ho toh turant.
    @Volatile private var pendingWakeCommand: String? = null
    // Share/prefill/ajnabi command: draft bankar Message dabbe
    // me jayega, apne aap kabhi nahi bheja jayega.
    @Volatile private var pendingDraft: String? = null
    // Widget/shortcut/wake se awaaz: asal phone mic khulega.
    @Volatile private var pendingListen = false
    // App lock: peeche gaye kitni der hui (relock ke liye).
    @Volatile private var pausedAtMs = 0L
    @Volatile private var pageReady = false
    // Purani baatcheet + crash note is page par ek hi baar.
    // Renderer marne par naya page = taaza DOM, phir se paint.
    @Volatile private var historyDelivered = false
    // History paint ka kaam pura hua ya nahi. Wake/draft iske
    // pehle page par nahi jayenge — warna wake ka naya bulbula
    // purani baatcheet ke upar ulta kram me judta aur history
    // paint chhod diya jata (onNewIntent wala raasta history
    // ka intezaar hi nahi karta tha).
    @Volatile private var historySettled = false
    // Crash wajah padh lene ke baad bhi tab tak yahi rakhi
    // rehti hai jab tak page "mil gaya" na keh de — beech me
    // renderer mar jaye toh wajah kharch hokar kho jati thi,
    // kyunki record pehle hi saaf ho chuka hota tha.
    @Volatile private var pendingCrashNote: String? = null
    // Wake/draft/note page ko bheje gaye par "mil gaya" jawab
    // abhi nahi aaya — kis page par bheje, yeh pehchan hai.
    // Pehle bhejte hi pending saaf ho jata tha: renderer
    // beech me mare ya JS function na mile toh command/draft
    // chup-chaap kho jata tha. Ab jawab mile tabhi saaf hota
    // hai; naya page aaye toh dobara bheja jata hai.
    private var wakeInFlightPage = -1L
    private var draftInFlightPage = -1L
    private var noteInFlightPage = -1L
    // Page ki pehchan: renderer marne/page fail hone par
    // badal jati hai. Purane page ke liye chala history kaam
    // naye page me paint nahi karega aur crash wajah
    // (readAndClear) kharch nahi karega — warna wajah us
    // page me jaati jo mar chuka hai aur kabhi dikhti nahi.
    private val pageGeneration = AtomicLong(0)
    // Screen vision: consent ke intezaar me rakha sawaal.
    // Haan mile toh frame ke saath jayega, na mile toh
    // imaandar mana chat me.
    @Volatile private var pendingScreenText: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun createWebView(): WebView = WebView(this).apply {
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.safeBrowsingEnabled = true
        // Jenna page ko mic/camera/location/khidki ki koi
        // zaroorat nahi — sab saaf band, andaze par nahi.
        settings.setGeolocationEnabled(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        // Naya APK = naya HTML pakka. Cache se purana design
        // chipka reh jaye toh user ko lagega update laga hi nahi.
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        webChromeClient = object : WebChromeClient() {
            // Page mic/camera maange toh hamesha na — asal
            // awaaz wala raasta app ke apne button se hai.
            override fun onPermissionRequest(request: PermissionRequest?) {
                try { request?.deny() } catch (ignored: Throwable) {}
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: android.webkit.GeolocationPermissions.Callback?
            ) {
                try { callback?.invoke(origin, false, false) }
                catch (ignored: Throwable) {}
            }
        }
        webViewClient = object : WebViewClient() {
            // Bahari link app ke andar nahi khulega — warna
            // bahari page ko JennaBridge (asal dimag) mil
            // jata. Dono roop band: purana aur naya.
            override fun shouldOverrideUrlLoading(
                view: WebView?, url: String?
            ): Boolean = url != null &&
                !url.startsWith("file:///android_asset/")

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/")
            }

            // WebView ka renderer mar jaye (memory dabav) toh
            // default me poori app band ho jati hai. Yaha naya
            // WebView bankar wahi page phir khul jata hai —
            // app zinda, dimag/data waisa hi.
            override fun onPageFinished(view: WebView?, url: String?) {
                // Error wali saadi page (loadData) bhi
                // onPageFinished bulati hai. Use asal Jenna
                // samajh liya toh purani baatcheet, crash wajah
                // aur wake/draft usi khaali page me kharch ho
                // jate — asal page khulne par kuch bachta hi
                // nahi. Sirf asal asset page hi taiyaar hai.
                if (url == null ||
                    !url.startsWith("file:///android_asset/")
                ) {
                    pageReady = false
                    return
                }
                pageReady = true
                if (!historyDelivered) {
                    historyDelivered = true
                    // Pehle purani baatcheet + crash wajah, phir
                    // wake/draft — warna wake ka naya bulbula
                    // purani chat ke upar ulta kram me judta.
                    deliverHistoryThenPending()
                } else {
                    deliverWakeCommand()
                    deliverDraft()
                    // Crash wajah ka "mil gaya" jawab pehle na
                    // aaya ho toh yaha phir koshish — pehle woh
                    // sirf history wale raaste se jati thi, ek
                    // baar atki toh hamesha pending reh jati.
                    deliverCrashNote()
                }
                if (rendererGoneNote) {
                    rendererGoneNote = false
                    // Naya page taiyaar: chalta jawab ruk gaya
                    // tha, yeh imaandari se keh do.
                    jsCall(
                        "__jennaDone",
                        "Ek pal ke liye screen band ho gayi thi, " +
                            "isliye pichhla jawab ruk gaya. " +
                            "Dobara bolo, main yahi hu.",
                        rendererGoneGeneration
                    )
                }
            }

            // Asal page hi na khule (asset toota) toh kaali
            // screen par chup nahi rahenge — wajah dikhegi.
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                try {
                    if (request?.isForMainFrame != true) return
                    pageReady = false
                    historySettled = false
                    pageGeneration.incrementAndGet()
                    CrashRecorder.record(
                        this@JennaActivity,
                        "JennaActivity.pageLoad",
                        RuntimeException(
                            "page load fail: " +
                                (error?.description?.toString() ?: "unknown")
                        )
                    )
                    view?.loadDataWithBaseURL(
                        null,
                        "<html><body style='background:#000;color:#fff;" +
                            "font-family:sans-serif;padding:24px'>" +
                            "<h3>Jenna khul nahi payi</h3>" +
                            "<p>App band karke phir kholo. Phir bhi " +
                            "na khule toh naya APK lagana hoga.</p>" +
                            "</body></html>",
                        "text/html",
                        "UTF-8",
                        null
                    )
                } catch (ignored: Throwable) {}
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                return try {
                    pageReady = false
                    historySettled = false
                    pageGeneration.incrementAndGet()
                    historyDelivered = false
                    turnGeneration.incrementAndGet()
                    rendererGoneGeneration = turnGeneration.get()
                    rendererGoneNote = true
                    turnJob?.cancel()
                    turnJob = null
                    val dead = web
                    web = null
                    try { dead?.removeJavascriptInterface("JennaBridge") }
                    catch (ignored: Throwable) {}
                    try { dead?.destroy() } catch (ignored: Throwable) {}
                    if (!isFinishing && !isDestroyed) {
                        val fresh = createWebView()
                        web = fresh
                        setContentView(fresh)
                        fresh.loadUrl("file:///android_asset/jenna/index.html")
                    }
                    true
                } catch (ignored: Throwable) {
                    // Naya chehra bhi na bane toh imaandar band —
                    // aadhi tooti screen par atke rehna aur bura.
                    false
                }
            }
        }
        addJavascriptInterface(Bridge(), "JennaBridge")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            handleWakeIntent(intent)
            val view = createWebView()
            web = view
            setContentView(view)
            view.loadUrl("file:///android_asset/jenna/index.html")
            // Peeche ka kaam (cron, gateway, heartbeat) zinda rahe.
            try {
                AssistantService.start(this)
            } catch (error: Throwable) {
                CrashRecorder.record(this, "AssistantService.start", error)
            }
            askNotificationPermissionOnce()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "JennaActivity.onCreate", error)
            // Screen bante hi fail ho toh kaali chuppi nahi —
            // wajah saamne, taaki user atka na rahe.
            try {
                val fallback = android.widget.TextView(this).apply {
                    text = "Jenna khul nahi payi.\n\n" +
                        "App band karke phir kholo. Phir bhi na " +
                        "khule toh naya APK lagana hoga."
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.BLACK)
                    textSize = 17f
                    setPadding(64, 64, 64, 64)
                }
                setContentView(fallback)
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
        deliverWakeCommand()
        deliverDraft()
        maybeStartListening()
    }

    /**
     * Wake word ka suna kaam. Yeh screen launcher se khuli hai,
     * isliye bahar ki app bhi extra bhej sakti hai — sirf apne
     * andar ke raaste (token wala) ka command apne aap chalega,
     * ajnabi ka command chup-chaap chhod diya jayega.
     */
    private fun handleWakeIntent(intent: Intent?) {
        try {
            if (intent == null) return
            // Dusri app se Share (text): draft, apne aap nahi.
            if (intent.action == Intent.ACTION_SEND &&
                intent.type?.startsWith("text/") == true
            ) {
                val caption = listOfNotNull(
                    intent.getStringExtra(Intent.EXTRA_SUBJECT)
                        ?.trim()?.takeIf { it.isNotEmpty() },
                    intent.getStringExtra(Intent.EXTRA_TEXT)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                ).joinToString("\n").take(8_000)
                intent.action = null
                intent.removeExtra(Intent.EXTRA_TEXT)
                intent.removeExtra(Intent.EXTRA_SUBJECT)
                if (caption.isNotEmpty()) pendingDraft = caption
                return
            }
            val command =
                intent.getStringExtra(ChatActivity.EXTRA_WAKE_COMMAND)
            val listen = intent.getBooleanExtra(
                ChatActivity.EXTRA_WAKE_LISTEN, false
            ) || intent.getStringExtra(
                ChatActivity.EXTRA_WAKE_LISTEN
            ) == "true"
            val prefill =
                intent.getStringExtra(ChatActivity.EXTRA_PREFILL)
            val trusted = ChatActivity.isInternal(intent)
            intent.removeExtra(ChatActivity.EXTRA_WAKE_COMMAND)
            intent.removeExtra(ChatActivity.EXTRA_WAKE_LISTEN)
            intent.removeExtra(ChatActivity.EXTRA_PREFILL)
            intent.removeExtra(ChatActivity.EXTRA_INTERNAL_TOKEN)
            when {
                !command.isNullOrBlank() && trusted ->
                    pendingWakeCommand = command.trim().take(8_000)
                // Ajnabi app ka command apne aap nahi chalega —
                // draft me rahega, bhejna user ke haath me.
                !command.isNullOrBlank() ->
                    pendingDraft = command.trim().take(8_000)
                !prefill.isNullOrBlank() ->
                    pendingDraft = prefill.trim().take(8_000)
                // Mic sirf apne raaste (widget/wake, token wala)
                // ya launcher shortcut (ACTION_VIEW, user ka
                // apna tap) se khulega. Ajnabi extra se nahi.
                listen && (trusted ||
                    intent.action == Intent.ACTION_VIEW) ->
                    pendingListen = true
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Page khulte hi purani baatcheet wapas dikhao aur pichhli
     * crash ki wajah (ho toh) bulbule me — pehle dono sirf
     * purani band chat screen par the, Jenna par chat khaali
     * khulti thi aur crash wajah kabhi dikhti hi nahi thi.
     * Beech me user naya message bhej de toh history paint
     * chhod do (dohra/ulta kram na bane); wake/draft har haal
     * me iske baad jayenge, DB atke toh 5 second par aage.
     */
    private fun deliverHistoryThenPending() {
        val generationAtStart = turnGeneration.get()
        val pageAtStart = pageGeneration.get()
        scope.launch {
            try {
                val rows = withTimeoutOrNull(5_000L) {
                    withContext(Dispatchers.IO) {
                        val app = AssistantApp.from(this@JennaActivity)
                        val sessionId = app.sessions.currentSessionId()
                        app.sessions.recentMessages(sessionId, 30)
                    }
                }.orEmpty()
                if (rows.isNotEmpty() &&
                    generationAtStart == turnGeneration.get() &&
                    pageAtStart == pageGeneration.get() && pageReady
                ) {
                    val array = JSONArray()
                    for (row in rows) {
                        if (row.role != "user" &&
                            row.role != "assistant"
                        ) continue
                        // Purana jawab waisa hi kachcha wapas
                        // nahi dikhega: beech-ruke turn ke
                        // bracket note (andar tool ke code-naam
                        // hote hain, woh model ke liye hain) aur
                        // purane mood-tag/code-naam saaf karke
                        // hi bulbula banta hai.
                        val text = if (row.role == "assistant") {
                            JennaPersona.cleanForChat(
                                row.content
                                    .replace(
                                        Regex(
                                            """\[(?:Jawab|Pichla turn) beech me ruk[^\]]*\]"""
                                        ),
                                        ""
                                    )
                            ).trim()
                        } else {
                            row.content.trim()
                        }
                        if (text.isEmpty()) continue
                        array.put(
                            JSONObject()
                                .put("role", row.role)
                                .put("text", text.take(6_000))
                        )
                    }
                    if (array.length() > 0) {
                        val quoted = JSONObject.quote(array.toString())
                        runOnUiThread {
                            try {
                                web?.evaluateJavascript(
                                    "window.__jennaHistory && " +
                                        "window.__jennaHistory($quoted)",
                                    null
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                }
                // Crash wajah ek hi baar padhi jati hai, par
                // page ka "mil gaya" jawab aane tak pending
                // rehti hai. Renderer beech me mare toh naya
                // page wahi note phir laata hai — record saaf
                // ho chuka hota hai, isliye note yahi bacha
                // rehna lazmi hai.
                if (pendingCrashNote == null &&
                    pageAtStart == pageGeneration.get() && pageReady
                ) {
                    val report = try {
                        CrashRecorder.readAndClear(this@JennaActivity)
                    } catch (ignored: Throwable) {
                        null
                    }
                    if (!report.isNullOrBlank()) {
                        pendingCrashNote =
                            "Pichli baar app band ho gayi thi. " +
                                "Wajah yeh likhi mili (iska screenshot " +
                                "bhej dena):\n\n" + report.take(2_000)
                    }
                }
                deliverCrashNote()
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                // History/crash note na mile toh khaali chat —
                // app kabhi nahi rukegi.
            } finally {
                // Sirf wahi page "settled" hoga jis ke liye
                // history chala tha. Beech me renderer mar gaya
                // ho toh naye page ki history abhi baaki hai —
                // purana kaam use settled keh kar wake/draft
                // aage nahi bhejega.
                if (pageAtStart == pageGeneration.get()) {
                    historySettled = true
                }
                deliverWakeCommand()
                deliverDraft()
            }
        }
    }

    /**
     * Pending cheez page ko bhejo aur "mil gaya" (JS ka 1)
     * jawab ka intezaar karo. Jawab na aaye (renderer mar
     * gaya, function nahi mila) toh pending waisi hi rehti
     * hai aur agle page par dobara jati hai — pehle bhejte
     * hi saaf ho jane se wake command/draft chup-chaap kho
     * sakta tha.
     */
    private fun deliverPending(
        fn: String,
        value: String,
        page: Long,
        onAck: (Boolean) -> Unit
    ) {
        val quoted = JSONObject.quote(value)
        runOnUiThread {
            try {
                val view = web
                if (view == null || !pageReady ||
                    page != pageGeneration.get()
                ) {
                    onAck(false)
                    return@runOnUiThread
                }
                view.evaluateJavascript(
                    "(window.$fn && window.$fn($quoted)) ? '1' : '0'"
                ) { result -> onAck(result == "\"1\"") }
            } catch (ignored: Throwable) {
                onAck(false)
            }
        }
    }

    private fun deliverDraft() {
        synchronized(this) {
            val draft = pendingDraft ?: return
            if (!pageReady || !historySettled) return
            val page = pageGeneration.get()
            if (draftInFlightPage == page) return
            draftInFlightPage = page
            deliverPending("__jennaDraft", draft, page) { ok ->
                var again: Boolean
                synchronized(this@JennaActivity) {
                    if (draftInFlightPage == page) {
                        draftInFlightPage = -1L
                    }
                    if (ok && pendingDraft == draft) {
                        pendingDraft = null
                    }
                    // Beech me naya draft aa gaya ho toh woh
                    // bhi abhi jayega; fail par dobara koshish
                    // agle page/trigger par hogi, loop nahi.
                    again = ok && pendingDraft != null
                }
                if (again) deliverDraft()
            }
        }
    }

    private fun deliverCrashNote() {
        synchronized(this) {
            val note = pendingCrashNote ?: return
            if (!pageReady) return
            val page = pageGeneration.get()
            if (noteInFlightPage == page) return
            noteInFlightPage = page
            deliverPending("__jennaNote", note, page) { ok ->
                synchronized(this@JennaActivity) {
                    if (noteInFlightPage == page) {
                        noteInFlightPage = -1L
                    }
                    if (ok && pendingCrashNote == note) {
                        pendingCrashNote = null
                    }
                }
            }
        }
    }

    /** Widget/shortcut/wake awaaz: phone ka asal mic. */
    private fun maybeStartListening() {
        if (!pendingListen || !resumed) return
        try {
            window.decorView.postDelayed({
                try {
                    if (isFinishing || isDestroyed) {
                        pendingListen = false
                        return@postDelayed
                    }
                    // Der ke beech screen peeche chali gayi toh
                    // sunna kho nahi jayega — pending waisa hi
                    // rahega, wapas aane par onResume phir
                    // koshish karega. Pehle pending pehle hi
                    // saaf ho jata tha aur mic kabhi khulta hi
                    // nahi tha.
                    if (!resumed) return@postDelayed
                    pendingListen = false
                    WakeWordEngine.pauseFor(30_000L)
                    VoiceEngine.stop()
                    val intent = Intent(
                        RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                    ).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE, "hi-IN"
                        )
                        putExtra(
                            RecognizerIntent.EXTRA_PROMPT,
                            "Bolo, sun rahi hu\u2026"
                        )
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQUEST_SPEECH)
                } catch (ignored: Throwable) {
                    // Mic na khule toh chat waisi hi saamne hai.
                }
            }, 600L)
        } catch (ignored: Throwable) {
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        try {
            if (requestCode == REQUEST_SCREEN) {
                handleScreenConsent(resultCode, data)
                return
            }
            if (requestCode != REQUEST_SPEECH) return
            // User ne khud band kiya toh nag nahi; par mic
            // khula aur kuch suna hi nahi toh Jenna apni
            // boli me dobara poochhegi — chup-chaap gayab
            // hona robotic lagta tha.
            if (resultCode != RESULT_OK) return
            val heard = data
                ?.getStringArrayListExtra(
                    RecognizerIntent.EXTRA_RESULTS
                )
                ?.firstOrNull()?.trim().orEmpty()
            if (heard.isNotEmpty()) {
                pendingWakeCommand = heard.take(8_000)
                deliverWakeCommand()
            } else {
                jsCall(
                    "__jennaNote",
                    "arre, suna nahi maine \uD83D\uDE48 " +
                        "ek baar phir bolo na",
                    turnGeneration.get()
                )
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Screen vision ka consent dabba (Android ka apna).
     * User haan dabaye tabhi service chalegi — bypass kabhi
     * nahi. Sawaal pending rakha hai; frame aate hi wahi
     * sawaal photo ke saath dimag ko jayega.
     */
    private fun requestScreenVision(text: String?) {
        try {
            if (!text.isNullOrBlank()) {
                pendingScreenText = text.trim().take(8_000)
            }
            if (ScreenVision.running) {
                sendWithScreenFrame(
                    System.currentTimeMillis() + 3_000L
                )
                return
            }
            val manager = getSystemService(
                android.content.Context.MEDIA_PROJECTION_SERVICE
            ) as android.media.projection.MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(
                manager.createScreenCaptureIntent(), REQUEST_SCREEN
            )
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.request", error)
            pendingScreenText = null
            jsCall(
                "__jennaDone",
                "Screen dekhne ki permission wala dabba khul " +
                    "nahi paya. Dobara bolo, phir try karti hu.",
                turnGeneration.get()
            )
        }
    }

    private fun handleScreenConsent(resultCode: Int, data: Intent?) {
        try {
            if (resultCode != RESULT_OK || data == null) {
                pendingScreenText = null
                jsCall(
                    "__jennaDone",
                    "Theek hai, screen nahi dekhungi. Jab mann " +
                        "ho toh \"screen dekho\" bolna, permission " +
                        "de dena.",
                    turnGeneration.get()
                )
                return
            }
            ScreenVisionService.start(this, resultCode, data)
            // Pehla frame aane me ek pal lagta hai — pakki
            // 1.2 second ki ghadi par nahi, frame aate hi
            // bhejo (5 second tak intezaar). Pehle dheemi
            // shuruaat par sawaal bina photo chala jata tha.
            sendWithScreenFrame(
                System.currentTimeMillis() + 5_000L
            )
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ScreenVision.consent", error)
            pendingScreenText = null
            jsCall(
                "__jennaDone",
                "Screen dekhna shuru nahi ho paya. Dobara " +
                    "bolo, phir try karti hu.",
                turnGeneration.get()
            )
        }
    }

    /**
     * Pending sawaal taaza frame ke saath dimag ko. Frame
     * abhi na aaya ho toh deadline tak ruk-ruk kar dekho;
     * photo na jaye toh model ko bhi saaf batao — pehle
     * photo na hone par bhi "photo hai" likha jata tha,
     * model andaze se screen bata sakta tha.
     */
    private fun sendWithScreenFrame(deadlineMs: Long = 0L) {
        val frame = ScreenVision.latestFrame()
        if (frame == null &&
            System.currentTimeMillis() < deadlineMs
        ) {
            window.decorView.postDelayed({
                try { sendWithScreenFrame(deadlineMs) }
                catch (ignored: Throwable) {}
            }, 400L)
            return
        }
        val text = pendingScreenText
            ?: "Meri screen dekho, kya dikh raha hai?"
        pendingScreenText = null
        // Reel/BGMI par boli saath-baithe wali ho, report
        // wali nahi — model ko saaf ishara yahi se jata hai.
        val lower = text.lowercase()
        val saathHint = when {
            listOf("reel", "video", "insta").any {
                lower.contains(it)
            } -> " Reel saath dekh rahe hain: pehle " +
                "pratikriya do, hasna/pasand-napasand " +
                "natural boli me, screen ka bayan mat karo."
            listOf("bgmi", "game", "sensi", "khel").any {
                lower.contains(it)
            } -> " BGMI khel chal raha hai: screen dekh " +
                "kar seedhi madad do, sensi ki baat saaf " +
                "aur chhoti, cheat/mod kabhi nahi."
            else -> ""
        }
        synchronized(this) {
            sendLockedInternal(
                if (frame != null) {
                    text + "\n\n(Saath me meri abhi ki screen ki " +
                        "photo hai — wahi dekh kar jawab do." +
                        saathHint + ")"
                } else {
                    text + "\n\n(Screen ki photo is baar nahi " +
                        "aa payi — screen dekhe bina andaza mat " +
                        "lagao, saaf batao ki photo nahi aayi.)"
                },
                frame
            )
        }
        if (frame == null) {
            // Frame abhi nahi aaya — sawaal gaya hai, par
            // imaandari se keh do photo nahi gayi.
            jsCall(
                "__jennaNote",
                "Screen ka frame abhi nahi aaya, isliye is " +
                    "baar photo nahi gayi. Ek pal ruk kar " +
                    "phir \"screen dekho\" bolo.",
                turnGeneration.get()
            )
        }
    }

    private fun deliverWakeCommand() {
        synchronized(this) {
            val command = pendingWakeCommand ?: return
            // History paint se pehle wake nahi jayega, warna
            // naya bulbula purani baatcheet ke upar judta aur
            // history chhod di jati. History ka finally hi
            // ise bhejega.
            if (!pageReady || !historySettled) return
            val page = pageGeneration.get()
            if (wakeInFlightPage == page) return
            wakeInFlightPage = page
            deliverPending("__jennaWake", command, page) { ok ->
                var again: Boolean
                synchronized(this@JennaActivity) {
                    if (wakeInFlightPage == page) {
                        wakeInFlightPage = -1L
                    }
                    if (ok && pendingWakeCommand == command) {
                        pendingWakeCommand = null
                    }
                    again = ok && pendingWakeCommand != null
                }
                if (again) deliverWakeCommand()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        try { approvalUi.attach() } catch (ignored: Throwable) {}
        try { web?.onResume() } catch (ignored: Throwable) {}
        // Atki hui pending cheezein (wake/draft/crash wajah)
        // screen wapas aane par phir koshish — ack na mila ho
        // toh woh chup-chaap pending hi reh jati thi.
        deliverWakeCommand()
        deliverDraft()
        deliverCrashNote()
        maybeStartListening()
        // App lock on ho aur app ek minute se zyada peeche
        // raha ho toh wapas aane par tala phir lagega.
        // Mic/consent dabbe ke chhote pause par nahi.
        try {
            val away = System.currentTimeMillis() - pausedAtMs
            if (pausedAtMs > 0L && away > 60_000L &&
                appLockPrefs().contains("pin_hash")
            ) {
                web?.evaluateJavascript(
                    "window.__jennaRelock && window.__jennaRelock()",
                    null
                )
            }
        } catch (ignored: Throwable) {
        }
        pausedAtMs = 0L
    }

    override fun onPause() {
        resumed = false
        pausedAtMs = System.currentTimeMillis()
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        try { web?.onPause() } catch (ignored: Throwable) {}
        super.onPause()
    }

    override fun onDestroy() {
        resumed = false
        // App band toh awaaz bhi band — peeche bolti nahi rahegi.
        try { VoiceEngine.stop() } catch (ignored: Throwable) {}
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        turnGeneration.incrementAndGet()
        turnJob?.cancel()
        scope.cancel()
        try { web?.stopLoading() } catch (ignored: Throwable) {}
        try { web?.removeJavascriptInterface("JennaBridge") } catch (ignored: Throwable) {}
        try { web?.destroy() } catch (ignored: Throwable) {}
        web = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Peeche dabane par pehle khula menu, phir khula page
        // band hoga; kuch khula na ho toh app peeche jayegi
        // (band nahi — dimag/service chalta rahega). Pehle
        // sirf Escape jata tha, jo menu ke alawa kuch band
        // nahi karta tha aur app se bahar bhi nahi nikalta
        // tha — user phansa rehta tha. App-lock khula ho toh
        // peeche dabana use kabhi nahi kholega.
        val view = web
        if (view == null) {
            try { moveTaskToBack(true) } catch (ignored: Throwable) {}
            return
        }
        try {
            view.evaluateJavascript(BACK_JS) { result ->
                if (result != "\"1\"") {
                    try { moveTaskToBack(true) }
                    catch (ignored: Throwable) {}
                }
            }
        } catch (ignored: Throwable) {
            try { moveTaskToBack(true) } catch (ignored2: Throwable) {}
        }
    }

    private fun askNotificationPermissionOnce() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 33) return
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val prefs = getSharedPreferences("ui_flags", MODE_PRIVATE)
            if (prefs.getBoolean("notif_asked", false)) return
            prefs.edit().putBoolean("notif_asked", true).apply()
            window.decorView.postDelayed({
                try {
                    if (!isFinishing && !isDestroyed) {
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            41
                        )
                    }
                } catch (ignored: Throwable) {
                }
            }, 1200)
        } catch (ignored: Throwable) {
        }
    }

    private fun jsCall(fn: String, text: String, generation: Long) {
        if (generation != turnGeneration.get()) return
        // Hadd-bada jawab ek hi evaluateJavascript me jaye toh
        // woh chup-chaap fail ho sakta hai aur "Soch rahi hu"
        // hamesha atka rahega. Seema par kaat kar saaf keh do.
        val safe = if (text.length > MAX_PAINT_CHARS) {
            text.take(MAX_PAINT_CHARS) +
                "\n\n(Jawab bahut lamba tha, yaha kata hua dikh raha hai.)"
        } else {
            text
        }
        val quoted = JSONObject.quote(safe)
        runOnUiThread {
            // Kataar me intezaar karte-karte naya message aa gaya
            // ho toh purana paint bilkul nahi hoga.
            if (generation != turnGeneration.get()) return@runOnUiThread
            try {
                web?.evaluateJavascript("window.$fn && window.$fn($quoted)", null)
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun appLockPrefs() =
        getSharedPreferences("app_lock", MODE_PRIVATE)

    private fun appLockHash(salt: String, pin: String): String {
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest((salt + ":" + pin).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    inner class Bridge {
        /** Shizuku app phone me hai ya nahi — asal haalat. */
        @JavascriptInterface
        fun shizukuInstalled(): Boolean =
            ShizukuControl.installed(this@JennaActivity)

        /**
         * Asal haalat ka chhota naam: not_installed,
         * not_running, no_permission ya ready. HTML isi se
         * status line rangta hai — jhoothi "Connected" nahi.
         */
        @JavascriptInterface
        fun shizukuState(): String =
            ShizukuControl.stateName(this@JennaActivity)

        /** Shizuku binder se phone haalat (sirf padhna). */
        @JavascriptInterface
        fun shizukuInfo(): String =
            ShizukuControl.info(this@JennaActivity)

        /**
         * Anumati maango — Shizuku ka apna dabba khulega,
         * haan/na user ke haath me. Natija HTML ko
         * __jennaShizukuState se wapas jata hai.
         */
        @JavascriptInterface
        fun requestShizukuPermission(): Boolean {
            val started = ShizukuControl.requestPermission {
                runOnUiThread {
                    try {
                        web?.evaluateJavascript(
                            "window.__jennaShizukuState && " +
                                "window.__jennaShizukuState(" +
                                JSONObject.quote(
                                    ShizukuControl.stateName(
                                        this@JennaActivity
                                    )
                                ) + ")",
                            null
                        )
                    } catch (ignored: Throwable) {
                    }
                }
            }
            return started
        }

        /** Shizuku app kholo (chalu karne ke liye). */
        @JavascriptInterface
        fun openShizuku(): Boolean {
            return try {
            val intent = packageManager.getLaunchIntentForPackage(
                ShizukuControl.PACKAGE
            ) ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
            } catch (ignored: Throwable) {
                false
            }
        }

        /** HTML se aam chat message — asal dimag ko. */
        @JavascriptInterface
        fun send(text: String?) {
            // Bridge binder thread par chalta hai: do message
            // ek saath aayein toh pehchan/cancel/launch ek hi
            // taale me — warna purana turn naye ko kaat sakta
            // tha ya do turn ek saath khade ho sakte the.
            synchronized(this@JennaActivity) {
                sendLockedInternal(text, null)
            }
        }

        /**
         * "Screen dekho" wala sawaal: vision chalu ho toh
         * taaza frame photo ki tarah saath jayega; band ho
         * toh pehle Android ka consent dabba khulega.
         */
        @JavascriptInterface
        fun sendScreen(text: String?) {
            runOnUiThread {
                try { requestScreenVision(text) }
                catch (ignored: Throwable) {}
            }
        }

        /**
         * Settings wala Clear chat: sirf screen saaf karna
         * jhooth tha — history database se wapas paint ho
         * jati thi. Ab chalta turn rukta hai aur chalu
         * baatcheet ke message asal me mitte hain; page
         * tabhi screen saaf karta hai jab yeh true bole.
         * Binder thread par chhoti local DB likhai theek
         * hai, seema ke saath.
         */
        @JavascriptInterface
        fun clearChat(): Boolean = synchronized(this@JennaActivity) {
            try {
                turnGeneration.incrementAndGet()
                turnJob?.cancel()
                try { VoiceEngine.stop() } catch (ignored: Throwable) {}
                val app = AssistantApp.from(this@JennaActivity)
                runBlocking {
                    withTimeoutOrNull(5_000) {
                        withContext(Dispatchers.IO) {
                            app.sessions.clearCurrentChat()
                        }
                    }
                } ?: false
            } catch (ignored: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun screenWatchRunning(): Boolean = ScreenVision.running

        @JavascriptInterface
        fun stopScreenWatch() {
            try { ScreenVision.stop() } catch (ignored: Throwable) {}
        }

        /**
         * Chat/voice page ka mic button: phone ka asal mic
         * khulega, suna hua __jennaWake se aam chat raaste
         * dimag ko jayega. Pehle button namuna shabd chalata
         * tha aur nakli jawab aata tha.
         */
        @JavascriptInterface
        fun startListening(): Boolean = try {
            pendingListen = true
            runOnUiThread {
                try { maybeStartListening() }
                catch (ignored: Throwable) {}
            }
            true
        } catch (ignored: Throwable) {
            false
        }

        /**
         * App lock asal haalat: PIN set hai ya nahi.
         * PIN khud kabhi rakha nahi jata — namak ke saath
         * SHA-256 hash hi prefs me rehta hai.
         */
        @JavascriptInterface
        fun appLockOn(): Boolean = try {
            appLockPrefs().contains("pin_hash")
        } catch (ignored: Throwable) {
            false
        }

        /** Naya PIN set karo (sirf jab lock band ho). */
        @JavascriptInterface
        fun setAppLockPin(pin: String?): Boolean = try {
            val clean = pin?.trim().orEmpty()
            if (!clean.matches(Regex("[0-9]{4}")) ||
                appLockPrefs().contains("pin_hash")
            ) {
                false
            } else {
                val saltBytes = ByteArray(16)
                java.security.SecureRandom().nextBytes(saltBytes)
                val salt = saltBytes.joinToString("") {
                    "%02x".format(it)
                }
                appLockPrefs().edit()
                    .putString("pin_salt", salt)
                    .putString(
                        "pin_hash", appLockHash(salt, clean)
                    )
                    .commit()
            }
        } catch (ignored: Throwable) {
            false
        }

        /** PIN sahi hai ya nahi (hash milan). */
        @JavascriptInterface
        fun verifyAppLockPin(pin: String?): Boolean = try {
            val clean = pin?.trim().orEmpty()
            val prefs = appLockPrefs()
            val salt = prefs.getString("pin_salt", null)
            val hash = prefs.getString("pin_hash", null)
            if (salt == null || hash == null) {
                false
            } else {
                java.security.MessageDigest.isEqual(
                    appLockHash(salt, clean)
                        .toByteArray(Charsets.UTF_8),
                    hash.toByteArray(Charsets.UTF_8)
                )
            }
        } catch (ignored: Throwable) {
            false
        }

        /** Sahi PIN par hi lock band hoga. */
        @JavascriptInterface
        fun disableAppLock(pin: String?): Boolean = try {
            if (!verifyAppLockPin(pin)) {
                false
            } else {
                appLockPrefs().edit().clear().commit()
            }
        } catch (ignored: Throwable) {
            false
        }

        /**
         * Jenna khud pehle message kare ya nahi — Settings
         * wala dabana. Band karte hi pehle-message band,
         * chalu karte hi ghante wali jaanch pakki.
         */
        @JavascriptInterface
        fun proactiveEnabled(): Boolean = try {
            AssistantApp.from(this@JennaActivity)
                .settings.proactiveMessagesEnabled
        } catch (ignored: Throwable) {
            true
        }

        @JavascriptInterface
        fun setProactiveEnabled(enabled: Boolean) {
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.proactiveMessagesEnabled = enabled
                if (enabled) {
                    ProactiveMessages.schedule(this@JennaActivity)
                }
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Powers wala "Voice" dabana: on ho toh Jenna ka
         * jawab awaaz me bhi sunta hai (asal voiceReply
         * setting). Pehle switch sirf rang badalta tha.
         */
        @JavascriptInterface
        fun voiceReply(): Boolean = try {
            AssistantApp.from(this@JennaActivity)
                .settings.voiceReply
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun setVoiceReply(enabled: Boolean) {
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.voiceReply = enabled
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Settings wala "Google Gemini" row: asal haalat
         * (provider ka naam + key hai ya nahi). Key ki
         * value page ko kabhi wapas nahi jati.
         */
        @JavascriptInterface
        fun geminiState(): String = try {
            val settings = AssistantApp.from(this@JennaActivity).settings
            val kind = settings.providerKind()
            JSONObject()
                .put("provider", kind.label)
                .put(
                    "isGemini",
                    kind == com.radhe.assistant.providers
                        .ProviderKind.GEMINI
                )
                .put("keySet", settings.apiKey.isNotBlank())
                .put("model", settings.model)
                .toString()
        } catch (ignored: Throwable) {
            "{\"provider\":\"\",\"isGemini\":false," +
                "\"keySet\":false,\"model\":\"\"}"
        }

        /**
         * User khud Settings me apni Gemini key paste karke
         * Save dabaye tabhi yeh chalta hai — wahi uska
         * provider chunav hai. Khaali key par kuch nahi
         * badalta (purani stored setting surakshit).
         * Key seedha Keystore tijori me jati hai; yahan
         * kahin likhi/log nahi hoti.
         */
        @JavascriptInterface
        fun saveGeminiKey(key: String?): Boolean {
            return try {
                val clean = com.radhe.assistant.core
                    .SecretClean.clean(key.orEmpty())
                if (clean.isBlank()) return false
                val settings =
                    AssistantApp.from(this@JennaActivity).settings
                val profile = com.radhe.assistant.providers
                    .ProviderProfiles.all.firstOrNull {
                        it.kind == com.radhe.assistant.providers
                            .ProviderKind.GEMINI
                    } ?: return false
                // Pehle key tijori me pakki, phir provider
                // badlo. Pehle ulta tha: key save fail ho
                // toh provider Gemini ho jata tha par purani
                // (dusre provider ki) key wahi rehti thi —
                // "key daali, fark nahi pada" wali haalat.
                if (!settings.saveApiKey(clean)) return false
                settings.providerUrl = profile.baseUrl
                // Dusre provider ka gemini-naam wala model
                // (jaise "...:free" pichla hissa) Google par
                // nahi chalta — saaf naam hi rakho, warna
                // taiyaar model. User ka saaf chuna Gemini
                // model waisa hi rehta hai.
                val currentModel = settings.model.trim()
                    .removePrefix("models/")
                val cleanModel = currentModel
                    .substringBefore(':').trim()
                if (!cleanModel.startsWith(
                        "gemini", ignoreCase = true
                    ) || cleanModel.any { it.isWhitespace() }
                ) {
                    settings.model = profile.exampleModel
                } else if (cleanModel != settings.model) {
                    settings.model = cleanModel
                }
                settings.providerKindId = profile.kind.id
                true
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * Feed/Ideas ka asal data (cache se turant).
         * Khabar AI/Android/BGMI/Hermes ki asal khabar hai,
         * ideas goal/khabar/roz ke sujhav se bante hain.
         */
        @JavascriptInterface
        fun feedData(): String = try {
            FeedEngine.cachedJson(this@JennaActivity)
        } catch (ignored: Throwable) {
            "{\"items\":[],\"ideas\":[],\"brief\":{}}"
        }

        /**
         * Feed taaza karo: purana (6 ghante se zyada) ho
         * toh peeche nayi khabar laakar page ko bhej do.
         * Saath me 6 ghante wala peeche ka kaam bhi pakka.
         */
        @JavascriptInterface
        fun refreshFeed() {
            try {
                FeedEngine.schedule(this@JennaActivity)
                if (!FeedEngine.isStale(this@JennaActivity)) {
                    return
                }
                scope.launch {
                    try {
                        val json = FeedEngine.refresh(
                            this@JennaActivity
                        )
                        val quoted = JSONObject.quote(json)
                        runOnUiThread {
                            try {
                                web?.evaluateJavascript(
                                    "window.__jennaFeed && " +
                                        "window.__jennaFeed($quoted)",
                                    null
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    } catch (ignored: Throwable) {
                        // Khabar na aaye toh cache wali asal
                        // khabar page par pehle se hai.
                    }
                }
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Library ki asal suchi (JSON): sirf Jenna ki
         * banayi/save ki hui workspace file — naam,
         * tarah, size, tareekh, document preview.
         * Phone ki saari file kabhi nahi.
         */
        @JavascriptInterface
        fun libraryFiles(): String = try {
            LibraryFiles.listJson(this@JennaActivity)
        } catch (ignored: Throwable) {
            "[]"
        }

        /** Document ka asal text; text na ho toh khaali. */
        @JavascriptInterface
        fun libraryFileText(path: String?): String = try {
            LibraryFiles.text(this@JennaActivity, path)
        } catch (ignored: Throwable) {
            ""
        }

        /** Photo chhoti karke data URI me (tile/viewer). */
        @JavascriptInterface
        fun libraryImage(path: String?, maxDim: Int): String = try {
            LibraryFiles.imageDataUri(this@JennaActivity, path, maxDim)
        } catch (ignored: Throwable) {
            ""
        }

        /** Awaaz file data URI me, page ke andar bajne ke liye. */
        @JavascriptInterface
        fun libraryAudio(path: String?): String = try {
            LibraryFiles.audioDataUri(this@JennaActivity, path)
        } catch (ignored: Throwable) {
            ""
        }

        /**
         * Video asal player me kholo. Sirf workspace ke
         * andar ki file; VideoActivity apni jaanch
         * khud bhi karta hai.
         */
        @JavascriptInterface
        fun openLibraryVideo(path: String?): Boolean {
            return try {
                val file = LibraryFiles.resolve(this@JennaActivity, path)
                    ?: return false
                if (!file.path.contains(
                        java.io.File.separator + "videos" +
                            java.io.File.separator
                    )
                ) {
                    return false
                }
                val intent = Intent(
                    this@JennaActivity, VideoActivity::class.java
                ).putExtra(VideoActivity.EXTRA_FILE_NAME, file.name)
                runOnUiThread {
                    try { startActivity(intent) } catch (ignored: Throwable) {}
                }
                true
            } catch (ignored: Throwable) {
                false
            }
        }

        // ---- Goals / Memory / Phone status: asal data ----
        // Pehle yeh page namuna data dikhate the (nakli %,
        // nakli yaadein, battery hamesha 78%). Ab bridge ho
        // toh asal store; bina bridge wala design namuna
        // waisa ka waisa rehta hai.

        private fun goalsJson(): String {
            val arr = JSONArray()
            for (goal in com.radhe.assistant.goals.GoalStore
                .load(this@JennaActivity)) {
                arr.put(JSONObject()
                    .put("id", goal.id.toString())
                    .put("title", goal.title)
                    .put("detail", goal.detail)
                    .put("done", goal.done)
                    .put("progress",
                        if (goal.done) 100 else goal.progress)
                    .put("lastNote", goal.notes.lastOrNull() ?: ""))
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun goalsData(): String = try {
            goalsJson()
        } catch (ignored: Throwable) {
            "[]"
        }

        @JavascriptInterface
        fun addGoal(title: String?, detail: String?): String {
            return try {
                val cleanTitle = title.orEmpty().trim()
                val cleanDetail = detail.orEmpty().trim()
                if (cleanTitle.isBlank() ||
                    com.radhe.assistant.core.SecretGuard
                        .looksSecret(cleanTitle + " " + cleanDetail)
                ) {
                    ""
                } else if (com.radhe.assistant.goals.GoalStore.add(
                        this@JennaActivity, cleanTitle, cleanDetail
                    ) == null
                ) {
                    ""
                } else {
                    goalsJson()
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun setGoalProgress(id: String?, pct: Int): String {
            return try {
                val goalId = id?.trim()?.toLongOrNull() ?: return ""
                if (com.radhe.assistant.goals.GoalStore.setProgress(
                        this@JennaActivity, goalId, pct
                    ) == null
                ) {
                    ""
                } else {
                    goalsJson()
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        private fun memoryJson(): String {
            val memory = AssistantApp.from(this@JennaActivity).memory
            val arr = JSONArray()
            for ((kind, notes) in listOf(
                com.radhe.assistant.memory.MemoryFiles.KIND_USER to
                    memory.notes(
                        com.radhe.assistant.memory.MemoryFiles.KIND_USER),
                com.radhe.assistant.memory.MemoryFiles.KIND_MEMORY to
                    memory.notes(
                        com.radhe.assistant.memory.MemoryFiles.KIND_MEMORY)
            )) {
                for (note in notes) {
                    arr.put(JSONObject()
                        .put("kind", kind).put("text", note))
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun memoryData(): String = try {
            memoryJson()
        } catch (ignored: Throwable) {
            "[]"
        }

        @JavascriptInterface
        fun addMemory(text: String?): String {
            return try {
                val result = AssistantApp.from(this@JennaActivity)
                    .memory.appendNote(
                        com.radhe.assistant.memory.MemoryFiles
                            .KIND_MEMORY,
                        text.orEmpty()
                    )
                if (result == "Yaad me rakh liya." ||
                    result == "Yeh baat pehle se yaad me hai."
                ) {
                    memoryJson()
                } else {
                    ""
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun deleteMemory(kind: String?, text: String?): String {
            return try {
                val cleanKind = if (kind ==
                    com.radhe.assistant.memory.MemoryFiles.KIND_USER
                ) {
                    com.radhe.assistant.memory.MemoryFiles.KIND_USER
                } else {
                    com.radhe.assistant.memory.MemoryFiles.KIND_MEMORY
                }
                if (AssistantApp.from(this@JennaActivity).memory
                        .removeNote(cleanKind, text.orEmpty())
                ) {
                    memoryJson()
                } else {
                    ""
                }
            } catch (ignored: Throwable) {
                ""
            }
        }

        /**
         * Asal phone haalat JSON me: battery %, charge,
         * storage, RAM, network tarah, system saver.
         * Operator/signal ke liye telephony anumati chahiye,
         * woh andaza nahi lagaya jata.
         */
        @JavascriptInterface
        fun phoneStatus(): String = try {
            val ctx = this@JennaActivity
            val intent = ctx.registerReceiver(
                null,
                android.content.IntentFilter(
                    android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            val level = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(
                android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val battery = if (level >= 0 && scale > 0) {
                level * 100 / scale
            } else {
                -1
            }
            val charging = status ==
                android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            val stat = android.os.StatFs(ctx.filesDir.absolutePath)
            val storageTotal = stat.totalBytes
            val storageUsed = storageTotal - stat.availableBytes
            val am = ctx.getSystemService(
                android.content.Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val cm = ctx.getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            val caps = try {
                cm?.getNetworkCapabilities(cm.activeNetwork)
            } catch (ignored: Throwable) {
                null
            }
            val network = when {
                caps == null -> "Offline"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_WIFI) ->
                    "Wi-Fi"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    "Mobile data"
                caps.hasTransport(
                    android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
                    "Ethernet"
                else -> "Connected"
            }
            val pm = ctx.getSystemService(
                android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager
            JSONObject()
                .put("battery", battery)
                .put("charging", charging)
                .put("storageUsed", storageUsed)
                .put("storageTotal", storageTotal)
                .put("ramUsed", memInfo.totalMem - memInfo.availMem)
                .put("ramTotal", memInfo.totalMem)
                .put("network", network)
                .put("systemSaver", pm?.isPowerSaveMode ?: false)
                .toString()
        } catch (ignored: Throwable) {
            "{}"
        }

        @JavascriptInterface
        fun batterySaverOn(): Boolean = try {
            AssistantApp.from(this@JennaActivity).settings.batterySaver
        } catch (ignored: Throwable) {
            false
        }

        @JavascriptInterface
        fun setBatterySaverOn(on: Boolean): Boolean = try {
            AssistantApp.from(this@JennaActivity).settings.batterySaver = on
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    private fun sendLockedInternal(text: String?, imageBase64: String?) {
        run {
            val clean = text?.trim().orEmpty()
            if (clean.isEmpty()) return
            // User ne abhi baat ki — Jenna ka pehle-message
            // iske turant baad nahi jayega.
            try {
                AssistantApp.from(this@JennaActivity)
                    .settings.lastUserChatAt =
                    System.currentTimeMillis()
            } catch (ignored: Throwable) {
            }
            val generation = turnGeneration.incrementAndGet()
            turnJob?.cancel()
            // Naya message = purani awaaz band, baat kat-ti nahi.
            try { VoiceEngine.stop() } catch (ignored: Throwable) {}
            if (clean.length > MAX_MESSAGE_CHARS) {
                jsCall(
                    "__jennaDone",
                    "Message bahut lamba hai — chhota karke bhejo, " +
                        "phir pura jawab dungi.",
                    generation
                )
                return
            }
            turnJob = scope.launch {
                try {
                    val app = AssistantApp.from(this@JennaActivity)
                    val streamed = StringBuilder()
                    var lastPaintAt = 0L
                    // Baaki sab darwazon (cron/Telegram/gateway)
                    // par turn ki samay-seema hai, chat par nahi
                    // thi — atka server "Soch rahi hu" hamesha
                    // latka sakta tha. 20 minute par imaandar ruk.
                    val reply = withTimeoutOrNull(TURN_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            app.agent.reply(
                                clean,
                                imageBase64 = imageBase64,
                                onStatus = { status ->
                                    jsCall("__jennaStatus", status, generation)
                                }
                            ) { piece ->
                                synchronized(streamed) { streamed.append(piece) }
                                val now = System.currentTimeMillis()
                                if (now - lastPaintAt >= 90) {
                                    lastPaintAt = now
                                    val snapshot = synchronized(streamed) {
                                        streamed.toString()
                                    }
                                    if (snapshot.isNotBlank()) {
                                        jsCall("__jennaDelta", snapshot, generation)
                                    }
                                }
                            }
                        }
                    }
                    if (reply == null) {
                        // Aadha jawab bhi wahi aakhri jaal se
                        // guzre — lecture/mood-tag timeout par
                        // bubble me pakka na reh jaye.
                        val partial = JennaPersona.tidyReply(
                            synchronized(streamed) {
                                streamed.toString()
                            }.trim(),
                            JennaPersona.isCasualAsk(clean),
                            clean
                        )
                        jsCall(
                            "__jennaDone",
                            if (partial.isBlank()) {
                                "Jawab me bahut der ho gayi, isliye " +
                                    "ruk gayi. Dobara bolo, phir " +
                                    "try karti hu."
                            } else {
                                partial + "\n\n(Jawab me bahut der " +
                                    "ho gayi, isliye yahi ruk gayi. " +
                                    "\u2018Aage badho\u2019 bolo toh " +
                                    "wahi se jaari karungi.)"
                            },
                            generation
                        )
                        return@launch
                    }
                    jsCall("__jennaDone", reply, generation)
                    try {
                        if (generation == turnGeneration.get() &&
                            resumed && app.settings.voiceReply
                        ) {
                            VoiceEngine.speak(this@JennaActivity, reply)
                            // Avatar ke honth awaaz jitni der
                            // hilein — mismatch nahi.
                            jsCall(
                                "__jennaSpeaking",
                                VoiceEngine.estimateSpeakMs(reply)
                                    .toString(),
                                generation
                            )
                            jsCall(
                                "__jennaMood",
                                app.settings.jennaMood,
                                generation
                            )
                        }
                    } catch (ignored: Throwable) {
                    }
                } catch (error: CancellationException) {
                    // Naya message aane par purana turn chup rahega —
                    // "(roka gaya)" naye turn ki kataar hata deta tha.
                    jsCall("__jennaDone", "(roka gaya)", generation)
                } catch (error: Throwable) {
                    // Asal wajah record me rehti hai (agle
                    // khulne par crash note), par chat me
                    // galti bhi Jenna ki boli me — HTTP code
                    // ya angrezi network line kabhi nahi.
                    CrashRecorder.record(this@JennaActivity, "JennaBridge.send", error)
                    // Wajah ke hisaab se alag saaf line
                    // (JennaPersona.errorLine) — galat key,
                    // model na milna, server gadbad, net,
                    // bheed sab alag; wahi ek line dohraai
                    // nahi jayegi (screenshot 2026-12-15).
                    val line = JennaPersona.errorLine(error.message)
                    jsCall("__jennaDone", line, generation)
                }
            }
        }
    }

    companion object {
        // Ek message ki seema: isse lamba paste model kharcha aur
        // yaad dono phula deta hai; imaandar wajah ke saath mana.
        private const val MAX_MESSAGE_CHARS = 20_000
        private const val MAX_PAINT_CHARS = 100_000
        // Chat turn ki seema: baaki darwaze 10 minute par
        // rukte hain; saamne baithe user ke liye 20 minute.
        private const val TURN_TIMEOUT_MS = 20 * 60_000L
        private const val REQUEST_SPEECH = 93
        private const val REQUEST_SCREEN = 94

        // Peeche wala kadam: "1" = kuch band hua ya lock khula
        // hai (app saamne rahe), "0" = kuch khula nahi tha.
        private const val BACK_JS =
            "(function(){try{" +
                "if(document.querySelector('.lockoverlay.open'))return '1';" +
                "var menus=document.querySelectorAll(" +
                "'.menu.open,.attachmenu.open,.photopick.open');" +
                "if(menus.length){menus.forEach(function(m){" +
                "m.classList.remove('open');" +
                "m.setAttribute('aria-hidden','true');});return '1';}" +
                "var els=document.querySelectorAll(" +
                "'.searchpage.open,.libviewer.open,.spaceoverlay.open," +
                ".spacepage.open,.settings.open,.powers.open," +
                ".voicepage.open,.memorypage.open,.connectorspage.open," +
                ".skillspage.open,.accountpage.open,.feedpage.open," +
                ".blankpage.open');" +
                "if(!els.length)return '0';" +
                "var el=els[els.length-1];" +
                "el.classList.remove('open');" +
                "el.setAttribute('aria-hidden','true');" +
                "if(el.classList.contains('feedpage')||" +
                "el.classList.contains('blankpage')){" +
                "document.querySelectorAll('.bottomtab').forEach(" +
                "function(t){t.classList.toggle('selected'," +
                "t.getAttribute('data-tab')==='main');});}" +
                "return '1';}catch(e){return '0';}})()"
    }
}
