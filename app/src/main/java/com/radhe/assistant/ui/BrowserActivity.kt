package com.radhe.assistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.UrlGuard
import com.radhe.assistant.tools.BrowserBridge

/**
 * Phase 7: app ke andar wala browser — dikhai dene wali screen.
 * Agent browser_open se yaha page kholta hai, browser_read/
 * click/type se kaam karta hai. User kabhi bhi BAND dabakar
 * chat par wapas aa sakta hai; peeche ka koi chhupa browser
 * nahi hai.
 */
class BrowserActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    private var webView: WebView? = null
    private lateinit var addressView: TextView


    /**
     * Tala laga ho toh page/bridge/resume kuch nahi
     * chalega — PIN wali screen par jao aur band ho
     * jao. Central guard resume par hai, par woh
     * onCreate ke load aur onResume ke bridge ke
     * BAAD aata tha: page ka JS/network/beacon PIN
     * se pehle chal jata tha.
     */
    private fun redirectIfLocked(): Boolean {
        val locked = try {
            AppLock.isLocked(this)
        } catch (ignored: Throwable) {
            true
        }
        if (!locked) return false
        try {
            webView?.onPause()
        } catch (ignored: Throwable) {
        }
        try {
            webView?.stopLoading()
        } catch (ignored: Throwable) {
        }
        try {
            startActivity(
                Intent(this, JennaActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
            )
        } catch (ignored: Throwable) {
        }
        finish()
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onResume() {
        super.onResume()
        if (redirectIfLocked()) return
        approvalUi.attach()
        // Dikhai dene wali screen hi bridge se bandhi ho.
        // Upar wali copy band hone par neeche wali screen
        // phir saamne aati thi, par bridge detach ho chuka
        // hota tha — page dikhta, agent use padh/click
        // nahi sakta tha aur browser_close bhi bekaar tha.
        // Pata/naam bhi isi page se taaza karo; anumati
        // (approvedHost) yaha wapas nahi banti, woh sirf
        // browser_open ki haan se banti hai.
        try {
            webView?.let { view ->
                BrowserBridge.attach(view)
                currentInstance = java.lang.ref.WeakReference(this)
                BrowserBridge.onPageStarted(view.url ?: "")
                BrowserBridge.noteTitle(view.title ?: "")
            }
        } catch (ignored: Throwable) {
        }
        try {
            webView?.onResume()
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        approvalUi.detach()
        // Screen peeche jaye toh page ke JS/timer bhi rukein —
        // dikhai dene wala browser peeche chup-chaap nahi chalega.
        try {
            webView?.onPause()
        } catch (ignored: Throwable) {
        }
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectIfLocked()) return
        try {
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Theme.background)
            }

            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Theme.surface)
                setPadding(24, 16, 24, 16)
            }
            addressView = TextView(this).apply {
                text = "Browser"
                textSize = 13f
                setTextColor(Theme.textPrimary)
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            bar.addView(addressView)
            bar.addView(Button(this).apply {
                text = "PEECHE"
                setOnClickListener {
                    try {
                        val view = webView
                        if (view != null && view.canGoBack()) view.goBack()
                    } catch (ignored: Throwable) {
                    }
                }
            })
            bar.addView(Button(this).apply {
                text = "BAND"
                setOnClickListener { finish() }
            })
            root.addView(bar)

            val view = WebView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                // File access band — page app ki files nahi padh sakta.
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                @Suppress("DEPRECATION")
                settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                settings.allowUniversalAccessFromFileURLs = false
                // https page ke andar http tukde, apne aap khulne
                // wali khidkiyaan aur jagah (location) — sab band.
                // Camera/mic/file chunav ke liye WebChromeClient me
                // koi handler hi nahi hai, woh bhi band hi rehte hain.
                settings.mixedContentMode =
                    WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.setSupportMultipleWindows(false)
                settings.setGeolocationEnabled(false)
                settings.safeBrowsingEnabled = true
                webChromeClient = object : WebChromeClient() {
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        try {
                            val url = view?.url ?: ""
                            // Host pehle: lamba title host
                            // ko patti se bahar dhakel deta
                            // tha — asal manzil dikhni
                            // chahiye, title baad me kate.
                            val host = try {
                                Uri.parse(url).host.orEmpty()
                            } catch (ignored: Throwable) {
                                ""
                            }
                            // §488: patti ke liye title/url
                            // kata hua — bada title main
                            // thread par nakal+measure
                            // karata tha, dikhta ellipsize
                            // se kata hi tha. currentUrl
                            // (host jaanch) achhuta hai.
                            addressView.text = listOf(
                                host.ifBlank {
                                    com.radhe.assistant.core
                                        .BoundedRead.takeSafe(
                                            url, 300
                                        )
                                },
                                com.radhe.assistant.core
                                    .BoundedRead.takeSafe(
                                        title ?: "", 200
                                    )
                            ).filter { it.isNotBlank() }
                                .joinToString(" — ")
                            // Naam load pura hone se pehle bhi aa
                            // jata hai — use load-pura manne se
                            // browser_open aadhe page par laut
                            // aata tha. Sirf naam rakho.
                            BrowserBridge.noteTitle(title ?: "")
                        } catch (ignored: Throwable) {
                        }
                    }
                }
                webViewClient = object : WebViewClient() {
                    // Page ke tukde (tasveer/script/fetch/beacon)
                    // navigation jaal se nahi guzarte — public page
                    // chup-chaap router/local seva par GET/POST
                    // bhej sakta tha, aur naam wala pata judte
                    // samay private par ghum sakta tha. Har http/
                    // https tukda yaha jaancha jata hai: anumati
                    // wala host chhod kar private manzil band.
                    // (WebSocket is jaal se bahar hai; naam-judav
                    // ke beech ka pal bhi — imaandar seema.)
                    private val hostVerdict =
                        java.util.concurrent.ConcurrentHashMap<String, Boolean>()

                    // Renderer mare (atka javascript_run
                    // terminate kare, ya system maar de) toh
                    // handler na ho toh poori app process gir
                    // sakti hai. Mara WebView dobara kaam ka
                    // nahi — bridge chhodo, view mitao, screen
                    // band karke Jenna par wapas (woh apna
                    // page taaza banayegi). Design waisa hi.
                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        try {
                            val dead = webView
                            webView = null
                            if (dead != null) {
                                try {
                                    BrowserBridge.detach(dead)
                                } catch (ignored: Throwable) {
                                }
                                try {
                                    (dead.parent as? ViewGroup)
                                        ?.removeView(dead)
                                } catch (ignored: Throwable) {
                                }
                                try {
                                    dead.destroy()
                                } catch (ignored: Throwable) {
                                }
                            }
                        } catch (ignored: Throwable) {
                        }
                        try {
                            finish()
                        } catch (ignored: Throwable) {
                        }
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        return try {
                            val uri = request?.url ?: return null
                            val scheme = uri.scheme?.lowercase()
                            if (scheme != "http" && scheme != "https") {
                                return null
                            }
                            val host = uri.host?.lowercase()
                                ?.trimEnd('.').orEmpty()
                            // Chhoot sirf tab jab page asal me
                            // anumati wale host par hai (tukde
                            // usi ke hain), ya asal page khud
                            // pending host par ja raha hai
                            // (agent ka kholna). Purana public
                            // page pending host par fetch karke
                            // chhoot nahi utha sakta.
                            val pageHost = UrlGuard.parseHttp(
                                BrowserBridge.currentUrl
                            )?.host?.lowercase()
                                ?.trimEnd('.').orEmpty()
                            // Chhoot sirf us host ko jo
                            // dabbe me dikha tha: seedha
                            // local pata, ya public naam jo
                            // asal me public resolve ho.
                            // Public naam ke peeche local
                            // pata (rebinding) chhoot nahi
                            // payega — dabbe me LOCAL
                            // chetaavni aayi hi nahi thi.
                            // §401: origin pin — wahi host
                            // dusra port/scheme alag seva
                            // hai, chhoot nahi payegi.
                            val reqOrigin = BrowserBridge
                                .originOf(uri.toString())
                            val exempt = host.isNotEmpty() &&
                                ((host == BrowserBridge
                                    .approvedHost &&
                                    pageHost == host &&
                                    (BrowserBridge
                                        .approvedOrigin
                                        .isBlank() ||
                                        reqOrigin ==
                                        BrowserBridge
                                            .approvedOrigin)) ||
                                    (request.isForMainFrame &&
                                        host == BrowserBridge
                                            .pendingHost &&
                                        (BrowserBridge
                                            .pendingOrigin
                                            .isBlank() ||
                                            reqOrigin ==
                                            BrowserBridge
                                                .pendingOrigin))) &&
                                (UrlGuard
                                    .isLiteralPrivateHost(host) ||
                                    !UrlGuard
                                        .resolvesToPrivate(host))
                            if (host.isEmpty() || exempt) {
                                return null
                            }
                            // Map seema-band: page hazaaron alag
                            // host ke tukde mangwa kar map ko
                            // bina seema phula sakta tha. Seema
                            // par saaf karke phir gin lo — faisla
                            // wahi banta hai, sirf dobara jaanch.
                            if (hostVerdict.size > 1024) {
                                hostVerdict.clear()
                            }
                            // §401: sirf blocked=true cache
                            // hoga. Public faisla hamesha
                            // bandh jata tha — baad me wahi
                            // naam private pate par ghum
                            // jaye (rebinding) toh bina
                            // jaanch nikal jata tha.
                            val blocked = hostVerdict[host]
                                ?: UrlGuard.isPrivateHost(host)
                                    .also { verdict ->
                                        if (verdict) {
                                            hostVerdict[host] =
                                                true
                                        }
                                    }
                            if (!blocked) {
                                null
                            } else {
                                WebResourceResponse(
                                    "text/plain", "utf-8", 403,
                                    "Blocked", emptyMap(),
                                    java.io.ByteArrayInputStream(
                                        ByteArray(0)
                                    )
                                )
                            }
                        } catch (ignored: Throwable) {
                            null
                        }
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        try {
                            // Redirect/JS se aayi manzil
                            // shouldOverrideUrlLoading se bach
                            // sakti hai — yaha dusra jaal: anumati
                            // wala host chhod kar local pata load
                            // hi nahi hoga.
                            val parsed = UrlGuard.parseHttp(url ?: "")
                            val host = parsed?.host?.lowercase()
                                ?.trimEnd('.').orEmpty()
                            val pageOrigin = BrowserBridge
                                .originOf(url ?: "")
                            val originApproved =
                                (host == BrowserBridge
                                    .approvedHost &&
                                    (BrowserBridge
                                        .approvedOrigin
                                        .isBlank() ||
                                        pageOrigin ==
                                        BrowserBridge
                                            .approvedOrigin)) ||
                                    (host == BrowserBridge
                                        .pendingHost &&
                                        (BrowserBridge
                                            .pendingOrigin
                                            .isBlank() ||
                                            pageOrigin ==
                                            BrowserBridge
                                                .pendingOrigin))
                            if (host.isNotEmpty() &&
                                UrlGuard.isLiteralPrivateHost(host) &&
                                !originApproved
                            ) {
                                view?.stopLoading()
                                addressView.text =
                                    "Roka gaya: page local pate " +
                                        "($host) par ja raha tha"
                                BrowserBridge.onNavigationBlocked(url ?: "")
                                return
                            }
                            // Page asal me kisi aur host par
                            // gaya toh purani local anumati
                            // khatam — woh whitelist bankar
                            // peeche nahi rahegi. http/https
                            // ke alawa wala page (data: aadi)
                            // bhi anumati saaf karta hai.
                            if (parsed != null) {
                                BrowserBridge.notePageHost(
                                    host, pageOrigin
                                )
                            } else if (!url.isNullOrBlank() &&
                                url != "about:blank"
                            ) {
                                BrowserBridge.clearApprovedHost()
                            }
                            addressView.text =
                                com.radhe.assistant.core
                                    .BoundedRead.takeSafe(
                                        url ?: "", 300
                                    )
                            BrowserBridge.onPageStarted(url ?: "")
                        } catch (ignored: Throwable) {
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        try {
                            BrowserBridge.onPageFinished(url ?: "", view?.title ?: "")
                        } catch (ignored: Throwable) {
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        try {
                            // Sirf asal page ki galti par load khatm maano,
                            // chhoti tasveer/script ki galti par nahi.
                            if (request?.isForMainFrame == true) {
                                BrowserBridge.onPageFinished(
                                    request.url?.toString() ?: "",
                                    view?.title ?: ""
                                )
                            }
                        } catch (ignored: Throwable) {
                        }
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        // Sirf http/https browser ke andar; baaki
                        // (tel:, whatsapp: aadi) bahar ki app ko —
                        // woh bhi sirf user ke tap par, apne aap nahi.
                        val uri: Uri = request?.url ?: return true
                        val scheme = uri.scheme?.lowercase() ?: return true
                        if (scheme == "http" || scheme == "https") {
                            val host = uri.host?.lowercase()
                                ?.trimEnd('.').orEmpty()
                            // Userinfo jaal ("https://asli@bura") aur
                            // bina host wala pata browser ke andar
                            // kabhi nahi khulega.
                            if (host.isEmpty() || uri.userInfo != null) {
                                addressView.text =
                                    "Roka gaya: pata sahi nahi lagta"
                                return true
                            }
                            // Page ghuma kar local/ghar ke pate
                            // (router, 127.0.0.1, .local) par nahi
                            // ja sakta. Local pata sirf tab, jab
                            // user ne browser_open ke dabbe me wahi
                            // host dekh kar haan kahi ho — aur tab
                            // bhi sirf usi host ke andar ghumna hai.
                            // Pending host yaha chhoot nahi deta:
                            // agent ka loadUrl is raaste se aata
                            // hi nahi, page ka JS/tap hi aata hai —
                            // purana page pending local pate par
                            // khud ghum kar anumati nahi utha sakta.
                            val navOrigin = BrowserBridge
                                .originOf(uri.toString())
                            if (UrlGuard.isLiteralPrivateHost(host) &&
                                !(host == BrowserBridge
                                    .approvedHost &&
                                    (BrowserBridge
                                        .approvedOrigin
                                        .isBlank() ||
                                        navOrigin ==
                                        BrowserBridge
                                            .approvedOrigin))
                            ) {
                                addressView.text =
                                    "Roka gaya: page local pate " +
                                        "($host) par ja raha tha"
                                return true
                            }
                            return false
                        }
                        // Sirf jaani-pehchani scheme bahar
                        // jayegi — file/content/intent
                        // jaisi scheme page ke tap se
                        // dusri app ko nahi milegi.
                        if (request.hasGesture() &&
                            scheme in setOf(
                                "tel", "sms", "smsto", "mailto",
                                "market", "whatsapp", "geo",
                                "upi", "paytmmp", "phonepe",
                                "gpay", "tez"
                            )
                        ) {
                            // Paise/sandesh wali scheme page
                            // ke tap se seedha bahar nahi
                            // jayegi: pehle dabba scheme +
                            // asal manzil dikhayega, user
                            // haan kahe tabhi khulega.
                            // tel/market/geo/mailto waisa hi.
                            if (scheme in setOf(
                                    "upi", "paytmmp", "phonepe",
                                    "gpay", "tez", "whatsapp",
                                    "sms", "smsto"
                                )
                            ) {
                                try {
                                    if (!AppLock.isLocked(
                                            this@BrowserActivity
                                        ) && !isFinishing &&
                                        !isDestroyed
                                    ) {
                                        val uriText =
                                            uri.toString()
                                        val builder =
                                            android.app.AlertDialog
                                                .Builder(
                                                    this@BrowserActivity
                                                )
                                        if (uriText.length > 300) {
                                            // Dabba sirf 300
                                            // akshar dikha
                                            // sakta tha, par
                                            // khulta poora
                                            // pata tha — paise
                                            // lene wala/rakam
                                            // 300 ke baad chhup
                                            // sakta tha. Poora
                                            // na dikhe toh
                                            // kholne ka vikalp
                                            // hi nahi.
                                            builder
                                                .setTitle(
                                                    "Link not opened"
                                                )
                                                .setMessage(
                                                    scheme +
                                                        " link is " +
                                                        "too long " +
                                                        "to check " +
                                                        "safely (" +
                                                        uriText
                                                            .length +
                                                        " " +
                                                        "characters), " +
                                                        "so it was " +
                                                        "not opened."
                                                )
                                                .setPositiveButton(
                                                    "OK", null
                                                )
                                        } else {
                                            builder
                                                .setTitle(
                                                    "Open in " +
                                                        "another app?"
                                                )
                                                .setMessage(
                                                    scheme +
                                                        ":\n" +
                                                        uriText
                                                )
                                                .setPositiveButton(
                                                    "Open"
                                                ) { _, _ ->
                                                    try {
                                                        if (!AppLock
                                                                .isLocked(
                                                                    this@BrowserActivity
                                                                ) &&
                                                            !isFinishing &&
                                                            !isDestroyed
                                                        ) {
                                                            startActivity(
                                                                Intent(
                                                                    Intent
                                                                        .ACTION_VIEW,
                                                                    uri
                                                                )
                                                            )
                                                        }
                                                    } catch (
                                                        ignored: Throwable
                                                    ) {
                                                    }
                                                }
                                                .setNegativeButton(
                                                    "Cancel", null
                                                )
                                        }
                                        builder.showTapGuarded()
                                    }
                                } catch (ignored: Throwable) {
                                }
                            } else {
                                try {
                                    startActivity(
                                        Intent(Intent.ACTION_VIEW, uri)
                                    )
                                } catch (ignored: Throwable) {
                                }
                            }
                        }
                        return true
                    }
                }
            }
            webView = view
            root.addView(view)
            setContentView(root)

            loadIntentUrl(intent, savedInstanceState)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "BrowserActivity.onCreate", error)
            try {
                finish()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * singleTask: browser pehle se khula ho aur naya
     * browser_open intent aaye (bridge kata ho tabhi
     * intent banta hai) toh nayi copy stack nahi hoti,
     * yahi screen saamne aakar naya pata kholti hai.
     * Pehle onNewIntent tha hi nahi aur standard mode
     * me dusri copy ban jaati thi.
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (redirectIfLocked()) return
        try {
            setIntent(intent)
            loadIntentUrl(intent)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "BrowserActivity.onNewIntent", error)
            try {
                finish()
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            // Is screen par configChanges nahi hai: ghumane /
            // process marne par screen dobara banti hai aur
            // pehle hamesha intent wala pehla pata khul jata
            // tha — user jis page par pahuncha tha (login ke
            // baad wala, form wala) woh kho jata tha. Chalu
            // pata, us samay ka intent pata aur anumati wala
            // host rakho taaki dobara banne par wahi page
            // wapas aaye.
            outState.putString(
                "browser_current_url", webView?.url.orEmpty()
            )
            outState.putString(
                "browser_intent_url",
                intent?.getStringExtra(EXTRA_URL).orEmpty()
            )
            outState.putString(
                "browser_approved_host",
                BrowserBridge.approvedHost.ifBlank {
                    BrowserBridge.pendingHost
                }
            )
            outState.putString(
                "browser_approved_origin",
                BrowserBridge.approvedOrigin.ifBlank {
                    BrowserBridge.pendingOrigin
                }
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Bridge is screen se bandho aur intent wala pata kholo. */
    private fun loadIntentUrl(
        source: Intent?,
        savedState: Bundle? = null
    ) {
        if (redirectIfLocked()) return
        val view = webView ?: return
        BrowserBridge.attach(view)
        currentInstance = java.lang.ref.WeakReference(this)

        val url = source?.getStringExtra(EXTRA_URL).orEmpty()
        // Dobara bani screen (ghumana/process): intent pata
        // wahi hai jo save ke samay tha toh chalu page hi
        // wapas khulega. Intent pata badla hai toh naya
        // browser_open hai — purana page use nahi rokega.
        val savedCurrent =
            savedState?.getString("browser_current_url")
        if (savedState != null && !savedCurrent.isNullOrBlank() &&
            savedState.getString("browser_intent_url") == url
        ) {
            val savedParsed = UrlGuard.parseHttp(savedCurrent)
            if (savedParsed != null) {
                // Anumati sirf usi host ko wapas milegi jise
                // save ke samay mili thi — roka gaya local
                // pata (403 wala) ghumane se anumati nahi
                // utha sakta. Baaki page aam jaal se guzrega.
                val host = savedParsed.host.orEmpty()
                    .lowercase().trimEnd('.')
                val savedOrigin = savedState
                    .getString("browser_approved_origin")
                    .orEmpty()
                val savedApproved = host.isNotEmpty() &&
                    host == savedState
                        .getString("browser_approved_host") &&
                    (savedOrigin.isBlank() ||
                        BrowserBridge.originOf(
                            savedCurrent
                        ) == savedOrigin)
                if (savedApproved) {
                    BrowserBridge.noteApprovedHost(
                        host,
                        BrowserBridge.originOf(savedCurrent)
                    )
                }
                if (UrlGuard.isLiteralPrivateHost(host) &&
                    !savedApproved
                ) {
                    // Bina anumati wala local/uljha pata
                    // dobara banne par bhi nahi khulega.
                    BrowserBridge.clearApprovedHost()
                    addressView.text =
                        "Roka gaya: page local pate " +
                            "($host) par ja raha tha"
                    view.loadUrl("about:blank")
                } else {
                    view.loadUrl(savedCurrent)
                }
            } else {
                // about:blank/data wala page tha — intent
                // wala pehla page wapas zinda nahi hoga.
                view.loadUrl("about:blank")
            }
            return
        }
        val parsed = UrlGuard.parseHttp(url)
        if (parsed != null) {
            val host = parsed.host.orEmpty()
                .lowercase().trimEnd('.')
            val origin = BrowserBridge.originOf(url)
            // Anumati sirf tab, jab intent wala pata
            // browser_open ki pending anumati se
            // bilkul (host + origin) mile. Pehle har
            // intent pata bina shart anumati pa leta
            // tha — bahar ki app intent bhej kar
            // local pate ki anumati bana sakti thi.
            val pendingMatch = host.isNotEmpty() &&
                host == BrowserBridge.pendingHost &&
                BrowserBridge.pendingOrigin.isNotBlank() &&
                origin == BrowserBridge.pendingOrigin
            if (pendingMatch) {
                BrowserBridge.noteApprovedHost(host, origin)
                view.loadUrl(url)
            } else if (UrlGuard.isLiteralPrivateHost(host)) {
                // Bina anumati local/uljha (0x7f000001
                // jaisa) pata khulega hi nahi, aur
                // purani/pending anumati bhi saaf.
                BrowserBridge.clearApprovedHost()
                addressView.text =
                    "Roka gaya: page local pate " +
                        "($host) par ja raha tha"
                view.loadUrl("about:blank")
            } else {
                // Aam public pata bina anumati khulega;
                // purani anumati peeche nahi rahegi.
                BrowserBridge.clearApprovedHost()
                view.loadUrl(url)
            }
        } else {
            view.loadUrl("about:blank")
        }
    }

    override fun onDestroy() {
        try {
            if (currentInstance?.get() === this) {
                currentInstance = null
            }
        } catch (ignored: Throwable) {
        }
        try {
            webView?.let { view ->
                BrowserBridge.detach(view)
                view.stopLoading()
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
            }
        } catch (ignored: Throwable) {
        }
        webView = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        try {
            val view = webView
            if (view != null && view.canGoBack()) {
                view.goBack()
                return
            }
        } catch (ignored: Throwable) {
        }
        super.onBackPressed()
    }

    companion object {
        const val EXTRA_URL = "browser_url"

        /** Khuli browser screen (kamzor pakad — leak nahi). */
        @Volatile
        private var currentInstance:
            java.lang.ref.WeakReference<BrowserActivity>? = null

        /**
         * Usi process ke andar se browser band karo — koi
         * broadcast nahi, isliye bahar ki app isse kabhi
         * nahi bula sakti, har API par surakshit. Browser
         * khula na ho toh kuch nahi hota.
         */
        fun requestClose() {
            try {
                val activity = currentInstance?.get() ?: return
                activity.runOnUiThread {
                    try {
                        activity.finish()
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}
