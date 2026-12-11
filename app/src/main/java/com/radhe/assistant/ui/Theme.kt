package com.radhe.assistant.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.CompoundButton
import android.widget.Switch

/**
 * ChatGPT-exact andaaz (user order 2026-12-11 21:10 IST —
 * browser me asal ChatGPT dekh kar note kiya): kala #000000
 * peeche, text #EDEDED, dabbe #212121, menu #262626, neela
 * accent #2F7CF6, user bulbula gehra neela #1D4E89, jawab
 * bina dabbe ke. Default skin "dark" yahi hai. Advanced me
 * purani skins ab bhi hain; stored choice reset nahi hoti.
 */
object Theme {
    var background: Int = Color.parseColor("#000000")
        private set
    var surface: Int = Color.parseColor("#212121")
        private set
    var userBubble: Int = Color.parseColor("#1D4E89")
        private set
    var agentBubble: Int = Color.parseColor("#000000")
        private set
    var textPrimary: Int = Color.parseColor("#EDEDED")
        private set
    var textMuted: Int = Color.parseColor("#9B9B9B")
        private set
    var accent: Int = Color.parseColor("#2F7CF6")
        private set

    /** Neeche accent dabbe par likhne ka rang — safed. */
    var onAccent: Int = Color.WHITE
        private set

    data class Skin(val id: String, val label: String)

    val skins = listOf(
        Skin("dark", "ChatGPT Black"),
        Skin("neela", "Gehra Neela"),
        Skin("hara", "Gehra Hara"),
        Skin("gulabi", "Gehra Gulabi"),
        Skin("sunahra", "Gehra Sunahra")
    )

    /** Skin lagao — ajnabi naam par full black, kabhi crash nahi. */
    fun apply(skinId: String) {
        try {
            when (skinId) {
                "neela" -> set("#050A18", "#101A30", "#1565C0", "#1A2745", "#42A5F5", "#000000")
                "hara" -> set("#04120B", "#0E2417", "#2E7D32", "#17301F", "#66BB6A", "#000000")
                "gulabi" -> set("#16060F", "#2A1020", "#AD1457", "#38182B", "#F06292", "#000000")
                "sunahra" -> set("#140E02", "#2A2008", "#B8860B", "#382D10", "#FFCA28", "#000000")
                // ChatGPT-exact — asal default.
                else -> set("#000000", "#212121", "#1D4E89", "#000000", "#2F7CF6", "#FFFFFF")
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun set(
        bg: String, surf: String, user: String,
        agent: String, acc: String, onAcc: String
    ) {
        background = Color.parseColor(bg)
        surface = Color.parseColor(surf)
        userBubble = Color.parseColor(user)
        agentBubble = Color.parseColor(agent)
        accent = Color.parseColor(acc)
        onAccent = Color.parseColor(onAcc)
        textPrimary = Color.parseColor("#EDEDED")
        textMuted = Color.parseColor("#9B9B9B")
    }

    /**
     * User bulbula — ChatGPT jaisa: chaaron kone ek jaise gol
     * (24dp), koi poochh nahi. Jawab par dabba lagta hi nahi.
     */
    fun bubble(
        color: Int,
        radiusPx: Float = 36f,
        fromUser: Boolean = false
    ): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
        }

    /** Neela accent text/link. */
    val violet: Int = Color.parseColor("#2F7CF6")

    /** Card ka rang — ChatGPT dabba #212121. */
    val card: Int = Color.parseColor("#212121")

    /** Menu ka rang — ChatGPT menu #262626. */
    val menu: Int = Color.parseColor("#262626")

    /** Send / voice gol button — neela, safed nishaan. */
    val sendBlue: Int = Color.parseColor("#2F7CF6")

    fun card(radius: Float = 36f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(card)
            setStroke(2, Color.parseColor("#2E2E2E"))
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

    /** Switch ChatGPT jaisa — ON neela, OFF gehra grey. */
    fun tintSwitch(toggle: Switch) {
        try {
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            )
            toggle.thumbTintList = ColorStateList(
                states,
                intArrayOf(Color.WHITE, Color.parseColor("#9B9B9B"))
            )
            toggle.trackTintList = ColorStateList(
                states,
                intArrayOf(
                    Color.parseColor("#2F7CF6"),
                    Color.parseColor("#333333")
                )
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Radio/checkbox neela/grey — form card ke liye. */
    fun tintCompound(button: CompoundButton) {
        try {
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            )
            button.buttonTintList = ColorStateList(
                states,
                intArrayOf(accent, Color.parseColor("#757575"))
            )
        } catch (ignored: Throwable) {
        }
    }
}
