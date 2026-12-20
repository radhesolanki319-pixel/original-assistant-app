// invokeOnCompletion(onCancelling=true): cancel par
// blocking HTTP call turant katne ke liye lazmi hai,
// warna handler job khatam hone par hi chalta tha
// aur call readTimeout tak phansi rehti thi.
@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.radhe.assistant.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewRenderProcess
import java.io.ByteArrayInputStream
import java.io.File
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.UrlGuard
import com.radhe.assistant.core.UrlShown
import com.radhe.assistant.voice.WakeWordEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Hermes ke bache hue auzaaron ke phone roop (v44):
 * javascript_run (code_execution), record_audio,
 * download_file. Teeno par har baar anumati — "ek baar
 * haan" yaad in par nahi lagti, kyunki har baar kaam
 * alag hota hai (code / mic / pata).
 */

/**
 * JavaScript chalana — chhupa WebView sandbox.
 * Network band: CSP connect-src 'none' (WebSocket/fetch/
 * XHR/EventSource/beacon sab), blockNetworkLoads +
 * shouldInterceptRequest (http/https resource), navigation
 * band, network constructor prelude me band (WebRTC CSP se
 * nahi rukta). Sirf intercept/blockNetworkLoads par bharosa
 * galat tha — WebSocket un dono ko dikhta hi nahi.
 * File/content access band, koi storage nahi. Code async
 * function ke andar chalta hai: `return` se natija,
 * console.log pakda jata hai. Samay seema par sandbox band;
 * code asal me atka ho (while(true) jaisa) toh renderer
 * probe ke baad terminate bhi hota hai — destroy akela
 * atke renderer ko nahi rok pata (neeche destroyView dekho).
 */
class JavascriptRunTool(private val context: Context) : Tool {
    override val name = "javascript_run"
    override val description =
        "Run JavaScript code in a sandbox (no network, no " +
            "files) for calculations and data work. The code " +
            "runs inside an async function: use return for " +
            "the result, console.log is captured. Python is " +
            "not available on the phone; this is the code " +
            "execution tool."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"code":{"type":"string","description":"JavaScript code; use return for the result"},""" +
            """"timeout_seconds":{"type":"integer","description":"1-30, default 10"}},""" +
            """"required":["code"]}"""
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val code = ToolArgs.string(args, "code").trim()
        val timeoutSec = ToolArgs.long(args, "timeout_seconds", 10)
            .coerceIn(1, 30)
        // Poora code dikhega jo chalega — pehle 200 akshar
        // ke peeche ka hissa bina dekhe chal sakta tha.
        // Seema se bada code run() mana karta hai.
        // Imaandar seema: network band karne ki poori
        // koshish hai (CSP + constructor + iframe band),
        // par WebView sandbox ki pakki guarantee nahi —
        // WebRTC jaisa raasta kisi WebView version me
        // khula reh sakta hai. "No network" ka pakka
        // daawa dabbe me nahi hoga.
        return "Run this JavaScript (network/files band " +
            "karne ki poori koshish hai, par WebView ki " +
            "seema hai — WebRTC jaisa raasta pakke taur " +
            "par band hone ki guarantee nahi; max " +
            "$timeoutSec seconds)?\n\n" +
            BoundedRead.takeSafe(code, MAX_CODE_CHARS) +
            if (code.length > MAX_CODE_CHARS) {
                "\n… (kul ${code.length} akshar, seema " +
                    "$MAX_CODE_CHARS — haan par bhi nahi chalega)"
            } else {
                ""
            }
    }

    override suspend fun run(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val code = ToolArgs.string(args, "code")
        if (code.isBlank()) return "Code khaali hai — chalane ko kuch nahi."
        if (code.length > MAX_CODE_CHARS) {
            return "Code bahut lamba hai (${code.length} " +
                "akshar), seema $MAX_CODE_CHARS hai."
        }
        val timeoutSec = ToolArgs.long(args, "timeout_seconds", 10)
            .coerceIn(1, 30)
        val wrapped = """
            (async function() {
              var __logs = [];
              var __logChars = 0;
              function __fmt(v) {
                try {
                  var s = JSON.stringify(v);
                  s = s === undefined ? String(v) : s;
                } catch (e) { s = String(v); }
                return s.length > 2000
                  ? s.slice(0, 2000) + '...' : s;
              }
              console.log = console.info = console.warn =
                console.error = function() {
                  // Log seema-band: hazaaron console.log
                  // bridge se bada text phone par nahi
                  // layenge (kata natija Kotlin me baad me
                  // lagta tha, memory pehle phulti thi).
                  if (__logs.length >= 50 ||
                      __logChars >= 8000) return;
                  var line = Array.prototype.map.call(
                    arguments, __fmt).join(' ');
                  __logChars += line.length;
                  __logs.push(line);
                };
              // Network darwaze band (CSP ke upar dusri parat):
              // WebRTC CSP connect-src se nahi rukta, isliye
              // constructor hi hata diye. Sirf upar wali
              // window par patch kaafi nahi tha: srcdoc
              // iframe ke andar taazi window milti thi jisme
              // asal RTCPeerConnection zinda tha. Isliye
              // iframe/frame banana hi band hai (createElement,
              // innerHTML, append — teeno raaste), iframe ke
              // contentWindow/contentDocument bhi band, aur
              // asal constructor ke prototype freeze hain
              // taaki kahin se mil bhi jaye toh badla na
              // ja sake. Galti saaf shabdon me.
              try {
                var __noNet = function() {
                  throw new Error(
                    'Network is disabled in this sandbox');
                };
                try { Object.freeze(__noNet); } catch (e) {}
                ['WebSocket', 'RTCPeerConnection',
                 'webkitRTCPeerConnection', 'RTCDataChannel',
                 'RTCDtlsTransport', 'RTCIceTransport',
                 'RTCSctpTransport', 'EventSource',
                 'Worker', 'SharedWorker', 'XMLHttpRequest',
                 'WebTransport'].forEach(function(k) {
                  try {
                    var __orig = window[k];
                    if (__orig && __orig.prototype) {
                      try {
                        Object.freeze(__orig.prototype);
                      } catch (e) {}
                    }
                  } catch (e) {}
                  try {
                    Object.defineProperty(window, k, {
                      value: __noNet, writable: false,
                      configurable: false
                    });
                  } catch (e) {}
                });
                try {
                  Object.defineProperty(window, 'fetch', {
                    value: function() {
                      return Promise.reject(new Error(
                        'Network is disabled in this sandbox'));
                    },
                    writable: false, configurable: false
                  });
                } catch (e) {}
                try {
                  Object.defineProperty(navigator, 'sendBeacon', {
                    value: function() { return false; },
                    writable: false, configurable: false
                  });
                } catch (e) {}
                try {
                  Object.defineProperty(navigator, 'mediaDevices', {
                    value: undefined, writable: false,
                    configurable: false
                  });
                } catch (e) {}
                try {
                  Object.defineProperty(window, 'open', {
                    value: __noNet, writable: false,
                    configurable: false
                  });
                } catch (e) {}
                // Iframe/frame/object/embed banana band:
                // taazi window hi WebRTC ka pichhla darwaza
                // thi. Aam hisaab-kitab ko inki zaroorat
                // nahi padti.
                var __blockedTag = function(tag) {
                  var t = String(tag).toLowerCase();
                  return t === 'iframe' || t === 'frame' ||
                    t === 'frameset' || t === 'object' ||
                    t === 'embed';
                };
                var __hasBlocked = function(html) {
                  return /<\s*(iframe|frame|frameset|object|embed)[\s>\/]/i
                    .test(String(html));
                };
                try {
                  var __create = Document.prototype.createElement;
                  Document.prototype.createElement =
                    function(tag) {
                      if (__blockedTag(tag)) throw new Error(
                        'Frames are disabled in this sandbox');
                      return __create.apply(this, arguments);
                    };
                  var __createNS =
                    Document.prototype.createElementNS;
                  Document.prototype.createElementNS =
                    function(ns, tag) {
                      if (__blockedTag(
                            String(tag).split(':').pop())) {
                        throw new Error(
                          'Frames are disabled in this sandbox');
                      }
                      return __createNS.apply(this, arguments);
                    };
                } catch (e) {}
                try {
                  [Element.prototype,
                   window.ShadowRoot &&
                     ShadowRoot.prototype].forEach(
                    function(proto) {
                      if (!proto) return;
                      ['innerHTML', 'outerHTML'].forEach(
                        function(prop) {
                          var desc =
                            Object.getOwnPropertyDescriptor(
                              proto, prop);
                          if (!desc || !desc.set) return;
                          Object.defineProperty(proto, prop, {
                            get: desc.get,
                            set: function(html) {
                              if (__hasBlocked(html)) {
                                throw new Error(
                                  'Frames are disabled in ' +
                                  'this sandbox');
                              }
                              return desc.set.call(this, html);
                            },
                            configurable: false
                          });
                        });
                    });
                  var __insert = Element.prototype
                    .insertAdjacentHTML;
                  if (__insert) {
                    Element.prototype.insertAdjacentHTML =
                      function(pos, html) {
                        if (__hasBlocked(html)) {
                          throw new Error(
                            'Frames are disabled in ' +
                            'this sandbox');
                        }
                        return __insert.apply(this, arguments);
                      };
                  }
                  if (Element.prototype.setHTML) {
                    var __setHTML = Element.prototype.setHTML;
                    Element.prototype.setHTML = function(html) {
                      if (__hasBlocked(html)) {
                        throw new Error(
                          'Frames are disabled in this sandbox');
                      }
                      return __setHTML.apply(this, arguments);
                    };
                  }
                } catch (e) {}
                try {
                  document.write = document.writeln = __noNet;
                } catch (e) {}
                // DOMParser/Range se bana iframe jodne par
                // bhi rukega, aur jode bina bhi uski window
                // nahi milegi (neeche contentWindow band).
                try {
                  var __checkNode = function(node) {
                    if (!node) return;
                    if (node.nodeType === 1 &&
                        __blockedTag(node.nodeName)) {
                      throw new Error(
                        'Frames are disabled in this sandbox');
                    }
                    if (node.querySelector &&
                        node.querySelector(
                          'iframe,frame,frameset,object,embed')) {
                      throw new Error(
                        'Frames are disabled in this sandbox');
                    }
                  };
                  ['appendChild', 'insertBefore',
                   'replaceChild'].forEach(function(method) {
                    var orig = Node.prototype[method];
                    if (!orig) return;
                    Node.prototype[method] = function(node) {
                      __checkNode(node);
                      return orig.apply(this, arguments);
                    };
                  });
                  ['append', 'prepend', 'replaceChildren',
                   'before', 'after', 'replaceWith'].forEach(
                    function(method) {
                      var orig = Element.prototype[method];
                      if (!orig) return;
                      Element.prototype[method] = function() {
                        for (var i = 0;
                             i < arguments.length; i++) {
                          __checkNode(arguments[i]);
                        }
                        return orig.apply(this, arguments);
                      };
                    });
                } catch (e) {}
                try {
                  [window.HTMLIFrameElement,
                   window.HTMLFrameElement].forEach(
                    function(ctor) {
                      if (!ctor) return;
                      ['contentWindow',
                       'contentDocument'].forEach(
                        function(prop) {
                          try {
                            Object.defineProperty(
                              ctor.prototype, prop, {
                                get: function() { return null; },
                                configurable: false
                              });
                          } catch (e) {}
                        });
                      try {
                        Object.freeze(ctor.prototype);
                      } catch (e) {}
                    });
                } catch (e) {}
              } catch (e) {}
              try {
                var __result = await (async function() {
            $code
                })();
                var __out = __result === undefined
                  ? '(no return value)' : __fmt(__result);
                window.__jennaOut = ((__logs.length
                    ? __logs.join('\n') + '\n' : '') +
                  __out).slice(0, 12000);
                AndroidBridge.done();
              } catch (e) {
                window.__jennaOut = ((__logs.length
                    ? __logs.join('\n') + '\n' : '') +
                  'Error: ' +
                  (e && e.stack ? e.stack : e)).slice(0, 12000);
                AndroidBridge.done();
              }
            })();
        """.trimIndent()
        // Ek samay par ek hi sandbox: sab WebView ek
        // hi renderer share karte hain, parallel run
        // CPU/memory guna karte the aur ek atke run
        // ka terminate dusre ko bhi gira deta tha.
        if (!RUNNING.compareAndSet(false, true)) {
            return "Ek JavaScript pehle se chal raha " +
                "hai — uske khatam hone ke baad chalao."
        }
        // Taala yahan finally me nahi khulta: natija
        // milte hi purana sandbox atke-renderer probe
        // (3 second tak) me ho sakta hai, aur taala
        // khulte hi agla run usi renderer par chadh
        // jata tha — phir purana probe terminate karke
        // naye run ko bhi gira deta tha. Taala sirf
        // teardown pura hone par khulega (neeche wala
        // callback); cancel par bhi wahi raasta hai.
        return try {
            val result = runInWebView(
                wrapped, timeoutSec * 1000
            ) { RUNNING.set(false) }
            BoundedRead.takeSafe(result, 12_000)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            "JavaScript nahi chala: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
        }
    }

    private suspend fun runInWebView(
        script: String,
        timeoutMs: Long,
        onTeardownComplete: () -> Unit
    ): String {
        // Teardown shuru hua kya aur pura hua kya —
        // dono alag nishan: setup hi phat jaye (teardown
        // shuru hi na ho) toh taala yahi khulega, warna
        // taala sirf teardown-pura callback kholega.
        val teardownStarted = AtomicBoolean(false)
        val teardownDone = AtomicBoolean(false)
        fun completeTeardown() {
            if (teardownDone.compareAndSet(false, true)) {
                onTeardownComplete()
            }
        }
        return try {
            suspendCancellableCoroutine { cont ->
        val mainHandler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        val evaluated = AtomicBoolean(false)
        // §446: bridge done() sirf pehli baar chalega.
        val doneClaimed = AtomicBoolean(false)
        var webView: WebView? = null

        // Har raaste par onComplete ek hi baar:
        // view na ho, renderer na ho, probe jawab de,
        // probe phate, ya grace ke baad terminate ho.
        fun destroyView(
            killIfHung: Boolean = false,
            onComplete: () -> Unit = { completeTeardown() }
        ) {
            teardownStarted.set(true)
            val completed = AtomicBoolean(false)
            fun done() {
                if (completed.compareAndSet(false, true)) {
                    onComplete()
                }
            }
            val posted = mainHandler.post {
                // Pakad kar khaali pehle: dusri teardown
                // koshish isi view ko dobara nahi chhuegi.
                // Har run ka apna view/closure hai, isliye
                // purana callback naye run ke natije ko
                // kuchal hi nahi sakta (finished ka CAS
                // dusri parat hai).
                val view = webView
                webView = null
                if (view == null) {
                    done()
                    return@post
                }
                // Har kadam alag catch me: stopLoading
                // phate toh destroy phir bhi chale — pehle
                // ek hi try tha, pehla kadam fail hote hi
                // view band hi nahi hota tha.
                try {
                    view.stopLoading()
                } catch (ignored: Throwable) {
                }
                try {
                    view.removeJavascriptInterface(
                        "AndroidBridge"
                    )
                } catch (ignored: Throwable) {
                }
                fun destroyNow() {
                    try {
                        view.destroy()
                    } catch (ignored: Throwable) {
                    }
                }
                // Atka-code jaal (sirf timeout/cancel par,
                // aur sirf jab code asal me shuru hua ho):
                // poori app ke WebView ek hi renderer
                // process share karte hain — Jenna ki
                // screen bhi wahi hai. while(true) jaisa
                // code renderer ka main thread phansa deta
                // hai; tab destroy ka sandesh bhi kataar
                // me atka rehta hai, screen jami rehti hai
                // aur agla javascript_run bhi usi atke
                // renderer par latak jata hai. Seedha
                // terminate bhi galat hai: lamba await
                // wala code renderer ko phansata nahi, aur
                // terminate Jenna screen ko bhi gira kar
                // dobara banata hai. Isliye pehle chhota
                // probe: jawab aaye toh renderer zinda hai,
                // sirf sandbox destroy. Jawab na aaye toh
                // code asal me atka hai — tab terminate hi
                // ek raasta hai, Jenna screen apne
                // onRenderProcessGone se taaza banegi aur
                // sandbox ka handler bhi true deta hai.
                // API 29 se neeche terminate hai hi nahi,
                // wahan sirf destroy (imaandar seema).
                val renderer: WebViewRenderProcess? =
                    if (killIfHung && evaluated.get() &&
                        Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.Q
                    ) {
                        try {
                            view.webViewRenderProcess
                        } catch (ignored: Throwable) {
                            null
                        }
                    } else {
                        null
                    }
                if (renderer == null) {
                    destroyNow()
                    done()
                    return@post
                }
                val settled = AtomicBoolean(false)
                val killHung = Runnable {
                    if (!settled.compareAndSet(false, true)) {
                        return@Runnable
                    }
                    try {
                        renderer?.terminate()
                    } catch (ignored: Throwable) {
                    }
                    destroyNow()
                    done()
                }
                mainHandler.postDelayed(
                    killHung, HUNG_GRACE_MS
                )
                try {
                    view.evaluateJavascript("void 0") { _ ->
                        if (settled.compareAndSet(
                                false, true
                            )
                        ) {
                            mainHandler.removeCallbacks(
                                killHung
                            )
                            destroyNow()
                            done()
                        }
                    }
                } catch (ignored: Throwable) {
                    // Probe hi phat gaya matlab view pehle
                    // se mara hua hai — andaze par poora
                    // renderer (screen samet) nahi girayenge.
                    if (settled.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(killHung)
                        destroyNow()
                        done()
                    }
                }
            }
            // Post hi na lage (looper band) toh teardown
            // pura maano — warna natija aur taala dono
            // hamesha atke rahenge.
            if (!posted) done()
        }

        var timeoutRef: Runnable? = null
        fun finish(text: String, killIfHung: Boolean = false) {
            if (!finished.compareAndSet(false, true)) return
            timeoutRef?.let { mainHandler.removeCallbacks(it) }
            // Natija teardown ke baad hi: pehle natija
            // turant laut jata tha aur agla run purane
            // probe ke terminate se gir sakta tha. Beech
            // me cancel ho jaye toh resume nahi hoga,
            // par taala teardown-pura par phir bhi
            // khulega (completeTeardown pehle).
            destroyView(killIfHung) {
                completeTeardown()
                if (cont.isActive) cont.resume(text)
            }
        }

        val timeout = Runnable {
            finish(
                "Samay seema khatam — code ${timeoutMs / 1000} " +
                    "second me pura nahi hua, isliye sandbox " +
                    "band kiya ja raha hai. Screen kuch pal " +
                    "atki lage toh woh isi atke code ki wajah " +
                    "se hai, thodi der me khud theek ho " +
                    "jayegi. Halka code karke dobara chalao.",
                killIfHung = true
            )
        }
        timeoutRef = timeout
        mainHandler.postDelayed(timeout, timeoutMs)

        cont.invokeOnCancellation {
            mainHandler.removeCallbacks(timeout)
            if (finished.compareAndSet(false, true)) {
                // Turn ruka par code atka ho toh renderer
                // phir bhi phansa rahega — wahi jaal.
                destroyView(killIfHung = true)
            }
        }

        mainHandler.post {
            // Timeout/cancel pehle ho chuka ho toh
            // WebView bane hi nahi — pehle yeh kataar
            // wala kaam phir bhi sandbox bana kar code
            // chala deta tha aur view kabhi band nahi
            // hota tha (destroy khaali par chala gaya tha).
            if (finished.get()) return@post
            try {
                val view = WebView(context)
                webView = view
                view.settings.javaScriptEnabled = true
                view.settings.allowFileAccess = false
                view.settings.allowContentAccess = false
                @Suppress("DEPRECATION")
                view.settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                view.settings.allowUniversalAccessFromFileURLs =
                    false
                view.settings.domStorageEnabled = false
                view.settings.databaseEnabled = false
                view.settings.setGeolocationEnabled(false)
                view.settings.blockNetworkLoads = true
                view.settings.blockNetworkImage = true
                view.settings.cacheMode =
                    WebSettings.LOAD_NO_CACHE
                view.settings.mixedContentMode =
                    WebSettings.MIXED_CONTENT_NEVER_ALLOW
                view.settings.javaScriptCanOpenWindowsAutomatically =
                    false
                view.settings.setSupportMultipleWindows(false)
                view.addJavascriptInterface(
                    object {
                        // Sirf ishara: natija bridge se
                        // nahi aata. Pehle done(text) tha
                        // — code done('x'.repeat(crore))
                        // bula kar wrapper ka 12k kataav
                        // bypass karke poora bada text
                        // app process me ghusa sakta tha
                        // (kataav String banne ke baad
                        // lagta tha). Ab natija JS ke
                        // andar kata hua kheencha jata
                        // hai, isliye aane wala text
                        // hamesha seema-band hai. Aur
                        // done() ke baad code atke
                        // (while(true) / busy interval)
                        // toh kheenchna atke ga — pull
                        // seema par wahi probe-terminate
                        // jaal chalega, renderer hamesha
                        // ke liye jama nahi rahega.
                        @JavascriptInterface
                        fun done() {
                            // §446: post se pehle daava —
                            // code done() loop me bulaye
                            // toh main-handler kataar
                            // bhar nahi sakti, pehla hi
                            // chalega.
                            if (!doneClaimed.compareAndSet(
                                    false, true
                                )
                            ) {
                                return
                            }
                            mainHandler.post {
                                if (finished.get()) {
                                    return@post
                                }
                                val pullTimeout = Runnable {
                                    finish(
                                        "JavaScript ka natija " +
                                            "atka raha — code " +
                                            "natija dene ke " +
                                            "baad bhi chal raha " +
                                            "tha, sandbox band " +
                                            "kiya ja raha hai.",
                                        killIfHung = true
                                    )
                                }
                                mainHandler.postDelayed(
                                    pullTimeout, HUNG_GRACE_MS
                                )
                                try {
                                    view.evaluateJavascript(
                                        "(function(){try{" +
                                            "var s=String(" +
                                            "window.__jennaOut" +
                                            "==null?'':" +
                                            "window.__jennaOut);" +
                                            "return s.slice(0,12000);" +
                                            "}catch(e){" +
                                            "return 'Error: '+e;}})()"
                                    ) { value ->
                                        mainHandler
                                            .removeCallbacks(
                                                pullTimeout
                                            )
                                        finish(
                                            BoundedRead.takeSafe(
                                                decodeJsString(
                                                    value
                                                ),
                                                12_000
                                            ),
                                            killIfHung = true
                                        )
                                    }
                                } catch (ignored: Throwable) {
                                    mainHandler.removeCallbacks(
                                        pullTimeout
                                    )
                                    finish(
                                        "JavaScript ka natija " +
                                            "nahi mila — sandbox " +
                                            "band kiya ja raha hai.",
                                        killIfHung = true
                                    )
                                }
                            }
                        }
                    },
                    "AndroidBridge"
                )
                view.webViewClient = object : WebViewClient() {
                    // Navigation poori band: location/form se
                    // bahar jaana bhi network hai, aur bridge
                    // navigation ke baad wale page ko bhi milta
                    // rehta. Sandbox ko kahin jaana hi nahi.
                    override fun shouldOverrideUrlLoading(
                        view: WebView?, url: String?
                    ): Boolean = true

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true

                    // Renderer crash/OOM (bhaari code) par
                    // default me poori app band ho jati hai.
                    // Yaha sirf sandbox band, imaandar wajah.
                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        mainHandler.removeCallbacks(timeout)
                        finish(
                            "JavaScript sandbox band ho gaya " +
                                "(renderer crash ya memory khatam) " +
                                "— halka code karke dobara chalao."
                        )
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse = WebResourceResponse(
                        "text/plain", "utf-8",
                        ByteArrayInputStream(ByteArray(0))
                    )

                    override fun onPageFinished(
                        view: WebView?,
                        url: String?
                    ) {
                        // onPageFinished do baar aaye toh code
                        // do baar nahi chalega; timeout/cancel
                        // ke baad aaye toh bhi nahi chalega.
                        if (finished.get()) return
                        if (!evaluated.compareAndSet(false, true)) return
                        try {
                            view?.evaluateJavascript(script, null)
                        } catch (error: Throwable) {
                            mainHandler.removeCallbacks(timeout)
                            finish(
                                "JavaScript nahi chala: " +
                                    PromptFence.strip(
                                        CrashRecorder.cleanMessage(
                                            error.message
                                        )
                                    ).ifBlank {
                                        error.javaClass.simpleName
                                    }
                            )
                        }
                    }
                }
                // CSP asal network jaal hai: connect-src
                // 'none' WebSocket/fetch/XHR/EventSource/
                // beacon rokta hai (intercept WebSocket ko
                // dekhta hi nahi). script-src me unsafe-inline/
                // eval isliye ki code khud anumati se chalta
                // hai — CSP ka kaam sirf bahar jaana rokna hai.
                // data:/blob: tasveer/media sthaniya kaam ke
                // liye khule hain, network nahi.
                view.loadDataWithBaseURL(
                    "about:blank",
                    "<html><head><meta http-equiv=" +
                        "\"Content-Security-Policy\" content=\"" +
                        "default-src 'none'; " +
                        "script-src 'unsafe-inline' " +
                        "'unsafe-eval' 'wasm-unsafe-eval'; " +
                        "connect-src 'none'; " +
                        "img-src data: blob:; " +
                        "media-src data: blob:; " +
                        "font-src data:; " +
                        "style-src 'unsafe-inline'; " +
                        "frame-src 'none'; child-src 'none'; " +
                        "worker-src 'none'; webrtc 'block'; " +
                        "object-src 'none'; form-action 'none'; " +
                        "base-uri 'none'\">" +
                        "</head><body></body></html>",
                    "text/html", "utf-8", null
                )
            } catch (error: Throwable) {
                mainHandler.removeCallbacks(timeout)
                finish(
                    "JavaScript sandbox nahi khula: " +
                        PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                            .ifBlank { error.javaClass.simpleName }
                )
            }
        }
            }
        } catch (error: Throwable) {
            // Cancel par teardown chal raha hota hai —
            // taala usi ke pura hone par khulega, yahan
            // nahi. Teardown shuru hi na hua ho (setup
            // phata) toh taala yahi kholo, warna agla
            // run hamesha ke liye atka rahega.
            if (!teardownStarted.get()) completeTeardown()
            throw error
        }
    }
    // evaluateJavascript ka jawab JSON-bandha
    // string hota hai ("..." escape samet) ya
    // "null". Bina library ke kholo; kharab
    // aakar par kachcha hi lautao, kataav
    // bulane wala lagata hai.
    private fun decodeJsString(value: String?): String {
        if (value.isNullOrEmpty() || value == "null") {
            return ""
        }
        if (value.length < 2 || value.first() != '"' ||
            value.last() != '"'
        ) {
            return value
        }
        val out = StringBuilder(value.length)
        var i = 1
        val end = value.length - 1
        while (i < end) {
            val c = value[i]
            if (c != '\\' || i + 1 >= end) {
                out.append(c)
                i++
                continue
            }
            when (val esc = value[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                'u' -> {
                    val hex = if (i + 6 <= end) {
                        value.substring(i + 2, i + 6)
                    } else {
                        ""
                    }
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        out.append(code.toChar())
                        i += 6
                    } else {
                        out.append(esc)
                        i += 2
                    }
                }
                else -> { out.append(esc); i += 2 }
            }
        }
        return out.toString()
    }

    private companion object {
        const val MAX_CODE_CHARS = 20_000
        val RUNNING = AtomicBoolean(false)

        // Timeout ke baad probe jawab ka intezaar:
        // zinda renderer ms me jawab deta hai, 3 second
        // galat-terminate se bachne ki dheel hai.
        const val HUNG_GRACE_MS = 3_000L
    }
}

/**
 * Mic se awaaz record karna — workspace/recordings me .m4a.
 * Anumati ke turant baad recording shuru hoti hai; file
 * transcribe_file se likhai me badli ja sakti hai.
 */
class RecordAudioTool(private val context: Context) : Tool {
    override val name = "record_audio"
    override val description =
        "Record the microphone for a few seconds and save " +
            "it as an .m4a file in workspace/recordings. " +
            "Recording starts right after the user approves. " +
            "Use transcribe_file afterwards to turn it into text."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"seconds":{"type":"integer","description":"1-60, default 10"}}}"""
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val seconds = ToolArgs.long(
            ToolArgs.parse(argsJson), "seconds", 10
        ).coerceIn(1, 60)
        return "Record the microphone for $seconds seconds? " +
            "Recording starts as soon as you tap Yes."
    }

    override suspend fun run(argsJson: String): String {
        val seconds = ToolArgs.long(
            ToolArgs.parse(argsJson), "seconds", 10
        ).coerceIn(1, 60)
        if (context.checkSelfPermission(
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return "Mic ki anumati nahi mili hai. Phone ki " +
                "Settings > Apps > Jenna > Permissions me " +
                "Microphone chalu karo, phir dobara bolo."
        }
        val workspace = Workspace(context)
        // Folder link ho toh recording bahar jati thi;
        // mic shuru hone se pehle imaandar mana.
        val dir = checkedWorkspaceSubdir(
            workspace.root, "recordings"
        ) ?: return "Recording rakhne ki jagah link " +
            "wali hai — suraksha ke liye recording nahi " +
            "hogi. Workspace ka recordings folder jaancho."
        // Pichhli recording beech me process marne se
        // atki ho toh uski aadhi jodi (.part + khaali
        // .m4a) hamesha padi rehti thi — Library me
        // khaali awaaz file dikhti thi aur backup me
        // bhi jati thi. Recording zyada se zyada 60
        // second ki hai, isliye 5 minute se purani
        // jodi chalti recording ki ho hi nahi sakti.
        // Sirf jodi mitegi: akeli khaali file user ki
        // ho sakti hai, use haath nahi lagega.
        try {
            val staleBefore =
                System.currentTimeMillis() - 5 * 60_000L
            // §465: listFiles poora folder memory me;
            // streaming + scan seema.
            var scannedRec = 0
            java.nio.file.Files.newDirectoryStream(dir.toPath())
                .use { entries ->
              for (entry in entries) {
                if (++scannedRec > 20_000) break
                val candidate = entry.toFile()
                if (candidate.isFile &&
                    candidate.name.startsWith("voice-") &&
                    candidate.name.endsWith(".m4a.part") &&
                    candidate.lastModified() in
                    1 until staleBefore
                ) {
                    val pair = File(
                        dir,
                        candidate.name.removeSuffix(".part")
                    )
                    if (pair.isFile && pair.length() == 0L &&
                        pair.lastModified() in
                        1 until staleBefore
                    ) {
                        candidate.delete()
                        pair.delete()
                    }
                }
              }
                }
        } catch (ignored: Throwable) {
        }
        // Millisecond samet — ek hi second me dusri
        // recording pehli file par upar nahi likhegi.
        // Part naam pehle createNewFile se pakka: pakka
        // naam par pehle se rakha link hota toh recorder
        // link ke paar ki file kaat deta tha.
        val stamp = SimpleDateFormat(
            "yyyyMMdd-HHmmss-SSS", Locale.US
        ).format(Date())
        var target: File? = null
        var part: File? = null
        for (n in 0 until 100) {
            val suffix = if (n == 0) "" else "-$n"
            val candidateTarget =
                File(dir, "voice-$stamp$suffix.m4a")
            val candidatePart =
                File(dir, "voice-$stamp$suffix.m4a.part")
            try {
                // Manzil bhi pakki: recording chalte beech
                // wahi naam ban jaye toh rename use kuchal
                // deta tha.
                if (candidateTarget.createNewFile()) {
                    if (candidatePart.createNewFile()) {
                        target = candidateTarget
                        part = candidatePart
                        break
                    }
                    candidateTarget.delete()
                }
            } catch (ignored: Throwable) {
                break
            }
        }
        if (target == null || part == null) {
            return "Recording ke liye khaali naam nahi mila."
        }

        var recorder: MediaRecorder? = null
        val wakeOwner = Any()
        var wakePaused = false
        return try {
            recorder = if (Build.VERSION.SDK_INT >= 31) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(
                MediaRecorder.OutputFormat.MPEG_4
            )
            recorder.setAudioEncoder(
                MediaRecorder.AudioEncoder.AAC
            )
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioEncodingBitRate(128_000)
            recorder.setOutputFile(part.absolutePath)
            // §453: wake-word sunna recording se pehle
            // roko — pehle SpeechRecognizer aur
            // MediaRecorder ek saath mic pakadte the,
            // recording khaali/kharab ho sakti thi aur
            // beech me wake phrase "Haan, bolo" ghusa
            // deta tha. Chat-mic/TTS wala hi raasta;
            // finally me deadline-pehchan ke saath
            // resume, taaki saath wali chat-mic pause
            // na mite.
            WakeWordEngine.pauseMic(
                wakeOwner, (seconds + 2) * 1000L
            )
            wakePaused = true
            recorder.prepare()
            recorder.start()
            delay(seconds * 1000)
            var stopOk = true
            try {
                recorder.stop()
            } catch (ignored: Throwable) {
                // stop() fail matlab sahi awaaz data mila
                // hi nahi aur file theek se bani hi nahi
                // (Android ka niyam) — pehle sirf size
                // dekh kar "Recording ho gayi" bol diya
                // jata tha, chahe file bajti hi na ho.
                stopOk = false
            }
            recorder.release()
            recorder = null
            if (!stopOk || !part.exists() ||
                part.length() == 0L
            ) {
                part.delete()
                target.delete()
                "Recording khaali rahi — mic se awaaz nahi aayi. " +
                    "Dobara koshish karo."
            } else if (part.renameTo(target)) {
                "Recording ho gayi: recordings/${target.name} " +
                    "($seconds second, ${target.length() / 1024} KB). " +
                    "Likhai chahiye toh transcribe_file chalao."
            } else {
                part.delete()
                target.delete()
                "Recording save nahi hui — dobara koshish karo."
            }
        } catch (error: CancellationException) {
            try {
                recorder?.stop()
            } catch (ignored: Throwable) {
            }
            try {
                recorder?.release()
            } catch (ignored: Throwable) {
            }
            part.delete()
            target.delete()
            throw error
        } catch (error: Throwable) {
            try {
                recorder?.release()
            } catch (ignored: Throwable) {
            }
            part.delete()
            target.delete()
            "Recording nahi hui: " +
                PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                    .ifBlank { error.javaClass.simpleName }
        } finally {
            if (wakePaused) {
                try {
                    WakeWordEngine.resumeMic(wakeOwner, 300L)
                } catch (ignored: Throwable) {
                }
            }
        }
    }
}

/**
 * Internet se file workspace me laana. Sirf https, har
 * redirect par wahi jaanch, ghar/local pate (127.0.0.1,
 * 192.168.x aadi) mana — app ke apne gateway tak is
 * raaste se koi nahi pahunchega. 50 MB seema, .part se
 * atomic, maujooda file kabhi upar se nahi likhi jati.
 */
class DownloadFileTool(private val context: Context) : Tool {
    override val name = "download_file"
    override val description =
        "Download a file from an https URL into the " +
            "workspace (default workspace/downloads). " +
            "Max 50 MB. Use when the user asks to save a " +
            "file, document or media from a link."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"url":{"type":"string","description":"https URL of the file"},""" +
            """"path":{"type":"string","description":"Optional save path inside the workspace"}},""" +
            """"required":["url"]}"""
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String =
        summaryOf(argsJson, plannedTargetOf(argsJson))

    /**
     * Dabbe me asal save-raasta: pehle sirf diya hua
     * raasta dikhta tha — link ghum kar file dusri jagah
     * jati thi, naam takraaye toh -1 wala naam banta tha,
     * aur raasta khaali ho toh downloads wala naam
     * dikhta hi nahi tha. Ab wahi raasta dikhega jo
     * pin hoga.
     */
    private fun summaryOf(
        argsJson: String,
        planned: File?
    ): String {
        val args = ToolArgs.parse(argsJson)
        val url = ToolArgs.string(args, "url").trim()
        val path = ToolArgs.string(args, "path").trim()
        val shownPath = planned?.let {
            Workspace(context).relative(it)
        } ?: path.ifBlank { "(raasta theek nahi)" }
        return "Download this file into the workspace as " +
            BoundedRead.takeSafe(
                dialogOneLine(shownPath), 1_000
            ) +
            " (redirect sirf usi site ke andar chalega, " +
            "dusri site par gaya toh rok diya jayega)" +
            if (path.length > MAX_PATH_CHARS) {
                " (diya raasta seema se bada hai — haan " +
                    "par bhi nahi chalega)"
            } else {
                ""
            } + ":\n" + BoundedRead.takeSafe(
                dialogOneLine(url), MAX_URL_CHARS
            ) +
            if (url.length > MAX_URL_CHARS) {
                "\n… (kul ${url.length} akshar, seema " +
                    "$MAX_URL_CHARS — haan par bhi nahi chalega)"
            } else {
                ""
            }
    }

    /** Diye pate/raaste se asal manzil (dedupe samet). */
    private fun plannedTargetOf(argsJson: String): File? {
        val args = ToolArgs.parse(argsJson)
        val url = ToolArgs.string(args, "url").trim()
        val pathArg = ToolArgs.string(args, "path").trim()
        if (url.length > MAX_URL_CHARS ||
            pathArg.length > MAX_PATH_CHARS
        ) {
            return null
        }
        val workspace = Workspace(context)
        var target = workspace.resolve(
            savePathOf(url, pathArg)
        ) ?: return null
        if (target.isDirectory ||
            target.canonicalPath ==
            workspace.root.canonicalPath
        ) {
            return null
        }
        if (target.exists()) {
            val base = target.nameWithoutExtension
            val ext = target.extension
            var n = 1
            do {
                val candidate = if (ext.isBlank()) {
                    "$base-$n"
                } else {
                    "$base-$n.$ext"
                }
                target = File(target.parentFile, candidate)
                n++
            } while (target.exists() && n < 100)
            val rootPath = workspace.root.canonicalPath
            if (!target.canonicalPath.startsWith(
                    rootPath + File.separator
                ) || target.exists()
            ) {
                return null
            }
        }
        return target
    }

    private fun savePathOf(url: String, pathArg: String): String =
        pathArg.ifBlank {
            val fromUrl = url.substringBefore('?')
                .substringAfterLast('/')
                .ifBlank { "download.bin" }
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dot = fromUrl.lastIndexOf('.')
            val capped = if (fromUrl.length <= 120) {
                fromUrl
            } else if (dot > 0 && fromUrl.length - dot <= 16) {
                fromUrl.take(120 - (fromUrl.length - dot)) +
                    fromUrl.substring(dot)
            } else {
                fromUrl.take(120)
            }
            "downloads/" + capped
        }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val planned = plannedTargetOf(argsJson)
        PreparedApproval(
            dialogDetail = summaryOf(argsJson, planned),
            token = planned?.path ?: ""
        )
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = "Kaam ki asal baat anumati dabbe " +
                "ke liye taiyaar nahi ho payi, isliye yeh " +
                "kaam nahi hua. Dobara koshish karo."
        )
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val pinned = prepared.token
        val now = plannedTargetOf(argsJson)?.path
        if (pinned.isNullOrEmpty() || pinned != now) {
            return "Anumati ke beech save-raasta badal gaya " +
                "(usi naam ki file ban gayi hogi), isliye " +
                "purani haan yahan nahi chalegi. Dobara " +
                "koshish karo, nayi anumati lagegi."
        }
        // §479: anumati wale pal ka parent canonical
        // pin karo — pehle jaanch HTTP jawab ke baad
        // hoti thi, download chalte beech parent
        // symlink se cron/skills/memory me badal
        // jaye toh file manzoor jagah ki jagah wahan
        // ban jati thi (workspace ke andar hi, par
        // manzil badli hui).
        val pinnedParent = try {
            File(pinned).parentFile?.canonicalPath
        } catch (ignored: Throwable) {
            null
        }
        return runInternal(
            argsJson, File(pinned), pinnedParent
        )
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, null)

    private suspend fun runInternal(
        argsJson: String,
        pinnedTarget: File?,
        pinnedParent: String? = null
    ): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            var url = ToolArgs.string(args, "url").trim()
            val pathArg = ToolArgs.string(args, "path").trim()
            if (url.length > MAX_URL_CHARS ||
                pathArg.length > MAX_PATH_CHARS
            ) {
                return@withContext "Pata ya save-raasta bahut " +
                    "lamba hai — chhota karke bolo."
            }
            if (!url.startsWith("https://", ignoreCase = true)) {
                // §451: galti me goonja pata bhi shownUrl
                // se — kachcha pata query/raaste ka token
                // model/itihaas tak le jata tha.
                return@withContext "Sirf https pata chalega — " +
                    "yeh pata surakshit nahi hai: " +
                    BoundedRead.takeSafe(shownUrl(url), 200)
            }
            val workspace = Workspace(context)
            // §454: sajha client (companion me) —
            // har call par naya client apna pool +
            // cleanup thread ~5 minute zinda rakhta
            // tha, connection reuse kabhi nahi.
            val client = downloadHttp
            // Anumati sirf diye pate ke liye thi: redirect
            // dusri site (scheme/host/port badla) par jaye
            // toh woh pata kabhi anumati me aaya hi nahi —
            // pehle file chup-chaap wahan se aa jati thi
            // aur natije me asal pata dikhta bhi nahi tha.
            val approvedOrigin = originOf(url)
            try {
                var hops = 0
                var finalText: String? = null
                while (finalText == null) {
                    currentCoroutineContext().ensureActive()
                    // Ek hi pakki jaanch (UrlGuard): userinfo
                    // jaal, .local/.internal/.home, multicast
                    // aur resolve-na-hone par bhi mana —
                    // pehle wali apni jaanch in sab se kamzor
                    // thi, aur redirect par bhi yahi chalti hai.
                    if (!UrlGuard.isPublicHttpUrl(url)) {
                        // §451: yeh goonj bhi shownUrl se
                        // (upar wala hi jaal).
                        finalText = "Yeh pata ghar/local network " +
                            "ka lagta hai — download mana hai: " +
                            BoundedRead.takeSafe(
                                shownUrl(url), 200
                            )
                        break
                    }
                    // Ek koshish: ya redirect ka naya pata,
                    // ya antim natija (safalta/gakti text).
                    val (redirect, done) = attempt(
                        client, workspace, url, pathArg,
                        pinnedTarget, pinnedParent
                    )
                    if (done != null) {
                        finalText = done
                    } else if (redirect != null) {
                        if (++hops > 5) {
                            finalText = "Bahut zyada redirect — " +
                                "download rok diya."
                        } else if (!redirect.startsWith(
                                "https://", ignoreCase = true
                            )
                        ) {
                            finalText = "Redirect asurakshit " +
                                "(https nahi) pate par ja raha " +
                                "tha — rok diya."
                        } else if (redirect.length > MAX_URL_CHARS) {
                            finalText = "Redirect ka pata bahut " +
                                "lamba hai — download rok diya."
                        } else if (approvedOrigin == null ||
                            originOf(redirect) != approvedOrigin
                        ) {
                            finalText = "Redirect dusri site " +
                                "par ja raha tha, anumati sirf " +
                                "di gayi site ke liye thi — " +
                                "download rok diya. Naya pata: " +
                                shownUrl(redirect)
                        } else {
                            url = redirect
                        }
                    } else {
                        finalText = "Download pura nahi hua."
                    }
                }
                finalText ?: "Download pura nahi hua."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Cancel par call band hokar IOException
                // aata hai — woh nakami nahi, rukna hai.
                currentCoroutineContext().ensureActive()
                "Download nahi hua: " +
                    PromptFence.strip(CrashRecorder.cleanMessage(error.message))
                        .ifBlank { error.javaClass.simpleName }
            }
        }

    /**
     * Ek HTTP koshish. Natija joda: (redirectPata, antimText)
     * — dono me se ek hi bhara hota hai.
     */
    private suspend fun attempt(
        client: OkHttpClient,
        workspace: Workspace,
        url: String,
        pathArg: String,
        pinnedTarget: File?,
        pinnedParent: String? = null
    ): Pair<String?, String?> {
        val request = Request.Builder().url(url)
            .header("User-Agent", "Jenna/1.0")
            .build()
        // Turn ruke toh blocking execute() bhi band ho
        // (tasveer wala hi jaal) — pehle cancel ke baad
        // bhi download callTimeout tak chalta rehta tha
        // aur file workspace me aa jati thi.
        return executeCancellable(
            client.newCall(request)
        ) { response ->
            if (response.code in 300..399) {
                val location =
                    response.header("Location")?.trim()
                        ?: return null to
                            "Server ne redirect diya par naya " +
                                "pata nahi diya."
                val next = try {
                    java.net.URI(url).resolve(location).toString()
                } catch (ignored: Throwable) {
                    location
                }
                return next to null
            }
            if (!response.isSuccessful) {
                return null to "Download nahi hua (server " +
                    "jawab ${response.code}). Pata jaanch kar " +
                    "dobara bolo."
            }
            val body = response.body
                ?: return null to "Server ne khaali jawab diya."
            val declared = body.contentLength()
            if (declared > MAX_BYTES) {
                return null to "File bahut badi hai " +
                    "(${declared / 1_000_000} MB) — seema " +
                    "50 MB hai."
            }
            // Pin wala raasta wahi jo dabbe me dikha tha;
            // redirect ke pate se naam dobara nahi banta
            // aur takraav par -1 wala naam chup-chaap
            // nahi lagta. Bina pin (seedha run) purana
            // plannedTarget wala hi hisaab hai.
            val target = pinnedTarget
                ?: plannedTargetOf(
                    org.json.JSONObject()
                        .put("url", url)
                        .put("path", pathArg)
                        .toString()
                )
                ?: return null to "Save ka raasta theek " +
                    "nahi hai — workspace ke andar file " +
                    "ka naam do (jaise downloads/file.zip)."
            val rootPath = workspace.root.canonicalPath
            if (!target.canonicalPath.startsWith(
                    rootPath + File.separator
                )
            ) {
                return null to "Save ka raasta workspace " +
                    "ke bahar ja raha hai — mana hai."
            }
            if (target.exists()) {
                return null to "Usi naam ki file pehle se " +
                    "hai — alag save-raasta batao."
            }
            // §479: mkdirs/.part se pehle anumati wala
            // parent pin milao — badla ho toh mana,
            // nayi anumati lagegi.
            if (pinnedParent != null) {
                val parentBefore = try {
                    target.parentFile?.canonicalPath
                } catch (ignored: Throwable) {
                    null
                }
                if (parentBefore != pinnedParent) {
                    return null to "Save ki jagah anumati " +
                        "ke baad badal gayi — download " +
                        "roka, dobara koshish karo, nayi " +
                        "anumati lagegi."
                }
            }
            try {
                target.parentFile?.mkdirs()
            } catch (ignored: Throwable) {
            }
            // Parent link se badal gaya ho toh tmp bahar
            // nahi banege: asal parent workspace ke
            // andar hi hona chahiye.
            val parentPath = try {
                target.parentFile?.canonicalPath
            } catch (ignored: Throwable) {
                null
            }
            if (parentPath == null ||
                (parentPath != rootPath &&
                    !parentPath.startsWith(
                        rootPath + File.separator
                    ))
            ) {
                return null to "Save ka raasta workspace " +
                    "ke bahar ja raha hai — mana hai."
            }
            // Manzoor parent backups/exports ke andar
            // ho toh bhi mana: aam auzaaron ke liye woh
            // hisse band hain, download link ghum kar
            // wahan copy/secret-file nahi rakhega
            // (resolve wala hi niyam, canonical hisso par).
            val parentSegments = if (parentPath == rootPath) {
                emptyList()
            } else {
                parentPath.removePrefix(
                    rootPath + File.separator
                ).split(File.separator)
            }
            if (parentSegments.any {
                    it.equals("backups", ignoreCase = true) ||
                        it.equals("exports", ignoreCase = true)
                }
            ) {
                return null to "Save ka raasta backups/" +
                    "exports ke andar ja raha hai — mana hai."
            }
            // Pakka .part naam pehle se padi usi naam ki file ko
            // chup-chaap mita deta tha — khaali tmp naam pakdo
            // (write_file wala hi jaal).
            val part = WorkspaceFileLock.uniqueTmp(
                target.parentFile, target.name + ".part"
            ) ?: return null to "Asthayi file nahi bani — " +
                "download nahi hua."
            // Beech me fail (network kata, disk bhari,
            // cancel) ho toh aadhi .part peeche na
            // chhoote — pehle sirf too-big/rename-fail
            // par delete hota tha, exception raaste
            // par nahi. Rename ho jaye tabhi bachegi.
            var renamed = false
            try {
                var total = 0L
                var tooBig = false
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_BYTES) {
                                tooBig = true
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (tooBig) {
                    part.delete()
                    return null to "File 50 MB se badi nikli — " +
                        "download rok kar aadhi file hata di."
                }
                // Aakhri pal ki jaanch taale me: download chalte
                // beech wahi naam ki file ban gayi ho (dusra
                // tool/terminal) toh rename use chup-chaap kuchal
                // deta tha — "maujooda file kabhi upar nahi"
                // wala niyam yahi toot-ta tha.
                currentCoroutineContext().ensureActive()
                renamed = synchronized(WorkspaceFileLock.lock) {
                    val parentNow = try {
                        target.parentFile?.canonicalPath
                    } catch (ignored: Throwable) {
                        null
                    }
                    val partParentNow = try {
                        part.parentFile?.canonicalPath
                    } catch (ignored: Throwable) {
                        null
                    }
                    // Sirf "workspace ke andar" kaafi nahi:
                    // download ke beech parent link ghum
                    // kar backups/exports ya dusre folder
                    // par chala gaya ho toh file manzoor
                    // jagah ki jagah wahan chali jati thi.
                    // Aakhri parent wahi canonical hona
                    // chahiye jo shuru me manzoor tha, aur
                    // .part bhi wahi pada ho.
                    if (target.exists() ||
                        parentNow != parentPath ||
                        partParentNow != parentPath
                    ) {
                        false
                    } else {
                        part.renameTo(target)
                    }
                }
                if (!renamed) {
                    part.delete()
                    return null to "File save nahi hui — usi naam " +
                        "ki file pehle se hai ya jagah nahi. " +
                        "Alag save-raasta batao."
                }
                val type = BoundedRead.takeSafe(
                    body.contentType()?.toString() ?: "unknown", 100
                )
                // Raasta/content-type bahari data se bante
                // hain — nishan saaf. Asal (redirect ke
                // baad wala) pata bhi natije me: file
                // kahan se aayi, yeh chhupa nahi rahega.
                return null to PromptFence.strip(
                    "Download ho gaya: " +
                        "${workspace.relative(target)} " +
                        "(${total / 1024} KB, $type). " +
                        "Asal pata: " + shownUrl(url)
                )
            } finally {
                if (!renamed) {
                    try { part.delete() } catch (ignored: Throwable) { }
                }
            }
        }
    }

    /** Pate ki pehchan: scheme + host + asal port.
     *  Host na mile (ajeeb pata) toh null — woh kisi
     *  manzoor site ke barabar kabhi nahi mana jayega. */
    private fun originOf(url: String): String? = try {
        val uri = java.net.URI(url)
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)
        if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
            null
        } else {
            val port = if (uri.port >= 0) {
                uri.port
            } else if (scheme == "https") {
                443
            } else {
                80
            }
            "$scheme://$host:$port"
        }
    } catch (ignored: Throwable) {
        null
    }

    /** Natije me dikhne wala pata: rahasya saaf,
     *  nishan saaf, seema-band (query me token ho
     *  sakta hai, woh model tak nahi jayega).
     *  §451: naam-wala scrub sirf jaane-pehchane
     *  naam (token/key/…) pakadta tha — "?x=<token>"
     *  ya raaste wala magic-link token natije me
     *  kachcha jata tha. UrlShown.shown query/
     *  fragment ke saare mulya aur raaste ke
     *  token-tukde mitata hai; pattern-scrub uske
     *  upar bhi rahega. Scrub kataav se pehle.
     *  Anumati dabbe ka poora pata (summaryOf)
     *  isse achhuta hai. */
    private fun shownUrl(url: String): String =
        PromptFence.strip(
            BoundedRead.takeSafe(
                SecretGuard.scrub(
                    UrlShown.shown(
                        CrashRecorder.cleanMessage(url)
                    )
                ), 500
            )
        )

    /** Blocking execute() turn rukne par bhi band ho. */
    private suspend inline fun <T> executeCancellable(
        call: okhttp3.Call,
        block: suspend (okhttp3.Response) -> T
    ): T {
        val handle = currentCoroutineContext()[Job]
            ?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) {
                    try { call.cancel() } catch (ignored: Throwable) {}
                }
            }
        return try {
            call.execute().use { response -> block(response) }
        } finally {
            try { handle?.dispose() } catch (ignored: Throwable) {}
        }
    }

    private companion object {
        // §454 sajha download client: DNS rebinding
        // jaal (naam judte samay private nikle toh
        // connection nahi), redirect haath se,
        // kul call seema slow-drip ke khilaf.
        val downloadHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(90, TimeUnit.SECONDS)
                .dns(UrlGuard.publicOnlyDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
        const val MAX_BYTES = 50L * 1024 * 1024
        const val MAX_URL_CHARS = 4_000
        const val MAX_PATH_CHARS = 300
    }
}
