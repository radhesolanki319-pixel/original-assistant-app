package com.radhe.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.radhe.assistant.AssistantApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Call ka asal engine (§498 dusra kadam).
 *
 * CallSession haalat sambhalta hai, yeh Android wala
 * hissa hai: on-device mic loop -> bola hua dimag ko
 * (AgentEngine.reply, teen-dimag kataar peeche) ->
 * jawab VoiceEngine ki awaaz me -> phir sunna.
 *
 * Niyam:
 * - Mic sirf on-device recognizer se. Aam recognizer
 *   par girna nahi hai — call ki awaaz server tak
 *   nahi jayegi. On-device na mile toh imaandar line
 *   bol kar call band.
 * - Call chale toh wake-word mic chhod dega
 *   (pauseMic apne malik-naam se), khatm par wapas.
 * - Har ghatna generation jaanch se: purana jawab,
 *   purana mic callback, band call ke baad kuch
 *   nahi chalega.
 * - Galti Kiwi ki boli me, raw error kabhi nahi.
 * - Bolte waqt mic band rehta hai (apni awaaz khud
 *   ko tokegi). Beech me tokna abhi bargeIn() se
 *   hai — page par tap; awaaz se tokna agla charan.
 */
object CallEngine {

    interface Listener {
        fun onState(state: CallState, muted: Boolean)
        fun onHeard(text: String, final: Boolean)
        fun onReply(text: String)
        fun onRing(start: Boolean)
        fun onEnded(line: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val micOwner = Any()

    private var session: CallSession? = null
    private var listener: Listener? = null
    private var appContext: Context? = null
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0L
    private var micWanted = false
    private var speakPoll: Runnable? = null
    private var tickPoll: Runnable? = null

    val active: Boolean get() = session?.active == true
    val incoming: Boolean get() = session?.incoming == true
    val state: CallState get() = session?.state ?: CallState.IDLE
    val muted: Boolean get() = session?.muted == true

    /** User ne call dabayi. Mic anumati page pehle lega. */
    fun startOutgoing(context: Context, listener: Listener): Boolean {
        return try {
            if (active) return false
            val ctx = context.applicationContext
            if (ctx.checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                listener.onEnded(
                    "Mic ki anumati do na, phir baat karte hain."
                )
                return false
            }
            if (!onDeviceAvailable(ctx)) {
                listener.onEnded(
                    "Is phone par bina-internet sunne wali " +
                        "seva nahi hai, call abhi nahi lagegi."
                )
                return false
            }
            begin(ctx, listener)
            val actions = session!!.startOutgoing(now())
            applyActions(actions)
            notifyState()
            true
        } catch (ignored: Throwable) {
            cleanup()
            try {
                listener.onEnded("Call nahi lagi, ek baar phir try karo na.")
            } catch (ignored2: Throwable) {
            }
            false
        }
    }

    /** Kiwi khud call kare (relay hukum, §498 kadam 4). */
    fun startIncoming(context: Context, listener: Listener): Boolean {
        return try {
            if (active) return false
            begin(context.applicationContext, listener)
            val actions = session!!.startIncoming(now())
            applyActions(actions)
            notifyState()
            true
        } catch (ignored: Throwable) {
            cleanup()
            false
        }
    }

    /**
     * Page khulne par haalat wahi le jao: ghanti peeche
     * (CallRing) shuru hui thi, ab callscreen sunega.
     * Ghanti ki awaaz/khabar band karna naye listener
     * ki zimmedari hai (haalat ringing se hate tab).
     */
    fun attachListener(newListener: Listener) {
        try {
            if (active) listener = newListener
        } catch (ignored: Throwable) {
        }
    }

    fun accept() {
        try {
            val s = session ?: return
            val ctx = appContext
            if (ctx == null || !onDeviceAvailable(ctx)) {
                end(
                    "Is phone par bina-internet sunne wali " +
                        "seva nahi hai, call abhi nahi lagegi."
                )
                return
            }
            if (appContext?.checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                end("Mic ki anumati do na, phir baat karte hain.")
                return
            }
            applyActions(s.accept(now()))
            notifyState()
        } catch (ignored: Throwable) {
            end(null)
        }
    }

    fun decline() {
        try {
            val s = session ?: return
            applyActions(s.decline())
        } catch (ignored: Throwable) {
        }
        finish(null)
    }

    fun setMuted(value: Boolean) {
        try {
            val s = session ?: return
            applyActions(s.setMuted(value))
            notifyState()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Uthane ke turant baad Kiwi ki pehli line (call
     * ki wajah). Sunne ki haalat me hi chalegi.
     */
    fun speakLine(line: String) {
        try {
            if (line.isBlank()) return
            if (session?.state != CallState.LISTENING) return
            speakAside(line.trim().take(300))
        } catch (ignored: Throwable) {
        }
    }

    /** Beech me tokna: Kiwi chup, mic phir khula. */
    fun bargeIn() {
        try {
            val s = session ?: return
            generation++
            applyActions(s.bargeIn(now()))
            notifyState()
        } catch (ignored: Throwable) {
        }
    }

    fun end(line: String? = null) {
        try {
            val s = session
            if (s != null) applyActions(s.end())
        } catch (ignored: Throwable) {
        }
        finish(line)
    }

    // ---- andar ka kaam ----

    private fun now(): Long = System.currentTimeMillis()

    private fun begin(ctx: Context, listener: Listener) {
        cleanup()
        appContext = ctx
        this.listener = listener
        session = CallSession()
        generation++
        // Wake mic chhode, call wala mic ek hi rahe.
        try {
            WakeWordEngine.pauseMic(micOwner, 10 * 60_000L)
        } catch (ignored: Throwable) {
        }
        startTick()
    }

    private fun applyActions(actions: List<CallAction>) {
        for (action in actions) {
            try {
                when (action) {
                    CallAction.RING -> listener?.onRing(true)
                    CallAction.STOP_RING -> listener?.onRing(false)
                    CallAction.START_MIC -> startMic()
                    CallAction.STOP_MIC -> stopMic()
                    CallAction.STOP_SPEAKING -> {
                        cancelSpeakPoll()
                        VoiceEngine.stop()
                    }
                    CallAction.END_CALL -> Unit
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun notifyState() {
        try {
            listener?.onState(state, muted)
        } catch (ignored: Throwable) {
        }
    }

    private fun onDeviceAvailable(ctx: Context): Boolean = try {
        Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
    } catch (ignored: Throwable) {
        false
    }

    private fun startMic() {
        micWanted = true
        main.post {
            try {
                val ctx = appContext ?: return@post
                val s = session ?: return@post
                if (!micWanted || s.state != CallState.LISTENING ||
                    s.muted
                ) return@post
                // Lambi call me wake-viram taaza rakho.
                try {
                    WakeWordEngine.pauseMic(micOwner, 10 * 60_000L)
                } catch (ignored: Throwable) {
                }
                val rec = recognizer
                    ?: SpeechRecognizer
                        .createOnDeviceSpeechRecognizer(ctx)
                        .also { recognizer = it }
                val gen = generation
                rec.setRecognitionListener(listenerFor(gen))
                val intent = Intent(
                    RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                ).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                rec.startListening(intent)
            } catch (ignored: Throwable) {
                // Mic pal bhar atka ho toh thodi der me phir.
                scheduleMicRestart(800L)
            }
        }
    }

    private fun stopMic() {
        micWanted = false
        main.post {
            try {
                recognizer?.cancel()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun scheduleMicRestart(delayMs: Long) {
        if (!micWanted) return
        main.postDelayed({
            try {
                if (micWanted &&
                    session?.state == CallState.LISTENING
                ) startMic()
            } catch (ignored: Throwable) {
            }
        }, delayMs)
    }

    private fun listenerFor(gen: Long): RecognitionListener =
        object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                try {
                    if (gen != generation) return
                    val text = results
                        ?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION
                        )
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                        .orEmpty()
                    if (text.isBlank()) {
                        scheduleMicRestart(300L)
                        return
                    }
                    heard(text)
                } catch (ignored: Throwable) {
                    scheduleMicRestart(500L)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                try {
                    if (gen != generation) return
                    val text = partialResults
                        ?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION
                        )
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                        .orEmpty()
                    if (text.isNotBlank()) {
                        listener?.onHeard(text, false)
                    }
                } catch (ignored: Throwable) {
                }
            }

            override fun onError(error: Int) {
                try {
                    if (gen != generation) return
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            end(
                                "Mic ki anumati do na, " +
                                    "phir baat karte hain."
                            )
                        // Chuppi / samajh nahi aaya: call
                        // band nahi, phir sunna shuru.
                        else -> scheduleMicRestart(500L)
                    }
                } catch (ignored: Throwable) {
                }
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }

    /** Pakki baat mili: dimag ko bhejo, jawab awaaz me. */
    private fun heard(text: String) {
        val s = session ?: return
        val ctx = appContext ?: return
        if (!s.heardFinal(text, now())) {
            scheduleMicRestart(300L)
            return
        }
        stopMic()
        notifyState()
        try {
            listener?.onHeard(text, true)
        } catch (ignored: Throwable) {
        }
        val gen = ++generation
        scope.launch {
            val reply = try {
                AssistantApp.from(ctx).agent.reply(
                    userText = text,
                    onDelta = {}
                )
            } catch (ignored: Throwable) {
                ""
            }
            try {
                if (gen != generation) return@launch
                val sess = session ?: return@launch
                if (sess.state != CallState.THINKING) return@launch
                val line = reply.trim().ifBlank {
                    "Dimag abhi set nahi hai na — Settings me " +
                        "ek baar setup kar do, phir call par " +
                        "asli baat hogi."
                }
                applyActions(sess.replyReady(now()))
                notifyState()
                try {
                    listener?.onReply(line)
                } catch (ignored: Throwable) {
                }
                speakThenListen(line, gen)
            } catch (ignored: Throwable) {
                if (gen == generation) {
                    try {
                        val sess = session
                        if (sess != null &&
                            sess.state == CallState.THINKING
                        ) {
                            applyActions(sess.replyReady(now()))
                            speakThenListen(
                                "Ek pal atki hu, phir bolo na.",
                                gen
                            )
                        }
                    } catch (ignored2: Throwable) {
                    }
                }
            }
        }
    }

    private fun speakThenListen(line: String, gen: Long) {
        val ctx = appContext ?: return
        try {
            VoiceEngine.speak(ctx, line)
        } catch (ignored: Throwable) {
        }
        cancelSpeakPoll()
        val deadline = now() +
            VoiceEngine.estimateSpeakMs(line) + 4_000L
        val poll = object : Runnable {
            override fun run() {
                try {
                    if (gen != generation) return
                    val s = session ?: return
                    if (s.state != CallState.SPEAKING) return
                    if (!VoiceEngine.isSpeaking() ||
                        now() > deadline
                    ) {
                        applyActions(s.speakingDone(now()))
                        notifyState()
                        return
                    }
                    main.postDelayed(this, 300L)
                } catch (ignored: Throwable) {
                }
            }
        }
        speakPoll = poll
        // TTS shuru hone me pal lagega; pehli jaanch der se.
        main.postDelayed(poll, 900L)
    }

    private fun cancelSpeakPoll() {
        speakPoll?.let { main.removeCallbacks(it) }
        speakPoll = null
    }

    /** Ghanti band / chuppi par halki yaad. */
    private fun startTick() {
        tickPoll?.let { main.removeCallbacks(it) }
        val tick = object : Runnable {
            override fun run() {
                try {
                    val s = session ?: return
                    if (!s.active) return
                    val result = s.tick(now())
                    if (result.actions.isNotEmpty()) {
                        applyActions(result.actions)
                        if (!s.active) {
                            finish(null)
                            return
                        }
                    }
                    if (result.silenceNudge &&
                        s.state == CallState.LISTENING
                    ) {
                        speakAside("Hmm? Sun rahi hu, bolo na.")
                    }
                    main.postDelayed(this, 5_000L)
                } catch (ignored: Throwable) {
                }
            }
        }
        tickPoll = tick
        main.postDelayed(tick, 5_000L)
    }

    /** Haalat badle bina chhoti line bolna (chuppi-yaad). */
    private fun speakAside(line: String) {
        val ctx = appContext ?: return
        val gen = generation
        stopMic()
        try {
            VoiceEngine.speak(ctx, line)
        } catch (ignored: Throwable) {
        }
        main.postDelayed({
            try {
                if (gen != generation) return@postDelayed
                val s = session ?: return@postDelayed
                if (s.state == CallState.LISTENING && !s.muted) {
                    startMic()
                }
            } catch (ignored: Throwable) {
            }
        }, VoiceEngine.estimateSpeakMs(line) + 600L)
    }

    private fun finish(line: String?) {
        val l = listener
        cleanup()
        try {
            l?.onEnded(line)
        } catch (ignored: Throwable) {
        }
    }

    private fun cleanup() {
        generation++
        micWanted = false
        cancelSpeakPoll()
        tickPoll?.let { main.removeCallbacks(it) }
        tickPoll = null
        main.post {
            try {
                recognizer?.cancel()
            } catch (ignored: Throwable) {
            }
            try {
                recognizer?.destroy()
            } catch (ignored: Throwable) {
            }
            recognizer = null
        }
        try {
            WakeWordEngine.resumeMic(micOwner, 300L)
        } catch (ignored: Throwable) {
        }
        session = null
        listener = null
        appContext = null
    }
}
