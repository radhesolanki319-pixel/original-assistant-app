package com.radhe.assistant.ui

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import java.io.File

/**
 * Bana video chalane ki saadi dark screen. Sirf
 * workspace/videos ke andar ki file, naam se. Har raasta
 * Throwable jaal me — galti par wajah, app band nahi.
 * Screen band hote hi video ruk jata hai.
 */
class VideoActivity : Activity() {

    private val approvalUi = ApprovalUi(this)
    private var videoView: VideoView? = null

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        try { videoView?.pause() } catch (ignored: Throwable) { }
        super.onPause()
    }

    override fun onDestroy() {
        try { videoView?.stopPlayback() } catch (ignored: Throwable) { }
        super.onDestroy()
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
            text = name.ifBlank { "Video" }
            setTextColor(Theme.textPrimary)
            textSize = 16f
        }
        root.addView(title)
        val video = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        videoView = video
        root.addView(video)
        val close = Button(this).apply {
            text = "Close"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener { finish() }
        }
        root.addView(close)
        setContentView(root)
        try {
            val dir = File(filesDir, "workspace/videos").canonicalFile
            val file = File(dir, name).canonicalFile
            if (name.isEmpty() ||
                !file.path.startsWith(dir.path + File.separator) ||
                !file.isFile
            ) {
                title.text = "Video nahi mila: $name"
                return
            }
            video.setOnErrorListener { _, _, _ ->
                title.text = "Video nahi chala: $name"
                true
            }
            val controller = MediaController(this)
            controller.setAnchorView(video)
            video.setMediaController(controller)
            video.setVideoPath(file.path)
            video.setOnPreparedListener { it.start() }
        } catch (error: Throwable) {
            title.text = "Video nahi khula: " +
                (error.message ?: error.javaClass.simpleName)
        }
    }

    companion object {
        const val EXTRA_FILE_NAME = "file_name"
    }
}
