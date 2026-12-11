package com.radhe.assistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.radhe.assistant.core.CrashRecorder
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

    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                finish()
            } catch (ignored: Throwable) {
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                webChromeClient = object : WebChromeClient() {
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        try {
                            val url = view?.url ?: ""
                            addressView.text = listOf(title ?: "", url)
                                .filter { it.isNotBlank() }.joinToString(" — ")
                            BrowserBridge.onPageFinished(url, title ?: "")
                        } catch (ignored: Throwable) {
                        }
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        try {
                            addressView.text = url ?: ""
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
                        if (scheme == "http" || scheme == "https") return false
                        if (request.hasGesture()) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, uri))
                            } catch (ignored: Throwable) {
                            }
                        }
                        return true
                    }
                }
            }
            webView = view
            root.addView(view)
            setContentView(root)

            BrowserBridge.attach(view)
            registerCloseReceiver()

            val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
            if (url.startsWith("http://") || url.startsWith("https://")) {
                view.loadUrl(url)
            } else {
                view.loadUrl("about:blank")
            }
        } catch (error: Throwable) {
            CrashRecorder.record(this, "BrowserActivity.onCreate", error)
            try {
                finish()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun registerCloseReceiver() {
        try {
            val filter = IntentFilter(ACTION_CLOSE)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(closeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(closeReceiver, filter)
            }
        } catch (ignored: Throwable) {
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(closeReceiver)
        } catch (ignored: Throwable) {
        }
        try {
            webView?.let { view ->
                BrowserBridge.detach(view)
                view.stopLoading()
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
        const val ACTION_CLOSE = "com.radhe.assistant.BROWSER_CLOSE"
    }
}
