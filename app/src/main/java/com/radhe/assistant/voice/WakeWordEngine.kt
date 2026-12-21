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
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.NewsStore
import com.radhe.assistant.ui.JennaActivity
import com.radhe.assistant.ui.ChatActivity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wake word (Phase 9 bacha hissa) — naam lekar jagao.
 *
 * Pakke niyam:
 * - Default BAND. Sirf user Settings se chalu karega, mic anumati
 *   ke saath. Anumati na ho toh chup-chaap band, koi zor nahi.
 * - Sirf phone ke andar wali (on-device) SpeechRecognizer
 *   baar-baar sunti hai — aam recognizer awaaz server tak
 *   bhej sakta hai, isliye woh raasta band hai; on-device
 *   seva na mile toh wake imaandari se band rahega, koi
 *   recording rakhi nahi jati. Yeh asal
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

    // Atomic: refresh watchdog thread se aur stop main
    // se ek saath aaye toh ++ ka read-modify-write takra
    // kar ek hi peedhi de sakta tha — kataar wala refresh
    // band ke baad mic chalu kar deta tha.
    private val generation = AtomicInteger(0)

    // Har listening session ki generation. Naya session
    // shuru hone par, aur beech me cancel/viram/band/
    // jagna hone par badhti hai. Har session ka apna
    // RecognitionListener yahi generation pakad kar
    // banta hai — callback ki pehchan yahi hai.
    private val sessionSeq = AtomicInteger(0)
    private var readySeq = 0

    // Chalu session ka jhanda: cancel/viram/band par turant
    // band. Generation milan ke saath milkar purane
    // session ka der se aaya natija/galti naye session
    // ka bankar nahi chalega.
    @Volatile
    private var sessionActive = false

    // Beech me cancel/invalidate hua session jis
    // recognizer par tha, woh recognizer "tainted" hai:
    // uska der wala callback (natija/galti/taiyaari)
    // kabhi bhi aa sakta hai. Ek hi recognizer par naya
    // listener laga dene se woh purana callback NAYE
    // listener ko milta (SpeechRecognizer callback ke
    // samay ka listener dekhta hai), isliye pehchan
    // mumkin nahi hoti — pehle quarantine jhanda sirf
    // taiyaari (onReady) se pehle ke callback rok pata
    // tha, taiyaari ke baad aaya der wala callback
    // naye session ko galti se jaga sakta tha.
    // Ab ilaaj pakka hai: tainted recognizer par naya
    // session kabhi shuru nahi hota. Agle beginListen
    // par purana recognizer destroy karke naya banta
    // hai, naye session ki generation pakde hue naye
    // listener ke saath. Purane recognizer ka der wala
    // callback purane listener ko hi jayega, generation
    // mismatch par chup-chaap ignore — naye session ki
    // taiyaari ho chuki ho tab bhi. Aam taur par
    // natija/galti se khatm hue session ke baad wahi
    // recognizer chalta rehta hai (terminal callback
    // ke baad us session ka aur callback nahi aata),
    // isliye har session par naya recognizer banane ki
    // battery/bandhan lagat bhi nahi padti.
    @Volatile
    private var recognizerTainted = false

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

    // §469: mic viram malik-wise. Pehle ek hi jhanda +
    // ek hi seema thi: Kiwi mic (300s) chalte recording
    // tool (62s) seema chhoti kar deta tha aur uska
    // resume Kiwi mic khula hote hue viram kaat deta
    // tha; ulta bhi. Ab har malik (activity khud, tool
    // ka har run alag token) apna hissa rakhta hai —
    // aakhri malik hate tabhi viram tail par aata hai,
    // dohra resume dusre malik ka hissa nahi khata.
    // Map sirf pauseLock ke andar chhuta hai.
    private val micOwners = HashMap<Any, Long>()
    private val legacyMicOwner = Any()

    @Volatile
    private var micSessionOpen = false

    // Sabse badi malik-seema: natija kho jaye
    // (activity mar jaye) toh wake hamesha behra nahi.
    @Volatile
    private var micSessionUntilMs = 0L

    // Beete malik saaf + jhanda/seema taaza. Taala
    // bulane wale ke paas hona chahiye (reentrant hai).
    private fun syncMicLocked(now: Long) {
        synchronized(pauseLock) {
            val it = micOwners.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value <= now) it.remove()
            }
            micSessionUntilMs =
                micOwners.values.maxOrNull() ?: 0L
            micSessionOpen = micOwners.isNotEmpty()
            if (micSessionOpen && listening) {
                micPauseUntilMs = micSessionUntilMs
                recomputePause()
            }
        }
    }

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

    // §457: deadline padhai/likhai aur kul-viram ka
    // hisaab ek hi taale me — pauseFor/resume taala lete
    // the par onWake aur stopLocked bina taale ke wahi
    // khane badal dete the, isliye do badlav takra kar
    // purani deadline kul-viram me chipka sakte the
    // (viram jaldi khatm ya bina wajah lamba). Taala
    // reentrant hai: pauseFor/resume ke andar se bulane
    // par bhi atakta nahi, aur taale ke andar sirf
    // ank badalte hain — koi dusra taala nahi lagta,
    // deadlock ka raasta nahi.
    private fun recomputePause() {
        synchronized(pauseLock) {
            pausedUntilMs = maxOf(
                micPauseUntilMs, ttsPauseUntilMs,
                wakePauseUntilMs
            )
        }
    }

    private fun deadlineOf(reason: PauseReason): Long =
        synchronized(pauseLock) {
            when (reason) {
                PauseReason.MIC -> micPauseUntilMs
                PauseReason.TTS -> ttsPauseUntilMs
                PauseReason.WAKE -> wakePauseUntilMs
            }
        }

    private fun setDeadline(reason: PauseReason, until: Long) {
        synchronized(pauseLock) {
            when (reason) {
                PauseReason.MIC -> micPauseUntilMs = until
                PauseReason.TTS -> ttsPauseUntilMs = until
                PauseReason.WAKE -> wakePauseUntilMs = until
            }
            recomputePause()
        }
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
                    ". Kiwi khol kar dekho."
            listening && now - lastReadyAtMs < 120_000L ->
                "Wake word: sun raha hai — " +
                    "\"${settings.wakePhraseOrDefault()}\" bolo"
            listening && now - lastAttemptAtMs < 20_000L ->
                "Wake word: chalu hai, sunna shuru ho raha hai"
            listening ->
                "Wake word: sun nahi pa raha — " +
                    "seva jawab nahi de rahi. " +
                    "Kiwi khol kar dekho."
            deadReason != null ->
                "Wake word: chalu hai par band pada hai — " +
                    deadReason
            now - lastAttemptAtMs < 20_000L ->
                "Wake word: chalu hai, sunna shuru ho raha hai"
            else ->
                "Wake word: chalu hai par band pada hai — " +
                    "Kiwi dobara kholo"
        }
    } catch (ignored: Throwable) {
        "Wake word: haal nahi mila"
    }

    /** Settings/service se bulao — haal ke hisaab se chalu ya band. */
    fun refresh(context: Context) {
        try {
            val ctx = context.applicationContext
            appContext = ctx
            // Peedhi pakdo: baad me stop() aaye toh yeh
            // kataar wala refresh band ke baad mic chalu
            // nahi karega (service marne ke baad sunna
            // chalu reh jata tha).
            val gen = generation.incrementAndGet()
            main.post {
                try {
                    if (gen != generation.get()) return@post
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
            // Peedhi badha do: pehle kataar me pada
            // refresh ab purana hai, band ke baad mic
            // chalu nahi karega. Stop ke BAAD aaya
            // refresh nayi peedhi ka hai — woh chalega
            // (service phir uthi ho toh naya engine
            // nahi marega, kataar kram se chalti hai).
            generation.incrementAndGet()
            main.post {
                try {
                    stopLocked()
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
    /**
     * §469: mic viram ek malik ke naam. Malik activity
     * khud (`this`) ya tool run ka alag token hai.
     * Band haalat me bhi malik darj hota hai (mic khula
     * ho aur wake baad me chalu ho toh takraav nahi).
     */
    fun pauseMic(owner: Any, ms: Long) {
        val now = System.currentTimeMillis()
        synchronized(pauseLock) {
            val until = now + ms
            val old = micOwners[owner] ?: 0L
            if (until > old) micOwners[owner] = until
            syncMicLocked(now)
            if (!listening) return
            sessionActive = false
            sessionSeq.incrementAndGet()
            recognizerTainted = true
        }
        cancelSessionForPause()
    }

    /**
     * §469: sirf apna mic hissa hatao. Aakhri malik hate
     * tabhi viram tail par aata hai; malik na ho
     * (dohra resume) toh kuch nahi hota.
     */
    fun resumeMic(owner: Any, tailMs: Long) {
        val now = System.currentTimeMillis()
        synchronized(pauseLock) {
            val removed = micOwners.remove(owner) != null
            syncMicLocked(now)
            if (!removed) return
            if (micOwners.isNotEmpty()) return
            if (!listening) return
            setDeadline(
                PauseReason.MIC,
                now + tailMs.coerceAtLeast(0L)
            )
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

    fun pauseFor(ms: Long, reason: PauseReason): Long {
        if (reason == PauseReason.MIC) {
            pauseMic(legacyMicOwner, ms)
            return micSessionUntilMs
        }
        // Band ho toh viram yaad mat rakho: baad me chalu
        // karne par engine "sun raha" dikhta par behra
        // rehta tha. Usi wajah ka chalu viram kabhi chhota
        // nahi hoga; dusri wajah ka viram alag rehta hai.
        val deadline: Long
        synchronized(pauseLock) {
            if (!listening) return 0L
            val until = System.currentTimeMillis() + ms
            if (until > deadlineOf(reason)) {
                setDeadline(reason, until)
            }
            deadline = deadlineOf(reason)
            sessionActive = false
            sessionSeq.incrementAndGet()
            recognizerTainted = true
        }
        cancelSessionForPause()
        return deadline
    }

    private fun cancelSessionForPause() {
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
                        sessionSeq.incrementAndGet()
                        recognizerTainted = true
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
        if (reason == PauseReason.MIC) {
            resumeMic(legacyMicOwner, tailMs)
            return
        }
        val now = System.currentTimeMillis()
        synchronized(pauseLock) {
            val current = deadlineOf(reason)
            // §453: pauseFor band haalat me 0 lautata
            // hai par mic-session nishan laga deta
            // hai — onlyIfDeadline=0 par purani mari
            // deadline se mismatch karke resume laut
            // jata tha aur nishan atka rehta tha.
            // 0 tabhi mile jab koi chalu (bhavishya
            // wali) deadline na ho — saath wali
            // chat-mic pause phir bhi surakshit.
            if (onlyIfDeadline > 0L &&
                current != onlyIfDeadline
            ) {
                return
            }
            if (onlyIfDeadline == 0L && current > now) {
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
        if (!onDeviceAvailable(ctx)) {
            // Aam recognizer par girna nahi hai: lagatar
            // sunne wali awaaz server tak ja sakti thi.
            deadReason = "phone par bina-internet (on-device) " +
                "sunne wali seva nahi hai"
            bellDead(ctx)
            return
        }
        var rec: SpeechRecognizer? = null
        try {
            rec = recognizer ?: createOnDeviceRecognizer(ctx)
                ?: throw IllegalStateException("on-device nahi")
            recognizer = rec
            // Listener yaha nahi lagta: woh beginListen
            // me us session ki generation ke saath
            // banta hai.
        } catch (ignored: Throwable) {
            // Bana hua recognizer band kiye bina
            // reference phenk diya jaye toh seva
            // bandhan leak hota hai, aur agli koshish
            // dusra recognizer bana leti hai.
            try {
                rec?.destroy()
            } catch (ignored2: Throwable) {
            }
            recognizer = null
            recognizerTainted = false
            deadReason = "sunne wali seva shuru nahi hui"
            bellDead(ctx)
            return
        }
        listening = true
        beginListen()
    }

    private fun onDeviceAvailable(ctx: Context): Boolean = try {
        Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
    } catch (ignored: Throwable) {
        false
    }

    private fun createOnDeviceRecognizer(
        ctx: Context
    ): SpeechRecognizer? =
        if (onDeviceAvailable(ctx)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        } else {
            null
        }

    private fun recreateLocked(ctx: Context) {
        sessionActive = false
        // Purana recognizer destroy: uska der wala
        // callback usi ke purane listener (purani
        // generation) ko jayega aur ignore hoga.
        // Naya recognizer saaf hai, taint khatm.
        // Listener yaha nahi lagta — beginListen me
        // naye session ki generation ke saath lagega.
        try {
            recognizer?.cancel()
        } catch (ignored: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (ignored: Throwable) {
        }
        recognizerTainted = false
        var fresh: SpeechRecognizer? = null
        recognizer = try {
            fresh = createOnDeviceRecognizer(ctx)
            fresh
        } catch (ignored: Throwable) {
            // Bana hua recognizer band kiye bina kho
            // jaye toh seva bandhan leak hota hai.
            try {
                fresh?.destroy()
            } catch (ignored2: Throwable) {
            }
            null
        }
    }

    private fun stopLocked(keepReason: Boolean = false) {
        listening = false
        // Purani taiyaari/koshish ka samay band
        // haalat me "sun raha hai / shuru ho raha
        // hai" na dikhaye; dobara chalu hone par
        // startLocked/beginListen taaza samay
        // likhte hi hain.
        lastReadyAtMs = 0L
        lastAttemptAtMs = 0L
        // Band→chalu jaldi ho toh purana viram naye engine
        // ko behra na rakhe; purana session bhi bekaar.
        // Par chat mic abhi khula ho (seema bachi ho) toh
        // uska jhanda yaha mat mitao: pehle stop→start
        // par jhanda mit jata tha aur wake dusra mic
        // kholkar chat mic se takrata tha. Jhanda sirf
        // seema beetne par (beginListen) ya resume(MIC)
        // par saaf hoga; beeta hua yahi saaf kar do.
        // §469: beete malik saaf, chalu malik bachein.
        syncMicLocked(System.currentTimeMillis())
        // §457: teeno deadline saaf karna bhi usi
        // taale me — beech me pauseFor nayi deadline
        // laga de toh aadhi saaf haalat kul-viram me
        // na chipke.
        synchronized(pauseLock) {
            micPauseUntilMs = 0L
            ttsPauseUntilMs = 0L
            wakePauseUntilMs = 0L
            recomputePause()
        }
        sessionSeq.incrementAndGet()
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
        recognizerTainted = false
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
        readySeq = sessionSeq.get()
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
        // viram beet jaye tab bhi malik rokega. Beete
        // malik (natija kho gaya) yahi saaf hote hain.
        syncMicLocked(System.currentTimeMillis())
        if (micSessionOpen) {
            scheduleRestart(1_000L)
            return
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
        if (recognizer == null || recognizerTainted) {
            // Recreate gira tha (null) ya pichhla session
            // beech me cancel hua tha (tainted): tainted
            // recognizer par naya session shuru karne se
            // purana der wala callback naye listener ko
            // milkar naye session ka ban sakta tha, isliye
            // pehle naya recognizer. Null par pehle
            // startListening chup-chaap kuch nahi karta
            // tha, sessionActive sach rehta tha aur 30
            // second watchdog tak wake behra rehta tha.
            // Abhi ek koshish, na bane toh backoff par
            // phir koshish hogi.
            appContext?.let { recreateLocked(it) }
            if (recognizer == null) {
                sessionActive = false
                // On-device seva hi na ho toh backoff par
                // ghumte rehna bekaar hai — band, wajah
                // ke saath; refresh phir jaanchega.
                if (ctxNow != null && !onDeviceAvailable(ctxNow)) {
                    deadReason = "phone par bina-internet " +
                        "(on-device) sunne wali seva nahi hai"
                    bellDead(ctxNow)
                    stopLocked(keepReason = true)
                    return
                }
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
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            lastAttemptAtMs = System.currentTimeMillis()
            sessionStartedAtMs = lastAttemptAtMs
            val seq = sessionSeq.incrementAndGet()
            sessionActive = true
            // Is session ka apna listener, generation
            // pakde hue. Baad me yeh session cancel ho
            // aur naya session (naye recognizer par)
            // chalu ho jaye, tab bhi iske der wale
            // callback isi listener ko aayenge aur
            // generation mismatch par ignore honge.
            recognizer?.setRecognitionListener(
                newSessionListener(seq)
            )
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
                                seq != sessionSeq.get()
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
            // Start aadha chalu hokar gira ho toh is
            // recognizer ka der wala callback mumkin
            // hai — agla session naye recognizer par.
            recognizerTainted = true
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

    /**
     * Callback asal me chalu session ka hai kya.
     * Generation mismatch (purana/cancel kiya session),
     * session band, ya engine band — teeno par callback
     * chup-chaap ignore hoga, chahe naye session ki
     * taiyaari (onReady) ho chuki ho. Jaanch ke liye
     * alag rakha saaf hisaab.
     */
    internal fun isCurrentSessionCallback(
        capturedGeneration: Int,
        currentGeneration: Int,
        sessionActiveNow: Boolean,
        listeningNow: Boolean
    ): Boolean =
        listeningNow && sessionActiveNow &&
            capturedGeneration == currentGeneration

    private fun isCurrentSession(
        capturedGeneration: Int
    ): Boolean = isCurrentSessionCallback(
        capturedGeneration,
        sessionSeq.get(),
        sessionActive,
        listening
    )

    /**
     * Har session ka apna listener. Generation band
     * (capture) hai: purane session ka der wala
     * callback naye session ke chalte hue aaye — taiyaari
     * ke baad bhi — toh pehchana jayega aur ignore hoga.
     * Bina haal badalne wale callback (awaaz ka star
     * aadi) khaali hain, unpar pehchan ki zarurat nahi.
     */
    private fun newSessionListener(
        sessionGeneration: Int
    ): RecognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            try {
                // Cancel/band ke baad aaya in-flight natija
                // na jagaye: pehle mic/TTS ke beech purana
                // natija wake shabd pakad kar screen khol
                // sakta tha, band engine bhi jag sakta tha.
                if (!isCurrentSession(sessionGeneration)) return
                sessionActive = false
                val nowMs = System.currentTimeMillis()
                if (nowMs < pausedUntilMs) {
                    scheduleRestart(pausedUntilMs - nowMs)
                    return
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
                    // Sirf pehli (sabse pakki) parikalpana:
                    // peeche wali kam-bharose wali me wake
                    // shabd milna galat jagna tha.
                    val text = heard.firstOrNull()
                    if (text != null) {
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
                // Purane session ki der wali galti naye
                // session ko bekaar na kare, fail-ginti
                // bhi na badhaye.
                if (!isCurrentSession(sessionGeneration)) return
                val nowMs = System.currentTimeMillis()
                if (nowMs < pausedUntilMs) {
                    sessionActive = false
                    // Apne cancel ki galti fail-ginti me
                    // nahi jayegi.
                    scheduleRestart(pausedUntilMs - nowMs)
                    return
                }
                // Cancel kiye session ki der wali
                // ERROR_CLIENT yaha tak aati hi nahi:
                // woh purane listener ko jaakar generation
                // mismatch par ruk jati hai. Yaha aayi
                // galti asal chalu session ki hai, isliye
                // fail-ginti/backoff aam raaste se chalega
                // (pehle quarantine use bhi nigal jata tha
                // aur watchdog tak intezaar hota tha).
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
                // ke watchdog ko dhokha na de, aur naye
                // session ki taiyaari ke baad bhi purana
                // callback pehchana jata rahega.
                if (!isCurrentSession(sessionGeneration)) return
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
        // §457: jaanch + likhai ek hi taale me —
        // bina taale ke beech me resume/stop deadline
        // badal deta tha aur yeh purani jaanch par
        // viram phir chipka deta tha.
        synchronized(pauseLock) {
            if (until > wakePauseUntilMs) {
                setDeadline(PauseReason.WAKE, until)
            }
        }
        sessionSeq.incrementAndGet()
        sessionActive = false
        // Cancel hone wala recognizer tainted: agla
        // session naye recognizer par shuru hoga, iska
        // der wala callback purani generation par
        // ignore hoga.
        recognizerTainted = true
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
        // kaam/mic Kiwi tala par chhod degi aur PIN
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
            // bell me khabar, tap karke Kiwi khulegi.
            try {
                NewsStore.addThrottled(
                    ctx,
                    "wake_open_fail",
                    "🔔",
                    "Kiwi ne sun liya",
                    if (command.isBlank()) {
                        "Screen nahi khul payi. Kiwi " +
                            "khol kar bolo."
                    } else {
                        "Tumhara kaam sun liya tha par " +
                            "screen nahi khuli. Kiwi " +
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
            "hey kiwi"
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
        if (phrase == "hey kiwi" || phrase == "kiwi" ||
            phrase == "hey jenna" || phrase == "jenna"
        ) {
            // §496 naam Kiwi ho gaya: hey kiwi mukhya,
            // purana hey jenna bhi chalta rahega.
            base += listOf(
                "hey kiwi", "hello kiwi", "ok kiwi", "hi kiwi",
                "हे कीवी", "हेलो कीवी", "हे किवी"
            )
            if (phrase == "kiwi") {
                base += listOf("कीवी", "किवी")
            }
            // hi-IN pehchan aksar Devanagari ya alag roop deti hai.
            // Khaali naam ("जेना") sirf tab jab chuna
            // shabd khud khaali naam ho — "hey jenna"
            // chuna ho toh aam baat me naam aane se
            // jagna nahi chahiye.
            base += listOf(
                "hey jenna", "hello jenna", "ok jenna", "hi jenna",
                "हे जेना", "हेलो जेना", "हे जैना"
            )
            if (phrase == "jenna") {
                base += listOf("जेना", "जैना")
            }
        }
        if (phrase == "hey assistant" || phrase == "assistant") {
            // Purana stored shabd bhi chalta rahe.
            base += listOf(
                "hey assistant", "hello assistant", "ok assistant",
                "हे असिस्टेंट", "हेलो असिस्टेंट"
            )
            if (phrase == "assistant") {
                base += listOf("असिस्टेंट")
            }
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
