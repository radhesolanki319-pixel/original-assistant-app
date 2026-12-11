package com.radhe.assistant.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import java.util.Calendar

/**
 * Home screen — user ke pasand kiye design (2026-12-11) jaisa:
 * upar Jenna patti, beech me badi gol photo (asal chehra),
 * naam, mood line, bade button. Har button asal kaam se juda
 * hai: Baat karo = chat, Awaaz = chat + mic, Kaam do = chat
 * me kaam likhne ki jagah taiyaar.
 */
class HomeActivity : Activity() {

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
            Theme.apply(AssistantApp.from(this).settings.skinId)
        } catch (ignored: Throwable) {
        }
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "HomeActivity.onCreate", error)
            // Home atke toh seedha chat — app kabhi band nahi.
            try {
                startActivity(Intent(this, ChatActivity::class.java))
                finish()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun greeting(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            hour < 5 -> "Itni raat ko jaag rahe ho?"
            hour < 12 -> "Suprabhat"
            hour < 17 -> "Namaste"
            hour < 21 -> "Shubhsandhya"
            else -> "Shubh raatri"
        }
    }

    private fun moodLine(): String {
        val mood = try {
            AssistantApp.from(this).settings.jennaMood
        } catch (ignored: Throwable) {
            "normal"
        }
        val label = when (mood) {
            "khush" -> "Khush"
            "gussa" -> "Thoda gussa"
            "sharma" -> "Sharma rahi hai"
            "udaas" -> "Thoda udaas"
            "pyaar" -> "Pyaar bhara"
            else -> "Shant aur khush"
        }
        return "Aaj ka mood: $label"
    }

    private fun openChat(listen: Boolean = false, prefill: String? = null) {
        try {
            val intent = Intent(this, ChatActivity::class.java)
            if (listen) {
                intent.putExtra(ChatActivity.EXTRA_WAKE_LISTEN, true)
            }
            if (!prefill.isNullOrBlank()) {
                intent.putExtra(ChatActivity.EXTRA_PREFILL, prefill)
            }
            startActivity(intent)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "HomeActivity.openChat", error)
        }
    }

    private fun buildUi() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Theme.background)
            setPadding(48, 40, 48, 48)
        }

        // Upar wali patti: ✦ Jenna ... ⚡ Powers  ⚙ Settings
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Theme.card(32f)
            setPadding(36, 20, 24, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        topBar.addView(TextView(this).apply {
            text = "✦  Jenna"
            textSize = 18f
            setTextColor(Theme.violet)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        fun iconButton(glyph: String, desc: String, action: () -> Unit) =
            Button(this).apply {
                text = glyph
                textSize = 18f
                contentDescription = desc
                setTextColor(Theme.textPrimary)
                background = Theme.circle(Theme.surface)
                layoutParams = LinearLayout.LayoutParams(110, 110).apply {
                    marginStart = 16
                }
                setOnClickListener {
                    try {
                        action()
                    } catch (ignored: Throwable) {
                    }
                }
            }
        topBar.addView(iconButton("⚡", "Jenna ki Powers") {
            startActivity(Intent(this, PowersActivity::class.java))
        })
        topBar.addView(iconButton("⚙", "Settings") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        column.addView(topBar)

        column.addView(TextView(this).apply {
            text = greeting()
            textSize = 22f
            setTextColor(Theme.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, 56, 0, 8)
        })
        column.addView(TextView(this).apply {
            text = "Aaj kya karna hai, bolo?"
            textSize = 15f
            setTextColor(Theme.textMuted)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        })

        // Badi gol photo baingani kinari ke saath — asal chehra.
        val ring = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = Theme.circle(Theme.violet)
            setPadding(10, 10, 10, 10)
            layoutParams = LinearLayout.LayoutParams(560, 560)
        }
        val photo = ImageView(this).apply {
            try {
                setImageResource(
                    resources.getIdentifier(
                        "jenna_face", "drawable", packageName
                    )
                )
            } catch (ignored: Throwable) {
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: android.view.View,
                    outline: android.graphics.Outline
                ) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            contentDescription = "Jenna"
            setOnClickListener { openChat() }
        }
        ring.addView(photo)
        column.addView(ring)

        column.addView(TextView(this).apply {
            text = "Jenna"
            textSize = 40f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 36, 0, 8)
        })
        column.addView(TextView(this).apply {
            text = moodLine()
            textSize = 15f
            setTextColor(Theme.textMuted)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        })

        fun bigButton(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            textSize = 19f
            isAllCaps = false
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            background = Theme.rounded(Color.parseColor("#23234A"), 40f)
            setPadding(48, 36, 48, 36)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 28 }
            setOnClickListener {
                try {
                    action()
                } catch (ignored: Throwable) {
                }
            }
        }
        column.addView(bigButton("💬   Baat karo") { openChat() })
        column.addView(bigButton("🎙   Awaaz se baat") { openChat(listen = true) })
        column.addView(bigButton("🧰   Kaam do") {
            openChat(prefill = "Jenna, ek kaam hai: ")
        })

        val scroller = ScrollView(this).apply {
            setBackgroundColor(Theme.background)
            addView(column)
        }
        setContentView(scroller)
    }
}
