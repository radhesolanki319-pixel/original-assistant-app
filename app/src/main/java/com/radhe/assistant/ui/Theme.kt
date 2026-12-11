package com.radhe.assistant.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Dark mode pehle din se — kaala peeche, user bulbula neela,
 * jawab bulbula gehra grey. Phase 9: skins — sab dark hi hain,
 * sirf rang badalta hai. Default hamesha asal dark ("dark").
 */
object Theme {
    var background: Int = Color.parseColor("#11131B")
        private set
    var surface: Int = Color.parseColor("#191B23")
        private set
    var userBubble: Int = Color.parseColor("#2563EB")
        private set
    var agentBubble: Int = Color.parseColor("#23252F")
        private set
    var textPrimary: Int = Color.WHITE
        private set
    var textMuted: Int = Color.parseColor("#A8ABB8")
        private set
    var accent: Int = Color.parseColor("#2563EB")
        private set

    data class Skin(val id: String, val label: String)

    val skins = listOf(
        Skin("dark", "Dark (asal)"),
        Skin("neela", "Gehra Neela"),
        Skin("hara", "Gehra Hara"),
        Skin("gulabi", "Gehra Gulabi"),
        Skin("sunahra", "Gehra Sunahra")
    )

    /** Skin lagao — ajnabi naam par asal dark, kabhi crash nahi. */
    fun apply(skinId: String) {
        try {
            when (skinId) {
                "neela" -> set("#050A18", "#101A30", "#1565C0", "#1A2745", "#42A5F5")
                "hara" -> set("#04120B", "#0E2417", "#2E7D32", "#17301F", "#66BB6A")
                "gulabi" -> set("#16060F", "#2A1020", "#AD1457", "#38182B", "#F06292")
                "sunahra" -> set("#140E02", "#2A2008", "#B8860B", "#382D10", "#FFCA28")
                else -> set("#11131B", "#191B23", "#2563EB", "#23252F", "#2563EB")
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun set(bg: String, surf: String, user: String, agent: String, acc: String) {
        background = Color.parseColor(bg)
        surface = Color.parseColor(surf)
        userBubble = Color.parseColor(user)
        agentBubble = Color.parseColor(agent)
        accent = Color.parseColor(acc)
        textPrimary = Color.WHITE
        textMuted = Color.parseColor("#A8ABB8")
    }

    fun bubble(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 36f
            setColor(color)
        }

    /** Design (2026-12-11): gehra baingani rang, card, gol button. */
    val violet: Int = Color.parseColor("#B4C5FF")
    val card: Int = Color.parseColor("#191B23")
    val sendBlue: Int = Color.parseColor("#2563EB")

    fun card(radius: Float = 36f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(card)
            setStroke(2, Color.parseColor("#2E3039"))
        }

    fun circle(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    fun rounded(color: Int, radius: Float = 24f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }
}
