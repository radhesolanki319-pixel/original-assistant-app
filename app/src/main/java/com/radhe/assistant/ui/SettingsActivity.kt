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
import com.radhe.assistant.providers.ModelCatalog
import com.radhe.assistant.providers.ProviderKind
import com.radhe.assistant.providers.ProviderProfiles
import com.radhe.assistant.voice.WakeWordEngine

/**
 * Settings — provider URL, model, key. Sirf user bharega.
 * Khaali chhodkar save karne se purani value nahi mitegi.
 */
class SettingsActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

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
            // Design jaisi icon wali suchi: naam se icon pehchano.
            val icon = when {
                text.startsWith("Provider URL") -> "☁  "
                text.startsWith("Model") -> "🧩  "
                text.startsWith("API Key") -> "🔑  "
                text.startsWith("Backup API") -> "🗝  "
                text.startsWith("Voice") -> "🔊  "
                text.startsWith("Screen control") -> "🛡  "
                text.startsWith("Background review") -> "🧠  "
                text.startsWith("Skin") -> "🌙  "
                text.startsWith("Telegram") -> "✈  "
                text.startsWith("Discord") -> "💬  "
                text.startsWith("Slack") -> "💬  "
                text.startsWith("WhatsApp") -> "📱  "
                text.startsWith("Jenna bridge") -> "🌉  "
                text.startsWith("Jenna cloud") -> "☁  "
                text.startsWith("Wake word") -> "👂  "
                text.startsWith("Persona") -> "🎭  "
                text.startsWith("Image model") -> "🖼  "
                else -> ""
            }
            this.text = icon + text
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

        // Design (2026-12-11): ‹ Settings, neeche Jenna • version,
        // phir icon wali saaf suchi wala card.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(Button(this).apply {
            text = "‹"
            textSize = 26f
            contentDescription = "Back"
            setTextColor(Theme.textPrimary)
            background = Theme.circle(Theme.surface)
            layoutParams = LinearLayout.LayoutParams(110, 110).apply {
                marginEnd = 28
            }
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "Settings"
            textSize = 32f
            setTextColor(Theme.textPrimary)
        })
        column.addView(header)
        column.addView(TextView(this).apply {
            text = "Jenna • all settings stay safe on this phone"
            textSize = 13f
            setTextColor(Theme.textMuted)
            gravity = android.view.Gravity.CENTER
            setPadding(0, 20, 0, 8)
        })


        // Stitch design: group wale naam (Companion / Preferences).
        fun groupTitle(text: String): TextView = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Theme.accent)
            setPadding(8, 40, 8, 4)
        }

        // Upar wala saar card: asal halat, tap = Powers screen
        // (Anumati/Yaad/Backup ki halat yahi se saaf dikhti hai).
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.card(36f)
            setPadding(36, 12, 36, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16 }
        }
        fun summaryRow(icon: String, name: String, value: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 22, 0, 22)
            }
            row.addView(TextView(this).apply {
                text = icon
                textSize = 18f
                gravity = android.view.Gravity.CENTER
                background = Theme.rounded(Theme.surface, 24f)
                layoutParams = LinearLayout.LayoutParams(96, 96).apply {
                    marginEnd = 28
                }
            })
            row.addView(TextView(this).apply {
                text = name
                textSize = 17f
                setTextColor(Theme.textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            row.addView(TextView(this).apply {
                text = value
                textSize = 14f
                setTextColor(Theme.textMuted)
            })
            row.addView(TextView(this).apply {
                text = "  ›"
                textSize = 20f
                setTextColor(Theme.textMuted)
            })
            summary.addView(row)
        }
        summaryRow("☁", "Provider", settings.providerKind().label)
        summaryRow(
            "🧩", "Model",
            settings.model.ifBlank { "not chosen" }
        )
        summaryRow(
            "🔑", "API Key",
            if (settings.apiKey.isNotBlank()) "set" else "Not set"
        )
        summaryRow(
            "🔊", "Voice",
            if (settings.voiceReply) "ON" else "OFF"
        )
        summaryRow("🛡", "Permissions", "asks before every risky task")
        summaryRow("🧠", "Memory", "on this phone")
        summaryRow(
            "☁", "Backup",
            if (settings.backupApiKey.isNotBlank()) {
                "backup key set"
            } else {
                "no backup key"
            }
        )
        summaryRow("🌙", "Dark mode", "always on")
        column.addView(groupTitle("Companion"))
        column.addView(summary)

        val powersButton = Button(this).apply {
            text = "⚡  Powers (on/off)"
            isAllCaps = false
            textSize = 17f
            setTextColor(Theme.textPrimary)
            background = Theme.card(32f)
            setPadding(36, 32, 36, 32)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 28 }
            setOnClickListener {
                try {
                    startActivity(
                        Intent(this@SettingsActivity, PowersActivity::class.java)
                    )
                } catch (ignored: Throwable) {
                }
            }
        }
        column.addView(powersButton)

        // Chat screen saaf hai (single chat) — Board/Jobs/Chats yaha milte hain.
        fun navButton(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 17f
                setTextColor(Theme.textPrimary)
                background = Theme.card(32f)
                setPadding(36, 32, 36, 32)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 16 }
                setOnClickListener {
                    try {
                        action()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            column.addView(button)
        }
        navButton("New chat") {
            startActivity(
                Intent(this, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_NEW_CHAT, true)
            )
        }
        navButton("Old chats") {
            startActivity(
                Intent(this, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_OLD_CHATS, true)
            )
        }
        navButton("Board") {
            startActivity(Intent(this, KanbanActivity::class.java))
        }
        navButton("Jobs") {
            startActivity(Intent(this, JobsActivity::class.java))
        }

        column.addView(groupTitle("Preferences"))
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

        // Server ke model laao: chuna model asal me hai ya nahi,
        // yahi se pakka hota hai. Tap = agla model field me.
        // Save phir bhi user ke haath me hai.
        var fetchedModels: List<String> = emptyList()
        var fetchedIndex = -1
        val modelsNote = TextView(this).apply {
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 12, 0, 8)
        }
        val modelsButton = Button(this).apply {
            text = "FETCH SERVER MODELS"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                if (fetchedModels.isNotEmpty()) {
                    fetchedIndex = (fetchedIndex + 1) % fetchedModels.size
                    modelField.setText(fetchedModels[fetchedIndex])
                    modelsNote.text = "Model ${fetchedIndex + 1}/" +
                        "${fetchedModels.size}: ${fetchedModels[fetchedIndex]}" +
                        " (tap = agla, SAVE dabana mat bhoolna)"
                    return@setOnClickListener
                }
                modelsNote.text = "Model suchi aa rahi hai… (URL/key badla ho toh pehle SAVE) " +
                    "(server jag raha ho toh ek minute lag sakta hai)"
                Thread {
                    val outcome = try {
                        val list = kotlinx.coroutines.runBlocking {
                            ModelCatalog.fetch(settings)
                        }
                        if (list.isEmpty()) {
                            "Server ne koi model nahi bataya."
                        } else {
                            fetchedModels = list
                            val chosen = settings.model.trim()
                            "Server par ${list.size} model hain. " +
                                if (chosen in list) {
                                    "Chuna model '$chosen' suchi me hai. "
                                } else {
                                    "Chuna model '$chosen' suchi me " +
                                        "NAHI hai. "
                                } +
                                "Button phir dabao = ek-ek karke chuno."
                        }
                    } catch (error: Throwable) {
                        "Model suchi nahi aayi: ${error.message}"
                    }
                    runOnUiThread {
                        try {
                            modelsNote.text = outcome
                        } catch (ignored: Throwable) {
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
        column.addView(modelsButton)
        column.addView(modelsNote)

        column.addView(label("Small model (for summaries, empty = main model)"))
        val auxModelField = field(
            "Chhote model ka naam (khaali chhod sakte ho)",
            settings.auxModel, secret = false
        )
        column.addView(auxModelField)

        column.addView(
            label("Image model (empty = no images)")
        )
        val imageModelField = field(
            "Tasveer wale model ka naam (khaali chhod sakte ho)",
            settings.imageModel, secret = false
        )
        column.addView(imageModelField)

        column.addView(
            label("Voice transcription model (empty = off)")
        )
        val transcriptionModelField = field(
            "Awaaz likhne wale model ka naam (khaali chhod sakte ho)",
            settings.transcriptionModel, secret = false
        )
        column.addView(transcriptionModelField)

        column.addView(label("Video model (empty = no videos)"))
        val videoModelField = field(
            "Video wale model ka naam (khaali chhod sakte ho)",
            settings.videoModel, secret = false
        )
        column.addView(videoModelField)

        column.addView(label("Multiple models (MoA) — comma separated"))
        val moaField = field(
            "model1, model2 (khaali chhod sakte ho)",
            settings.moaModels, secret = false
        )
        column.addView(moaField)

        column.addView(
            label("Persona instruction (empty = default style)")
        )
        val personaField = field(
            "Jaise: seedhi aasan Hinglish me chhota jawab do",
            settings.personaInstruction, secret = false
        ).apply {
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        column.addView(personaField)

        column.addView(label("API Key"))
        val keyField = field("Apni key yaha dalo", settings.apiKey, secret = true)
        column.addView(keyField)

        column.addView(label("Backup API Keys (comma separated, tried one by one)"))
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
        column.addView(label("Provider type (tap to change)"))
        column.addView(kindButton)

        // Taiyaar profile: tap karte hi URL/model/prakar bhar jayenge,
        // key tumhari waisi ki waisi — save tumhare haath me hai.
        var profileIndex = -1
        val profileButton = Button(this).apply {
            text = "Choose a profile (tap)"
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
        column.addView(label("Ready provider profiles"))
        column.addView(profileButton)


        // Telegram darwaza (Phase 6): BotFather se bot banao, token
        // yaha dalo, phir bot ko "/pair CODE" bhejo — wahi chat malik.
        column.addView(label("Telegram bot token (from BotFather)"))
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
                text = "END TELEGRAM PAIRING"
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
                text = "END DISCORD PAIRING"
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
                text = "END SLACK PAIRING"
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

        // WhatsApp darwaza: Cloud API token + phone number id +
        // malik ka number. Webhook ke liye HTTPS tunnel lagega jo
        // 127.0.0.1:8643/whatsapp/webhook par bheje — Meta seedha
        // phone tak nahi aata.
        column.addView(label("WhatsApp token (Cloud API)"))
        val whatsappField = field(
            "Token (khaali = WhatsApp band)",
            settings.whatsappToken, secret = true
        )
        column.addView(whatsappField)
        column.addView(label("WhatsApp phone number id"))
        val whatsappPhoneIdField = field(
            "Phone number id (Meta dashboard se)",
            settings.whatsappPhoneNumberId, secret = false
        )
        column.addView(whatsappPhoneIdField)
        column.addView(label("WhatsApp malik ka number (desh code ke saath)"))
        val whatsappOwnerField = field(
            "Jaise 91XXXXXXXXXX (khaali = sab ignore)",
            settings.whatsappOwnerNumber, secret = false
        )
        column.addView(whatsappOwnerField)
        column.addView(label("WhatsApp app secret (signature jaanch ke liye)"))
        val whatsappSecretField = field(
            "App secret (khaali = signature jaanch band)",
            settings.whatsappAppSecret, secret = true
        )
        column.addView(whatsappSecretField)
        val whatsappNote = TextView(this).apply {
            text = "Webhook verify token (Meta dashboard me dalna): " +
                settings.whatsappVerifyToken() +
                "\nPata: tunnel se /whatsapp/webhook par bhejo."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        column.addView(whatsappNote)

        // Awaaz + skin (Phase 9): tap karke badlo, save par pakka.
        var voiceOn = settings.voiceReply
        val voiceButton = Button(this).apply {
            text = if (voiceOn) "Voice replies: ON" else "Voice replies: OFF"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                voiceOn = !voiceOn
                text = if (voiceOn) "Voice replies: ON" else "Voice replies: OFF"
            }
        }
        column.addView(label("Voice (mic button is on the chat screen)"))
        column.addView(voiceButton)

        // Wake word: default band. Chalu karne par mic anumati
        // mangi jayegi. Battery lagegi — saaf likha hai.
        var wakeOn = settings.wakeWordEnabled
        val wakeButton = Button(this).apply {
            text = if (wakeOn) "Wake word: ON" else "Wake word: OFF"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                wakeOn = !wakeOn
                text = if (wakeOn) "Wake word: ON" else "Wake word: OFF"
                if (wakeOn && !WakeWordEngine.hasMicPermission(
                        this@SettingsActivity
                    )
                ) {
                    try {
                        requestPermissions(
                            arrayOf(android.Manifest.permission.RECORD_AUDIO),
                            88
                        )
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }
        column.addView(
            label("Wake word — say the name to wake (uses battery)")
        )
        column.addView(wakeButton)
        val wakePhraseField = field(
            "Jagane wala shabd (khaali = hey jenna)",
            settings.wakePhrase, secret = false
        )
        column.addView(wakePhraseField)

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
                "Background learning: ON"
            } else {
                "Background learning: OFF"
            }
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                reviewOn = !reviewOn
                text = if (reviewOn) {
                    "Background learning: ON"
                } else {
                    "Background learning: OFF"
                }
            }
        }
        column.addView(label("Background review (auto-save key facts to memory)"))
        column.addView(reviewButton)

        // Permission mode: har baar poochho (default) ya is
        // session me ek tool ke liye ek baar. Peeche bina
        // screen ke khatarnak kaam phir bhi kabhi nahi.
        var approvalOnce = settings.approvalOncePerSession
        fun approvalLabel(): String = if (approvalOnce) {
            "Permissions: ask once per tool (this session)"
        } else {
            "Permissions: ask every time"
        }
        val approvalButton = Button(this).apply {
            text = approvalLabel()
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(32, 28, 32, 28)
            setOnClickListener {
                approvalOnce = !approvalOnce
                text = approvalLabel()
            }
        }
        column.addView(label("Permissions for risky actions"))
        column.addView(approvalButton)

        column.addView(label("Skin (all dark, tap = next)"))
        column.addView(skinButton)

        // Screen control (computer_use): chalu sirf user karega,
        // phone ki Accessibility settings se. Button wahi le jata hai.
        val screenButton = Button(this).apply {
            text = if (ScreenControlService.isRunning) {
                "Screen control: ON"
            } else {
                "Turn on screen control (Accessibility)"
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
                        "Suchi me Jenna chuno aur chalu karo",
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
            label("Screen control (never runs without permission)")
        )
        column.addView(screenButton)

        // Jenna bridge (jenna-bridge mailbox) + cloud worker.
        // Token/secret tijori me; khaali save purana nahi mitata.
        column.addView(
            label("Jenna bridge — task mailbox")
        )
        val bridgeRepoField = field(
            "Bridge repo (khaali = radhesolanki319-pixel/jenna-bridge)",
            settings.bridgeRepo, secret = false
        )
        column.addView(bridgeRepoField)
        val bridgeTokenField = field(
            "Bridge token (fine-grained PAT, Contents RW)",
            settings.bridgeToken, secret = true
        )
        column.addView(bridgeTokenField)
        val bridgeSecretField = field(
            "Bridge secret (HMAC dastakhat ke liye)",
            settings.bridgeSecret, secret = true
        )
        column.addView(bridgeSecretField)
        column.addView(
            label("Jenna cloud worker — heavy tasks on cloud")
        )
        val cloudUrlField = field(
            "Cloud worker ka pata (https://... khaali = band)",
            settings.cloudWorkerUrl, secret = false
        )
        column.addView(cloudUrlField)

        val note = TextView(this).apply {
            text = "Leave a field empty to keep its old value."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 28, 0, 28)
        }
        column.addView(note)

        val saveButton = Button(this).apply {
            text = "SAVE"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener {
                try {
                    settings.providerUrl = urlField.text?.toString().orEmpty()
                    settings.model = modelField.text?.toString().orEmpty()
                    settings.auxModel = auxModelField.text?.toString().orEmpty()
                    settings.moaModels = moaField.text?.toString().orEmpty()
                    settings.imageModel =
                        imageModelField.text?.toString().orEmpty()
                    settings.transcriptionModel =
                        transcriptionModelField.text?.toString().orEmpty()
                    settings.videoModel =
                        videoModelField.text?.toString().orEmpty()
                    settings.personaInstruction =
                        personaField.text?.toString().orEmpty()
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
                    settings.whatsappToken =
                        whatsappField.text?.toString().orEmpty()
                    settings.whatsappPhoneNumberId =
                        whatsappPhoneIdField.text?.toString().orEmpty()
                    settings.whatsappOwnerNumber =
                        whatsappOwnerField.text?.toString().orEmpty()
                    settings.whatsappAppSecret =
                        whatsappSecretField.text?.toString().orEmpty()
                    settings.bridgeRepo =
                        bridgeRepoField.text?.toString().orEmpty()
                    settings.bridgeToken =
                        bridgeTokenField.text?.toString().orEmpty()
                    settings.bridgeSecret =
                        bridgeSecretField.text?.toString().orEmpty()
                    settings.cloudWorkerUrl =
                        cloudUrlField.text?.toString().orEmpty()
                    settings.wakeWordEnabled = wakeOn
                    settings.wakePhrase =
                        wakePhraseField.text?.toString().orEmpty()
                    settings.voiceReply = voiceOn
                    settings.backgroundReview = reviewOn
                    settings.approvalOncePerSession = approvalOnce
                    com.radhe.assistant.tools.ApprovalGate
                        .oncePerSession = approvalOnce
                    settings.skinId = Theme.skins[skinIndex].id
                    Theme.apply(settings.skinId)
                    WakeWordEngine.refresh(this@SettingsActivity)
                    Toast.makeText(
                        this@SettingsActivity, "Saved", Toast.LENGTH_SHORT
                    ).show()
                    finish()
                } catch (error: Throwable) {
                    CrashRecorder.record(this@SettingsActivity, "Settings.save", error)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Could not save: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        column.addView(saveButton)

        val scroller = ScrollView(this).apply {
            setBackgroundColor(Theme.background)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(column)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            addView(scroller)
            addView(NavBar.bar(this@SettingsActivity, "settings"))
        }
        setContentView(root)
    }
}
