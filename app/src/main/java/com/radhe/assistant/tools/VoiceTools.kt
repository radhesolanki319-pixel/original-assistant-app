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

    override suspend fun run(argsJson: String): String {
        val text = ToolArgs.string(ToolArgs.parse(argsJson), "text").trim()
        if (text.isBlank()) return "Bolne ke liye text nahi mila."
        return VoiceEngine.speak(appContext, text)
    }
}

class StopSpeakingTool : Tool {
    override val name = "stop_speaking"
    override val description = "Stop any speech currently being spoken aloud."

    override suspend fun run(argsJson: String): String {
        VoiceEngine.stop()
        return "Awaaz band kar di."
    }
}
