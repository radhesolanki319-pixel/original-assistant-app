package com.radhe.assistant.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder

/**
 * Jenna ki Powers — user ke pasand kiye design (2026-12-11)
 * jaisi card suchi. Switch jhootha nahi: band power ke tools
 * BuiltinToolRegistry agent ko deta hi nahi. Terminal abhi
 * app me hai hi nahi, isliye saaf "jald aa raha hai" aur
 * switch band (dabega nahi).
 */
class PowersActivity : Activity() {

    private val approvalUi = ApprovalUi(this)

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    private data class Power(
        val id: String,
        val icon: String,
        val iconColor: String,
        val title: String,
        val detail: String,
        val available: Boolean = true
    )

    private val powers = listOf(
        Power("file", "📄", "#2563EB", "Files",
            "Create, read, edit and search files"),
        Power("web", "🌐", "#6D28D9", "Web search",
            "Search the web and read pages"),
        Power("memory", "🧠", "#0F766E", "Memory",
            "Remember notes and conversations"),
        Power("cron", "🕐", "#EA580C", "Scheduled tasks (cron)",
            "Tasks and reminders on time (off = no new ones)"),
        Power("photo", "🖼", "#C026D3", "Photos",
            "View photos and create images"),
        Power("voice", "🎙", "#16A34A", "Voice",
            "Speak replies out loud"),
        Power("terminal", ">_", "#1E3A8A", "Terminal",
            "Coming soon — not in the app yet",
            available = false),
        Power("skills", "⭐", "#CA8A04", "Skills",
            "Create and run skills")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            Theme.apply(AssistantApp.from(this).settings.skinId)
        } catch (ignored: Throwable) {
        }
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "PowersActivity.onCreate", error)
        }
    }

    private fun buildUi() {
        val settings = AssistantApp.from(this).settings
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(40, 40, 40, 48)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
            text = "Powers"
            textSize = 30f
            setTextColor(Color.WHITE)
        })
        column.addView(header)

        column.addView(TextView(this).apply {
            text = "Turn capabilities on or off for Jenna.\n" +
                "Tools of a power that is off are not given to Jenna."
            textSize = 14f
            setTextColor(Theme.textMuted)
            setPadding(8, 20, 8, 36)
        })

        for (power in powers) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Theme.card(36f)
                setPadding(32, 28, 32, 28)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 24 }
            }
            card.addView(TextView(this).apply {
                text = power.icon
                textSize = 22f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = Theme.rounded(
                    Color.parseColor(power.iconColor), 28f
                )
                layoutParams = LinearLayout.LayoutParams(120, 120).apply {
                    marginEnd = 32
                }
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            texts.addView(TextView(this).apply {
                text = power.title
                textSize = 19f
                setTextColor(Color.WHITE)
            })
            texts.addView(TextView(this).apply {
                text = power.detail
                textSize = 14f
                setTextColor(Theme.textMuted)
                setPadding(0, 6, 0, 0)
            })
            card.addView(texts)

            val toggle = Switch(this).apply {
                isChecked = power.available &&
                    settings.isPowerEnabled(power.id)
                isEnabled = power.available
                contentDescription = power.title
                setOnCheckedChangeListener { _, checked ->
                    try {
                        settings.setPowerEnabled(power.id, checked)
                        Toast.makeText(
                            this@PowersActivity,
                            if (checked) {
                                "${power.title}: ON"
                            } else {
                                "${power.title}: OFF"
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (ignored: Throwable) {
                    }
                }
            }
            card.addView(toggle)
            column.addView(card)
        }

        column.addView(TextView(this).apply {
            text = "Phone tasks (alarm, calendar, open app), " +
                "goals, board and backup always stay on."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(8, 12, 8, 0)
        })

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
            addView(NavBar.bar(this@PowersActivity, "powers"))
        }
        setContentView(root)
    }
}
