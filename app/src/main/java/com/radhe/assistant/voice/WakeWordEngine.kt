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
import com.radhe.assistant.core.AppLock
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

    // Chalu session ka jhanda: cancel/viram/band par turant
    // band. Purane session ka der se aaya natija/galatii
    // naye session ka bankar nahi chalega (sessionSeq sirf
    // watchdog dekhta tha, callback nahi).
    @Volatile
    private var sessionActive = false

    // Cancel kiye session ka der se aaya callback naye
    // session ka bankar na chale: Bundle me session id
    // hai hi nahi, isliye pehchan mumkin nahi. Cancel
    // (viram/jagna/recognizer badalna) par yeh jhanda
    // lagta hai; naye session ki taiyaari (onReady)
    // milte hi hat jata hai. Taiyaari se pehle aaya
    // pehla natija/ERROR_CLIENT purana maana jayega —
    // taiyaari ke baad aaya der wala callback ab bhi
    // pehchanna mumkin nahi, yeh imaandar seema hai
    // (viram+tail ke baad utni der ka callback asal
    // me aata bhi nahi). Taiyaari kabhi na dene wale
    // phone par sirf ek natija chhutega, phir jhanda
    // hat kar aam bartav chalega.
    @Volatile
    private var staleQuarantine = false

    // Session shuru ka samay + lagatar chhote session
    // ki ginti: seva turant no-match/khaali natija
    // dene lage toh pehle har 500-600ms par naya
    // session khulta tha (restart toofan, battery) aur
    // markAlive galti-ginti saaf karke haal bhi "sun
    // raha hai" rakhta tha. Chhota session dohrane par
    // viram badhega; aam lamba session ginti saaf karega.
    @Volatile
    private var sessionStartedAtMs = 0L

    @Volatile
    private var shortSessionStreak = 0

    private val pauseLock = Any()

    // Chat mic dialog khula hai — samay-andaze se nahi,
    // asal jhande se. Lambi dictation 30s paar kare toh
    // wake dusra mic kholkar takrata tha (busy fail +
    // jhoothi bell). pauseFor(MIC) lagata hai,
    // resume(MIC) hatata hai; cap safety-net hai.
    @Volatile
    private var micSessionOpen = false

    // Jhanda samay-seema ke saath: natija kho jaye
    // (activity mar jaye) toh wake hamesha behra nahi.
    @Volatile
    private var micSessionUntilMs = 0L

    @Volatile
    private var pausedUntilMs = 0L

    // Viram wajah-wise: mic khatm hone par sirf mic wala
    // viram hate, boli (TTS) wala bana rahe — pehle ek hi
    // deadline thi, resume ka raasta hi nahi tha, isliye
    // mic 3 second me band ho tab bhi wake pure 30 second
    // behra rehta tha. pausedUntilMs = teeno ka sabse bada.
    enum class PauseReason { MIC, TTS, WAKE }

    @Volatile
    private var micPauseUntilMs = 0L

    @Volatile
    private var ttsPauseUntilMs = 0L

    @Volatile
    private var wakePauseUntilMs = 0L

    private fun recomputePause() {
        pausedUntilMs = maxOf(
            micPauseUntilMs, ttsPauseUntilMs, wakePauseUntilMs
        )
    }

    private fun deadlineOf(reason: PauseReason): Long =
        when (reason) {
            PauseReason.MIC -> micPauseUntilMs
            PauseReason.TTS -> ttsPauseUntilMs
            PauseReason.WAKE -> wakePauseUntilMs
        }

    private fun setDeadline(reason: PauseReason, until: Long) {
        when (reason) {
            PauseReason.MIC -> micPauseUntilMs = until
            PauseReason.TTS -> ttsPauseUntilMs = until
            PauseReason.WAKE -> wakePauseUntilMs = until
        }
        recomputePause()
    }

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
            listening && micSessionOpen &&
                now < micSessionUntilMs ->
                "Wake word: thodi der ruka hai " +
                    "(mic khula hai)"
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
        try {
            val ctx = context.applicationContext
            appContext = ctx
            generation++
            main.post {
                try {
                    val settings = AssistantApp.from(ctx).settings
                    if (settings.wakeWordEnabled &&
                        hasMicPermission(ctx)
                    ) {
                        startLocked(ctx)
                    } else {
                        stopLocked()
                    }
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    fun stop() {
        try {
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
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Kuch der chup — chat ka mic / apni awaaz khud ko na
     * jagaye. Deadline turant (usi pal) lagti hai, cancel/
     * restart main par jata hai: pehle sab main.post me tha,
     * main vyast ho toh mic/TTS shuru hone ke baad bhi wake
     * sunta rehta tha. Natija: is wajah ki deadline (resume
     * me pehchan ke liye — purani boli ka resume nayi boli
     * ka viram na kaate).
     */
    fun pauseFor(ms: Long, reason: PauseReason): Long {
        // Band ho toh viram yaad mat rakho: baad me chalu
        // karne par engine "sun raha" dikhta par behra
        // rehta tha. Usi wajah ka chalu viram kabhi chhota
        // nahi hoga; dusri wajah ka viram alag rehta hai.
        val deadline: Long
        if (reason == PauseReason.MIC) {
            micSessionOpen = true
            micSessionUntilMs =
                System.currentTimeMillis() + ms
        }
        synchronized(pauseLock) {
            if (!listening) return 0L
            val until = System.currentTimeMillis() + ms
            if (until > deadlineOf(reason)) {
                setDeadline(reason, until)
            }
            deadline = deadlineOf(reason)
            sessionActive = false
            sessionSeq++
            staleQuarantine = true
        }
        try {
            main.post {
                try {
                    val nowMs = System.currentTimeMillis()
                    val micOpen = micSessionOpen &&
                        nowMs < micSessionUntilMs
                    if (nowMs < pausedUntilMs || micOpen ||
                        VoiceEngine.isSpeaking()
                    ) {
                        main.removeCallbacksAndMessages(
                            WATCHDOG_TOKEN
                        )
                        // Viram lagne ke baad par is runnable
                        // se pehle beginListen jaanch paar
                        // karke session chalu kar chuka ho
                        // sakta hai (woh main par tha, yeh
                        // post peeche khada tha) — woh
                        // session bhi bekaar karo, warna
                        // cancel ke baad aaya natija/galti
                        // naye session ki bankar chal sakta
                        // tha. Par post itna der se aaye ki
                        // viram beet gaya ho aur naya asal
                        // session chal raha ho (na viram,
                        // na mic, na boli) toh use mat
                        // kaato — pehle woh bhi cancel ho
                        // jata tha aur wake shabd kho sakta
                        // tha.
                        sessionActive = false
                        sessionSeq++
                        staleQuarantine = true
                        try {
                            recognizer?.cancel()
                        } catch (ignored: Throwable) {
                        }
                        scheduleRestart(
                            pausedUntilMs -
                                System.currentTimeMillis()
                        )
                    } else if (!sessionActive) {
                        scheduleRestart(300L)
                    }
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
        }
        return deadline
    }

    /**
     * Ek wajah ka viram jaldi khatm karo (mic band ho gaya,
     * boli khatm ho gayi). Sirf wahi wajah ghategi, dusri
     * wajah ka viram bana rahega. tailMs goonj/mic-chhodne
     * ka chhota samay hai. onlyIfDeadline diya ho toh viram
     * tabhi ghatega jab deadline wahi ho (nayi boli ka
     * viram purane resume se nahi katega). force ho toh
     * deadline beet chuki ho tab bhi tail lagega (boli
     * andaaz se lambi chali ho toh goonj ka viram bache).
     */
    fun resume(
        reason: PauseReason,
        tailMs: Long,
        onlyIfDeadline: Long = -1L,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        synchronized(pauseLock) {
            val current = deadlineOf(reason)
            if (onlyIfDeadline >= 0L &&
                current != onlyIfDeadline
            ) {
                return
            }
            if (reason == PauseReason.MIC) {
                micSessionOpen = false
                micSessionUntilMs = 0L
            }
            if (!listening) return
            // Deadline beet chuki ho tab bhi tail lagao:
            // wake busy-backoff me atka ho toh mic band
            // hone par turant sunna shuru kare, der se nahi.
            if (current <= now && !force &&
                reason != PauseReason.MIC
            ) return
            setDeadline(reason, now + tailMs.coerceAtLeast(0L))
        }
        try {
            main.post {
                try {
                    scheduleRestart(
                        (pausedUntilMs -
                            System.currentTimeMillis())
                            .coerceAtLeast(300L)
                    )
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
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
        val available = try {
            SpeechRecognizer.isRecognitionAvailable(ctx)
        } catch (ignored: Throwable) {
            false
        }
        if (!available) {
            // Pehle yeh jaanch jaal ke bahar thi: girne par
            // na wajah, na bell, haal bhi jhootha rehta tha.
            deadReason = "phone par sunne wali seva nahi hai"
            bellDead(ctx)
            return
        }
        var rec: SpeechRecognizer? = null
        try {
            rec = recognizer
                ?: SpeechRecognizer.createSpeechRecognizer(ctx)
            recognizer = rec
            rec?.setRecognitionListener(listener)
        } catch (ignored: Throwable) {
            // Listener lagte-lagte gira toh bana hua
            // recognizer band kiye bina reference phenk
            // diya jata tha — seva bandhan leak, aur agli
            // koshish dusra recognizer bana leti thi.
            try {
                rec?.destroy()
            } catch (ignored2: Throwable) {
            }
            recognizer = null
            deadReason = "sunne wali seva shuru nahi hui"
            bellDead(ctx)
            return
        }
        listening = true
        beginListen()
    }

    private fun recreateLocked(ctx: Context) {
        sessionActive = false
        // Purana recognizer tha toh uska der wala
        // callback naye session ka na bane (quarantine).
        if (recognizer != null) staleQuarantine = true
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (ignored: Throwable) {
        }
        var fresh: SpeechRecognizer? = null
        recognizer = try {
            fresh = SpeechRecognizer.createSpeechRecognizer(ctx)
            fresh?.setRecognitionListener(listener)
            fresh
        } catch (ignored: Throwable) {
            // Bana hua recognizer listener par gira toh
            // band kiye bina kho jata tha (leak).
            try {
                fresh?.destroy()
            } catch (ignored2: Throwable) {
            }
            null
        }
    }

    private fun stopLocked(keepReason: Boolean = false) {
        listening = false
        // Band→chalu jaldi ho toh purana viram naye engine
        // ko behra na rakhe; purana session bhi bekaar.
        micSessionOpen = false
        micSessionUntilMs = 0L
        micPauseUntilMs = 0L
        ttsPauseUntilMs = 0L
        wakePauseUntilMs = 0L
        recomputePause()
        sessionSeq++
        sessionActive = false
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
        shortSessionStreak = 0
        staleQuarantine = false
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
            // Yeh jaal ke bahar tha: clearThrottle girne
            // par bulane wale ka scheduleRestart reh jata
            // tha aur wake refresh tak behra padta tha.
            try {
                appContext?.let {
                    NewsStore.clearThrottle(it, "wake_word_dead")
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Session khatm hone par restart ka viram. Aam lamba
     * session (bol sunne ki asal khidki) par wahi chhota
     * viram; lagatar turant khatm hone wale session par
     * viram dugna hota jayega (seema 15 second) — seva
     * turant no-match dene lage toh restart toofan nahi.
     */
    private fun sessionRestartDelay(baseMs: Long): Long {
        val durationMs =
            System.currentTimeMillis() - sessionStartedAtMs
        shortSessionStreak = if (
            sessionStartedAtMs > 0L && durationMs in 0L..1_500L
        ) {
            (shortSessionStreak + 1).coerceAtMost(5)
        } else {
            0
        }
        return shortSessionDelayMs(baseMs, shortSessionStreak)
    }

    /** Jaanch ke liye alag rakha saaf hisaab. */
    internal fun shortSessionDelayMs(
        baseMs: Long,
        streak: Int
    ): Long =
        (baseMs shl streak.coerceIn(0, 5))
            .coerceAtMost(15_000L)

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
        // Session pehle se chalu hai toh dusra
        // startListening kabhi nahi: resume/onDone se
        // der se aaya restart runnable chalte session
        // par beginListen phir chala deta tha —
        // recognizer busy galti deta, sessionSeq badh
        // jata aur asal session ka natija bekaar ho
        // jata tha. Chalu session ka rakhwala watchdog
        // hai; yaha se sirf wapas.
        if (sessionActive) return
        if (System.currentTimeMillis() < pausedUntilMs) {
            scheduleRestart(pausedUntilMs - System.currentTimeMillis())
            return
        }
        // Boli andaaz se lambi chale (dheeri raftaar/lamba
        // jawab) toh viram beet sakta hai — boli ke beech
        // sunna shuru hua toh apni hi awaaz wake shabd
        // bankar jaga degi. Boli khatm hone tak ruko.
        if (VoiceEngine.isSpeaking()) {
            scheduleRestart(1_000L)
            return
        }
        // Chat mic khula ho toh dusra mic kabhi nahi —
        // viram beet jaye tab bhi jhanda rokega.
        if (micSessionOpen &&
            System.currentTimeMillis() < micSessionUntilMs
        ) {
            scheduleRestart(1_000L)
            return
        }
        if (micSessionOpen) {
            // Seema beet gayi, natija kho gaya hoga —
            // jhanda saaf karke sunna phir shuru.
            micSessionOpen = false
            micSessionUntilMs = 0L
        }
        // Anumati beech me chhin jaye (system setting/
        // AppOps) toh har restart par jaanch: pehle
        // beginListen anumati dekhta hi nahi tha, seva
        // ki galtiyon par backoff ghumta rehta tha aur
        // wajah bhi imaandar nahi milti thi. Anumati
        // na ho toh band, wajah ke saath — dobara mile
        // toh refresh (watchdog/Settings) jaga dega.
        val ctxNow = appContext
        if (ctxNow != null && !hasMicPermission(ctxNow)) {
            deadReason = "mic anumati nahi mili"
            stopLocked(keepReason = true)
            return
        }
        if (recognizer == null) {
            // Recreate gira tha: pehle null par
            // startListening chup-chaap kuch nahi karta
            // tha, sessionActive sach rehta tha aur 30
            // second watchdog tak wake behra rehta tha.
            // Abhi ek koshish, na bane toh backoff par
            // phir koshish hogi.
            appContext?.let { recreateLocked(it) }
            if (recognizer == null) {
                sessionActive = false
                noteFail("sunne wali seva shuru nahi hui")
                scheduleRestart(backoffMs())
                return
            }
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
            sessionStartedAtMs = lastAttemptAtMs
            val seq = ++sessionSeq
            sessionActive = true
            recognizer?.startListening(intent)
            // Session rakhwala: 30 second me taiyaari ka
            // saboot na mile toh seva chup-chaap mari hui
            // hai (mic kisi aur ke paas, seva gir gayi) —
            // pehle koi restart hi nahi lagta tha aur
            // haal hamesha "sun raha hai" rehta tha.
            // Taiyaari mil jaye par session kabhi khatm
            // hi na ho (na natija, na galti — seva beech
            // me atki) toh dusra charan 60 second aur
            // dekh kar wahi ilaaj karta hai; pehle aisa
            // session hamesha ke liye atka rehta tha,
            // wake behra aur koi restart bhi nahi lagta
            // tha. Asal wake bol 90 second se lambi
            // nahi hoti.
            fun armWatchdog(delayMs: Long, secondStage: Boolean) {
                main.postAtTime(
                    {
                        try {
                            if (!listening ||
                                seq != sessionSeq
                            ) {
                                return@postAtTime
                            }
                            val nowMs =
                                System.currentTimeMillis()
                            if (nowMs < pausedUntilMs) {
                                // Viram ke beech rakhwala
                                // khatm nahi hoga — viram
                                // ke baad phir jaancho.
                                // (pauseFor session bekaar
                                // kar deta hai, tab seq
                                // milan par yeh ruk jayega.)
                                armWatchdog(
                                    pausedUntilMs - nowMs +
                                        500L,
                                    secondStage
                                )
                                return@postAtTime
                            }
                            when {
                                readySeq < seq -> {
                                    noteFail(
                                        "sunne wali seva " +
                                            "jawab nahi de rahi"
                                    )
                                    appContext?.let {
                                        recreateLocked(it)
                                    }
                                    beginListen()
                                }
                                !sessionActive -> {
                                    // Session asal me khatm
                                    // ho chuka, restart apne
                                    // raaste par hai.
                                }
                                !secondStage -> armWatchdog(
                                    60_000L, true
                                )
                                else -> {
                                    noteFail(
                                        "sunne wali seva " +
                                            "jawab nahi de rahi"
                                    )
                                    appContext?.let {
                                        recreateLocked(it)
                                    }
                                    beginListen()
                                }
                            }
                        } catch (ignored: Throwable) {
                            // Rakhwala khud gir jaye toh bhi
                            // restart ka raasta bache —
                            // pehle chuppi me wake refresh
                            // tak behra pad sakta tha.
                            try {
                                if (listening &&
                                    !sessionActive
                                ) {
                                    scheduleRestart(backoffMs())
                                }
                            } catch (ignored2: Throwable) {
                            }
                        }
                    },
                    WATCHDOG_TOKEN,
                    android.os.SystemClock.uptimeMillis() +
                        delayMs
                )
            }
            main.removeCallbacksAndMessages(WATCHDOG_TOKEN)
            armWatchdog(30_000L, false)
        } catch (ignored: Throwable) {
            sessionActive = false
            noteFail("sunne wali seva shuru nahi hui")
            scheduleRestart(backoffMs())
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        try {
            if (!listening) return
            main.removeCallbacksAndMessages(RESTART_TOKEN)
            if (appContext == null) return
            main.postAtTime(
                {
                    // Restart runnable jaal me: beginListen
                    // ka ajnabi throw main thread gira
                    // sakta tha. Girne par backoff se phir
                    // koshish, app kabhi nahi giregi.
                    try {
                        beginListen()
                    } catch (ignored: Throwable) {
                        try {
                            sessionActive = false
                            noteFail(
                                "sunne wali seva shuru nahi hui"
                            )
                            scheduleRestart(backoffMs())
                        } catch (ignored2: Throwable) {
                        }
                    }
                },
                RESTART_TOKEN,
                android.os.SystemClock.uptimeMillis() +
                    delayMs.coerceAtLeast(300L)
            )
        } catch (ignored: Throwable) {
        }
    }

    private fun backoffMs(): Long {
        errorStreak = (errorStreak + 1).coerceAtMost(6)
        return (700L shl errorStreak).coerceAtMost(15_000L)
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            try {
                // Cancel/band ke baad aaya in-flight natija
                // na jagaye: pehle mic/TTS ke beech purana
                // natija wake shabd pakad kar screen khol
                // sakta tha, band engine bhi jag sakta tha.
                if (!listening || !sessionActive) return
                sessionActive = false
                val nowMs = System.currentTimeMillis()
                if (nowMs < pausedUntilMs) {
                    scheduleRestart(pausedUntilMs - nowMs)
                    return
                }
                if (staleQuarantine) {
                    staleQuarantine = false
                    if (readySeq < sessionSeq) {
                        // Cancel kiye session ka der wala
                        // natija (apni boli/chat mic ki
                        // awaaz ho sakti hai) — jagana
                        // nahi, naya session phir sunega.
                        scheduleRestart(500L)
                        return
                    }
                }
                // Anumati beech me gayi ho toh suna hua
                // jagayega nahi; wajah ke saath band.
                val ctxPerm = appContext
                if (ctxPerm != null &&
                    !hasMicPermission(ctxPerm)
                ) {
                    deadReason = "mic anumati nahi mili"
                    stopLocked(keepReason = true)
                    return
                }
                val heard = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty().filterNotNull()
                markAlive()
                // Boli chal rahi ho toh suna hua apni hi
                // awaaz ho sakti hai — match mat karo.
                if (VoiceEngine.isSpeaking()) {
                    scheduleRestart(1_000L)
                    return
                }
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
            scheduleRestart(sessionRestartDelay(500L))
        }

        override fun onError(error: Int) {
            try {
                if (!listening || !sessionActive) return
                val nowMs = System.currentTimeMillis()
                if (nowMs < pausedUntilMs) {
                    sessionActive = false
                    // Apne cancel ki galti fail-ginti me
                    // nahi jayegi.
                    scheduleRestart(pausedUntilMs - nowMs)
                    return
                }
                if (staleQuarantine &&
                    error == SpeechRecognizer.ERROR_CLIENT &&
                    readySeq < sessionSeq
                ) {
                    // Cancel kiye session ki der wali
                    // ERROR_CLIENT: naya session asal me
                    // chal raha ho sakta hai, use bekaar
                    // mat karo aur fail-ginti bhi mat
                    // badhao. Yeh asal naye session ki
                    // galti ho toh watchdog (30s, taiyaari
                    // nahi) recognizer badal kar jaga dega.
                    staleQuarantine = false
                    return
                }
                sessionActive = false
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        deadReason = "mic anumati nahi mili"
                        stopLocked(keepReason = true)
                    }
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        // Seva ne jawab diya, bas kuch suna
                        // nahi — yeh zinda hone ka saboot hai.
                        // Turant dohrane par viram badhega
                        // (restart toofan band).
                        markAlive()
                        scheduleRestart(sessionRestartDelay(600L))
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        // Mic lambe samay busy ho toh pehle
                        // har 3 second par koshish + har
                        // teesri par recognizer badalna
                        // ghumta rehta tha. Ab backoff:
                        // pehli koshish jaldi (mic chhut-te
                        // hi), dohrane par viram badhega.
                        noteFail("mic kisi aur kaam me hai")
                        scheduleRestart(backoffMs())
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
                // Purane session ki taiyaari naye session
                // ke watchdog ko dhokha na de.
                if (!sessionActive) return
                // Naye session ki taiyaari mil gayi —
                // purane callback ki quarantine khatm.
                staleQuarantine = false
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
        // Wake viram bhi wajah-wise aur kabhi chhota nahi:
        // pehle seedha assignment lambi TTS pause ko kaat
        // sakta tha, boli ke beech khud jagna mumkin tha.
        val until =
            System.currentTimeMillis() + PAUSE_AFTER_WAKE_MS
        if (until > wakePauseUntilMs) {
            setDeadline(PauseReason.WAKE, until)
        }
        sessionSeq++
        sessionActive = false
        staleQuarantine = true
        shortSessionStreak = 0
        main.removeCallbacksAndMessages(WATCHDOG_TOKEN)
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        scheduleRestart(
            pausedUntilMs - System.currentTimeMillis()
        )
        // Screen khulne ke baad wake viram ka kaam khatm:
        // mic khule toh mic-viram, jawab bole toh TTS-viram
        // sambhalega. Warna mic jaldi band ho tab bhi wake
        // 20 second behra rehta. Beech me naya wake viram
        // laga ho toh use haath nahi lagega.
        val wakeDeadline = wakePauseUntilMs
        // Wake viram tabhi jaldi hate jab mic/boli ka viram
        // asal me lag chuka ho. Kaam sochne me der lage aur
        // koi viram na ho toh wake phir sunega aur dohra
        // jagna chalta turn kaat dega — tab har 2.5 second
        // phir jaancho, wake deadline tak.
        fun checkWakeResume() {
            main.postDelayed({
                try {
                    if (wakePauseUntilMs != wakeDeadline) {
                        return@postDelayed
                    }
                    val now = System.currentTimeMillis()
                    if (micPauseUntilMs > now ||
                        ttsPauseUntilMs > now
                    ) {
                        resume(PauseReason.WAKE, 300L)
                    } else if (now < wakeDeadline) {
                        checkWakeResume()
                    }
                } catch (ignored: Throwable) {
                }
            }, 2_500L)
        }
        checkWakeResume()
        // Tala laga ho toh "Haan, bolo" bhi nahi: suna
        // kaam/mic Jenna tala par chhod degi aur PIN
        // khulne par imaandar note degi — purana kaam
        // khulne ke baad apne aap kabhi nahi chalega.
        // Screen phir bhi khulegi taaki PIN daal sake.
        // Tala-jaanch gir jaye toh tala laga hi maano
        // (boli nahi) par screen phir bhi khulegi —
        // pehle throw onResults ke jaal me jaakar
        // jagna hi chup-chaap kho deta tha.
        val locked = try {
            AppLock.isLocked(ctx)
        } catch (ignored: Throwable) {
            true
        }
        if (command.isBlank() && !locked) {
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
                ChatActivity.markInternal(ctx, this)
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
