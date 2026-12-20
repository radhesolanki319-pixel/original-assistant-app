package com.radhe.assistant.ui

import android.app.Activity
import com.radhe.assistant.core.AppLock
import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.os.Bundle
import android.text.InputType
import android.view.View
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
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.voice.WakeWordEngine

/**
 * Settings — provider URL, model, key. Sirf user bharega.
 * Khaali chhodkar save karne se purani value nahi mitegi.
 */
class SettingsActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    private var wakeStatusView: TextView? = null
    private var wakeToggleOn: Boolean? = null

    // Upar wala saar / screen-control button wapas aane par
    // taaza: Google login, key remove, Accessibility se
    // wapas — pehle purani haalat hi dikhti rehti thi.
    private var summaryRefresh: (() -> Unit)? = null
    private var screenButtonRefresh: (() -> Unit)? = null
    private var pairRefresh: (() -> Unit)? = null

    /**
     * Tala laga ho toh Jenna (PIN) par jao aur band
     * ho jao — refresh/Drive natija tala ke peeche
     * nahi chalega. onCreate wala hi jaal, resume
     * aur natije par bhi (chhoot beetne par tala
     * resume par hi lagta hai).
     */
    private fun redirectIfLocked(): Boolean {
        val locked = try {
            AppLock.isLocked(this)
        } catch (ignored: Throwable) {
            true
        }
        if (!locked) return false
        approvalUi.detach()
        // Gate har touch par bulata hai — band hoti
        // screen par baar-baar redirect nahi.
        if (isFinishing || isDestroyed) return true
        try {
            startActivity(
                Intent(this, JennaActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
            )
        } catch (ignored: Throwable) {
        }
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (redirectIfLocked()) return
        approvalUi.attach()
        updateWakeStatus()
        try { summaryRefresh?.invoke() } catch (ignored: Throwable) {}
        try {
            screenButtonRefresh?.invoke()
        } catch (ignored: Throwable) {
        }
        try { pairRefresh?.invoke() } catch (ignored: Throwable) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults
        )
        // Mic anumati ka jawab aate hi asal haalat dikhao —
        // pehle mana karne par bhi ON save ho jata tha aur
        // wajah kahin dikhti hi nahi thi.
        if (redirectIfLocked()) return
        if (requestCode == 88) updateWakeStatus()
    }

    private fun updateWakeStatus() {
        val view = wakeStatusView ?: return
        try {
            var line = WakeWordEngine.statusLine(this)
            val stored =
                AssistantApp.from(this).settings.wakeWordEnabled
            val toggle = wakeToggleOn
            if (toggle != null && toggle != stored) {
                line += " (badlav Save karne par lagega)"
            }
            view.text = line
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Tala laga ho toh data/UI banne se pehle hi
        // Jenna (PIN) par — central guard resume par
        // hai, par onCreate usse pehle chalta tha.
        if (try {
                AppLock.isLocked(this)
            } catch (ignored: Throwable) {
                true
            }
        ) {
            try {
                startActivity(
                    android.content.Intent(
                        this, JennaActivity::class.java
                    ).addFlags(
                        android.content.Intent
                            .FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent
                                .FLAG_ACTIVITY_SINGLE_TOP
                    )
                )
            } catch (ignored: Throwable) {
            }
            finish()
            return
        }
        // Tapjacking jaal: overlay ke peeche se is
        // screen par tap nahi lagega.
        window.decorView.guardTouchesWhenObscured()
        try {
            window.setSoftInputMode(
                android.view.WindowManager.LayoutParams
                    .SOFT_INPUT_STATE_ALWAYS_HIDDEN
            )
        } catch (ignored: Throwable) {
        }
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "SettingsActivity.onCreate", error)
            // Screen bante hi fail ho toh khaali kaali
            // screen par atka nahi rahega — wajah saamne
            // (JennaActivity wala hi jaal).
            try {
                setContentView(TextView(this).apply {
                    text = "Settings khul nahi payi.\n\n" +
                        "Peeche jakar phir kholo. Phir bhi " +
                        "na khule toh naya APK lagana hoga."
                    textSize = 17f
                    setTextColor(Theme.textPrimary)
                    setBackgroundColor(Theme.background)
                    setPadding(64, 64, 64, 64)
                })
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun buildUi() {
        val settings = AssistantApp.from(this).settings
        // ChatGPT andaaz: saare naap dp me, kacche pixel nahi.
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        fun dpF(value: Float): Float = value * density

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }

        fun label(text: String): TextView = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(18), dp(2), dp(6))
        }

        fun field(hint: String, current: String, secret: Boolean): EditText =
            EditText(this).apply {
                // Rahasya dabba khaali rehta hai: asal key/token
                // view me baitha ho toh dusri accessibility
                // seva use padh sakti hai. Khaali save purana
                // rakhta hai (har setter ka niyam), isliye
                // bartav waisa hi — hint haalat batata hai.
                this.hint = if (secret && current.isNotBlank()) {
                    "Already set — paste new to change"
                } else {
                    hint
                }
                if (!secret) setText(current)
                if (secret) {
                    importantForAutofill =
                        android.view.View
                            .IMPORTANT_FOR_AUTOFILL_NO
                }
                setHintTextColor(Theme.textMuted)
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(14f))
                setPadding(dp(16), dp(14), dp(16), dp(14))
                if (secret) {
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

        // Rahasya mitane ka saaf raasta: khaali Save purana
        // rakhta hai (pakka niyam), isliye set hue secret
        // ke neeche Remove button — pakki haan ke baad hi
        // mitta hai, natija sach bolta hai. Pehle leak hua
        // token app ke andar se band hi nahi hota tha.
        fun removeSecretButton(
            parent: LinearLayout,
            name: String,
            isSet: Boolean,
            field: EditText,
            emptyHint: String,
            after: (() -> Unit)? = null,
            clear: () -> Boolean
        ) {
            if (!isSet) return
            val button = Button(this).apply {
                text = "Remove $name"
                isAllCaps = false
                textSize = 14f
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(14f))
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            button.setOnClickListener {
                try {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Remove $name?")
                        .setMessage(
                            "Yeh $name is phone se mit jayega " +
                                "aur wapas nahi aayega. " +
                                "Phir chahiye toh dobara " +
                                "paste karna hoga."
                        )
                        .setPositiveButton("Remove") { _, _ ->
                            val ok = try {
                                clear()
                            } catch (ignored: Throwable) {
                                false
                            }
                            if (ok) {
                                // Dabbe me likha naya (abhi save
                                // nahi hua) rahasya Remove se
                                // nahi mitega — sirf stored
                                // purana mitta hai.
                                if (field.text?.toString()
                                        .isNullOrBlank()
                                ) {
                                    field.setText("")
                                    field.hint = emptyHint
                                }
                                button.visibility =
                                    android.view.View.GONE
                                try { after?.invoke() }
                                catch (ignored: Throwable) {}
                                try {
                                    summaryRefresh?.invoke()
                                } catch (ignored: Throwable) {
                                }
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "$name removed",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "$name remove nahi hua — " +
                                        "phir try karo",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .showTapGuarded()
                } catch (ignored: Throwable) {
                }
            }
            parent.addView(button)
        }

        // Design (2026-12-11): ‹ Settings, neeche Jenna • version,
        // phir icon wali saaf suchi wala card.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(Button(this).apply {
            text = "←"
            textSize = 26f
            contentDescription = "Back"
            setTextColor(Theme.textPrimary)
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(12)
            }
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "Settings"
            textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Theme.textPrimary)
        })
        column.addView(header)
        column.addView(TextView(this).apply {
            text = "Jenna • all settings stay safe on this phone"
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(6), 0, dp(4))
        })


        // Stitch design: group wale naam (Companion / Preferences).
        fun groupTitle(text: String): TextView = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(24), dp(2), dp(8))
        }

        // Upar wala saar card: asal halat, tap = Powers screen
        // (Anumati/Yaad/Backup ki halat yahi se saaf dikhti hai).
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.card(dpF(16f))
            setPadding(dp(16), dp(4), dp(16), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            // Tap = Powers screen (upar wala vaada):
            // pehle card par "›" dikhta tha par tap par
            // kuch hota hi nahi tha — mara hua button.
            isClickable = true
            isFocusable = true
            contentDescription = "Powers"
            setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            this@SettingsActivity,
                            PowersActivity::class.java
                        )
                    )
                } catch (ignored: Throwable) {
                }
            }
        }
        fun summaryRow(
            icon: String, name: String, value: String
        ): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
            }
            row.addView(TextView(this).apply {
                text = icon
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Theme.textMuted)
                gravity = android.view.Gravity.CENTER
                background = Theme.rounded(Theme.menu, dpF(10f))
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    marginEnd = dp(12)
                }
            })
            row.addView(TextView(this).apply {
                text = name
                textSize = 16f
                setTextColor(Theme.textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            val valueView = TextView(this).apply {
                text = value
                textSize = 13f
                setTextColor(Theme.textMuted)
            }
            row.addView(valueView)
            row.addView(TextView(this).apply {
                text = "  ›"
                textSize = 20f
                setTextColor(Theme.textMuted)
            })
            summary.addView(row)
            return valueView
        }
        val summaryProvider = summaryRow(
            "P", "Provider", settings.providerKind().label
        )
        val summaryModel = summaryRow(
            "M", "Model",
            settings.model.ifBlank { "not chosen" }
        )
        val summaryKey = summaryRow(
            "K", "API Key",
            if (settings.apiKey.isNotBlank()) "set" else "Not set"
        )
        val summaryVoice = summaryRow(
            "V", "Voice",
            if (settings.voiceReply) "ON" else "OFF"
        )
        summaryRow("!", "Permissions", "asks before every risky task")
        summaryRow("◉", "Memory", "on this phone")
        val summaryBackup = summaryRow(
            "B", "Backup",
            if (settings.backupApiKey.isNotBlank()) {
                "backup key set"
            } else {
                "no backup key"
            }
        )
        summaryRow("☾", "Dark mode", "always on")
        summaryRefresh = {
            summaryProvider.text = settings.providerKind().label
            summaryModel.text =
                settings.model.ifBlank { "not chosen" }
            summaryKey.text =
                if (settings.apiKey.isNotBlank()) "set" else "Not set"
            summaryVoice.text =
                if (settings.voiceReply) "ON" else "OFF"
            summaryBackup.text =
                if (settings.backupApiKey.isNotBlank()) {
                    "backup key set"
                } else {
                    "no backup key"
                }
        }
        column.addView(groupTitle("Companion"))
        column.addView(summary)

        val powersButton = Button(this).apply {
            text = "Powers (on/off)"
            isAllCaps = false
            textSize = 17f
            setTextColor(Theme.textPrimary)
            background = Theme.card(dpF(16f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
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

        // Ek hi chat hai — Board/Jobs yaha milte hain, new/old chat nahi.
        fun navButton(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 17f
                setTextColor(Theme.textPrimary)
                background = Theme.card(dpF(16f))
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    try {
                        action()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            column.addView(button)
        }
        navButton("Board") {
            startActivity(Intent(this, KanbanActivity::class.java))
        }
        navButton("Jobs") {
            startActivity(Intent(this, JobsActivity::class.java))
        }

        column.addView(groupTitle("Preferences"))

        // Saaf Settings (user order 2026-12-11): upar sirf kaam ki
        // cheezein. Baaki sab band "Advanced" hisse ke peeche —
        // tap karne par hi khulta hai. Save dono ka hota hai,
        // purani save setting kabhi nahi mit ti.
        val mainBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val advancedBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        column.addView(mainBox)
        val advancedButton = Button(this).apply {
            text = "Advanced  ›"
            isAllCaps = false
            textSize = 17f
            setTextColor(Theme.textPrimary)
            background = Theme.card(dpF(16f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
            setOnClickListener {
                val show = advancedBox.visibility != android.view.View.VISIBLE
                advancedBox.visibility = if (show) {
                    android.view.View.VISIBLE
                } else {
                    android.view.View.GONE
                }
                text = if (show) "Advanced  ⌄" else "Advanced  ›"
            }
        }
        column.addView(advancedButton)
        column.addView(advancedBox)
        mainBox.addView(label("Provider URL"))
        val urlField = field(
            "https://generativelanguage.googleapis.com/v1beta",
            settings.providerUrl,
            secret = false
        )
        mainBox.addView(urlField)

        mainBox.addView(label("Model"))
        val modelField = field("Model name", settings.model, secret = false)
        mainBox.addView(modelField)

        // Server ke model laao: chuna model asal me hai ya nahi,
        // yahi se pakka hota hai. Tap = agla model field me.
        // Save phir bhi user ke haath me hai.
        var fetchedModels: List<String> = emptyList()
        var fetchedIndex = -1
        var fetchingModels = false
        // Pata badla toh purane server ki suchi bekaar:
        // pehle profile/pata badalne ke baad bhi tap purane
        // server ke model ghumata tha aur Save naye pate
        // ke saath purana model jod deta tha. Chalti fetch
        // ka natija bhi tab nahi lagega (peedhi jaanch).
        var fetchGeneration = 0
        val modelsNote = TextView(this).apply {
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 12, 0, 8)
        }
        urlField.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int,
                    count: Int, after: Int
                ) {
                }

                override fun onTextChanged(
                    s: CharSequence?, start: Int,
                    before: Int, count: Int
                ) {
                }

                override fun afterTextChanged(
                    s: android.text.Editable?
                ) {
                    fetchGeneration++
                    fetchedModels = emptyList()
                    fetchedIndex = -1
                    modelsNote.text = ""
                }
            }
        )
        val modelsButton = Button(this).apply {
            text = "FETCH SERVER MODELS"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                if (fetchedModels.isNotEmpty()) {
                    fetchedIndex = (fetchedIndex + 1) % fetchedModels.size
                    modelField.setText(fetchedModels[fetchedIndex])
                    modelsNote.text = "Model ${fetchedIndex + 1}/" +
                        "${fetchedModels.size}: ${fetchedModels[fetchedIndex]}" +
                        " (tap = next, remember to SAVE)"
                    return@setOnClickListener
                }
                // Load hote hue dohra tap dusri fetch nahi
                // chalayega (dono ka natija takrata tha).
                if (fetchingModels) return@setOnClickListener
                fetchingModels = true
                val generation = fetchGeneration
                modelsNote.text = "Loading models… (SAVE first if you changed URL/key; " +
                    "the server may take a minute to wake)"
                Thread {
                    var fetchedList: List<String> = emptyList()
                    val outcome = try {
                        val fetched =
                            kotlinx.coroutines.runBlocking {
                                ModelCatalog.fetch(settings)
                            }
                        val list = fetched.models
                        val chosen = fetched.chosen
                        if (list.isEmpty()) {
                            if (fetched.truncated) {
                                "The model list was cut at " +
                                    "the limit and no usable " +
                                    "name was in the part read."
                            } else {
                                "The server listed no models."
                            }
                        } else {
                            fetchedList = list
                            (if (fetched.truncated) {
                                "At least ${list.size} models " +
                                    "on the server (list cut " +
                                    "at the limit). "
                            } else {
                                "${list.size} models on the server. "
                            }) +
                                if (chosen in list) {
                                    "Chosen model '$chosen' is in the list. "
                                } else if (fetched.truncated) {
                                    "Chosen model '$chosen' is " +
                                        "not in the cut list — " +
                                        "it may still be on " +
                                        "the server. "
                                } else {
                                    "Chosen model '$chosen' is NOT " +
                                        "in the list. "
                                } +
                                "Tap again to pick one by one."
                        }
                    } catch (error: Throwable) {
                        "Model suchi nahi aayi — pata/key jaanch kar phir try karo"
                    }
                    runOnUiThread {
                        fetchingModels = false
                        try {
                            if (generation == fetchGeneration) {
                                fetchedModels = fetchedList
                                fetchedIndex = -1
                                modelsNote.text = outcome
                            }
                        } catch (ignored: Throwable) {
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
        mainBox.addView(modelsButton)
        mainBox.addView(modelsNote)

        advancedBox.addView(label("Small model (for summaries, empty = main model)"))
        val auxModelField = field(
            "Small model name (can stay empty)",
            settings.auxModel, secret = false
        )
        advancedBox.addView(auxModelField)

        advancedBox.addView(
            label("Image model (empty = no images)")
        )
        val imageModelField = field(
            "Image model name (can stay empty)",
            settings.imageModel, secret = false
        )
        advancedBox.addView(imageModelField)

        advancedBox.addView(
            label("Voice transcription model (empty = off)")
        )
        val transcriptionModelField = field(
            "Transcription model name (can stay empty)",
            settings.transcriptionModel, secret = false
        )
        advancedBox.addView(transcriptionModelField)

        advancedBox.addView(label("Video model (empty = no videos)"))
        val videoModelField = field(
            "Video model name (can stay empty)",
            settings.videoModel, secret = false
        )
        advancedBox.addView(videoModelField)

        advancedBox.addView(label("Multiple models (MoA) — comma separated"))
        val moaField = field(
            "model1, model2 (can stay empty)",
            settings.moaModels, secret = false
        )
        advancedBox.addView(moaField)

        advancedBox.addView(
            label("Persona instruction (empty = default style)")
        )
        val personaField = field(
            "Example: reply short and simple",
            settings.personaInstruction, secret = false
        ).apply {
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        advancedBox.addView(personaField)

        mainBox.addView(label("API Key"))
        val keyField = field("Paste your key here", settings.apiKey, secret = true)
        mainBox.addView(keyField)
        removeSecretButton(
            mainBox, "API key", settings.apiKey.isNotBlank(),
            keyField, "Paste your key here"
        ) { settings.clearApiKey() }

        advancedBox.addView(label("Backup API Keys (comma separated, tried one by one)"))
        val backupKeyField = field(
            "Paste backup keys",
            settings.backupApiKey,
            secret = true
        )
        advancedBox.addView(backupKeyField)
        removeSecretButton(
            advancedBox, "backup keys",
            settings.backupApiKey.isNotBlank(),
            backupKeyField, "Paste backup keys"
        ) { settings.clearBackupApiKey() }

        // Provider prakar: Auto (URL se pehchan) ya haath se chuna.
        // Dabane par badlega; save par hi pakka hoga.
        var chosenKindId = settings.providerKindId
        fun kindLabel(): String {
            val kind = ProviderKind.fromId(chosenKindId)
            return if (kind == null) {
                "Provider type: Auto (${settings.providerKind().label})"
            } else {
                "Provider type: ${kind.label}"
            }
        }
        val kindButton = Button(this).apply {
            text = kindLabel()
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                val order = listOf(
                    "", "openai", "anthropic", "gemini",
                    "google-login", "chatgpt-login"
                )
                val next = (order.indexOf(chosenKindId) + 1) % order.size
                chosenKindId = order[next]
                text = kindLabel()
            }
        }
        mainBox.addView(label("Provider type (tap to change)"))
        mainBox.addView(kindButton)

        // Screen khulne ki provider haalat (pata/
        // model/prakar). Login/logout stored haalat
        // badal dein toh snapshot wahi nayi stored
        // haalat ban jata hai — par user ke bina-save
        // kiye badlav (dirty dabbe) mit-te nahi:
        // woh dabbe me rehte hain aur Save par hi
        // lagenge. Pehle login/logout dabbe seedha
        // stored se bhar deta tha (dirty badlav
        // chup-chaap gaya) aur snapshot purana rehne
        // se Save "na badla" samajh kar jhootha
        // "Saved" bol deta tha.
        val providerSnapshot = arrayOf(
            urlField.text?.toString().orEmpty(),
            modelField.text?.toString().orEmpty(),
            chosenKindId
        )
        fun refreshProviderFieldsPreservingDirty() {
            val urlDirty =
                urlField.text?.toString().orEmpty() !=
                    providerSnapshot[0]
            val modelDirty =
                modelField.text?.toString().orEmpty() !=
                    providerSnapshot[1]
            val kindDirty = chosenKindId != providerSnapshot[2]
            providerSnapshot[0] = settings.providerUrl
            providerSnapshot[1] = settings.model
            providerSnapshot[2] = settings.providerKindId
            if (!urlDirty) {
                urlField.setText(providerSnapshot[0])
            }
            if (!modelDirty) {
                modelField.setText(providerSnapshot[1])
            }
            if (!kindDirty) {
                chosenKindId = providerSnapshot[2]
            }
            kindButton.text = kindLabel()
        }

        // Taiyaar profile: tap karte hi URL/model/prakar bhar jayenge,
        // key tumhari waisi ki waisi — save tumhare haath me hai.
        var profileIndex = -1
        val profileButton = Button(this).apply {
            text = "Choose a profile (tap)"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                profileIndex = (profileIndex + 1) % ProviderProfiles.all.size
                val profile = ProviderProfiles.all[profileIndex]
                urlField.setText(profile.baseUrl)
                modelField.setText(profile.exampleModel)
                chosenKindId = profile.kind.id
                kindButton.text = kindLabel()
                text = "Profile: ${profile.name} (tap = next)"
            }
        }
        mainBox.addView(label("Ready provider profiles"))
        mainBox.addView(profileButton)

        // Google Gemini saaf upar (Advanced ke peeche nahi):
        // dabate hi URL/model/prakar Gemini ke ho jate hain,
        // key user khud upar wale dabbe me paste karke SAVE kare.
        // Stored key ko yeh button haath nahi lagata.
        val geminiButton = Button(this).apply {
            text = "Use Google Gemini"
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    val profile = ProviderProfiles.all.firstOrNull {
                        it.kind == ProviderKind.GEMINI
                    }
                    if (profile != null) {
                        urlField.setText(profile.baseUrl)
                        if (!modelField.text.toString()
                                .startsWith("gemini", ignoreCase = true)
                        ) {
                            modelField.setText(profile.exampleModel)
                        }
                        chosenKindId = profile.kind.id
                        kindButton.text = kindLabel()
                        Toast.makeText(
                            this@SettingsActivity,
                            "Google Gemini chuna gaya — apni key " +
                                "paste karke SAVE dabao",
                            Toast.LENGTH_LONG
                        ).show()
                        keyField.requestFocus()
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(geminiButton)

        // Google login wala raasta (Antigravity jaisa):
        // key nahi, Google account login se Gemini.
        // Stored key/provider ko haath nahi lagta; login
        // pura ho tabhi provider login wala banta hai.
        // Logout button hamesha banta hai, login na ho toh
        // chhupa: pehle login isi screen par pura karne ke
        // baad logout ka raasta screen dobara khole bina
        // milta hi nahi tha.
        lateinit var googleLogoutButton: Button
        val googleLoginButton = Button(this).apply {
            text = if (settings.isGoogleLoggedIn()) {
                "Google login laga hai — phir login karo"
            } else {
                "Login with Google"
            }
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    val started =
                        com.radhe.assistant.providers.GoogleLogin
                            .startLogin(
                                this@SettingsActivity, settings
                            ) { ok, message ->
                                // Natija peeche wale thread se
                                // aa sakta hai — Toast/view
                                // sirf UI thread se, warna
                                // natija gir jata tha aur
                                // screen purani haalat par
                                // atki rehti thi.
                                runOnUiThread {
                                Toast.makeText(
                                    this@SettingsActivity, message,
                                    Toast.LENGTH_LONG
                                ).show()
                                if (ok) {
                                    text = "Google login laga hai " +
                                        "— phir login karo"
                                    // Login ne stored pata/model/
                                    // prakar badal diye hain —
                                    // snapshot nayi stored
                                    // haalat, dirty dabbe bache
                                    // rahenge (upar wala niyam).
                                    refreshProviderFieldsPreservingDirty()
                                    googleLogoutButton.visibility =
                                        View.VISIBLE
                                    try {
                                        summaryRefresh?.invoke()
                                    } catch (ignored: Throwable) {
                                    }
                                }
                                }
                            }
                    // Login pehle se chal raha ho toh
                    // "browser me login karo" wala jhootha
                    // sandesh nahi — asal wajah callback
                    // se aayegi.
                    if (started) {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Browser me Google login karo, " +
                                "phir Jenna par wapas aao",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(googleLoginButton)
        googleLogoutButton = Button(this).apply {
            text = "Logout Google"
            visibility = if (settings.isGoogleLoggedIn()) {
                View.VISIBLE
            } else {
                View.GONE
            }
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background =
                Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    // Chal raha login pehle roko, warna
                    // woh logout ke baad khud save hokar
                    // login wapas laga dega.
                    com.radhe.assistant.providers
                        .GoogleLogin.cancelLogin()
                    // Server revoke ke liye token mitane
                    // se pehle pakdo; local mitna safal
                    // ho tabhi peeche se revoke.
                    val revokeToken =
                        settings.googleRefreshToken()
                    // Peedhi tijori mitne se PEHLE
                    // badhao: beech me shuru hui purani
                    // fetch logout ke baad purana
                    // token cache/jawab me wapas na
                    // laaye.
                    com.radhe.assistant.providers
                        .GoogleLogin.clearCaches()
                    val cleared = settings.clearGoogleLogin()
                    if (cleared) {
                        com.radhe.assistant.providers
                            .GoogleLogin.revokeAsync(
                                revokeToken, settings
                            )
                    }
                    if (cleared) {
                        visibility = View.GONE
                        googleLoginButton.text =
                            "Login with Google"
                        // Snapshot logout ke baad wali
                        // stored haalat, dirty dabbe
                        // bache rahenge (upar wala
                        // niyam). Saar bhi taaza.
                        refreshProviderFieldsPreservingDirty()
                        try {
                            summaryRefresh?.invoke()
                        } catch (ignored: Throwable) {
                        }
                        Toast.makeText(
                            this@SettingsActivity,
                            "Google logout ho gaya",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Google logout nahi hua — " +
                                "phir try karo",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(googleLogoutButton)

        // Teen dimag: Gemini key + Google login + ChatGPT
        // login — teeno ki asal haalat ek saaf line me.
        // ChatGPT login se stored provider/model/key apne
        // aap nahi badalta (sirf pehle kuch stored hi na
        // ho toh core khud ChatGPT ko pehla bana deta
        // hai); pehla dimag banana user ke button se hi
        // hota hai. Logout/pehla-dimag button hamesha
        // bante hain, login na ho toh chhupe: login isi
        // screen par pura ho toh bina screen dobara khole
        // dono dikh jate hain.
        val teenStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(16), dp(2), dp(2))
        }
        mainBox.addView(teenStatus)
        lateinit var chatGptLoginButton: Button
        lateinit var chatGptLogoutButton: Button
        lateinit var chatGptFirstButton: Button
        fun refreshTeenDimag() {
            try {
                // §414: apiKey khane me kisi bhi
                // provider ki key ho sakti hai — sirf
                // Gemini pehla dimag ho, ya key Gemini-
                // aakar (AIza/AQ.) ki ho, tabhi "Gemini
                // key lagi hai" bolo (geminiKeyRoute
                // wala hi niyam). Warna jhootha daawa.
                val allKeys = (listOf(settings.apiKey) +
                    settings.backupApiKeys())
                    .filter { it.isNotBlank() }
                val geminiKeyHai = allKeys.any {
                    settings.providerKind() ==
                        ProviderKind.GEMINI ||
                        it.startsWith("AIza") ||
                        it.startsWith("AQ.")
                }
                val keyLine = if (geminiKeyHai) {
                    "Gemini key lagi hai"
                } else {
                    "Gemini key nahi lagi"
                }
                val googleLine = if (settings.isGoogleLoggedIn()) {
                    "Google login hai"
                } else {
                    "Google login nahi hai"
                }
                val chatGptLine = if (settings.isChatGptLoggedIn()) {
                    "ChatGPT login hai"
                } else {
                    "ChatGPT login nahi hai"
                }
                teenStatus.text =
                    "Teen dimag: $keyLine • $googleLine • $chatGptLine"
                chatGptLoginButton.text =
                    if (settings.isChatGptLoggedIn()) {
                        "ChatGPT login laga hai — phir login karo"
                    } else {
                        "Login with ChatGPT"
                    }
                val chatGptVisibility =
                    if (settings.isChatGptLoggedIn()) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                chatGptLogoutButton.visibility = chatGptVisibility
                chatGptFirstButton.visibility = chatGptVisibility
            } catch (ignored: Throwable) {
            }
        }
        // Dabbe stored haalat se taaza: login/logout/pehla
        // dimag stored pata/model/prakar badal sakte hain,
        // warna agla Save purane dabbon se woh badlav
        // palat deta tha. Andaaz se kuch nahi badalta.
        fun refreshProviderFields() {
            refreshProviderFieldsPreservingDirty()
        }
        chatGptLoginButton = Button(this).apply {
            text = if (settings.isChatGptLoggedIn()) {
                "ChatGPT login laga hai — phir login karo"
            } else {
                "Login with ChatGPT"
            }
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    val started =
                        com.radhe.assistant.providers.ChatGptLogin
                            .startLogin(
                                this@SettingsActivity, settings
                            ) { ok, message ->
                                // Google login wala hi jaal:
                                // natija UI thread par.
                                runOnUiThread {
                                Toast.makeText(
                                    this@SettingsActivity, message,
                                    Toast.LENGTH_LONG
                                ).show()
                                if (ok) {
                                    refreshProviderFields()
                                    try {
                                        summaryRefresh?.invoke()
                                    } catch (ignored: Throwable) {
                                    }
                                }
                                refreshTeenDimag()
                                }
                            }
                    // Login pehle se chal raha ho toh
                    // "browser me login karo" wala jhootha
                    // sandesh nahi — asal wajah callback
                    // se aayegi.
                    if (started) {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Browser me ChatGPT login karo, " +
                                "phir Jenna par wapas aao",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(chatGptLoginButton)
        chatGptLogoutButton = Button(this).apply {
            text = "Logout ChatGPT"
            visibility = if (settings.isChatGptLoggedIn()) {
                View.VISIBLE
            } else {
                View.GONE
            }
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background =
                Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    // Chal raha login pehle roko, warna
                    // woh logout ke baad khud save hokar
                    // login wapas laga dega.
                    com.radhe.assistant.providers
                        .ChatGptLogin.cancelLogin()
                    // Server par band karne ke liye token
                    // mitane se pehle pakdo; local mitna
                    // safal ho tabhi peeche se revoke.
                    val revokeClient =
                        settings.chatGptClientId()
                    // Ghuma token ka aakhri naam
                    // clearCaches se pehle pakdo,
                    // warna woh anaath zinda reh
                    // jayega.
                    val revokeToken =
                        com.radhe.assistant.providers
                            .ChatGptLogin.latestRefreshToken(
                                settings.chatGptRefreshToken(),
                                revokeClient
                            )
                    // Peedhi tijori mitne se PEHLE
                    // badhao (Google wala hi jaal).
                    com.radhe.assistant.providers
                        .ChatGptLogin.clearCaches()
                    val cleared = settings.clearChatGptLogin()
                    if (cleared) {
                        com.radhe.assistant.providers
                            .ChatGptLogin.revokeAsync(
                                revokeToken, revokeClient,
                                settings
                            )
                    }
                    if (cleared) {
                        refreshProviderFields()
                        try {
                            summaryRefresh?.invoke()
                        } catch (ignored: Throwable) {
                        }
                        Toast.makeText(
                            this@SettingsActivity,
                            "ChatGPT logout ho gaya",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
                            "ChatGPT logout nahi hua — " +
                                "phir try karo",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    refreshTeenDimag()
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(chatGptLogoutButton)
        chatGptFirstButton = Button(this).apply {
            text = "ChatGPT ko pehla dimag banao"
            visibility = if (settings.isChatGptLoggedIn()) {
                View.VISIBLE
            } else {
                View.GONE
            }
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.textPrimary)
            background =
                Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                try {
                    val ok = settings.useChatGptFirst()
                    if (ok) {
                        refreshProviderFields()
                        try {
                            summaryRefresh?.invoke()
                        } catch (ignored: Throwable) {
                        }
                        Toast.makeText(
                            this@SettingsActivity,
                            "ChatGPT ab pehla dimag hai",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
                            "ChatGPT pehla dimag nahi bana — " +
                                "phir try karo",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    refreshTeenDimag()
                } catch (ignored: Throwable) {
                }
            }
        }
        mainBox.addView(chatGptFirstButton)
        // Saar taaza hone par teen-dimag line/button bhi
        // taaza: Google login/logout, key remove aur
        // screen par wapas aana (onResume) purani haalat
        // nahi dikhayega.
        val summaryRefreshBeforeTeen = summaryRefresh
        summaryRefresh = {
            summaryRefreshBeforeTeen?.invoke()
            refreshTeenDimag()
        }
        refreshTeenDimag()

        // Darwaza note imaandar: token/config khaali ho
        // toh config wali line hi mukhya — bot hi nahi
        // hai toh "owner connected" ya "/pair CODE"
        // bhejne ki line jhooth/gumrah hai (gateway
        // statusLine wala hi niyam: config sabse pehle,
        // "chalu" tabhi jab asal me chalu ho).
        fun telegramPairNoteText(): String = when {
            settings.telegramBotToken.isBlank() ->
                "Telegram: off — add the bot token above first."
            settings.telegramAllowedChatId != 0L ->
                "Telegram: owner connected."
            else ->
                "Pairing: send the bot  /pair " +
                    settings.telegramPairCode()
        }
        fun discordPairNoteText(): String = when {
            settings.discordBotToken.isBlank() ||
                !settings.discordChannelId
                    .matches(Regex("[0-9]{5,25}")) ->
                "Discord: off — add the bot token and " +
                    "channel id above first."
            settings.discordOwnerId.isNotBlank() ->
                "Discord: owner connected. Use a private " +
                    "channel — everyone in the channel " +
                    "can read the replies."
            else ->
                "Pairing: send in that channel  /pair " +
                    settings.discordPairCode() +
                    "  Use a private channel — everyone " +
                    "in the channel can read the replies."
        }
        fun slackPairNoteText(): String = when {
            settings.slackBotToken.isBlank() ||
                settings.slackChannelId.isBlank() ->
                "Slack: off — add the bot token and " +
                    "channel id above first."
            settings.slackOwnerId.isNotBlank() ->
                "Slack: owner connected. Use a private " +
                    "channel — everyone in the channel " +
                    "can read the replies."
            else ->
                "Pairing: send in that channel  /pair " +
                    settings.slackPairCode() +
                    "  Use a private channel — everyone " +
                    "in the channel can read the replies."
        }

        // Telegram darwaza (Phase 6): BotFather se bot banao, token
        // yaha dalo, phir bot ko "/pair CODE" bhejo — wahi chat malik.
        advancedBox.addView(label("Telegram bot token (from BotFather)"))
        val telegramField = field(
            "Paste bot token",
            settings.telegramBotToken, secret = true
        )
        advancedBox.addView(telegramField)
        removeSecretButton(
            advancedBox, "Telegram token",
            settings.telegramBotToken.isNotBlank(),
            telegramField, "Paste bot token"
        ) { settings.clearTelegramToken() }

        val pairNote = TextView(this).apply {
            text = telegramPairNoteText()
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        advancedBox.addView(pairNote)

        if (settings.telegramAllowedChatId != 0L) {
            val unpairButton = Button(this).apply {
                text = "END TELEGRAM PAIRING"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(14f))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    try {
                        // Safalta tabhi, jab malik asal
                        // me saaf ho — commit fail par
                        // button waisa hi rahega, jhoothi
                        // "removed" khabar nahi jayegi.
                        val removed =
                            settings.resetTelegramPairing() &&
                                settings
                                    .telegramAllowedChatId == 0L
                        pairNote.text = telegramPairNoteText()
                        if (removed) {
                            visibility =
                                android.view.View.GONE
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing removed",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing could not be " +
                                    "removed — try again",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            }
            advancedBox.addView(unpairButton)
        }

        // Discord darwaza: Developer Portal se bot token +
        // channel id. Message Content Intent chalu karna hoga.
        advancedBox.addView(label("Discord bot token"))
        val discordField = field(
            "Paste bot token",
            settings.discordBotToken, secret = true
        )
        advancedBox.addView(discordField)
        removeSecretButton(
            advancedBox, "Discord token",
            settings.discordBotToken.isNotBlank(),
            discordField, "Paste bot token"
        ) { settings.clearDiscordToken() }
        advancedBox.addView(label("Discord channel id"))
        val discordChannelField = field(
            "Channel id (empty = off)",
            settings.discordChannelId, secret = false
        )
        advancedBox.addView(discordChannelField)
        val discordPairNote = TextView(this).apply {
            text = discordPairNoteText()
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        advancedBox.addView(discordPairNote)
        if (settings.discordOwnerId.isNotBlank()) {
            val discordUnpair = Button(this).apply {
                text = "END DISCORD PAIRING"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(14f))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    try {
                        // Telegram wala hi niyam: malik
                        // asal me saaf ho tabhi safalta.
                        val removed =
                            settings.resetDiscordPairing() &&
                                settings.discordOwnerId
                                    .isBlank()
                        discordPairNote.text =
                            discordPairNoteText()
                        if (removed) {
                            visibility =
                                android.view.View.GONE
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing removed",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing could not be " +
                                    "removed — try again",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            }
            advancedBox.addView(discordUnpair)
        }

        // Slack darwaza: bot token (xoxb-...) + channel id.
        // Bot ko channel me bulana hoga.
        advancedBox.addView(label("Slack bot token"))
        val slackField = field(
            "Paste bot token",
            settings.slackBotToken, secret = true
        )
        advancedBox.addView(slackField)
        removeSecretButton(
            advancedBox, "Slack token",
            settings.slackBotToken.isNotBlank(),
            slackField, "Paste bot token"
        ) { settings.clearSlackToken() }
        advancedBox.addView(label("Slack channel id"))
        val slackChannelField = field(
            "Channel id (empty = off)",
            settings.slackChannelId, secret = false
        )
        advancedBox.addView(slackChannelField)
        val slackPairNote = TextView(this).apply {
            text = slackPairNoteText()
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        advancedBox.addView(slackPairNote)
        if (settings.slackOwnerId.isNotBlank()) {
            val slackUnpair = Button(this).apply {
                text = "END SLACK PAIRING"
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(14f))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    try {
                        // Telegram wala hi niyam: malik
                        // asal me saaf ho tabhi safalta.
                        val removed =
                            settings.resetSlackPairing() &&
                                settings.slackOwnerId
                                    .isBlank()
                        slackPairNote.text =
                            slackPairNoteText()
                        if (removed) {
                            visibility =
                                android.view.View.GONE
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing removed",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this@SettingsActivity,
                                "Pairing could not be " +
                                    "removed — try again",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            }
            advancedBox.addView(slackUnpair)
        }

        // Pairing peeche poori ho sakti hai (bot ko code
        // bhejkar wapas aana) — wapas aane par note asal
        // haalat dikhaye, purana code nahi.
        pairRefresh = {
            pairNote.text = telegramPairNoteText()
            discordPairNote.text = discordPairNoteText()
            slackPairNote.text = slackPairNoteText()
        }

        // WhatsApp darwaza: Cloud API token + phone number id +
        // malik ka number. Webhook ke liye HTTPS tunnel lagega jo
        // 127.0.0.1:8643/whatsapp/webhook par bheje — Meta seedha
        // phone tak nahi aata.
        advancedBox.addView(label("WhatsApp token (Cloud API)"))
        val whatsappField = field(
            "Paste token",
            settings.whatsappToken, secret = true
        )
        advancedBox.addView(whatsappField)
        removeSecretButton(
            advancedBox, "WhatsApp token",
            settings.whatsappToken.isNotBlank(),
            whatsappField, "Paste token"
        ) { settings.clearWhatsappToken() }
        advancedBox.addView(label("WhatsApp phone number id"))
        val whatsappPhoneIdField = field(
            "Phone number id (from Meta dashboard)",
            settings.whatsappPhoneNumberId, secret = false
        )
        advancedBox.addView(whatsappPhoneIdField)
        advancedBox.addView(label("WhatsApp owner number (with country code)"))
        val whatsappOwnerField = field(
            "Example 91XXXXXXXXXX (empty = ignore all)",
            settings.whatsappOwnerNumber, secret = false
        )
        advancedBox.addView(whatsappOwnerField)
        advancedBox.addView(label("WhatsApp app secret (for signature check)"))
        val whatsappSecretField = field(
            "Paste app secret",
            settings.whatsappAppSecret, secret = true
        )
        advancedBox.addView(whatsappSecretField)
        removeSecretButton(
            advancedBox, "WhatsApp app secret",
            settings.whatsappAppSecret.isNotBlank(),
            whatsappSecretField, "Paste app secret"
        ) { settings.clearWhatsappAppSecret() }
        val whatsappNote = TextView(this).apply {
            text = "Webhook verify token (put in Meta dashboard): " +
                settings.whatsappVerifyToken() +
                "\nAddress: send via tunnel to /whatsapp/webhook."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 16, 0, 8)
        }
        advancedBox.addView(whatsappNote)
        advancedBox.addView(Button(this).apply {
            text = "New WhatsApp verify token"
            isAllCaps = false
            textSize = 14f
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                try {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("New verify token?")
                        .setMessage(
                            "Purana token turant bekaar ho " +
                                "jayega. Naya token Meta " +
                                "dashboard me bhi dalna hoga."
                        )
                        .setPositiveButton("Make new") { _, _ ->
                            val fresh = try {
                                settings
                                    .rotateWhatsappVerifyToken()
                            } catch (ignored: Throwable) {
                                ""
                            }
                            if (fresh.isNotBlank()) {
                                whatsappNote.text =
                                    "Webhook verify token " +
                                        "(put in Meta " +
                                        "dashboard): " + fresh +
                                        "\nAddress: send via " +
                                        "tunnel to " +
                                        "/whatsapp/webhook."
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "New verify token ready",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "Naya token nahi bana — " +
                                        "purana hi chalega",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .showTapGuarded()
                } catch (ignored: Throwable) {
                }
            }
        })

        // Awaaz + skin (Phase 9): tap karke badlo, save par pakka.
        var voiceOn = settings.voiceReply
        val voiceButton = Button(this).apply {
            text = if (voiceOn) "Voice replies: ON" else "Voice replies: OFF"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                voiceOn = !voiceOn
                text = if (voiceOn) "Voice replies: ON" else "Voice replies: OFF"
            }
        }
        mainBox.addView(label("Voice (mic button is on the chat screen)"))
        mainBox.addView(voiceButton)

        // Wake word: default band. Chalu karne par mic anumati
        // mangi jayegi. Battery lagegi — saaf likha hai.
        var wakeOn = settings.wakeWordEnabled
        wakeToggleOn = wakeOn
        val wakeButton = Button(this).apply {
            text = if (wakeOn) "Wake word: ON" else "Wake word: OFF"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                wakeOn = !wakeOn
                wakeToggleOn = wakeOn
                text = if (wakeOn) "Wake word: ON" else "Wake word: OFF"
                updateWakeStatus()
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
        advancedBox.addView(
            label("Wake word — say the name to wake (uses battery)")
        )
        advancedBox.addView(wakeButton)
        // Asal haalat yahi dikhegi — sirf ON/OFF ka jhanda
        // anumati/seva ki asal sthiti nahi batata tha.
        wakeStatusView = TextView(this).apply {
            text = WakeWordEngine.statusLine(this@SettingsActivity)
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }
        advancedBox.addView(wakeStatusView)
        val wakePhraseField = field(
            "Wake phrase (empty = hey jenna)",
            settings.wakePhrase, secret = false
        )
        advancedBox.addView(wakePhraseField)

        var skinIndex = Theme.skins.indexOfFirst { it.id == settings.skinId }
            .takeIf { it >= 0 } ?: 0
        val skinButton = Button(this).apply {
            text = "Skin: ${Theme.skins[skinIndex].label}"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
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
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                reviewOn = !reviewOn
                text = if (reviewOn) {
                    "Background learning: ON"
                } else {
                    "Background learning: OFF"
                }
            }
        }
        advancedBox.addView(label("Background review (auto-save key facts to memory)"))
        advancedBox.addView(reviewButton)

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
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                approvalOnce = !approvalOnce
                text = approvalLabel()
            }
        }
        mainBox.addView(label("Permissions for risky actions"))
        mainBox.addView(approvalButton)

        advancedBox.addView(label("Skin (all dark, tap = next)"))
        advancedBox.addView(skinButton)

        // Screen control (computer_use): chalu sirf user karega,
        // phone ki Accessibility settings se. Button wahi le jata hai.
        val screenButton = Button(this).apply {
            text = if (ScreenControlService.isRunning) {
                "Screen control: ON"
            } else {
                "Turn on screen control (Accessibility)"
            }
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(14f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                try {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    )
                    Toast.makeText(
                        this@SettingsActivity,
                        "Pick Jenna in the list and turn it on",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (ignored: Throwable) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Could not open Accessibility settings",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        advancedBox.addView(
            label("Screen control (never runs without permission)")
        )
        advancedBox.addView(screenButton)
        // Accessibility settings se wapas aane par asal
        // haalat dikhe — pehle button purana hi rehta tha.
        screenButtonRefresh = {
            screenButton.text = if (ScreenControlService.isRunning) {
                "Screen control: ON"
            } else {
                "Turn on screen control (Accessibility)"
            }
        }

        // Jenna bridge (jenna-bridge mailbox) + cloud worker.
        // Token/secret tijori me; khaali save purana nahi mitata.
        advancedBox.addView(
            label("Jenna bridge — task mailbox")
        )
        val bridgeRepoField = field(
            "Bridge repo (empty = radhesolanki319-pixel/jenna-bridge)",
            settings.bridgeRepo, secret = false
        )
        advancedBox.addView(bridgeRepoField)
        val bridgeTokenField = field(
            "Bridge token (fine-grained PAT, Contents RW)",
            settings.bridgeToken, secret = true
        )
        advancedBox.addView(bridgeTokenField)
        removeSecretButton(
            advancedBox, "bridge token",
            settings.bridgeToken.isNotBlank(),
            bridgeTokenField,
            "Bridge token (fine-grained PAT, Contents RW)"
        ) { settings.clearBridgeToken() }
        val bridgeSecretField = field(
            "Bridge secret (for HMAC signature)",
            settings.bridgeSecret, secret = true
        )
        advancedBox.addView(bridgeSecretField)
        removeSecretButton(
            advancedBox, "bridge secret",
            settings.bridgeSecret.isNotBlank(),
            bridgeSecretField,
            "Bridge secret (for HMAC signature)"
        ) { settings.clearBridgeSecret() }
        advancedBox.addView(
            label("Jenna cloud worker — heavy tasks on cloud")
        )
        val cloudUrlField = field(
            "Cloud worker address (https://... empty = off)",
            settings.cloudWorkerUrl, secret = false
        )
        advancedBox.addView(cloudUrlField)

        val note = TextView(this).apply {
            text = "Empty key/token fields keep their old value — use the Remove button under a set key/token to delete it. Other fields marked empty = off really turn off."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(2), dp(16), dp(2), dp(16))
        }
        column.addView(note)

        // Screen khulte samay ki haalat. Save sirf wahi
        // likhega jo user ne is screen par badla hai —
        // peeche badli stored choice (Google login ka
        // provider, Jenna page se voice) purane dabbon se
        // palat nahi jayegi. Rahasya dabbe khaali shuru
        // hote hain, unka khaali=purana niyam setter me hai.
        var initialUrl = providerSnapshot[0]
        var initialModel = providerSnapshot[1]
        var initialKindId = providerSnapshot[2]
        var initialAuxModel =
            auxModelField.text?.toString().orEmpty()
        var initialMoa = moaField.text?.toString().orEmpty()
        var initialImageModel =
            imageModelField.text?.toString().orEmpty()
        var initialTranscriptionModel =
            transcriptionModelField.text?.toString().orEmpty()
        var initialVideoModel =
            videoModelField.text?.toString().orEmpty()
        var initialPersona =
            personaField.text?.toString().orEmpty()
        var initialDiscordChannel =
            discordChannelField.text?.toString().orEmpty()
        var initialSlackChannel =
            slackChannelField.text?.toString().orEmpty()
        var initialWhatsappPhoneId =
            whatsappPhoneIdField.text?.toString().orEmpty()
        var initialWhatsappOwner =
            whatsappOwnerField.text?.toString().orEmpty()
        var initialBridgeRepo =
            bridgeRepoField.text?.toString().orEmpty()
        var initialCloudUrl =
            cloudUrlField.text?.toString().orEmpty()
        var initialWakePhrase =
            wakePhraseField.text?.toString().orEmpty()
        var initialWakeOn = wakeOn
        var initialVoiceOn = voiceOn
        var initialReviewOn = reviewOn
        var initialApprovalOnce = approvalOnce
        var initialSkinIndex = skinIndex

        val saveButton = Button(this).apply {
            text = "Save"
            isAllCaps = false
            textSize = 16f
            setTextColor(Theme.onAccent)
            background = Theme.rounded(Theme.accent, dpF(28f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                try {
                    // Login/logout ne snapshot badla ho
                    // toh wahi asal aadhar hai — purana
                    // initial jhootha "Saved" deta tha.
                    initialUrl = providerSnapshot[0]
                    initialModel = providerSnapshot[1]
                    initialKindId = providerSnapshot[2]
                    // Sirf badla dabba likho (upar snapshot
                    // wala niyam).
                    fun saveIfChanged(
                        field: EditText,
                        initial: String,
                        write: (String) -> Unit
                    ) {
                        val now =
                            field.text?.toString().orEmpty()
                        if (now != initial) write(now)
                    }
                    // Pata/model/prakar/key ek hi taale me
                    // ek saath (saveProviderProfile). Pehle
                    // key pehle tijori me jaati thi aur
                    // pata/model baad me alag setter se
                    // badalte the — beech me peeche chalta
                    // turn nayi key purane host par bhej
                    // sakta tha. Key pakki na ho toh kuch
                    // nahi badalta aur "Saved" ka jhooth
                    // bhi nahi. Khaali key dabba = purani
                    // key waisi hi.
                    // Na badla hissa null = stored waisa hi
                    // (saveProviderProfile ka niyam) — sirf
                    // prakar badla ho toh purana pata/model
                    // peeche badli choice ko nahi kuchlega.
                    val urlNow =
                        urlField.text?.toString().orEmpty()
                    val modelNow =
                        modelField.text?.toString().orEmpty()
                    val keyNow =
                        keyField.text?.toString().orEmpty()
                    val providerChanged = urlNow != initialUrl ||
                        modelNow != initialModel ||
                        chosenKindId != initialKindId ||
                        keyNow.isNotBlank()
                    if (providerChanged &&
                        !settings.saveProviderProfile(
                            url = if (urlNow != initialUrl) {
                                urlNow
                            } else {
                                null
                            },
                            modelName =
                                if (modelNow != initialModel) {
                                    modelNow
                                } else {
                                    null
                                },
                            kindId =
                                if (chosenKindId != initialKindId) {
                                    chosenKindId
                                } else {
                                    null
                                },
                            key = keyNow
                        )
                    ) {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Setting save nahi hui — purani " +
                                "setting waisi hi hai. Pata/" +
                                "model hadd se lamba ho sakta " +
                                "hai, ya key phir daal kar " +
                                "Save karo",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    if (providerChanged) {
                        // Fetch purane stored pate/key se
                        // chali thi; Save ke baad uski suchi
                        // naye provider par nahi lagegi
                        // (secret fail par screen khuli
                        // rehti hai, wahi purani suchi tap
                        // par purana model bhar deti thi).
                        fetchGeneration++
                        fetchedModels = emptyList()
                        fetchedIndex = -1
                        modelsNote.text = ""
                    }
                    saveIfChanged(auxModelField, initialAuxModel) {
                        settings.auxModel = it
                    }
                    saveIfChanged(moaField, initialMoa) {
                        settings.moaModels = it
                    }
                    saveIfChanged(imageModelField, initialImageModel) {
                        settings.imageModel = it
                    }
                    saveIfChanged(
                        transcriptionModelField,
                        initialTranscriptionModel
                    ) { settings.transcriptionModel = it }
                    saveIfChanged(videoModelField, initialVideoModel) {
                        settings.videoModel = it
                    }
                    saveIfChanged(personaField, initialPersona) {
                        settings.personaInstruction = it
                    }
                    // Asal key/pata/model/prakar upar ek
                    // saath pakke ho chuke hain.
                    settings.backupApiKey = backupKeyField.text?.toString().orEmpty()
                    settings.telegramBotToken =
                        telegramField.text?.toString().orEmpty()
                    settings.discordBotToken =
                        discordField.text?.toString().orEmpty()
                    saveIfChanged(
                        discordChannelField, initialDiscordChannel
                    ) { settings.discordChannelId = it }
                    settings.slackBotToken =
                        slackField.text?.toString().orEmpty()
                    saveIfChanged(
                        slackChannelField, initialSlackChannel
                    ) { settings.slackChannelId = it }
                    settings.whatsappToken =
                        whatsappField.text?.toString().orEmpty()
                    saveIfChanged(
                        whatsappPhoneIdField, initialWhatsappPhoneId
                    ) { settings.whatsappPhoneNumberId = it }
                    saveIfChanged(
                        whatsappOwnerField, initialWhatsappOwner
                    ) { settings.whatsappOwnerNumber = it }
                    settings.whatsappAppSecret =
                        whatsappSecretField.text?.toString().orEmpty()
                    saveIfChanged(bridgeRepoField, initialBridgeRepo) {
                        settings.bridgeRepo = it
                    }
                    settings.bridgeToken =
                        bridgeTokenField.text?.toString().orEmpty()
                    settings.bridgeSecret =
                        bridgeSecretField.text?.toString().orEmpty()
                    saveIfChanged(cloudUrlField, initialCloudUrl) {
                        settings.cloudWorkerUrl = it
                    }
                    // Samvedansheel toggle likhai fail
                    // ho toh neeche notSaved me naam
                    // jayega — "Saved" ka jhooth nahi,
                    // aur asal haalat purani hi rahegi
                    // (refresh wahi padhega).
                    var wakeSaveFailed = false
                    if (wakeOn != initialWakeOn) {
                        wakeSaveFailed =
                            !settings.setWakeWordEnabled(wakeOn)
                    }
                    saveIfChanged(wakePhraseField, initialWakePhrase) {
                        settings.wakePhrase = it
                    }
                    if (voiceOn != initialVoiceOn) {
                        settings.voiceReply = voiceOn
                    }
                    if (reviewOn != initialReviewOn) {
                        settings.backgroundReview = reviewOn
                    }
                    var approvalSaveFailed = false
                    if (approvalOnce != initialApprovalOnce) {
                        approvalSaveFailed = !settings
                            .setApprovalOncePerSession(
                                approvalOnce
                            )
                    }
                    // Gate hamesha stored haalat se, purane
                    // toggle snapshot se nahi.
                    com.radhe.assistant.tools.ApprovalGate
                        .oncePerSession =
                        settings.approvalOncePerSession
                    if (skinIndex != initialSkinIndex) {
                        settings.skinId = Theme.skins[skinIndex].id
                    }
                    Theme.apply(settings.skinId)
                    WakeWordEngine.refresh(this@SettingsActivity)
                    // Service ko bhi jagao taaki mic type
                    // wake ke hisaab se taaza ho jaye.
                    try {
                        AssistantService.start(this@SettingsActivity)
                    } catch (ignored: Throwable) {
                    }
                    // Tijori wale token chup-chaap fail ho sakte
                    // hain — jo likha tha wahi wapas padhkar
                    // milao. Na mile toh "Saved" ka jhooth nahi:
                    // naam bolkar screen khuli rakho taaki user
                    // wahi phir daal sake. Khaali dabba = purana
                    // rakho wala niyam, jaanch se bahar.
                    val notSaved = mutableListOf<String>()
                    fun checkSecret(
                        name: String, typed: String, stored: String
                    ) {
                        val clean = typed.trim()
                        if (clean.isNotBlank() && clean != stored) {
                            notSaved.add(name)
                        }
                    }
                    val backupTyped =
                        backupKeyField.text?.toString().orEmpty()
                    if (backupTyped.isNotBlank() &&
                        com.radhe.assistant.core.SecretClean
                            .cleanPool(backupTyped) !=
                        settings.backupApiKey
                    ) {
                        notSaved.add("backup key")
                    }
                    checkSecret(
                        "Telegram token",
                        telegramField.text?.toString().orEmpty(),
                        settings.telegramBotToken
                    )
                    checkSecret(
                        "Discord token",
                        discordField.text?.toString().orEmpty(),
                        settings.discordBotToken
                    )
                    checkSecret(
                        "Slack token",
                        slackField.text?.toString().orEmpty(),
                        settings.slackBotToken
                    )
                    checkSecret(
                        "WhatsApp token",
                        whatsappField.text?.toString().orEmpty(),
                        settings.whatsappToken
                    )
                    checkSecret(
                        "WhatsApp secret",
                        whatsappSecretField.text?.toString()
                            .orEmpty(),
                        settings.whatsappAppSecret
                    )
                    checkSecret(
                        "bridge token",
                        bridgeTokenField.text?.toString().orEmpty(),
                        settings.bridgeToken
                    )
                    checkSecret(
                        "bridge secret",
                        bridgeSecretField.text?.toString().orEmpty(),
                        settings.bridgeSecret
                    )
                    // §441: seema-paar plain field setter
                    // purana rakhta hai (§440/§441) — wapas
                    // padhkar milao, warna "Saved" bolkar
                    // kata/na-bacha badlav chup jata tha.
                    fun checkPlain(
                        name: String, typed: String,
                        stored: String
                    ) {
                        if (typed.trim() != stored) {
                            notSaved.add(name)
                        }
                    }
                    checkPlain(
                        "aux model",
                        auxModelField.text?.toString().orEmpty(),
                        settings.auxModel
                    )
                    checkPlain(
                        "MoA models",
                        moaField.text?.toString().orEmpty(),
                        settings.moaModels
                    )
                    checkPlain(
                        "image model",
                        imageModelField.text?.toString()
                            .orEmpty(),
                        settings.imageModel
                    )
                    checkPlain(
                        "transcription model",
                        transcriptionModelField.text
                            ?.toString().orEmpty(),
                        settings.transcriptionModel
                    )
                    checkPlain(
                        "video model",
                        videoModelField.text?.toString()
                            .orEmpty(),
                        settings.videoModel
                    )
                    checkPlain(
                        "persona",
                        personaField.text?.toString().orEmpty(),
                        settings.personaInstruction
                    )
                    checkPlain(
                        "Discord channel",
                        discordChannelField.text?.toString()
                            .orEmpty(),
                        settings.discordChannelId
                    )
                    checkPlain(
                        "Slack channel",
                        slackChannelField.text?.toString()
                            .orEmpty(),
                        settings.slackChannelId
                    )
                    checkPlain(
                        "WhatsApp phone id",
                        whatsappPhoneIdField.text?.toString()
                            .orEmpty(),
                        settings.whatsappPhoneNumberId
                    )
                    if (whatsappOwnerField.text?.toString()
                            .orEmpty()
                            .filter { it.isDigit() } !=
                        settings.whatsappOwnerNumber
                    ) {
                        notSaved.add("WhatsApp owner")
                    }
                    checkPlain(
                        "bridge repo",
                        bridgeRepoField.text?.toString()
                            .orEmpty(),
                        settings.bridgeRepo
                    )
                    if (cloudUrlField.text?.toString()
                            .orEmpty().trim().trimEnd('/') !=
                        settings.cloudWorkerUrl
                    ) {
                        notSaved.add("cloud worker URL")
                    }
                    checkPlain(
                        "wake phrase",
                        wakePhraseField.text?.toString()
                            .orEmpty(),
                        settings.wakePhrase
                    )
                    if (wakeSaveFailed) {
                        notSaved.add("wake word")
                    }
                    // Pakki-likhai wale toggle/skin fail
                    // par purani haalat wapas aati hai —
                    // wapas padhkar milao, warna "Saved"
                    // bolkar na-bacha badlav chup jata
                    // tha (wake/permissions wala hi jaal,
                    // in teen par bacha tha).
                    if (settings.voiceReply != voiceOn) {
                        notSaved.add("Voice replies")
                    }
                    if (settings.backgroundReview != reviewOn) {
                        notSaved.add("Background learning")
                    }
                    // Skin sirf badla ho tabhi milao:
                    // khaali stored skin par pehla index
                    // dikhta hai, bina badlav woh milan
                    // har Save ko jhootha na-bacha bolta.
                    if (skinIndex != initialSkinIndex &&
                        settings.skinId !=
                        Theme.skins[skinIndex].id
                    ) {
                        notSaved.add("Skin")
                    }
                    if (approvalSaveFailed) {
                        notSaved.add("permissions")
                    }
                    if (notSaved.isNotEmpty()) {
                        // Baaki sab save ho chuka hai, isliye
                        // snapshot bhi ab wahi hai. Warna
                        // user koi dabba purani (screen
                        // khulne wali) value par wapas laakar
                        // Save kare toh woh badlav "na
                        // badla" samajh kar likha hi nahi
                        // jata tha aur "Saved" bolkar screen
                        // band ho jati thi.
                        initialUrl =
                            urlField.text?.toString().orEmpty()
                        initialModel =
                            modelField.text?.toString().orEmpty()
                        initialKindId = chosenKindId
                        providerSnapshot[0] = initialUrl
                        providerSnapshot[1] = initialModel
                        providerSnapshot[2] = initialKindId
                        initialAuxModel =
                            auxModelField.text?.toString()
                                .orEmpty()
                        initialMoa =
                            moaField.text?.toString().orEmpty()
                        initialImageModel =
                            imageModelField.text?.toString()
                                .orEmpty()
                        initialTranscriptionModel =
                            transcriptionModelField.text
                                ?.toString().orEmpty()
                        initialVideoModel =
                            videoModelField.text?.toString()
                                .orEmpty()
                        initialPersona =
                            personaField.text?.toString()
                                .orEmpty()
                        initialDiscordChannel =
                            discordChannelField.text
                                ?.toString().orEmpty()
                        initialSlackChannel =
                            slackChannelField.text?.toString()
                                .orEmpty()
                        initialWhatsappPhoneId =
                            whatsappPhoneIdField.text
                                ?.toString().orEmpty()
                        initialWhatsappOwner =
                            whatsappOwnerField.text?.toString()
                                .orEmpty()
                        initialBridgeRepo =
                            bridgeRepoField.text?.toString()
                                .orEmpty()
                        initialCloudUrl =
                            cloudUrlField.text?.toString()
                                .orEmpty()
                        initialWakePhrase =
                            wakePhraseField.text?.toString()
                                .orEmpty()
                        initialWakeOn = if (wakeSaveFailed) {
                            settings.wakeWordEnabled
                        } else {
                            wakeOn
                        }
                        initialVoiceOn = settings.voiceReply
                        initialReviewOn =
                            settings.backgroundReview
                        initialApprovalOnce =
                            if (approvalSaveFailed) {
                                settings.approvalOncePerSession
                            } else {
                                approvalOnce
                            }
                        initialSkinIndex =
                            Theme.skins.indexOfFirst {
                                it.id == settings.skinId
                            }.takeIf { it >= 0 } ?: 0
                        Toast.makeText(
                            this@SettingsActivity,
                            "Baaki save ho gaya, par yeh nahi " +
                                "bacha: " +
                                notSaved.joinToString(", ") +
                                " — phir daal kar Save karo",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    Toast.makeText(
                        this@SettingsActivity, "Saved", Toast.LENGTH_SHORT
                    ).show()
                    finish()
                } catch (error: Throwable) {
                    CrashRecorder.record(this@SettingsActivity, "Settings.save", error)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Save nahi hua — phir try karo",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        column.addView(saveButton)

        // Google Drive backup sync card (v174 port):
        // account chuno, drive.file anumati, ek hi
        // file update, Restore/Backup Now yahi se.
        // JennaActivity §395 wala dispatch jaal:
        // card khula rehte tala lag jaye toh dabav
        // (Backup/Restore/Connect) card tak
        // pahunchega hi nahi.
        val driveGate = object : LinearLayout(this) {
            override fun dispatchTouchEvent(
                event: android.view.MotionEvent
            ): Boolean {
                if (redirectIfLocked()) return true
                return super.dispatchTouchEvent(event)
            }

            override fun dispatchKeyEvent(
                event: android.view.KeyEvent
            ): Boolean {
                if (redirectIfLocked()) return true
                return super.dispatchKeyEvent(event)
            }
        }
        driveGate.orientation = LinearLayout.VERTICAL
        column.addView(driveGate)
        com.radhe.assistant.memory.DriveSyncManager
            .attachSettingsCard(this, driveGate)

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
        }
        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        // Tala laga ho toh Drive natija nahi lagega
        // (JennaActivity wala hi niyam).
        if (redirectIfLocked()) return
        // Drive account chunna / anumati ka natija.
        // Natija sambhalte galti aaye toh Settings
        // band nahi hogi.
        try {
            com.radhe.assistant.memory.DriveSyncManager
                .onActivityResult(
                    this, requestCode, resultCode, data
                )
        } catch (ignored: Throwable) {
        }
    }
}
