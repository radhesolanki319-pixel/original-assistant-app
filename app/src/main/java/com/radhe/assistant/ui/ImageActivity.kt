package com.radhe.assistant.ui

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Bani tasveer dikhane ki saadi dark screen. Sirf
 * workspace/images ke andar ki file, naam se. Badi tasveer
 * sample karke khulti hai taaki memory na phate; har raasta
 * Throwable jaal me — galti par wajah, app band nahi.
 */
class ImageActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent?.getStringExtra(EXTRA_FILE_NAME).orEmpty()
            .substringAfterLast('/').substringAfterLast('\\')
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = name.ifBlank { "Tasveer" }
            setTextColor(Theme.textPrimary)
            textSize = 16f
        }
        root.addView(title)
        val image = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(image)
        val close = Button(this).apply {
            text = "BAND KARO"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener { finish() }
        }
        root.addView(close)
        setContentView(root)
        try {
            val dir = File(filesDir, "workspace/images").canonicalFile
            val file = File(dir, name).canonicalFile
            if (name.isEmpty() ||
                !file.path.startsWith(dir.path + File.separator) ||
                !file.isFile
            ) {
                title.text = "Tasveer nahi mili: $name"
                return
            }
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (bounds.outWidth / sample > MAX_DIMENSION ||
                bounds.outHeight / sample > MAX_DIMENSION
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            val bitmap = BitmapFactory.decodeFile(file.path, options)
            if (bitmap == null) {
                title.text = "Tasveer khul nahi payi: $name"
            } else {
                image.setImageBitmap(bitmap)
            }
        } catch (error: Throwable) {
            try {
                title.text = "Tasveer nahi khuli: " +
                    (error.message ?: error.javaClass.simpleName)
            } catch (ignored: Throwable) {
            }
        }
    }

    companion object {
        const val EXTRA_FILE_NAME = "file_name"
        private const val MAX_DIMENSION = 2048
    }
}
