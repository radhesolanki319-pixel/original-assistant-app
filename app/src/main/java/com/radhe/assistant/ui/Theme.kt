package com.radhe.assistant.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.CompoundButton
import android.widget.Switch

/**
 * Full dark black (user order 2026-12-11: "gulabi nahi mujhe
 * full dark black chahiye") — gehra kala peeche, accent sirf
 * safed/grey, user bulbula gehra grey, jawab bulbula usse
 * halka gehra. Default skin "dark" yahi hai. Advanced me
 * purani skins ab bhi hain; stored choice reset nahi hoti.
 */
object Theme {
    var background: Int = Color.parseColor("#000000")
        private set
    var surface: Int = Color.parseColor("#161616")
        private set
    var userBubble: Int = Color.parseColor("#333333")
        private set
    var agentBubble: Int = Color.parseColor("#1E1E1E")
        private set
    var textPrimary: Int = Color.WHITE
        private set
    var textMuted: Int = Color.parseColor("#9E9E9E")
        private set
    var accent: Int = Color.WHITE
        private set

    /** Accent (safed) dabbe par likhne ka rang — kala. */
    var onAccent: Int = Color.BLACK
        private set

    data class Skin(val id: String, val label: String)

    val skins = listOf(
        Skin("dark", "Full Black"),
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
                // Full dark black — asal default.
                else -> set("#000000", "#161616", "#333333", "#1E1E1E", "#FFFFFF", "#000000")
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
        textPrimary = Color.WHITE
        textMuted = Color.parseColor("#9E9E9E")
    }

    /**
     * Chat bulbula — zyada gol kinari, neeche wala ek kona
     * chhota (poochh jaisa andaaz). radiusPx dp se badla hua
     * aata hai; kaccha pixel naap phone par chipka lagta tha.
     */
    fun bubble(
        color: Int,
        radiusPx: Float = 36f,
        fromUser: Boolean = false
    ): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            val tail = radiusPx * 0.3f
            // Kram: upar-bayein, upar-dayein, neeche-dayein,
            // neeche-bayein (har kona x,y joda).
            cornerRadii = if (fromUser) {
                floatArrayOf(
                    radiusPx, radiusPx, radiusPx, radiusPx,
                    tail, tail, radiusPx, radiusPx
                )
            } else {
                floatArrayOf(
                    radiusPx, radiusPx, radiusPx, radiusPx,
                    radiusPx, radiusPx, tail, tail
                )
            }
            setColor(color)
        }

    /** Halka grey accent text (pehle baingani tha). */
    val violet: Int = Color.parseColor("#E8E8E8")

    /** Card ka rang — kaale par halka gehra. */
    val card: Int = Color.parseColor("#161616")

    /** Send / bada button — safed gol, kala nishaan. */
    val sendBlue: Int = Color.WHITE

    fun card(radius: Float = 36f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(card)
            setStroke(2, Color.parseColor("#2A2A2A"))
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

    /** Switch safed/grey — phone ka neela-teal rang na aaye. */
    fun tintSwitch(toggle: Switch) {
        try {
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            )
            toggle.thumbTintList = ColorStateList(
                states,
                intArrayOf(accent, Color.parseColor("#757575"))
            )
            toggle.trackTintList = ColorStateList(
                states,
                intArrayOf(
                    Color.parseColor("#616161"),
                    Color.parseColor("#333333")
                )
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Radio/checkbox safed/grey — form card ke liye. */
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
