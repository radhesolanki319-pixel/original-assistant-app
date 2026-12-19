package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.voice.VoiceEngine

/**
 * Awaaz auzaar (Phase 9): agent user ke kehne par kuch bol sakta
 * hai. Sirf tab use ho jab user bole "bolo / sunao" — apne aap
 * kabhi nahi, khaas kar peeche (cron/Telegram) ke kaam me.
 */
class SpeakTool(context: Context) : Tool {
    private val appContext = context.applicationContext

    override val name = "speak"
    override val description =
        "Speak a short text aloud on the phone using text-to-speech. " +
            "Use ONLY when the user explicitly asks you to say/speak/read aloud. " +
            "Keep it short and clean, no code or links."
    override val parametersJson =
        """{"type":"object","properties":{"text":{"type":"string","description":"Text to speak aloud"}},"required":["text"]}"""
    // Awaaz bahar jati hai — saamne wale turn me
    // bhi ghusi hidayat (web/screen/file) bina
    // dabbe ke kuch bulwa sakti thi. Har baar ka
    // text alag hai, isliye haan yaad nahi rahegi —
    // pehli haan ke baad chhupa text bina dabbe
    // bol jata tha. Peeche bilkul band.
    override val needsApproval = true
    override val rememberApproval = false
    override val backgroundAllowed = false

    override fun approvalSummary(argsJson: String): String {
        val text = ToolArgs.string(
            ToolArgs.parse(argsJson), "text"
        ).trim()
        // Poora bolne wala text dabbe me: pehle 300
        // akshar dikhte the, bolta 1500 tha — masoom
        // shuruaat ke peeche chhupa hissa bina dekhe
        // haan pa jata tha.
        return "Phone se awaaz me bolu: \"" +
            text.take(MAX_SPEAK_CHARS) + "\"" +
            if (text.length > MAX_SPEAK_CHARS) {
                "\n(Kul ${text.length} akshar hain; " +
                    "pehle $MAX_SPEAK_CHARS hi bolenge.)"
            } else {
                ""
            }
    }

    override suspend fun run(argsJson: String): String {
        // Peeche wala kaam (cron/Telegram) phone se awaaz
        // nahi nikalega — upar wala niyam sirf description
        // me tha, code me jaanch hi nahi thi; prompt-injection
        // peeche se kuch bhi bulwa sakta tha.
        if (ApprovalGate.backgroundTurns.get() > 0) {
            return "Peeche chalte kaam se awaaz nahi niklegi — " +
                "bolna ho toh user saamne aakar kahe."
        }
        val text = ToolArgs.string(ToolArgs.parse(argsJson), "text").trim()
        if (text.isBlank()) return "Bolne ke liye text nahi mila."
        // Seema: model lamba text bhej de toh awaaz ghanto
        // chalti rehti thi (engine tukdo me sab bolta hai).
        // Chhota bolna hi is tool ka kaam hai; kata ho toh
        // imaandari se batao taaki model baaki chat me de.
        val cut = text.length > MAX_SPEAK_CHARS
        val spoken = if (cut) {
            val capped = text.take(MAX_SPEAK_CHARS)
            // Seema aadhe akshar par kate toh akela aadha
            // hissa awaaz ko na jaye.
            if (capped.lastOrNull()?.isHighSurrogate() == true) {
                capped.dropLast(1)
            } else {
                capped
            }
        } else {
            text
        }
        val result = VoiceEngine.speak(appContext, spoken)
        return if (cut) {
            "$result (Text lamba tha, pehle $MAX_SPEAK_CHARS " +
                "akshar bole; baaki chat me likh do.)"
        } else {
            result
        }
    }

    companion object {
        private const val MAX_SPEAK_CHARS = 1500
    }
}

class StopSpeakingTool : Tool {
    override val name = "stop_speaking"
    override val description = "Stop any speech currently being spoken aloud."
    // Peeche wala kaam (cron/Telegram) saamne chalti
    // boli band nahi karega — speak wala hi niyam.
    override val backgroundAllowed = false

    override suspend fun run(argsJson: String): String {
        VoiceEngine.stop()
        return "Awaaz band kar di."
    }
}
