package com.radhe.assistant.ui

import android.app.Activity
import com.radhe.assistant.core.AppLock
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

    // Chat me mood/samaj badal sakta hai — wapas aane par
    // purani greeting/mood line na dikhe.
    private var greetingView: TextView? = null
    private var moodView: TextView? = null

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
        try {
            greetingView?.text = greeting()
            moodView?.text = moodLine()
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
            hour < 5 -> "Still awake?"
            hour < 12 -> "Good morning"
            hour < 17 -> "Hello"
            hour < 21 -> "Good evening"
            else -> "Good night"
        }
    }

    private fun moodLine(): String {
        val mood = try {
            AssistantApp.from(this).settings.jennaMood
        } catch (ignored: Throwable) {
            "normal"
        }
        val label = when (mood) {
            "khush" -> "Happy"
            "gussa" -> "A little upset"
            "sharma" -> "Shy"
            "udaas" -> "A little sad"
            "pyaar" -> "Loving"
            else -> "Calm and happy"
        }
        return "Today's mood: $label"
    }

    private fun openChat(listen: Boolean = false, prefill: String? = null) {
        try {
            val intent = Intent(this, ChatActivity::class.java)
            if (listen) {
                intent.putExtra(ChatActivity.EXTRA_WAKE_LISTEN, true)
                ChatActivity.markInternal(this, intent)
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
        topBar.addView(iconButton("⚡", "Powers") {
            startActivity(Intent(this, PowersActivity::class.java))
        })
        topBar.addView(iconButton("⚙", "Settings") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        column.addView(topBar)

        // Stitch design: Online pill (green dot ke saath).
        column.addView(TextView(this).apply {
            text = "●  Online"
            textSize = 13f
            setTextColor(Color.parseColor("#4ADE80"))
            gravity = Gravity.CENTER
            background = Theme.rounded(Theme.surface, 40f)
            setPadding(36, 14, 36, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 36 }
        })

        column.addView(TextView(this).apply {
            text = greeting()
            textSize = 22f
            setTextColor(Theme.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, 56, 0, 8)
        }.also { greetingView = it })
        column.addView(TextView(this).apply {
            text = "What shall we do today?"
            textSize = 15f
            setTextColor(Theme.textMuted)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        })

        // Badi gol photo baingani kinari ke saath — asal chehra.
        val ring = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = Theme.rounded(Theme.accent, 64f)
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
                    outline.setRoundRect(0, 0, view.width, view.height, 56f)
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
        }.also { moodView = it })

        fun bigButton(
            label: String,
            color: Int,
            textColor: Int = Color.WHITE,
            action: () -> Unit
        ) = Button(this).apply {
            text = label
            textSize = 19f
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(textColor)
            background = Theme.rounded(color, 40f)
            setPadding(32, 40, 32, 40)
            setOnClickListener {
                try {
                    action()
                } catch (ignored: Throwable) {
                }
            }
        }
        column.addView(bigButton("Chat", Theme.sendBlue, Theme.onAccent) { openChat() }
            .apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 24 }
            })
        val sideRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        sideRow.addView(
            bigButton("Talk by voice", Theme.surface) {
                openChat(listen = true)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = 12 }
            }
        )
        sideRow.addView(
            bigButton("Give a task", Theme.surface) {
                openChat(prefill = "Jenna, I have a task: ")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = 12 }
            }
        )
        column.addView(sideRow)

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
}
