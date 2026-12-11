package com.radhe.assistant.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Neeche wali patti — Home / Chat / Powers / Settings har
 * screen par, jo screen khuli hai woh safed, baaki grey
 * (full dark black andaaz, user order 2026-12-11). Tap asal
 * me usi screen par le jata hai.
 */
object NavBar {

    fun bar(activity: Activity, current: String): LinearLayout {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Theme.surface)
            setPadding(dp(8), dp(8), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val items = listOf(
            Triple("home", "⌂", "Home"),
            Triple("chat", "💬", "Chat"),
            Triple("powers", "⚡", "Powers"),
            Triple("settings", "⚙", "Settings")
        )
        for ((id, glyph, label) in items) {
            val active = id == current
            val cell = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                contentDescription = label
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (active) return@setOnClickListener
                    try {
                        val target = when (id) {
                            "home" -> HomeActivity::class.java
                            "chat" -> ChatActivity::class.java
                            "powers" -> PowersActivity::class.java
                            else -> SettingsActivity::class.java
                        }
                        val intent = Intent(activity, target)
                        intent.addFlags(
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        activity.startActivity(intent)
                    } catch (ignored: Throwable) {
                    }
                }
            }
            cell.addView(TextView(activity).apply {
                text = glyph
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(
                    if (active) Theme.accent else Theme.textMuted
                )
            })
            cell.addView(TextView(activity).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(
                    if (active) Theme.accent else Theme.textMuted
                )
            })
            row.addView(cell)
        }
        return row
    }
}
