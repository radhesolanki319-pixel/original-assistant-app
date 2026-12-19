package com.radhe.assistant.ui

import android.app.Activity
import com.radhe.assistant.core.AppLock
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
 * BuiltinToolRegistry agent ko deta hi nahi. Terminal bhi
 * asal hai (v39) — phone ka shell, har command par anumati.
 */
class PowersActivity : Activity() {

    private val approvalUi = ApprovalUi(this)

    // Switch aur uska "wapas palat raha hu" jhanda saath:
    // wapas aane par asal stored haalat dikhani hai (Jenna
    // page se power badla ho sakta hai), par woh badlav
    // listener ko dobara save/toast na karaye.
    private class ToggleBinding(
        val powerId: String,
        val toggle: Switch,
        var reverting: Boolean = false
    )

    private val toggleBindings = mutableListOf<ToggleBinding>()

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
        try {
            val settings = AssistantApp.from(this).settings
            for (binding in toggleBindings) {
                val stored = settings.isPowerEnabled(binding.powerId)
                if (binding.toggle.isChecked != stored) {
                    binding.reverting = true
                    try {
                        binding.toggle.isChecked = stored
                    } finally {
                        binding.reverting = false
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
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
        Power("file", "📄", "#33452F", "Files",
            "Create, read, edit and search files"),
        Power("web", "🌐", "#33452F", "Web search",
            "Search the web and read pages"),
        Power("memory", "🧠", "#33452F", "Memory",
            "Remember notes and conversations"),
        Power("cron", "🕐", "#33452F", "Scheduled tasks (cron)",
            "Tasks and reminders on time (off = no new ones)"),
        Power("photo", "🖼", "#33452F", "Photos",
            "View photos and create images"),
        Power("voice", "🎙", "#33452F", "Voice tools",
            "Let Jenna speak, record and transcribe when asked"),
        Power("terminal", ">_", "#33452F", "Terminal",
            "Run phone shell commands (you approve each one)"),
        Power("skills", "⭐", "#33452F", "Skills",
            "Create and run skills")
    )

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
        toggleBindings.clear()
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
            text = "←"
            textSize = 26f
            contentDescription = "Back"
            setTextColor(Theme.textPrimary)
            background = null
            layoutParams = LinearLayout.LayoutParams(110, 110).apply {
                marginEnd = 28
            }
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "Powers"
            textSize = 24f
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
                Theme.tintSwitch(this)
                isChecked = power.available &&
                    settings.isPowerEnabled(power.id)
                isEnabled = power.available
                contentDescription = power.title
            }
            val binding = ToggleBinding(power.id, toggle)
            toggleBindings.add(binding)
            toggle.setOnCheckedChangeListener { toggle, checked ->
                if (binding.reverting) {
                    return@setOnCheckedChangeListener
                }
                try {
                    val saved = settings.setPowerEnabled(
                        power.id, checked
                    ) && settings.isPowerEnabled(power.id) == checked
                    if (saved) {
                        Toast.makeText(
                            this@PowersActivity,
                            if (checked) {
                                "${power.title}: ON"
                            } else {
                                "${power.title}: OFF"
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        // Likhai fail: switch wapas purani
                        // haalat par; reverting jaal listener
                        // ko dobara save karne se rokta hai
                        // (warna fail par ulta-seedha loop).
                        binding.reverting = true
                        try {
                            toggle.isChecked = !checked
                        } finally {
                            binding.reverting = false
                        }
                        Toast.makeText(
                            this@PowersActivity,
                            "${power.title}: badlav save nahi hua",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (ignored: Throwable) {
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
        }
        setContentView(root)
    }
}
