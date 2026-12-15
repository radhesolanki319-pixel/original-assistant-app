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
import com.radhe.assistant.core.NewsStore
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

    // Imaandar haalat: "listening" sirf iraada hai, asal
    // saboot onReadyForSpeech / onResults / no-match jawab
    // hai. Pehle atki hui seva bhi "sun raha hai" dikhti
    // thi aur refresh() bhi use jaga nahi pata tha.
    @Volatile
    private var lastReadyAtMs = 0L

    @Volatile
    private var lastAttemptAtMs = 0L

    @Volatile
    private var failStreak = 0

    @Volatile
    private var firstFailAtMs = 0L

    @Volatile
    private var deadReason: String? = null

    @Volatile
    private var generation = 0

    private var sessionSeq = 0
    private var readySeq = 0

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
        val now = System.currentTimeMillis()
        when {
            !settings.wakeWordEnabled ->
                "Wake word: band (Settings se chalu karo)"
            !hasMicPermission(context) ->
                "Wake word: mic anumati baki hai"
            listening && now < pausedUntilMs ->
                "Wake word: thodi der ruka hai " +
                    "(mic/awaaz ke kaaran)"
            listening && failStreak >= 3 ->
                "Wake word: sun nahi pa raha — " +
                    (deadReason ?: "lagatar galti") +
                    ". Jenna khol kar dekho."
            listening && now - lastReadyAtMs < 120_000L ->
                "Wake word: sun raha hai — " +
                    "\"${settings.wakePhraseOrDefault()}\" bolo"
            listening && now - lastAttemptAtMs < 20_000L ->
                "Wake word: chalu hai, sunna shuru ho raha hai"
            listening ->
                "Wake word: sun nahi pa raha — " +
                    "seva jawab nahi de rahi. " +
                    "Jenna khol kar dekho."
            deadReason != null ->
                "Wake word: chalu hai par band pada hai — " +
                    deadReason
            now - lastAttemptAtMs < 20_000L ->
                "Wake word: chalu hai, sunna shuru ho raha hai"
            else ->
                "Wake word: chalu hai par band pada hai — " +
                    "Jenna dobara kholo"
        }
    } catch (ignored: Throwable) {
        "Wake word: haal nahi mila"
    }

    /** Settings/service se bulao — haal ke hisaab se chalu ya band. */
    fun refresh(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        generation++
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
        // Service band hone par band karo, par beech me
        // refresh() aa gaya ho (service phir uth gayi)
        // toh naya chalu engine mat maro.
        val gen = generation
        main.post {
            try {
                if (gen == generation) stopLocked()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Kuch der chup — chat ka mic / apni awaaz khud ko na jagaye. */
    fun pauseFor(ms: Long) {
        // Band ho toh viram yaad mat rakho: baad me chalu
        // karne par engine "sun raha" dikhta par behra
        // rehta tha. Chalu viram kabhi chhota bhi nahi hoga.
        if (!listening) return
        val until = System.currentTimeMillis() + ms
        if (until > pausedUntilMs) pausedUntilMs = until
        val remaining =
            pausedUntilMs - System.currentTimeMillis()
        main.post {
            try {
                recognizer?.cancel()
            } catch (ignored: Throwable) {
            }
            scheduleRestart(remaining)
        }
    }

    private fun startLocked(ctx: Context) {
        if (listening) {
            // Atka hua engine refresh se jage: lambi der se
            // na taiyaari ka saboot, na nayi koshish, aur
            // viram bhi nahi — recognizer naya bana kar suno.
            val now = System.currentTimeMillis()
            if (now >= pausedUntilMs &&
                now - lastReadyAtMs > 45_000L &&
                now - lastAttemptAtMs > 30_000L
            ) {
                recreateLocked(ctx)
                beginListen()
            }
            return
        }
        lastAttemptAtMs = System.currentTimeMillis()
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            deadReason = "phone par sunne wali seva nahi hai"
            bellDead(ctx)
            return
        }
        try {
            val rec = recognizer
                ?: SpeechRecognizer.createSpeechRecognizer(ctx)
                    .also { recognizer = it }
            rec.setRecognitionListener(listener)
        } catch (ignored: Throwable) {
            recognizer = null
            deadReason = "sunne wali seva shuru nahi hui"
            bellDead(ctx)
            return
        }
        listening = true
        beginListen()
    }

    private fun recreateLocked(ctx: Context) {
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (ignored: Throwable) {
        }
        recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(ctx)
                .also { it.setRecognitionListener(listener) }
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun stopLocked(keepReason: Boolean = false) {
        listening = false
        main.removeCallbacksAndMessages(RESTART_TOKEN)
        main.removeCallbacksAndMessages(WATCHDOG_TOKEN)
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (ignored: Throwable) {
        }
        recognizer = null
        if (!keepReason) {
            deadReason = null
            failStreak = 0
            firstFailAtMs = 0L
            errorStreak = 0
        }
    }

    /** Seva asal me zinda hai — taiyaari/natija/no-match saboot. */
    private fun markAlive() {
        val wasFailing = failStreak > 0 || deadReason != null
        lastReadyAtMs = System.currentTimeMillis()
        readySeq = sessionSeq
        failStreak = 0
        firstFailAtMs = 0L
        errorStreak = 0
        deadReason = null
        if (wasFailing) {
            appContext?.let {
                NewsStore.clearThrottle(it, "wake_word_dead")
            }
        }
    }

    private fun noteFail(reason: String) {
        val now = System.currentTimeMillis()
        if (failStreak == 0) firstFailAtMs = now
        failStreak++
        deadReason = reason
        // Atki hui seva wahi recognizer baar-baar ghumane
        // se nahi sudhregi — har teesri galti par naya.
        if (failStreak % 3 == 0) {
            appContext?.let { recreateLocked(it) }
        }
        if (failStreak >= 5 && now - firstFailAtMs >= 60_000L) {
            appContext?.let { bellDead(it) }
        }
    }

    private fun bellDead(ctx: Context) {
        try {
            NewsStore.addThrottled(
                ctx,
                "wake_word_dead",
                "🔔",
                "Wake word sun nahi pa raha",
                "Naam lekar jagana abhi kaam nahi kar " +
                    "raha. Settings me wake word band-" +
                    "chalu karke dekho, mic anumati bhi " +
                    "jaancho."
            )
        } catch (ignored: Throwable) {
        }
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
            lastAttemptAtMs = System.currentTimeMillis()
            val seq = ++sessionSeq
            recognizer?.startListening(intent)
            // Session rakhwala: 30 second me taiyaari ka
            // saboot na mile toh seva chup-chaap mari hui
            // hai (mic kisi aur ke paas, seva gir gayi) —
            // pehle koi restart hi nahi lagta tha aur
            // haal hamesha "sun raha hai" rehta tha.
            main.removeCallbacksAndMessages(WATCHDOG_TOKEN)
            main.postAtTime(
                {
                    try {
                        if (listening && seq == sessionSeq &&
                            readySeq < seq &&
                            System.currentTimeMillis() >=
                            pausedUntilMs
                        ) {
                            noteFail(
                                "sunne wali seva jawab " +
                                    "nahi de rahi"
                            )
                            appContext?.let {
                                recreateLocked(it)
                            }
                            beginListen()
                        }
                    } catch (ignored: Throwable) {
                    }
                },
                WATCHDOG_TOKEN,
                android.os.SystemClock.uptimeMillis() + 30_000L
            )
        } catch (ignored: Throwable) {
            noteFail("sunne wali seva shuru nahi hui")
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
                markAlive()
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
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        deadReason = "mic anumati nahi mili"
                        stopLocked(keepReason = true)
                    }
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        // Seva ne jawab diya, bas kuch suna
                        // nahi — yeh zinda hone ka saboot hai.
                        markAlive()
                        scheduleRestart(600L)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        noteFail("mic kisi aur kaam me hai")
                        scheduleRestart(3_000L)
                    }
                    else -> {
                        // Pakki galtiyaan (internet nahi,
                        // Hindi pack nahi, mic band) pehle
                        // hamesha ke liye backoff me ghumti
                        // thi aur haal "sun raha hai" rehta
                        // tha. Ab wajah + bell dono imaandar.
                        noteFail(
                            when (error) {
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                                SpeechRecognizer.ERROR_SERVER,
                                SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                                    "internet/seva nahi mil rahi"
                                SpeechRecognizer.ERROR_AUDIO ->
                                    "mic se awaaz nahi aa rahi"
                                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                                    "Hindi sunne ka pack nahi hai"
                                else ->
                                    "sunne wali seva atki hai"
                            }
                        )
                        scheduleRestart(backoffMs())
                    }
                }
            } catch (ignored: Throwable) {
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {
            try {
                markAlive()
            } catch (ignored: Throwable) {
            }
        }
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
        if (command.isBlank()) {
            try {
                VoiceEngine.speak(ctx, "Haan, bolo")
            } catch (ignored: Throwable) {
            }
        }
        try {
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
            // Peeche se screen khulna Android rok de toh
            // suna hua kaam chup-chaap gayab nahi hoga —
            // bell me khabar, tap karke Jenna khulegi.
            try {
                NewsStore.addThrottled(
                    ctx,
                    "wake_open_fail",
                    "🔔",
                    "Jenna ne sun liya",
                    if (command.isBlank()) {
                        "Screen nahi khul payi. Jenna " +
                            "khol kar bolo."
                    } else {
                        "Tumhara kaam sun liya tha par " +
                            "screen nahi khuli. Jenna " +
                            "khol kar phir bolo."
                    }
                )
            } catch (ignored2: Throwable) {
            }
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
    private val WATCHDOG_TOKEN = Any()
}
