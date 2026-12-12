package com.radhe.assistant.tools

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.radhe.assistant.core.UrlGuard
import com.radhe.assistant.ui.BrowserActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Phase 7: app ke andar wala browser.
 *
 * Browser dikhai dene wali screen hai (chhupa hua nahi) — user
 * dekh sakta hai agent kahan gaya, aur khud band bhi kar sakta
 * hai. Tools isi screen se JS ke zariye baat karte hain.
 *
 * Suraksha niyam:
 * - Sirf http/https khulta hai.
 * - Password dabbe me type karna hamesha mana hai.
 * - Form bharna/bhejna anumati se hota hai (browser_type).
 * - Screen band ho toh tools imaandar wajah dete hain, app
 *   kabhi nahi girti. Peeche (cron/Telegram) se browser kholna
 *   Android rok sakta hai — woh bhi wajah me saaf aayega.
 */
object BrowserBridge {

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var webViewRef: WeakReference<WebView>? = null

    @Volatile
    var currentUrl: String = ""
        private set

    @Volatile
    var currentTitle: String = ""
        private set

    @Volatile
    private var loadWaiter: CompletableDeferred<Boolean>? = null

    fun attach(webView: WebView) {
        webViewRef = WeakReference(webView)
    }

    fun detach(webView: WebView) {
        if (webViewRef?.get() === webView) {
            webViewRef = null
            currentUrl = ""
            currentTitle = ""
            loadWaiter?.complete(false)
            loadWaiter = null
        }
    }

    fun onPageStarted(url: String) {
        currentUrl = url
    }

    fun onPageFinished(url: String, title: String) {
        currentUrl = url
        currentTitle = title
        loadWaiter?.complete(true)
        loadWaiter = null
    }

    fun isOpen(): Boolean = webViewRef?.get() != null

    private fun webView(): WebView? = webViewRef?.get()

    /** Agla page load pura hone ka intezaar (seema ke saath). */
    private suspend fun awaitLoad(timeoutMs: Long): Boolean {
        val waiter = CompletableDeferred<Boolean>()
        loadWaiter = waiter
        val ok = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (loadWaiter === waiter) loadWaiter = null
        return ok == true
    }

    /**
     * Browser screen kholo aur page load ka intezaar karo.
     * Screen pehle se khuli ho toh wahi naye pate par jati hai.
     */
    suspend fun open(context: Context, url: String): String {
        val existing = webView()
        if (existing != null) {
            val waiter = CompletableDeferred<Boolean>()
            loadWaiter = waiter
            main.post {
                try {
                    existing.loadUrl(url)
                } catch (ignored: Throwable) {
                    waiter.complete(false)
                }
            }
            withTimeoutOrNull(LOAD_TIMEOUT_MS) { waiter.await() }
            if (loadWaiter === waiter) loadWaiter = null
            return describe()
        }
        val waiter = CompletableDeferred<Boolean>()
        loadWaiter = waiter
        try {
            val intent = Intent(context, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_URL, url)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (error: Throwable) {
            if (loadWaiter === waiter) loadWaiter = null
            return "Browser nahi khula: ${error.message ?: error.javaClass.simpleName}. " +
                "App saamne ho tabhi browser khul sakta hai."
        }
        val loaded = withTimeoutOrNull(LOAD_TIMEOUT_MS) { waiter.await() }
        if (loadWaiter === waiter) loadWaiter = null
        if (!isOpen()) {
            return "Browser screen nahi khuli (Android ne peeche se kholna roka hoga). " +
                "User ko app saamne lane ko kaho."
        }
        return if (loaded == true) describe()
        else "Page load me samay lag raha hai. " + describe() +
            " Thodi der baad browser_read se dekho."
    }

    fun describe(): String =
        "Browser me khula hai: ${currentTitle.ifBlank { "(bina naam)" }} — $currentUrl"

    /**
     * Page me JS chalao, natija text me lo. JS ko hamesha ek
     * string return karni chahiye.
     */
    suspend fun eval(js: String, timeoutMs: Long = EVAL_TIMEOUT_MS): String? {
        val view = webView() ?: return null
        val result = CompletableDeferred<String?>()
        main.post {
            try {
                view.evaluateJavascript(js) { raw ->
                    result.complete(decodeJsString(raw))
                }
            } catch (ignored: Throwable) {
                result.complete(null)
            }
        }
        return withTimeoutOrNull(timeoutMs) { result.await() }
    }

    /** evaluateJavascript natija JSON-uli hui string deta hai. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            JSONObject("{\"v\":$raw}").optString("v")
        } catch (ignored: Throwable) {
            raw.trim('"')
        }
    }

    /** Click ke baad naya page aaye toh uska intezaar karo. */
    suspend fun clickAndWait(js: String): String? {
        val before = currentUrl
        val waiter = CompletableDeferred<Boolean>()
        loadWaiter = waiter
        val clicked = eval(js)
        if (clicked == null || clicked.startsWith("NAHI")) {
            if (loadWaiter === waiter) loadWaiter = null
            return clicked
        }
        // Kuch click page nahi badalte (menu khulna aadi) — chhota intezaar.
        withTimeoutOrNull(CLICK_LOAD_TIMEOUT_MS) { waiter.await() }
        if (loadWaiter === waiter) loadWaiter = null
        return if (currentUrl != before) "$clicked\n" + describe() else clicked
    }

    suspend fun goBack(): String {
        val view = webView() ?: return CLOSED_MSG
        val waiter = CompletableDeferred<Boolean>()
        loadWaiter = waiter
        var moved = false
        val done = CompletableDeferred<Unit>()
        main.post {
            try {
                if (view.canGoBack()) {
                    moved = true
                    view.goBack()
                }
            } catch (ignored: Throwable) {
            }
            done.complete(Unit)
        }
        withTimeoutOrNull(2_000) { done.await() }
        if (!moved) {
            if (loadWaiter === waiter) loadWaiter = null
            return "Peeche koi page nahi hai. " + describe()
        }
        withTimeoutOrNull(LOAD_TIMEOUT_MS) { waiter.await() }
        if (loadWaiter === waiter) loadWaiter = null
        return describe()
    }

    fun close(context: Context): String {
        if (!isOpen()) return CLOSED_MSG
        try {
            context.sendBroadcast(
                Intent(BrowserActivity.ACTION_CLOSE).setPackage(context.packageName)
            )
        } catch (ignored: Throwable) {
        }
        return "Browser band karne ko kaha gaya."
    }

    const val CLOSED_MSG =
        "Browser khula nahi hai. Pehle browser_open se page kholo."
    private const val LOAD_TIMEOUT_MS = 30_000L
    private const val CLICK_LOAD_TIMEOUT_MS = 8_000L
    private const val EVAL_TIMEOUT_MS = 10_000L
}

/** JS string me surakshit daalne ke liye. */
private fun jsQuote(value: String): String = JSONObject.quote(value)

private fun validWebUrl(raw: String): String? {
    val url = raw.trim()
    val withScheme = when {
        url.startsWith("https://", true) || url.startsWith("http://", true) -> url
        url.contains(".") && !url.contains(" ") -> "https://$url"
        else -> return null
    }
    if (withScheme.length !in 10..2048) return null
    // Host hona chahiye aur userinfo wala jaal nahi
    // ("https://asli-naam@bura-pata" dabbe me asli lagta hai).
    // Local pata yahan band nahi — browser dikhai deta hai
    // aur kholne se pehle anumati dabba aata hai.
    return withScheme.takeIf { UrlGuard.parseHttp(it) != null }
}

class BrowserOpenTool(private val context: Context) : Tool {
    override val name = "browser_open"
    override val description =
        "App ke andar browser me web page kholo (user ko dikhai deta hai). " +
            "Page padhne/click karne se pehle yahi chalao. Sirf http/https."
    override val parametersJson =
        """{"type":"object","properties":{"url":{"type":"string","description":"Khulne wala pata"}},"required":["url"]}"""
    // Page khulna dikhai dene wala kaam hai aur pata har baar
    // alag hota hai — open_url ki tarah har baar dabba, poora
    // pata dikhakar. Web page ke ishare par chup-chaap naya
    // page (tracking/GET side-effect) nahi khulega.
    override val needsApproval = true
    override val rememberApproval = false
    override fun approvalSummary(argsJson: String): String {
        val raw = ToolArgs.string(ToolArgs.parse(argsJson), "url").trim()
        val url = validWebUrl(raw)
        return if (url == null) {
            "Browser me yeh pata kholna hai (sahi http/https pata nahi lagta):\n\n" +
                raw.take(2048)
        } else {
            "Browser me yeh page kholu?\n\n" + url
        }
    }

    override suspend fun run(argsJson: String): String {
        val url = validWebUrl(ToolArgs.string(ToolArgs.parse(argsJson), "url"))
            ?: return "Sahi web pata nahi mila. Poora pata do, jaise https://example.com"
        return BrowserBridge.open(context, url)
    }
}

class BrowserReadTool : Tool {
    override val name = "browser_read"
    override val description =
        "Khule browser page ka saaf text aur click karne layak link/button ki " +
            "ginti wali suchi padho. Click se pehle yahi chalao."
    override val parametersJson = """{"type":"object","properties":{}}"""

    override suspend fun run(argsJson: String): String {
        if (!BrowserBridge.isOpen()) return BrowserBridge.CLOSED_MSG
        val js = """
            (function(){
              var text = (document.body ? document.body.innerText : '') || '';
              text = text.replace(/\n{3,}/g,'\n\n').slice(0,9000);
              var items = [];
              var els = document.querySelectorAll('a,button,input[type=submit],input[type=button],[role=button]');
              for (var i=0;i<els.length && items.length<60;i++){
                var el = els[i];
                var label = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().replace(/\s+/g,' ');
                if (!label) continue;
                var r = el.getBoundingClientRect();
                if (r.width===0 || r.height===0) continue;
                items.push((items.length+1)+'. '+label.slice(0,80));
              }
              return 'PAGE: '+(document.title||'')+'\nPATA: '+location.href+
                     '\n\n'+text+'\n\nCLICK KARNE LAYAK:\n'+items.join('\n');
            })()
        """.trimIndent()
        return BrowserBridge.eval(js)
            ?: "Page padh nahi paya (page abhi load ho raha hoga). Thodi der baad phir dekho."
    }
}

class BrowserClickTool : Tool {
    override val name = "browser_click"
    override val description =
        "Khule page par dikhne wale text wala link/button click karo. " +
            "Text browser_read ki suchi jaisa do."
    override val parametersJson =
        """{"type":"object","properties":{"text":{"type":"string","description":"Click karne wale link/button par likha text"}},"required":["text"]}"""
    override val needsApproval = true
    override val rememberApproval = false
    override fun approvalSummary(argsJson: String): String {
        val text = ToolArgs.string(ToolArgs.parse(argsJson), "text")
        return "Browser me \"$text\" par click karu?"
    }

    override suspend fun run(argsJson: String): String {
        if (!BrowserBridge.isOpen()) return BrowserBridge.CLOSED_MSG
        val text = ToolArgs.string(ToolArgs.parse(argsJson), "text").trim()
        if (text.isEmpty()) return "Click karne wala text nahi mila."
        if (text.length > 200) return "Click wala text hadd se bada hai (200 akshar seema)."
        val js = """
            (function(){
              var want = ${jsQuote(text.lowercase())};
              var els = document.querySelectorAll('a,button,input[type=submit],input[type=button],[role=button]');
              var partial = null;
              for (var i=0;i<els.length;i++){
                var el = els[i];
                var label = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().replace(/\s+/g,' ');
                if (!label) continue;
                var r = el.getBoundingClientRect();
                if (r.width===0 || r.height===0) continue;
                if (label.toLowerCase() === want) { el.scrollIntoView(); el.click(); return 'Click hua: '+label.slice(0,80); }
                if (!partial && label.toLowerCase().indexOf(want) >= 0) partial = el;
              }
              if (partial) {
                var l = (partial.innerText || partial.value || '').trim().replace(/\s+/g,' ');
                partial.scrollIntoView(); partial.click();
                return 'Click hua: '+l.slice(0,80);
              }
              return 'NAHI mila: is text wala link/button page par nahi hai. browser_read se suchi dekho.';
            })()
        """.trimIndent()
        return BrowserBridge.clickAndWait(js)
            ?: "Click nahi ho paya (page badal raha hoga). browser_read se haal dekho."
    }
}

class BrowserTypeTool : Tool {
    override val name = "browser_type"
    override val description =
        "Khule page ke form dabbe me text bharo (khoj dabba, naam aadi). " +
            "field me dabbe ke paas likha shabd ya placeholder do. " +
            "Password dabba kabhi nahi bharta. submit=true par Enter/form bhejta hai."
    override val parametersJson =
        """{"type":"object","properties":{"field":{"type":"string","description":"Dabbe ki pehchan: placeholder ya paas ka shabd (khaali = pehla khoj/text dabba)"},"value":{"type":"string","description":"Bharne wala text"},"submit":{"type":"boolean","description":"Bharne ke baad form bhejna hai ya nahi"}},"required":["value"]}"""
    override val needsApproval = true
    override val rememberApproval = false
    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val field = ToolArgs.string(args, "field").trim()
        val value = ToolArgs.string(args, "value")
        val submit = ToolArgs.bool(args, "submit")
        if (field.length > 200) return "Dabbe ki pehchan hadd se badi hai (200 akshar seema)."
        if (value.length > 4_000) return "Bharne wala text hadd se bada hai (4000 akshar seema)."
        val where = if (field.isBlank()) {
            "pehle khoj/text dabbe"
        } else {
            "\"$field\" dabbe"
        }
        return "Browser form ke $where me yeh bharu" +
            (if (submit) " aur bhej du?" else "?") + "\n\n" + value
    }

    override suspend fun run(argsJson: String): String {
        if (!BrowserBridge.isOpen()) return BrowserBridge.CLOSED_MSG
        val args = ToolArgs.parse(argsJson)
        val field = ToolArgs.string(args, "field").trim()
        val value = ToolArgs.string(args, "value")
        val submit = ToolArgs.bool(args, "submit")
        val js = """
            (function(){
              var want = ${jsQuote(field.lowercase())};
              var val = ${jsQuote(value)};
              var els = document.querySelectorAll('input,textarea');
              var chosen = null;
              for (var i=0;i<els.length;i++){
                var el = els[i];
                var type = (el.type || 'text').toLowerCase();
                if (type==='hidden'||type==='submit'||type==='button'||type==='checkbox'||type==='radio'||type==='file') continue;
                var r = el.getBoundingClientRect();
                if (r.width===0 || r.height===0) continue;
                var hint = ((el.placeholder||'')+' '+(el.name||'')+' '+(el.id||'')+' '+(el.getAttribute('aria-label')||'')).toLowerCase();
                if (!want) { if (type==='search'||type==='text'||el.tagName==='TEXTAREA') { chosen = el; break; } continue; }
                if (hint.indexOf(want) >= 0) { chosen = el; break; }
              }
              if (!chosen) return 'NAHI mila: aisa form dabba page par nahi hai. browser_read se dekho.';
              if ((chosen.type||'').toLowerCase() === 'password')
                return 'NAHI: password dabba main kabhi nahi bharta. User khud bharega.';
              chosen.focus();
              var proto = chosen.tagName==='TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
              var setter = Object.getOwnPropertyDescriptor(proto,'value');
              if (setter && setter.set) setter.set.call(chosen, val); else chosen.value = val;
              chosen.dispatchEvent(new Event('input',{bubbles:true}));
              chosen.dispatchEvent(new Event('change',{bubbles:true}));
              ${if (submit) """
              var form = chosen.form;
              if (form) { if (form.requestSubmit) form.requestSubmit(); else form.submit(); return 'Bhar kar bhej diya.'; }
              chosen.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));
              return 'Bhar diya, Enter dabaa diya (form nahi mila).';
              """ else "return 'Bhar diya.';"}
            })()
        """.trimIndent()
        val result = if (submit) BrowserBridge.clickAndWait(js) else BrowserBridge.eval(js)
        return result ?: "Form bhar nahi paya. browser_read se haal dekho."
    }
}

class BrowserScrollTool : Tool {
    override val name = "browser_scroll"
    override val description =
        "Khula page upar/neeche ghumao taaki neeche ka hissa load/padh sako."
    override val parametersJson =
        """{"type":"object","properties":{"direction":{"type":"string","description":"down ya up"}},"required":["direction"]}"""

    override suspend fun run(argsJson: String): String {
        if (!BrowserBridge.isOpen()) return BrowserBridge.CLOSED_MSG
        val down = ToolArgs.string(ToolArgs.parse(argsJson), "direction")
            .trim().lowercase() != "up"
        val js = "(function(){ window.scrollBy(0, ${if (down) "window.innerHeight*0.9" else "-window.innerHeight*0.9"}); " +
            "return 'Page ${if (down) "neeche" else "upar"} ghumaya. Ab browser_read se dekho.'; })()"
        return BrowserBridge.eval(js) ?: "Page ghuma nahi paya."
    }
}

class BrowserBackTool : Tool {
    override val name = "browser_back"
    override val description = "Browser me pichle page par jao."
    override val parametersJson = """{"type":"object","properties":{}}"""
    override suspend fun run(argsJson: String): String = BrowserBridge.goBack()
}

class BrowserCloseTool(private val context: Context) : Tool {
    override val name = "browser_close"
    override val description = "Browser screen band karke chat par wapas aao."
    override val parametersJson = """{"type":"object","properties":{}}"""
    override suspend fun run(argsJson: String): String = BrowserBridge.close(context)
}
