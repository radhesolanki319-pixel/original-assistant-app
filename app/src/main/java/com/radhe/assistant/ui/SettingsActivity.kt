package com.radhe.assistant.ui

import android.app.Activity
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
import com.radhe.assistant.core.CrashRecorder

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

        column.addView(label("API Key"))
        val keyField = field("Apni key yaha dalo", settings.apiKey, secret = true)
        column.addView(keyField)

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
                    settings.apiKey = keyField.text?.toString().orEmpty()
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
