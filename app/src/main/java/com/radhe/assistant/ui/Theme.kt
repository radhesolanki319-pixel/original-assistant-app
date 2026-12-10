package com.radhe.assistant.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Dark mode pehle din se — kaala peeche, user bulbula neela,
 *  jawab bulbula gehra grey. */
object Theme {
    val background: Int = Color.BLACK
    val surface: Int = Color.parseColor("#1C1C1E")
    val userBubble: Int = Color.parseColor("#1E88E5")
    val agentBubble: Int = Color.parseColor("#2C2C2E")
    val textPrimary: Int = Color.WHITE
    val textMuted: Int = Color.parseColor("#9E9E9E")
    val accent: Int = Color.parseColor("#1E88E5")

    fun bubble(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 36f
            setColor(color)
        }

    fun rounded(color: Int, radius: Float = 24f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }
}
