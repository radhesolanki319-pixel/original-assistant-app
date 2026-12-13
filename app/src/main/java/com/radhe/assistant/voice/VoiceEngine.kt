package com.radhe.assistant.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Awaaz (Phase 9) — phone ki apni TextToSpeech se jawab bolna.
 *
 * Niyam: engine lazy banta hai (startup par kabhi nahi), har
 * raasta Throwable jaal me hai — awaaz atke toh chat kabhi nahi
 * rukegi. Bolne se pehle text saaf hota hai: code, link, nishan
 * awaaz me nahi padhe jate.
 */
object VoiceEngine {

    @Volatile
    private var tts: TextToSpeech? = null
    private val ready = AtomicBoolean(false)
    private val starting = AtomicBoolean(false)

    @Volatile
    private var pending: String? = null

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
            val text = cleanForSpeech(rawText)
            if (text.isBlank()) return "Bolne ke liye kuch nahi hai."
            if (failedAtMs > 0L &&
                System.currentTimeMillis() - failedAtMs <
                RETRY_AFTER_MS
            ) {
                return "Awaaz nahi chali — phone ki TTS setting " +
                    "jaancho (Settings > Text-to-speech)."
            }
            failedAtMs = 0L
            val engine = tts
            if (engine != null && ready.get()) {
                if (enqueue(engine, text)) {
                    "Bol rahi hu."
                } else {
                    // Engine mara hua hai par ready jhanda
                    // purana tha — "bol rahi hu" jhooth hota.
                    markFailed(engine)
                    "Awaaz nahi chali — phone ki TTS setting " +
                        "jaancho (Settings > Text-to-speech)."
                }
            } else {
                pending = text
                startEngine(context.applicationContext)
                "Awaaz taiyaar ho rahi hai, ek pal me bolungi."
            }
        } catch (ignored: Throwable) {
            "Awaaz nahi chali — phone ki TTS setting jaancho."
        }
    }

    fun stop() {
        try {
            pending = null
            tts?.stop()
        } catch (ignored: Throwable) {
        }
    }

    fun isSpeaking(): Boolean = try {
        tts?.isSpeaking == true || pending != null
    } catch (ignored: Throwable) {
        false
    }

    fun isReady(): Boolean = ready.get()

    private fun startEngine(appContext: Context) {
        if (!starting.compareAndSet(false, true)) return
        try {
            tts = TextToSpeech(appContext) { status ->
                try {
                    if (status != TextToSpeech.SUCCESS) {
                        pending = null
                        markFailed(tts)
                    } else {
                        pickLanguage()
                        ready.set(true)
                        val queued = pending
                        pending = null
                        if (!queued.isNullOrBlank()) {
                            val engine = tts
                            if (engine == null ||
                                !enqueue(engine, queued)
                            ) {
                                markFailed(engine)
                            }
                        }
                    }
                } catch (ignored: Throwable) {
                } finally {
                    starting.set(false)
                }
            }
        } catch (ignored: Throwable) {
            // Engine bante-bante gira: pending saaf karo,
            // warna isSpeaking hamesha sach dikhata aur
            // wake-word apni hi awaaz samajh kar atka rehta.
            pending = null
            markFailed(tts)
            starting.set(false)
        }
    }

    /** Fail ka nishan + purana engine saaf; retry samay ke baad. */
    private fun markFailed(engine: TextToSpeech?) {
        failedAtMs = System.currentTimeMillis()
        ready.set(false)
        if (tts === engine) tts = null
        try { engine?.shutdown() } catch (ignored: Throwable) {}
    }

    /**
     * Jenna ki awaaz — garam, dostana ladki wali awaaz
     * (Jenna.anti ki hi-IN-SwaraNeural wali pasand; phone par
     * usi rang ki Hindi female voice khojte hain). Hindi pehle,
     * na mile toh phone ki apni bhasha.
     */
    private fun pickLanguage() {
        val engine = tts ?: return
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

    /**
     * Lambe jawab tukdo me — TTS ki seema se chhote.
     * Pehla tukda hi mana ho jaye (engine mara hua) toh
     * false — upar wala "bol rahi hu" nahi kahega.
     */
    private fun enqueue(engine: TextToSpeech, text: String): Boolean {
        var rest = text
        var first = true
        while (rest.isNotEmpty()) {
            val chunk = if (rest.length <= MAX_CHUNK) {
                rest
            } else {
                val cut = rest.lastIndexOf(' ', MAX_CHUNK)
                    .takeIf { it > MAX_CHUNK / 2 } ?: MAX_CHUNK
                rest.substring(0, cut)
            }
            rest = rest.substring(chunk.length).trimStart()
            val result = engine.speak(
                chunk,
                if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null,
                "assistant-voice"
            )
            if (first && result == TextToSpeech.ERROR) return false
            first = false
        }
        return true
    }

    /** Chat ke nishan awaaz me nahi: code block, link, markdown saaf. */
    fun cleanForSpeech(raw: String): String {
        var text = raw
        // Mood tag awaaz me kabhi nahi padha jayega.
        text = text.replace(Regex("""\[mood:\s*[a-zA-Z]+\s*\]"""), " ")
        text = text.replace(Regex("```[\\s\\S]*?```"), " ")
        text = text.replace(Regex("`[^`]*`"), " ")
        text = text.replace(Regex("https?://\\S+"), " ")
        text = text.replace(Regex("[#*_>~|]"), " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        return text.take(MAX_SPEAK_CHARS)
    }

    private const val MAX_CHUNK = 1200
    private const val MAX_SPEAK_CHARS = 6000
    private const val RETRY_AFTER_MS = 60_000L
}
