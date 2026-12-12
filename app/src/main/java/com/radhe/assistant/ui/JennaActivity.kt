package com.radhe.assistant.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.voice.VoiceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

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
    private var web: WebView? = null
    private val approvalUi = ApprovalUi(this)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val view = WebView(this).apply {
                setBackgroundColor(Color.BLACK)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    // Bahari link app ke andar nahi khulega.
                    override fun shouldOverrideUrlLoading(
                        view: WebView?, url: String?
                    ): Boolean = url != null && !url.startsWith("file:///android_asset/")
                }
                addJavascriptInterface(Bridge(), "JennaBridge")
                loadUrl("file:///android_asset/jenna/index.html")
            }
            web = view
            setContentView(view)
            // Peeche ka kaam (cron, gateway, heartbeat) zinda rahe.
            try {
                AssistantService.start(this)
            } catch (error: Throwable) {
                CrashRecorder.record(this, "AssistantService.start", error)
            }
            askNotificationPermissionOnce()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "JennaActivity.onCreate", error)
        }
    }

    override fun onResume() {
        super.onResume()
        try { approvalUi.attach() } catch (ignored: Throwable) {}
        try { web?.onResume() } catch (ignored: Throwable) {}
    }

    override fun onPause() {
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        try { web?.onPause() } catch (ignored: Throwable) {}
        super.onPause()
    }

    override fun onDestroy() {
        try { approvalUi.detach() } catch (ignored: Throwable) {}
        turnJob?.cancel()
        scope.cancel()
        try { web?.destroy() } catch (ignored: Throwable) {}
        web = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Peeche dabane par app band nahi — HTML ko Escape bhejo,
        // khula page/menu band ho jayega.
        try {
            web?.evaluateJavascript(
                "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}))",
                null
            )
        } catch (ignored: Throwable) {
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

    private fun jsCall(fn: String, text: String) {
        val quoted = JSONObject.quote(text)
        runOnUiThread {
            try {
                web?.evaluateJavascript("window.$fn && window.$fn($quoted)", null)
            } catch (ignored: Throwable) {
            }
        }
    }

    inner class Bridge {
        /** Shizuku app phone me hai ya nahi — asal haalat. */
        @JavascriptInterface
        fun shizukuInstalled(): Boolean = try {
            packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (ignored: Throwable) {
            false
        }

        /** Shizuku app kholo (chalu karne ke liye). */
        @JavascriptInterface
        fun openShizuku(): Boolean {
            return try {
            val intent = packageManager.getLaunchIntentForPackage(
                "moe.shizuku.privileged.api"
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
        fun send(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            turnJob?.cancel()
            turnJob = scope.launch {
                try {
                    val app = AssistantApp.from(this@JennaActivity)
                    val streamed = StringBuilder()
                    var lastPaintAt = 0L
                    val reply = withContext(Dispatchers.IO) {
                        app.agent.reply(
                            clean,
                            onStatus = { status -> jsCall("__jennaStatus", status) }
                        ) { piece ->
                            synchronized(streamed) { streamed.append(piece) }
                            val now = System.currentTimeMillis()
                            if (now - lastPaintAt >= 90) {
                                lastPaintAt = now
                                val snapshot = synchronized(streamed) {
                                    streamed.toString()
                                }
                                if (snapshot.isNotBlank()) {
                                    jsCall("__jennaDelta", snapshot)
                                }
                            }
                        }
                    }
                    jsCall("__jennaDone", reply)
                    try {
                        if (app.settings.voiceReply) {
                            VoiceEngine.speak(this@JennaActivity, reply)
                        }
                    } catch (ignored: Throwable) {
                    }
                } catch (error: CancellationException) {
                    jsCall("__jennaDone", "(roka gaya)")
                } catch (error: Throwable) {
                    CrashRecorder.record(this@JennaActivity, "JennaBridge.send", error)
                    jsCall(
                        "__jennaDone",
                        "Jawab nahi aaya — " +
                            (error.message ?: error.javaClass.simpleName) +
                            " Dobara bolo, phir try karti hu."
                    )
                }
            }
        }
    }
}
