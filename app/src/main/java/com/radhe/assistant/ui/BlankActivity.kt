package com.radhe.assistant.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Khaali screen (2026-12-12 user order): purana pura UI hata
 * diya gaya hai. Naya UI user ke step-by-step guide se banega;
 * tab tak app khulne par sirf kaali khaali screen, beech me
 * chhota "Jenna" naam. Koi button, menu ya patti nahi.
 * Dimag/tools/data sab andar waisa hi hai — sirf chehra gaya.
 */
class BlankActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
            }
            val name = TextView(this).apply {
                text = "Jenna"
                setTextColor(Color.rgb(0x8A, 0x8A, 0x8A))
                textSize = 18f
                gravity = Gravity.CENTER
            }
            root.addView(
                name,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            setContentView(root)
        } catch (ignored: Throwable) {
            // Khaali screen bhi atke toh app band nahi hogi.
        }
    }
}
