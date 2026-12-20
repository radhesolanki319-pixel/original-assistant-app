package com.radhe.assistant.voice

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.core.SecretGuard
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Awaaz (Phase 9) — phone ki apni TextToSpeech se jawab bolna.
 *
 * Niyam: engine lazy banta hai (startup par kabhi nahi), har
 * raasta Throwable jaal me hai — awaaz atke toh chat kabhi nahi
 * rukegi. Bolne se pehle text saaf hota hai: code, link, nishan
 * awaaz me nahi padhe jate.
 *
 * Natural boli (2026-12-14, user: "sab kuch max natural"):
 * jawab ek saans me robot jaise nahi padha jata. Chhote-chhote
 * tukde, beech me saans ke rukav, mood ke hisaab se dheere-tez
 * aur awaaz ka utaar-chadhaav. Emoji awaaz me kabhi nahi padhe
 * jate — woh mood batate hain, boli ka hissa nahi bante.
 * Seema: phone ki TTS awaaz hi hai; asal hasna/rona TTS nahi
 * kar sakta, sirf halki hasi wala shabd aur mood ki raftaar.
 */
object VoiceEngine {

    @Volatile
    private var tts: TextToSpeech? = null

    // §399: tala sirf speak() ke darwaze par jaancha
    // jata tha — lamba jawab queue me pada ho aur
    // beech me AppLock lag jaye toh band app ke peeche
    // private jawab bolta rehta tha. Har tukde ke
    // onStart par tala dobara jaancha jayega, isliye
    // app context yaha rakha hai.
    @Volatile
    private var appContextRef: Context? = null
    private val ready = AtomicBoolean(false)
    private val starting = AtomicBoolean(false)

    // Boli ka tala: speak tool agent thread se, stop/speak
    // button main se, TTS callback apne thread se aata hai.
    // Peedhi jaanch aur engine.speak alag-alag pal the —
    // stop ke baad bhi purana tukda queue me jud sakta tha,
    // aur do boli ek dusre ko kaat kar purani jeet sakti
    // thi. Har tukda + stop ab ek hi tale me hai.
    private val speechLock = Any()

    // Engine ki pehchan: timeout par purana engine band
    // karke naya banta hai, par purane ka der se aaya init
    // callback naye engine ko ready/fail ghoshit kar sakta
    // tha. Callback sirf apni peedhi par chalega.
    private var engineSeq = 0L

    @Volatile
    private var pending: Triple<String, String, Long>? = null

    @Volatile
    private var pendingSinceMs = 0L

    // Boli ki peedhi: stop()/nayi boli purani peedhi ke
    // bache tukde rok deti hai — pehle enqueue chalte
    // samay stop aaye toh baaki tukde phir bhi jud jate the.
    private val generation = AtomicLong(0L)

    /** Aakhri tukde ki pehchan — bolna khatam hua ya nahi,
     *  isSpeaking imaandari se yahi batata hai. */
    @Volatile
    private var lastUtteranceId: String? = null

    @Volatile
    private var speakingNow = false

    // Boli ki andaaz-deadline: TTS callback kho jaye
    // (tukda ERROR, engine mara) toh speakingNow hamesha
    // atka rehta tha aur wake-word mic kabhi nahi khulta
    // tha. Deadline beetne par jhanda khud saaf hoga.
    @Volatile
    private var speakingUntilMs = 0L

    @Volatile
    private var utteranceSeq = 0L

    /** Voice page ka chuna andaaz/raftaar — har speak par
     *  stored setting se taaza (tick/slider asal me lage). */
    @Volatile
    private var voiceStyle = "warm"

    @Volatile
    private var voiceSpeed = 1.0f

    // Chalu boli ke wake-viram ki deadline: resume sirf
    // tabhi lage jab deadline wahi ho — purani boli ka
    // onDone/stop nayi boli ka viram na kaat de.
    @Volatile
    private var ttsPauseDeadline = 0L

    /** Engine ek baar fail ho jaye toh wajah imaandari se batao,
     *  hamesha "taiyaar ho rahi hai" nahi. Par fail hamesha ke
     *  liye bhi nahi: user TTS setting theek kar le ya engine
     *  pal bhar atka ho, toh thodi der baad ek koshish phir
     *  hogi — pehle app band kiye bina awaaz kabhi wapas
     *  aati hi nahi thi. */
    @Volatile
    private var failedAtMs = 0L

    /** Jawab bolo. Engine taiyaar na ho toh peeche banega, phir bolega. */
    fun speak(context: Context, rawText: String): String {
        return try {
            // Ek hi darwaza: tala laga ho toh awaaz se kuch
            // bahar nahi jayega, chahe bulane wala koi bhi ho.
            appContextRef = context.applicationContext
            if (AppLock.isLocked(context)) {
                return "Pehle tala kholo na, phir bolungi."
            }
            // Seema sabse pehle: lakhon akshar par
            // scrub/regex pass chalana hi mehenga tha,
            // bolna toh $MAX_SPEAK_CHARS tak hi hai.
            // §457: par seema thik scrub se pehle katne
            // par seema par phansa rahasya aadha kat kar
            // scrub ki pehchan se bach jata tha aur
            // aadha awaaz me padha jata tha. Isliye
            // thodi badi khidki scrub karo, phir asal
            // seema kato — rahasya poora dikhega toh
            // mitega bhi poora.
            val rawText =
                com.radhe.assistant.core.BoundedRead
                    .takeSafe(
                        SecretGuard.scrub(
                            com.radhe.assistant.core
                                .BoundedRead.takeSafe(
                                    rawText,
                                    MAX_SPEAK_CHARS + 1024
                                )
                        ),
                        MAX_SPEAK_CHARS
                    )
            try {
                val settings = AssistantApp.from(context).settings
                voiceStyle = settings.voiceStyle
                voiceSpeed = settings.voiceSpeed
            } catch (ignored: Throwable) {
            }
            val mood = detectMood(rawText)
            var text = cleanForSpeech(rawText)
            if (text.isBlank() && mood == "khush" &&
                rawText.any { it.code > 0x2000 }
            ) {
                // Sirf hasi wala emoji aaya tha — jawab bhi
                // halki hasi hi hai, khaali chup nahi.
                text = "hehe"
            }
            if (text.isBlank() ||
                text.none { it.isLetterOrDigit() }
            ) {
                // Sirf "..." / "?!" jaisa text: tukde bante
                // hi nahi the, enqueue false deta tha aur
                // sehatmand engine fail ghoshit hokar band
                // ho jata tha, phir 60 second awaaz band.
                return "Bolne ke liye kuch nahi hai."
            }
            synchronized(speechLock) {
                if (pending != null && !ready.get() &&
                    pendingSinceMs > 0L &&
                    System.currentTimeMillis() -
                    pendingSinceMs > PENDING_TIMEOUT_MS
                ) {
                    // Init callback kabhi aaya hi nahi aur
                    // user baar-baar bolne ko keh raha hai:
                    // har speak pendingSince taaza kar deta
                    // tha, isliye timeout kabhi lagta hi
                    // nahi tha aur awaaz hamesha "taiyaar ho
                    // rahi hai" par atki rehti thi. Atka
                    // engine band, isi boli se nayi koshish.
                    markFailed(tts)
                    failedAtMs = 0L
                }
            }
            if (failedAtMs > 0L &&
                System.currentTimeMillis() - failedAtMs <
                RETRY_AFTER_MS
            ) {
                return "Awaaz nahi chali — phone ki TTS setting " +
                    "jaancho (Settings > Text-to-speech)."
            }
            failedAtMs = 0L
            // Peedhi sirf asal boli par badhe: pehle khaali/
            // fail wali speak() bhi peedhi badha deti thi aur
            // engine bante-bante queued boli chup-chaap gir
            // jati thi (gen milta hi nahi tha).
            // Peedhi + viram + pending/engine faisla ek hi
            // tale me: stop iske beech ghus kar pending
            // saaf kare aur phir yeh boli use phir zinda
            // kar de, aisa nahi hoga.
            var engineToUse: TextToSpeech? = null
            var myDeadline = 0L
            val gen: Long
            synchronized(speechLock) {
                gen = generation.incrementAndGet()
                // Apni awaaz wake recognizer ko na jagaye
                // aur bolte samay user ki baat bhi na
                // khoye — pehle sirf jagte samay viram
                // lagta tha, aam jawab ki awaaz recognizer
                // sun sakta tha.
                try {
                    ttsPauseDeadline = WakeWordEngine.pauseFor(
                        pauseEstimateMs(text),
                        WakeWordEngine.PauseReason.TTS
                    )
                    myDeadline = ttsPauseDeadline
                } catch (ignored: Throwable) {
                }
                val engine = tts
                if (engine != null && ready.get()) {
                    engineToUse = engine
                } else {
                    pending = Triple(text, mood, gen)
                    // Intezaar ki ghadi pehli pending boli
                    // se chalegi: har nayi speak use taaza
                    // kar de toh 30 second se kam antar par
                    // bolne se atka engine kabhi timeout
                    // par aata hi nahi tha.
                    if (pendingSinceMs == 0L) {
                        pendingSinceMs =
                            System.currentTimeMillis()
                    }
                }
            }
            val engine = engineToUse
            if (engine != null) {
                if (enqueue(engine, text, mood, gen)) {
                    "Bol rahi hu."
                } else {
                    // Engine mara hua hai par ready jhanda
                    // purana tha — "bol rahi hu" jhooth hota.
                    // Peedhi jaanch aur markFailed ek hi
                    // tale me: beech me nayi boli sehatmand
                    // enqueue kar chuki ho toh purani fail
                    // use band nahi karegi.
                    var failed = false
                    // §467: tala beech me lag jaye toh
                    // enqueue lock ki wajah se false deta
                    // hai — woh engine ki galti nahi.
                    // Pehle sehatmand engine band hokar
                    // 60s jhootha TTS-setting sandesh
                    // deta tha, tala khulne ke baad bhi.
                    val lockedNow = try {
                        AppLock.isLocked(context)
                    } catch (ignored: Throwable) {
                        false
                    }
                    synchronized(speechLock) {
                        if (!lockedNow &&
                            gen == generation.get()
                        ) {
                            markFailed(engine)
                            failed = true
                        }
                        // §469: tala par boli giri, kuch
                        // bola hi nahi — wake ka andaaz
                        // viram (~3 minute tak) bhi hatao.
                        // Peedhi jaanch lazmi: nayi boli
                        // ko wahi purani deadline mili ho
                        // sakti hai, sirf deadline-milan
                        // uska viram kaat deta.
                        if (lockedNow &&
                            gen == generation.get()
                        ) {
                            try {
                                WakeWordEngine.resume(
                                    WakeWordEngine
                                        .PauseReason.TTS,
                                    300L,
                                    onlyIfDeadline =
                                        myDeadline
                                )
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                    when {
                        lockedNow ->
                            "Pehle tala kholo na, phir bolungi."
                        failed ->
                            "Awaaz nahi chali — phone ki " +
                                "TTS setting jaancho " +
                                "(Settings > " +
                                "Text-to-speech)."
                        isSpeaking() -> "Bol rahi hu."
                        else -> "Awaaz band kar di."
                    }
                }
            } else {
                startEngine(context.applicationContext)
                "Awaaz taiyaar ho rahi hai, ek pal me bolungi."
            }
        } catch (ignored: Throwable) {
            "Awaaz nahi chali — phone ki TTS setting jaancho."
        }
    }

    fun stop() {
        try {
            val deadline: Long
            synchronized(speechLock) {
                generation.incrementAndGet()
                pending = null
                pendingSinceMs = 0L
                speakingNow = false
                speakingUntilMs = 0L
                lastUtteranceId = null
                deadline = ttsPauseDeadline
                // Tale ke andar: enqueue ka tukda ya toh
                // isse pehle queue me gaya (yeh stop use
                // kaatega) ya iske baad peedhi jaanch par
                // rukega. Stop ke baad bolna mumkin nahi.
                tts?.stop()
            }
            // Boli ruk gayi toh wake andaaz-wale pure samay
            // behra nahi rahega.
            WakeWordEngine.resume(
                WakeWordEngine.PauseReason.TTS, 300L,
                onlyIfDeadline = deadline
            )
        } catch (ignored: Throwable) {
        }
    }

    fun isSpeaking(): Boolean = try {
        synchronized(speechLock) {
        if (pending != null && pendingSinceMs > 0L &&
            System.currentTimeMillis() - pendingSinceMs >
            PENDING_TIMEOUT_MS
        ) {
            // TTS init callback kabhi aaya hi nahi (seva
            // mari hui): pending+starting hamesha latke
            // rehte, isSpeaking hamesha sach aur wake mic
            // hamesha behra rehta tha. Atka engine band,
            // retry samay ke baad apne aap hoga.
            markFailed(tts)
            starting.set(false)
        }
        if (speakingNow && speakingUntilMs > 0L &&
            System.currentTimeMillis() > speakingUntilMs &&
            tts?.isSpeaking != true
        ) {
            // Callback kabhi aaya hi nahi — atka jhanda saaf.
            speakingNow = false
            speakingUntilMs = 0L
            lastUtteranceId = null
        }
        speakingNow || tts?.isSpeaking == true || pending != null
        }
    } catch (ignored: Throwable) {
        false
    }

    /** Kitni der bolegi, andaaz — avatar ke honth utni der
     *  hilte rahein, awaaz se mismatch na ho. */
    fun estimateSpeakMs(rawText: String): Long {
        val chars = cleanForSpeech(rawText).length
        return (900L + chars * 72L).coerceIn(1_200L, 45_000L)
    }

    /**
     * Wake-viram ka andaaz: raftaar dheeri ho toh boli
     * lambi chalegi, 45 second ki seema bhi yaha nahi —
     * viram chhota pada toh apni awaaz khud ko jaga degi.
     * (beginListen me isSpeaking jaanch dusri suraksha hai.)
     */
    private fun pauseEstimateMs(text: String): Long {
        val chars = text.length
        val rate = (voiceSpeed * 0.9f).coerceIn(0.4f, 1.5f)
        return ((900L + chars * 72L) / rate).toLong()
            .coerceIn(1_500L, 180_000L) + 1_500L
    }

    fun isReady(): Boolean = ready.get()

    private fun startEngine(appContext: Context) {
        if (!starting.compareAndSet(false, true)) return
        var token = -1L
        synchronized(speechLock) {
            // Boli ne pending rakhi, phir onInit ne use
            // utha kar engine ready kar diya, aur boli
            // wala thread ab startEngine par aaya: ready
            // engine ke upar dusra engine banane se purana
            // bandhan leak hota tha aur ready jhanda naye
            // (abhi bane nahi) engine par lag jata tha —
            // agli boli ERROR par sehatmand awaaz band.
            if (ready.get() && tts != null) {
                starting.set(false)
                return
            }
            // Purana engine pada hai par ready nahi aur koi
            // init bhi nahi chal raha (callback beech me
            // gira tha): use band kiye bina naya banane se
            // purana TTS bandhan leak hota tha.
            val old = tts
            if (old != null && !ready.get()) {
                tts = null
                try {
                    old.shutdown()
                } catch (ignored: Throwable) {
                }
            }
            token = ++engineSeq
        }
        try {
            // Constructor + assignment ek hi tale me: init
            // callback dusre thread par turant aa jaye toh
            // use apna engine tts me mila hi milega, khaali
            // dekh kar woh sehatmand engine fail nahi karega.
            synchronized(speechLock) {
                if (token != engineSeq) return
                tts = TextToSpeech(
                appContext,
                object : TextToSpeech.OnInitListener {
                    override fun onInit(status: Int) {
                        try {
                            var engine: TextToSpeech? = null
                            var queued:
                                Triple<String, String, Long>? =
                                null
                            synchronized(speechLock) {
                                // Purane engine ka der se aaya
                                // callback naye engine ki
                                // haalat nahi badlega.
                                if (token != engineSeq) return
                                engine = tts
                                if (status !=
                                    TextToSpeech.SUCCESS
                                ) {
                                    pending = null
                                    pendingSinceMs = 0L
                                    // Fail yahi, tale ke andar
                                    // pakka karo: tale ke bahar
                                    // markFailed tak nayi boli
                                    // pending rakh chuki hoti
                                    // thi aur woh chup-chaap
                                    // kat jati thi, phir 60
                                    // second retry bhi band.
                                    markFailed(engine)
                                } else {
                                    pickLanguage(engine)
                                    ready.set(true)
                                    queued = pending
                                    pending = null
                                    pendingSinceMs = 0L
                                    val q = queued
                                    // §469: tala-jaanch
                                    // jaal me — throw ho
                                    // toh tala laga maano,
                                    // boli + viram chup-
                                    // chaap na khoyein.
                                    val lockedNow = try {
                                        AppLock.isLocked(
                                            appContext
                                        )
                                    } catch (
                                        ignored: Throwable
                                    ) {
                                        true
                                    }
                                    if (q != null &&
                                        q.first.isNotBlank() &&
                                        q.third ==
                                        generation.get() &&
                                        !lockedNow
                                    ) {
                                        // Engine der se bana ho
                                        // toh pehla viram beet
                                        // chuka ho sakta hai —
                                        // boli se pehle taaza
                                        // viram, warna apni
                                        // awaaz jaga degi.
                                        try {
                                            ttsPauseDeadline =
                                                WakeWordEngine
                                                    .pauseFor(
                                                        pauseEstimateMs(
                                                            q.first
                                                        ),
                                                        WakeWordEngine
                                                            .PauseReason
                                                            .TTS
                                                    )
                                        } catch (
                                            ignored: Throwable
                                        ) {
                                        }
                                    } else {
                                        queued = null
                                        // §469: tala par
                                        // pending boli giri
                                        // toh wake viram bhi
                                        // hatao (peedhi
                                        // jaanch ke saath).
                                        if (q != null &&
                                            q.third ==
                                            generation.get() &&
                                            lockedNow
                                        ) {
                                            try {
                                                WakeWordEngine
                                                    .resume(
                                                        WakeWordEngine
                                                            .PauseReason
                                                            .TTS,
                                                        300L,
                                                        onlyIfDeadline =
                                                            ttsPauseDeadline
                                                    )
                                            } catch (
                                                ignored: Throwable
                                            ) {
                                            }
                                        }
                                    }
                                }
                            }
                            val q = queued
                            if (status != TextToSpeech.SUCCESS) {
                                // Upar tale ke andar ho chuka.
                            } else if (q != null) {
                                val eng = engine
                                if (eng == null ||
                                    !enqueue(
                                        eng, q.first,
                                        q.second, q.third
                                    )
                                ) {
                                    // Stop/nayi boli se ruka
                                    // enqueue engine ki galti
                                    // nahi hai. Jaanch aur
                                    // markFailed ek tale me,
                                    // warna beech me aayi nayi
                                    // boli kat sakti thi.
                                    synchronized(speechLock) {
                                        if (q.third ==
                                            generation.get()
                                        ) {
                                            markFailed(eng)
                                        }
                                    }
                                }
                            }
                        } catch (ignored: Throwable) {
                        } finally {
                            synchronized(speechLock) {
                                if (token == engineSeq) {
                                    starting.set(false)
                                }
                            }
                        }
                    }
                }
                )
            }
        } catch (ignored: Throwable) {
            // Engine bante-bante gira: pending saaf karo,
            // warna isSpeaking hamesha sach dikhata aur
            // wake-word apni hi awaaz samajh kar atka rehta.
            // Sirf apni peedhi par — purani koshish ki galti
            // naye engine ki pending na kaate.
            synchronized(speechLock) {
                if (token == engineSeq) {
                    pending = null
                    pendingSinceMs = 0L
                    markFailed(tts)
                    starting.set(false)
                }
            }
        }
    }

    /** Fail ka nishan + purana engine saaf; retry samay ke baad. */
    private fun markFailed(engine: TextToSpeech?) {
        val deadline: Long
        synchronized(speechLock) {
            // Purane engine ki fail-khabar naye engine ki
            // ready/pending/speaking haalat nahi kaategi —
            // pehle der se aayi fail nayi sehatmand awaaz
            // ko bhi band kar deti thi.
            if (engine != null && tts !== engine) {
                try {
                    engine.shutdown()
                } catch (ignored: Throwable) {
                }
                return
            }
            if (engine == null && tts != null) return
            deadline = ttsPauseDeadline
            // Is engine ka koi der se aaya callback ab
            // haalat nahi badlega.
            engineSeq++
            starting.set(false)
            failedAtMs = System.currentTimeMillis()
            // Engine band ho raha hai, callback ab kabhi
            // nahi aayega — speaking jhanda yahi saaf karo,
            // warna wake-word hamesha behra rehta.
            speakingNow = false
            speakingUntilMs = 0L
            lastUtteranceId = null
            pending = null
            pendingSinceMs = 0L
            ready.set(false)
            if (tts === engine) tts = null
            try {
                engine?.shutdown()
            } catch (ignored: Throwable) {
            }
        }
        // Boli hui hi nahi toh wake ka viram bhi nahi.
        try {
            WakeWordEngine.resume(
                WakeWordEngine.PauseReason.TTS, 0L,
                onlyIfDeadline = deadline
            )
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Jenna ki awaaz — garam, dostana ladki wali awaaz
     * (Jenna.anti ki hi-IN-SwaraNeural wali pasand; phone par
     * usi rang ki Hindi female voice khojte hain). Hindi pehle,
     * na mile toh phone ki apni bhasha.
     */
    private fun pickLanguage(engineIn: TextToSpeech?) {
        val engine = engineIn ?: return
        try {
            val hindi = Locale("hi", "IN")
            val result = engine.setLanguage(hindi)
            if (result == TextToSpeech.LANG_MISSING_DATA ||
                result == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine.language = Locale.getDefault()
            }
            pickJennaVoice(engine)
            engine.setSpeechRate(0.98f)
            engine.setPitch(1.05f)
            try {
                engine.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {
                            // §399: har tukda shuru hone par
                            // tala jaancho — beech me tala
                            // laga ho toh queue wahi roko,
                            // band app ke peeche private
                            // jawab nahi bolega.
                            val ctx = appContextRef
                            if (ctx != null &&
                                try {
                                    AppLock.isLocked(ctx)
                                } catch (ignored: Throwable) {
                                    false
                                }
                            ) {
                                stop()
                                return
                            }
                            // Stop ke baad der se aaya onStart
                            // speaking jhanda phir khada kar
                            // deta tha aur deadline bhi nahi
                            // bachi thi — isSpeaking hamesha
                            // sach, wake mic hamesha behra.
                            // Sirf aakhri tukde ka onStart.
                            synchronized(speechLock) {
                                if (id != null &&
                                    id == lastUtteranceId
                                ) {
                                    speakingNow = true
                                }
                            }
                        }

                        override fun onDone(id: String?) {
                            val doneDeadline: Long
                            synchronized(speechLock) {
                                if (id == null ||
                                    id != lastUtteranceId
                                ) {
                                    return
                                }
                                speakingNow = false
                                speakingUntilMs = 0L
                                doneDeadline = ttsPauseDeadline
                            }
                            // Boli asal me khatm — wake
                            // andaaz se pehle sunega.
                            // force: andaaz beet chuka
                            // ho tab bhi goonj ka chhota
                            // viram bache.
                            WakeWordEngine.resume(
                                WakeWordEngine.PauseReason.TTS,
                                800L,
                                onlyIfDeadline = doneDeadline,
                                force = true
                            )
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            val errorDeadline: Long
                            synchronized(speechLock) {
                                if (id == null ||
                                    id != lastUtteranceId
                                ) {
                                    return
                                }
                                speakingNow = false
                                speakingUntilMs = 0L
                                errorDeadline = ttsPauseDeadline
                            }
                            WakeWordEngine.resume(
                                WakeWordEngine.PauseReason.TTS,
                                300L,
                                onlyIfDeadline = errorDeadline
                            )
                        }
                    }
                )
            } catch (ignored: Throwable) {
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Hindi female voice mile toh wahi Jenna ki awaaz hai. */
    private fun pickJennaVoice(engine: TextToSpeech) {
        try {
            val voices = engine.voices ?: return
            val hindiVoices = voices.filter {
                it.locale?.language == "hi"
            }
            val female = hindiVoices.firstOrNull { voice ->
                val name = voice.name.lowercase()
                "female" in name || "swara" in name ||
                    "neerja" in name || "-f-" in name ||
                    name.endsWith("-f") || "aria" in name
            } ?: hindiVoices.firstOrNull {
                val name = it.name.lowercase()
                "male" !in name && "-m-" !in name
            }
            if (female != null) {
                engine.voice = female
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Mood ke hisaab se raftaar/awaaz — ek hi robot lay nahi. */
    private fun moodVoice(mood: String): Triple<Float, Float, Float> =
        when (mood) {
            // rate, pitch, volume
            "khush" -> Triple(1.04f, 1.12f, 1.0f)
            "pyaar" -> Triple(0.93f, 1.10f, 0.92f)
            "sharma" -> Triple(0.95f, 1.13f, 0.88f)
            "gussa" -> Triple(1.02f, 0.98f, 0.96f)
            "udaas" -> Triple(0.88f, 0.97f, 0.85f)
            "thakaan" -> Triple(0.86f, 0.96f, 0.82f)
            else -> Triple(0.98f, 1.05f, 0.97f)
        }

    /**
     * Jawab natural tukdo me bolo: vaakya aur alp-viraam par
     * saans ka rukav, har tukde ki raftaar me halka farak,
     * sawaal par awaaz upar, khushi par tez. Pehla tukda hi
     * mana ho jaye (engine mara hua) toh false — upar wala
     * "bol rahi hu" nahi kahega.
     */
    private fun enqueue(
        engine: TextToSpeech,
        text: String,
        mood: String,
        gen: Long
    ): Boolean {
        val phrases = splitPhrases(text)
        if (phrases.isEmpty()) return false
        val (moodRate, moodPitch, volume) = moodVoice(mood)
        // Voice page ka andaaz mood ke upar: bright tez+oonchi,
        // calm dheeri+neechi, warm waisa hi. Raftaar slider
        // mood raftaar se guna hoti hai.
        val (styleRate, stylePitch) = when (voiceStyle) {
            "bright" -> 0.06f to 0.08f
            "calm" -> -0.10f to -0.04f
            else -> 0.0f to 0.0f
        }
        val baseRate = (moodRate + styleRate) * voiceSpeed
        val basePitch = moodPitch + stylePitch
        var first = true
        var anyQueued = false
        for ((index, phrasePair) in phrases.withIndex()) {
            val (phrase, pauseAfter) = phrasePair
            // Har tukda tale ke andar: peedhi jaanch aur
            // engine.speak ek hi pal hai. Stop ya toh isse
            // pehle aayega (tukda rukega) ya iske baad
            // (queue kata hua milega) — beech me ghus kar
            // stop ke baad bolna ab mumkin nahi. Do boli
            // ek saath enqueue karein toh bhi purani nayi
            // ko flush nahi karegi, aur utterance id bhi
            // dohre nahi banege.
            synchronized(speechLock) {
                if (gen != generation.get()) return anyQueued
                val ctx = appContextRef
                if (ctx != null &&
                    try {
                        AppLock.isLocked(ctx)
                    } catch (ignored: Throwable) {
                        false
                    }
                ) {
                    return anyQueued
                }
                // Har tukda bilkul ek jaisa na lage: halka,
                // pakka (hash se) farak — be-tartib nahi.
                val wobble =
                    ((phrase.hashCode() and 7) - 3) * 0.008f
                var rate = baseRate + wobble
                var pitch = basePitch + wobble
                when {
                    phrase.endsWith("?") -> pitch += 0.06f
                    phrase.endsWith("!") -> {
                        rate += 0.05f
                        pitch += 0.04f
                    }
                }
                try {
                    engine.setSpeechRate(
                        rate.coerceIn(0.45f, 1.65f)
                    )
                    engine.setPitch(
                        pitch.coerceIn(0.85f, 1.3f)
                    )
                } catch (ignored: Throwable) {
                }
                val id = "jenna-" + (++utteranceSeq)
                val params = Bundle().apply {
                    putFloat(
                        TextToSpeech.Engine.KEY_PARAM_VOLUME,
                        volume
                    )
                }
                val result = engine.speak(
                    phrase,
                    if (first) TextToSpeech.QUEUE_FLUSH
                    else TextToSpeech.QUEUE_ADD,
                    params,
                    id
                )
                if (result == TextToSpeech.ERROR) {
                    // Pehle sirf pehla tukda jaancha jata
                    // tha: baad wala tukda ERROR ho toh usi
                    // ka id aakhri ban jata tha, callback
                    // kabhi aata hi nahi aur speaking
                    // hamesha atka rehta.
                    if (first) return false
                } else {
                    first = false
                    anyQueued = true
                    lastUtteranceId = id
                    speakingNow = true
                    if (pauseAfter > 0 &&
                        index < phrases.lastIndex
                    ) {
                        val pauseId =
                            "jenna-pause-" + (++utteranceSeq)
                        try {
                            val pauseResult = engine
                                .playSilentUtterance(
                                    pauseAfter.toLong(),
                                    TextToSpeech.QUEUE_ADD,
                                    pauseId
                                )
                            if (pauseResult !=
                                TextToSpeech.ERROR
                            ) {
                                lastUtteranceId = pauseId
                            }
                        } catch (ignored: Throwable) {
                        }
                    }
                }
            }
        }
        synchronized(speechLock) {
            // Stop/nayi boli ke baad purani boli ki deadline
            // nayi boli ke jhande par na lage.
            if (anyQueued && gen == generation.get()) {
                speakingUntilMs = System.currentTimeMillis() +
                    pauseEstimateMs(text)
            }
        }
        return anyQueued
    }

    /** Vaakya/alp-viraam par todo; har tukde ke baad kitna
     *  rukna hai woh bhi saath. Lambe tukde TTS seema se
     *  chhote rakho. */
    private fun splitPhrases(text: String): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        val pattern = Regex("""[^.!?…,:;\n]+(?:\.{3}|[.!?…,:;])?""")
        for (match in pattern.findAll(text)) {
            var piece = match.value.trim()
            if (piece.isBlank()) continue
            val pause = when {
                piece.endsWith("...") || piece.endsWith("…") -> 380
                piece.endsWith(".") || piece.endsWith("!") ||
                    piece.endsWith("?") -> 250
                piece.endsWith(",") || piece.endsWith(";") ||
                    piece.endsWith(":") -> 120
                else -> 160
            }
            while (piece.length > MAX_CHUNK) {
                val cut = piece.lastIndexOf(' ', MAX_CHUNK)
                    .takeIf { it > MAX_CHUNK / 2 } ?: MAX_CHUNK
                out.add(piece.substring(0, cut).trim() to 140)
                piece = piece.substring(cut).trim()
            }
            if (piece.isNotBlank()) out.add(piece to pause)
        }
        return out
    }

    /** Mood tag, emoji aur shabdon se mood pehchano —
     *  awaaz usi rang me bolegi. */
    fun detectMood(raw: String): String {
        val tag = Regex("""\[mood:\s*([^\]]{1,40})\]""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.trim()?.lowercase()
            ?.split(Regex("[^a-z]+"))?.firstOrNull { it.isNotEmpty() }
        if (tag != null && tag in MOODS) return tag
        val t = raw.lowercase()
        return when {
            "🙈" in raw || "sharma" in t -> "sharma"
            "😤" in raw || "🙄" in raw -> "gussa"
            "😴" in raw || "🥱" in raw || "neend" in t ||
                "thak gayi" in t -> "thakaan"
            "🥺" in raw || "udaas" in t || "sorry" in t -> "udaas"
            "💙" in raw || "❤" in raw || "🥰" in raw ||
                "pyaar" in t -> "pyaar"
            "😂" in raw || "🤣" in raw || "😊" in raw ||
                "haha" in t || "hehe" in t -> "khush"
            else -> "normal"
        }
    }

    /** Chat ke nishan awaaz me nahi: code block, link, markdown saaf. */
    fun cleanForSpeech(raw: String): String {
        // Regex passon se pehle seema (speak wala hi
        // niyam) — seedha bulane wala bhi mehenga
        // pass nahi chalwayega.
        var text = com.radhe.assistant.core.BoundedRead
            .takeSafe(raw, MAX_SPEAK_CHARS)
        // Mood tag awaaz me kabhi nahi padha jayega.
        text = text.replace(Regex("""\[mood:[^\]]{0,40}\]""", RegexOption.IGNORE_CASE), " ")
        text = text.replace(Regex("```[\\s\\S]*?```"), " ")
        text = text.replace(Regex("`[^`]*`"), " ")
        text = text.replace(Regex("https?://\\S+"), " ")
        text = text.replace(Regex("[#*_>~|]"), " ")
        // Emoji awaaz me kabhi nahi padhe jayenge — pehle
        // TTS unke naam bol deta tha, wahi sabse robotic tha.
        text = text.replace(
            Regex(
                "[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}" +
                    "\\x{FE0F}\\x{200D}]"
            ),
            " "
        )
        text = text.replace("₹", " rupaye ")
        text = text.replace("%", " percent ")
        text = text.replace("&", " aur ")
        text = text.replace(Regex("[()\\[\\]{}<>]"), " ")
        // Hasi ek baar, halki — "hahaha" robot jaise nahi.
        text = text.replace(
            Regex("(?i)\\b(ha){2,}h?\\b"), "hehe"
        )
        text = text.replace(Regex("\\s+"), " ").trim()
        val capped = text.take(MAX_SPEAK_CHARS)
        // Seema aadhe akshar (surrogate jodi) par kate toh
        // akela aadha hissa TTS ko na jaye.
        return if (capped.lastOrNull()?.isHighSurrogate() ==
            true
        ) {
            capped.dropLast(1)
        } else {
            capped
        }
    }

    private val MOODS = setOf(
        "khush", "gussa", "sharma", "udaas", "pyaar",
        "thakaan", "normal"
    )
    private const val MAX_CHUNK = 1200
    private const val MAX_SPEAK_CHARS = 6000
    private const val RETRY_AFTER_MS = 60_000L
    private const val PENDING_TIMEOUT_MS = 30_000L
}
