package com.radhe.assistant.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import com.radhe.assistant.core.AppLock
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

    // Taiyaar (prepared) hone se pehle screen peeche chali
    // jaye toh pause() kuch nahi karta tha aur prepared
    // callback peeche hi video chala deta tha — awaaz
    // dusri app ke upar bajti rehti. Ab shuruaat sirf
    // saamne wali screen par; wapas aane par wahi se
    // chalega jahan ruka tha, par user ne khud roka ho
    // toh apne aap nahi chalega.
    private var resumed = false
    private var prepared = false
    private var resumeWhenReady = true

    // Process mar jaye toh video shuru se na chale aur
    // user ne roka tha toh apne aap bhi na chale.
    private var pendingSeekMs = 0

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            outState.putInt(
                "video_pos",
                maxOf(pendingSeekMs, videoView?.currentPosition ?: 0)
            )
            outState.putBoolean("video_resume", resumeWhenReady)
        } catch (ignored: Throwable) { }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        approvalUi.attach()
        try {
            if (prepared && resumeWhenReady &&
                videoView?.isPlaying == false &&
                !AppLock.isLocked(this)
            ) {
                videoView?.start()
            }
        } catch (ignored: Throwable) { }
    }

    override fun onPause() {
        resumed = false
        approvalUi.detach()
        try {
            // Taiyaar hi na hua ho toh shuruaat ka iraada
            // waisa hi rakho (restore hua roka-iraada bhi);
            // taiyaar ho toh sirf tab dobara chalao jab
            // asal me chal raha tha.
            if (prepared) {
                resumeWhenReady = videoView?.isPlaying == true
            }
            videoView?.pause()
        } catch (ignored: Throwable) { }
        super.onPause()
    }

    override fun onDestroy() {
        try {
            videoView?.setOnPreparedListener(null)
            videoView?.setOnErrorListener(null)
            videoView?.stopPlayback()
        } catch (ignored: Throwable) { }
        super.onDestroy()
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
        pendingSeekMs = savedInstanceState?.getInt("video_pos") ?: 0
        resumeWhenReady =
            savedInstanceState?.getBoolean("video_resume", true) ?: true
        // Naam (purana raasta: workspace/videos/<naam>) ya
        // workspace-relative raasta (Library se) — dono.
        val relPath = intent?.getStringExtra(EXTRA_FILE_NAME)
            .orEmpty().trim().trimStart('/')
        val name = relPath.substringAfterLast('/')
            .substringAfterLast('\\')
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
            setTextColor(Theme.onAccent)
            background = Theme.rounded(Theme.accent, 24f)
            setOnClickListener { finish() }
        }
        root.addView(close)
        setContentView(root)
        try {
            val workspace = File(filesDir, "workspace").canonicalFile
            // Raaste me "/" ho toh workspace-relative hai,
            // warna purana videos/<naam> wala roop.
            val file = if (relPath.contains('/')) {
                File(workspace, relPath).canonicalFile
            } else {
                File(File(workspace, "videos"), name).canonicalFile
            }
            if (name.isEmpty() ||
                !file.path.startsWith(
                    workspace.path + File.separator
                ) ||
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
            video.setOnPreparedListener { player ->
                prepared = true
                try {
                    // Aakhir ke paas wali jagah par seek karke
                    // turant khatam na ho.
                    if (pendingSeekMs > 0 &&
                        pendingSeekMs < player.duration - 1_000
                    ) {
                        player.seekTo(pendingSeekMs)
                    }
                    pendingSeekMs = 0
                } catch (ignored: Throwable) { }
                if (resumed && resumeWhenReady &&
                    !isFinishing && !isDestroyed &&
                    !AppLock.isLocked(this@VideoActivity)
                ) {
                    try { player.start() } catch (ignored: Throwable) { }
                }
            }
        } catch (error: Throwable) {
            title.text = "Video nahi khula: " +
                (error.message ?: error.javaClass.simpleName)
        }
    }

    companion object {
        const val EXTRA_FILE_NAME = "file_name"
    }
}
