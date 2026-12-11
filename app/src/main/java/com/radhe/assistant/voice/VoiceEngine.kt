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
     *  hamesha "taiyaar ho rahi hai" nahi. */
    @Volatile
    private var failed = false

    /** Jawab bolo. Engine taiyaar na ho toh peeche banega, phir bolega. */
    fun speak(context: Context, rawText: String): String {
        return try {
            val text = cleanForSpeech(rawText)
            if (text.isBlank()) return "Bolne ke liye kuch nahi hai."
            if (failed) {
                return "Awaaz nahi chali — phone ki TTS setting " +
                    "jaancho (Settings > Text-to-speech)."
            }
            val engine = tts
            if (engine != null && ready.get()) {
                enqueue(engine, text)
                "Bol rahi hu."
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
                        failed = true
                        pending = null
                        try { tts?.shutdown() } catch (ignored: Throwable) {}
                        tts = null
                    } else {
                        pickLanguage()
                        ready.set(true)
                        val queued = pending
                        pending = null
                        if (!queued.isNullOrBlank()) {
                            tts?.let { enqueue(it, queued) }
                        }
                    }
                } catch (ignored: Throwable) {
                } finally {
                    starting.set(false)
                }
            }
        } catch (ignored: Throwable) {
            starting.set(false)
        }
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

    /** Lambe jawab tukdo me — TTS ki seema se chhote. */
    private fun enqueue(engine: TextToSpeech, text: String) {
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
            engine.speak(
                chunk,
                if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null,
                "assistant-voice"
            )
            first = false
        }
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
}
