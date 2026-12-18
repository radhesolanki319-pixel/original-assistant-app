package com.radhe.assistant.ui

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.radhe.assistant.core.AppLock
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
        // Tala laga ho toh naam/decode se pehle hi Jenna
        // (PIN) par — central guard resume par hai, par
        // decode/title usse pehle ban jata tha.
        if (AppLock.isLocked(this)) {
            try {
                startActivity(
                    Intent(this, JennaActivity::class.java)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                )
            } catch (ignored: Throwable) {
            }
            finish()
            return
        }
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
            setTextColor(Theme.onAccent)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener { finish() }
        }
        root.addView(close)
        setContentView(root)
        val file = try {
            val dir = File(filesDir, "workspace/images").canonicalFile
            val candidate = File(dir, name).canonicalFile
            if (name.isEmpty() ||
                !candidate.path.startsWith(dir.path + File.separator) ||
                !candidate.isFile
            ) {
                title.text = "Tasveer nahi mili: $name"
                return
            }
            candidate
        } catch (error: Throwable) {
            try {
                title.text = "Tasveer nahi khuli: " +
                    (error.message ?: error.javaClass.simpleName)
            } catch (ignored: Throwable) {
            }
            return
        }
        // Decode peeche ke thread me — badi/kharab tasveer
        // pehle main thread par screen atka deti thi (ANR
        // ka khatra). Natija sirf tab lagta hai jab screen
        // abhi zinda ho; band ho chuki ho toh bitmap phenk
        // diya jata hai, mare hue view par kuch nahi lagta.
        Thread {
            var failure: String? = null
            val bitmap = try {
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
                BitmapFactory.decodeFile(
                    file.path,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                    }
                )
            } catch (error: Throwable) {
                failure = error.message ?: error.javaClass.simpleName
                null
            }
            try {
                runOnUiThread {
                    try {
                        if (isFinishing || isDestroyed ||
                            AppLock.isLocked(this@ImageActivity)
                        ) {
                            bitmap?.recycle()
                            return@runOnUiThread
                        }
                        when {
                            bitmap != null ->
                                image.setImageBitmap(bitmap)
                            failure != null ->
                                title.text = "Tasveer nahi khuli: $failure"
                            else ->
                                title.text = "Tasveer khul nahi payi: $name"
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (ignored: Throwable) {
            }
        }.also { thread ->
            thread.isDaemon = true
            thread.name = "image-decode"
        }.start()
    }

    companion object {
        const val EXTRA_FILE_NAME = "file_name"
        private const val MAX_DIMENSION = 2048
    }
}
