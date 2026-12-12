package com.radhe.assistant.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.CompoundButton
import android.widget.Switch

/**
 * Asal Rin wala andaaz (user faisla 2026-12-12 12:58 IST —
 * "asal Rin wala hi lagao"): kala #000000 peeche, text
 * #EDEDED, card #141414, user bulbula gehra grey #2A2A2A,
 * halka hara accent #B7D8A8 (voice/send gol button, switch,
 * link), jawab bina dabbe ke. Default skin "dark" yahi hai.
 * Advanced me purani skins ab bhi hain; stored choice
 * reset nahi hoti.
 */
object Theme {
    var background: Int = Color.parseColor("#000000")
        private set
    var surface: Int = Color.parseColor("#171717")
        private set
    var userBubble: Int = Color.parseColor("#2A2A2A")
        private set
    var agentBubble: Int = Color.parseColor("#000000")
        private set
    var textPrimary: Int = Color.parseColor("#EDEDED")
        private set
    var textMuted: Int = Color.parseColor("#9B9B9B")
        private set
    var accent: Int = Color.parseColor("#B7D8A8")
        private set

    /** Neeche accent dabbe par likhne ka rang — safed. */
    var onAccent: Int = Color.BLACK
        private set

    data class Skin(val id: String, val label: String)

    val skins = listOf(
        Skin("dark", "Rin Black"),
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
                // Asal Rin — default.
                else -> set("#000000", "#171717", "#2A2A2A", "#000000", "#B7D8A8", "#000000")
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

    /** Hara accent text/link — Rin wala. */
    val violet: Int = Color.parseColor("#B7D8A8")

    /** Card ka rang — Rin card #141414. */
    val card: Int = Color.parseColor("#141414")

    /** Menu/icon dabba — gehra grey #262626. */
    val menu: Int = Color.parseColor("#262626")

    /** Send / voice gol button — halka hara, kala nishaan. */
    val sendBlue: Int = Color.parseColor("#B7D8A8")

    /** Gehra hara pill (Online/Max andaaz) ka peeche rang. */
    val pillGreen: Int = Color.parseColor("#3A4A38")

    fun card(radius: Float = 36f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(card)
            setStroke(2, Color.parseColor("#262626"))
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

    /** Rin Message dabba — kala andar, patli grey kinari. */
    fun pillOutline(radius: Float = 72f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#0A0A0A"))
            setStroke(3, Color.parseColor("#4A4A4A"))
        }

    /** Switch Rin jaisa — ON halka hara, OFF gehra grey. */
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
                    Color.parseColor("#B7D8A8"),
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
