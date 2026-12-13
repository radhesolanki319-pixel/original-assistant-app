package com.radhe.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.ui.JennaActivity
import com.radhe.assistant.ui.ChatActivity

/**
 * Wake word (Phase 9 bacha hissa) — naam lekar jagao.
 *
 * Pakke niyam:
 * - Default BAND. Sirf user Settings se chalu karega, mic anumati
 *   ke saath. Anumati na ho toh chup-chaap band, koi zor nahi.
 * - Phone ki apni SpeechRecognizer baar-baar sunti hai (koi
 *   bahari seva nahi, koi recording rakhi nahi jati). Yeh asal
 *   hamesha-sunne wala engine nahi hai — beech me chhote viram
 *   aate hain, battery bhi lagegi; Settings me saaf likha hai.
 * - Galti par backoff (restart toofan nahi), har raasta
 *   Throwable jaal me — awaaz atke toh app kabhi nahi giregi.
 * - Jagte hi chat khulti hai: shabd ke baad ka kaam suna ho toh
 *   seedha message, warna mic khul kar "bolo" sunta hai.
 *   Khatarnak tool par anumati dabba waisa hi lagega.
 */
object WakeWordEngine {

    @Volatile
    var listening: Boolean = false
        private set

    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var recognizer: SpeechRecognizer? = null
    private var appContext: Context? = null
    private var errorStreak = 0

    @Volatile
    private var pausedUntilMs = 0L

    fun hasMicPermission(context: Context): Boolean = try {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    } catch (ignored: Throwable) {
        false
    }

    fun statusLine(context: Context): String = try {
        val settings = AssistantApp.from(context).settings
        when {
            !settings.wakeWordEnabled ->
                "Wake word: band (Settings se chalu karo)"
            !hasMicPermission(context) ->
                "Wake word: mic anumati baki hai"
            listening ->
                "Wake word: sun raha hai — \"${settings.wakePhraseOrDefault()}\" bolo"
            else -> "Wake word: chalu hai, sunna shuru ho raha hai"
        }
    } catch (ignored: Throwable) {
        "Wake word: haal nahi mila"
    }

    /** Settings/service se bulao — haal ke hisaab se chalu ya band. */
    fun refresh(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        main.post {
            try {
                val settings = AssistantApp.from(ctx).settings
                if (settings.wakeWordEnabled && hasMicPermission(ctx)) {
                    startLocked(ctx)
                } else {
                    stopLocked()
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    fun stop() {
        main.post {
            try {
                stopLocked()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Kuch der chup — chat ka mic / apni awaaz khud ko na jagaye. */
    fun pauseFor(ms: Long) {
        pausedUntilMs = System.currentTimeMillis() + ms
        main.post {
            try {
                recognizer?.cancel()
            } catch (ignored: Throwable) {
            }
            scheduleRestart(ms)
        }
    }

    private fun startLocked(ctx: Context) {
        if (listening) return
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) return
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(ctx)
            .also { recognizer = it }
        rec.setRecognitionListener(listener)
        listening = true
        beginListen()
    }

    private fun stopLocked() {
        listening = false
        main.removeCallbacksAndMessages(RESTART_TOKEN)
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

    private fun beginListen() {
        if (!listening) return
        if (System.currentTimeMillis() < pausedUntilMs) {
            scheduleRestart(pausedUntilMs - System.currentTimeMillis())
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            recognizer?.startListening(intent)
        } catch (ignored: Throwable) {
            scheduleRestart(backoffMs())
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!listening) return
        main.removeCallbacksAndMessages(RESTART_TOKEN)
        if (appContext == null) return
        main.postAtTime(
            { beginListen() },
            RESTART_TOKEN,
            android.os.SystemClock.uptimeMillis() + delayMs.coerceAtLeast(300L)
        )
    }

    private fun backoffMs(): Long {
        errorStreak = (errorStreak + 1).coerceAtMost(6)
        return (700L shl errorStreak).coerceAtMost(15_000L)
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            try {
                val heard = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                errorStreak = 0
                val ctx = appContext
                if (ctx != null) {
                    for (text in heard) {
                        val command = matchWake(ctx, text)
                        if (command != null) {
                            onWake(ctx, command)
                            return
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
            scheduleRestart(500L)
        }

        override fun onError(error: Int) {
            try {
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        stopLocked()
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                        scheduleRestart(3_000L)
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        errorStreak = 0
                        scheduleRestart(600L)
                    }
                    else -> scheduleRestart(backoffMs())
                }
            } catch (ignored: Throwable) {
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun onWake(ctx: Context, command: String) {
        // Apni awaaz / chat mic khud ko dobara na jagaye.
        pausedUntilMs = System.currentTimeMillis() + PAUSE_AFTER_WAKE_MS
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        scheduleRestart(PAUSE_AFTER_WAKE_MS)
        try {
            if (command.isBlank()) {
                VoiceEngine.speak(ctx, "Haan, bolo")
            }
            val intent = Intent(ctx, JennaActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(ChatActivity.EXTRA_WAKE_COMMAND, command)
                putExtra(ChatActivity.EXTRA_WAKE_LISTEN, command.isBlank())
                ChatActivity.markInternal(this)
            }
            ctx.startActivity(intent)
        } catch (ignored: Throwable) {
            // Peeche se screen khulna Android roke toh bhi awaaz
            // se pata chal gaya; user app khol kar bol sakta hai.
        }
    }

    /**
     * Suna hua wake shabd hai kya. Ho toh uske baad ka kaam
     * (khaali bhi ho sakta hai), na ho toh null.
     */
    fun matchWake(context: Context, heardRaw: String): String? {
        val phrase = try {
            AssistantApp.from(context).settings.wakePhraseOrDefault()
        } catch (ignored: Throwable) {
            "hey jenna"
        }
        return matchWakePhrase(phrase, heardRaw)
    }

    /** Jaanch ke liye alag rakha saaf hisaab. */
    fun matchWakePhrase(phraseRaw: String, heardRaw: String): String? {
        val heard = normalize(heardRaw)
        if (heard.isBlank()) return null
        val variants = variantsFor(normalize(phraseRaw))
        for (variant in variants) {
            if (variant.isBlank()) continue
            // Shabd seema lazmi: wake shabd kisi bade shabd ke
            // beech me mile toh woh jagna nahi hai (jaise apna
            // shabd "ram" ho aur suna "program karo" — pehle
            // beech wala hissa milkar galat jag jata tha).
            // Pehla milan seema par na ho toh aage ke milan bhi
            // dekho, asal wala baad me ho sakta hai.
            var from = 0
            while (true) {
                val index = heard.indexOf(variant, from)
                if (index < 0) break
                val end = index + variant.length
                val pehleSaaf = index == 0 ||
                    !heard[index - 1].isLetterOrDigit()
                val baadSaaf = end >= heard.length ||
                    !heard[end].isLetterOrDigit()
                if (pehleSaaf && baadSaaf) {
                    return heard.substring(end)
                        .trim().trim(',', ':', '-').trim()
                }
                from = index + 1
            }
        }
        return null
    }

    private fun variantsFor(phrase: String): List<String> {
        val base = mutableListOf(phrase)
        if (phrase == "hey jenna" || phrase == "jenna") {
            // hi-IN pehchan aksar Devanagari ya alag roop deti hai.
            base += listOf(
                "hey jenna", "hello jenna", "ok jenna", "hi jenna",
                "हे जेना", "हेलो जेना", "जेना", "जैना", "हे जैना"
            )
        }
        if (phrase == "hey assistant" || phrase == "assistant") {
            // Purana stored shabd bhi chalta rahe.
            base += listOf(
                "hey assistant", "hello assistant", "ok assistant",
                "हे असिस्टेंट", "हेलो असिस्टेंट", "असिस्टेंट"
            )
        }
        // Lambe roop pehle, taaki baad ka kaam sahi kate.
        return base.distinct().sortedByDescending { it.length }
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private const val PAUSE_AFTER_WAKE_MS = 20_000L
    private val RESTART_TOKEN = Any()
}
