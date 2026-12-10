package com.radhe.assistant.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.ProviderProfiles

/**
 * Settings — provider URL, model, key. Sirf user bharega.
 * Khaali chhodkar save karne se purani value nahi mitegi.
 */
class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "SettingsActivity.onCreate", error)
        }
    }

    private fun buildUi() {
        val settings = AssistantApp.from(this).settings

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(40, 40, 40, 40)
        }

        fun label(text: String): TextView = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Theme.textMuted)
            setPadding(0, 36, 0, 12)
        }

        fun field(hint: String, current: String, secret: Boolean): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(current)
                setHintTextColor(Theme.textMuted)
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, 20f)
                setPadding(32, 28, 32, 28)
                if (secret) {
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

        val title = TextView(this).apply {
            text = "Settings"
            textSize = 22f
            setTextColor(Theme.textPrimary)
        }
        column.addView(title)

        column.addView(label("Provider URL"))
        val urlField = field(
            "https://freellmapi-backup.onrender.com/v1",
            settings.providerUrl,
            secret = false
        )
        column.addView(urlField)

        column.addView(label("Model"))
        val modelField = field("Model ka naam", settings.model, secret = false)
        column.addView(modelField)

        column.addView(label("Chhota model (saar/naam ke liye, khaali = asal model)"))
        val auxModelField = field(
            "Chhote model ka naam (khaali chhod sakte ho)",
            settings.auxModel, secret = false
        )
        column.addView(auxModelField)

        column.addView(label("Kai model (MoA) — comma se alag, khaali = asal+chhota"))
        val moaField = field(
            "model1, model2 (khaali chhod sakte ho)",
            settings.moaModels, secret = false
        )
        column.addView(moaField)

        column.addView(label("API Key"))
        val keyField = field("Apni key yaha dalo", settings.apiKey, secret = true)
        column.addView(keyField)

        column.addView(label("Backup API Key (asal key atke toh)"))
        val backupKeyField = field(
            "Backup key (khaali = koi backup nahi)",
            settings.backupApiKey,
            secret = true
        )
        column.addView(backupKeyField)

        // Provider prakar: Auto (URL se pehchan) ya haath se chuna.
        // Dabane par badlega; save par hi pakka hoga.
        var chosenKindId = settings.providerKindId
        fun kindLabel(): String {
            val kind = ProviderKind.fromId(chosenKindId)
            return if (kind == null) {
                "Provider prakar: Auto (${settings.providerKind().label})"
            } else {
                "Provider prakar: ${kind.label}"
            }
        }
        val kindButton = Button(this).apply {
            text = kindLabel()
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                val order = listOf("", "openai", "anthropic", "gemini")
                val next = (order.indexOf(chosenKindId) + 1) % order.size
                chosenKindId = order[next]
                text = kindLabel()
            }
        }
        column.addView(label("Provider prakar (tap karke badlo)"))
        column.addView(kindButton)

        // Taiyaar profile: tap karte hi URL/model/prakar bhar jayenge,
        // key tumhari waisi ki waisi — save tumhare haath me hai.
        var profileIndex = -1
        val profileButton = Button(this).apply {
            text = "Taiyaar profile chuno (tap)"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                profileIndex = (profileIndex + 1) % ProviderProfiles.all.size
                val profile = ProviderProfiles.all[profileIndex]
                urlField.setText(profile.baseUrl)
                modelField.setText(profile.exampleModel)
                chosenKindId = profile.kind.id
                kindButton.text = kindLabel()
                text = "Profile: ${profile.name} (tap = agla)"
            }
        }
        column.addView(label("Taiyaar provider profile"))
        column.addView(profileButton)


        // Telegram darwaza (Phase 6): BotFather se bot banao, token
        // yaha dalo, phir bot ko "/pair CODE" bhejo — wahi chat malik.
        column.addView(label("Telegram bot token (BotFather se)"))
        val telegramField = field(
            "Bot token (khaali = Telegram band)",
            settings.telegramBotToken, secret = true
        )
        column.addView(telegramField)

        val pairNote = TextView(this).apply {
            text = if (settings.telegramAllowedChatId != 0L) {
                "Telegram: malik juda hai."
            } else {
                "Pairing: bot ko bhejo  /pair ${settings.telegramPairCode()}"
            }
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        column.addView(pairNote)

        if (settings.telegramAllowedChatId != 0L) {
            val unpairButton = Button(this).apply {
                text = "TELEGRAM PAIRING TODO"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, 20f)
                setPadding(32, 24, 32, 24)
                setOnClickListener {
                    try {
                        settings.resetTelegramPairing()
                        pairNote.text =
                            "Pairing: bot ko bhejo  /pair ${settings.telegramPairCode()}"
                        Toast.makeText(
                            this@SettingsActivity, "Pairing tut gayi",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            column.addView(unpairButton)
        }

        // Discord darwaza: Developer Portal se bot token +
        // channel id. Message Content Intent chalu karna hoga.
        column.addView(label("Discord bot token"))
        val discordField = field(
            "Bot token (khaali = Discord band)",
            settings.discordBotToken, secret = true
        )
        column.addView(discordField)
        column.addView(label("Discord channel id"))
        val discordChannelField = field(
            "Channel id (khaali = band)",
            settings.discordChannelId, secret = false
        )
        column.addView(discordChannelField)
        val discordPairNote = TextView(this).apply {
            text = if (settings.discordOwnerId.isNotBlank()) {
                "Discord: malik juda hai."
            } else {
                "Pairing: us channel me bhejo  /pair ${settings.discordPairCode()}"
            }
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        column.addView(discordPairNote)
        if (settings.discordOwnerId.isNotBlank()) {
            val discordUnpair = Button(this).apply {
                text = "DISCORD PAIRING TODO"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, 20f)
                setPadding(32, 24, 32, 24)
                setOnClickListener {
                    try {
                        settings.resetDiscordPairing()
                        discordPairNote.text = "Pairing: us channel me " +
                            "bhejo  /pair ${settings.discordPairCode()}"
                        Toast.makeText(
                            this@SettingsActivity, "Pairing tut gayi",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            column.addView(discordUnpair)
        }

        // Slack darwaza: bot token (xoxb-...) + channel id.
        // Bot ko channel me bulana hoga.
        column.addView(label("Slack bot token"))
        val slackField = field(
            "Bot token (khaali = Slack band)",
            settings.slackBotToken, secret = true
        )
        column.addView(slackField)
        column.addView(label("Slack channel id"))
        val slackChannelField = field(
            "Channel id (khaali = band)",
            settings.slackChannelId, secret = false
        )
        column.addView(slackChannelField)
        val slackPairNote = TextView(this).apply {
            text = if (settings.slackOwnerId.isNotBlank()) {
                "Slack: malik juda hai."
            } else {
                "Pairing: us channel me bhejo  /pair ${settings.slackPairCode()}"
            }
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        column.addView(slackPairNote)
        if (settings.slackOwnerId.isNotBlank()) {
            val slackUnpair = Button(this).apply {
                text = "SLACK PAIRING TODO"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, 20f)
                setPadding(32, 24, 32, 24)
                setOnClickListener {
                    try {
                        settings.resetSlackPairing()
                        slackPairNote.text = "Pairing: us channel me " +
                            "bhejo  /pair ${settings.slackPairCode()}"
                        Toast.makeText(
                            this@SettingsActivity, "Pairing tut gayi",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            column.addView(slackUnpair)
        }

        // Awaaz + skin (Phase 9): tap karke badlo, save par pakka.
        var voiceOn = settings.voiceReply
        val voiceButton = Button(this).apply {
            text = if (voiceOn) "Jawab awaaz me: CHALU" else "Jawab awaaz me: BAND"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                voiceOn = !voiceOn
                text = if (voiceOn) "Jawab awaaz me: CHALU" else "Jawab awaaz me: BAND"
            }
        }
        column.addView(label("Awaaz (mic chat screen par BOLO button hai)"))
        column.addView(voiceButton)

        var skinIndex = Theme.skins.indexOfFirst { it.id == settings.skinId }
            .takeIf { it >= 0 } ?: 0
        val skinButton = Button(this).apply {
            text = "Skin: ${Theme.skins[skinIndex].label}"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                skinIndex = (skinIndex + 1) % Theme.skins.size
                text = "Skin: ${Theme.skins[skinIndex].label}"
            }
        }
        // Background review: jawab ke baad peeche pakki baat yaad me.
        var reviewOn = settings.backgroundReview
        val reviewButton = Button(this).apply {
            text = if (reviewOn) {
                "Peeche se yaad seekhna: CHALU"
            } else {
                "Peeche se yaad seekhna: BAND"
            }
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                reviewOn = !reviewOn
                text = if (reviewOn) {
                    "Peeche se yaad seekhna: CHALU"
                } else {
                    "Peeche se yaad seekhna: BAND"
                }
            }
        }
        column.addView(label("Background review (pakki baat apne aap yaad me)"))
        column.addView(reviewButton)

        column.addView(label("Skin (sab dark, tap = agla)"))
        column.addView(skinButton)

        // Screen control (computer_use): chalu sirf user karega,
        // phone ki Accessibility settings se. Button wahi le jata hai.
        val screenButton = Button(this).apply {
            text = if (ScreenControlService.isRunning) {
                "Screen control: CHALU hai"
            } else {
                "Screen control chalu karo (Accessibility)"
            }
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                try {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    )
                    Toast.makeText(
                        this@SettingsActivity,
                        "Suchi me Assistant chuno aur chalu karo",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (ignored: Throwable) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Accessibility settings nahi khuli",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        column.addView(
            label("Screen control (anumati ke bina kabhi nahi chalega)")
        )
        column.addView(screenButton)

        val note = TextView(this).apply {
            text = "Khaali chhodoge toh purani value waisi ki waisi rahegi."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 28, 0, 28)
        }
        column.addView(note)

        val saveButton = Button(this).apply {
            text = "SAVE KARO"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener {
                try {
                    settings.providerUrl = urlField.text?.toString().orEmpty()
                    settings.model = modelField.text?.toString().orEmpty()
                    settings.auxModel = auxModelField.text?.toString().orEmpty()
                    settings.moaModels = moaField.text?.toString().orEmpty()
                    settings.apiKey = keyField.text?.toString().orEmpty()
                    settings.backupApiKey = backupKeyField.text?.toString().orEmpty()
                    settings.providerKindId = chosenKindId
                    settings.telegramBotToken =
                        telegramField.text?.toString().orEmpty()
                    settings.discordBotToken =
                        discordField.text?.toString().orEmpty()
                    settings.discordChannelId =
                        discordChannelField.text?.toString().orEmpty()
                    settings.slackBotToken =
                        slackField.text?.toString().orEmpty()
                    settings.slackChannelId =
                        slackChannelField.text?.toString().orEmpty()
                    settings.voiceReply = voiceOn
                    settings.backgroundReview = reviewOn
                    settings.skinId = Theme.skins[skinIndex].id
                    Theme.apply(settings.skinId)
                    Toast.makeText(
                        this@SettingsActivity, "Save ho gaya", Toast.LENGTH_SHORT
                    ).show()
                    finish()
                } catch (error: Throwable) {
                    CrashRecorder.record(this@SettingsActivity, "Settings.save", error)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Save nahi hua: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        column.addView(saveButton)

        val scroller = ScrollView(this).apply {
            setBackgroundColor(Theme.background)
            addView(column)
        }
        setContentView(scroller)
    }
}
