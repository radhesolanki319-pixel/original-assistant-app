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

    // Peedhi is screen ki apni hai, process-bhar
    // saajhi nahi: pehle dusri tasveer (B) khulte hi
    // saajhi peedhi badh jati thi aur peeche wali
    // screen (A) ka decode natija phenk diya jata
    // tha — wapas aane par A khaali dikhti thi.
    // Decode thread ab bhi ek hi saajha hai.
    private val decodeGeneration =
        java.util.concurrent.atomic.AtomicLong(0)

    override fun onDestroy() {
        // Band ho chuki screen ka kataar me pada
        // decode chhoot jaye, thread na atke.
        decodeGeneration.incrementAndGet()
        super.onDestroy()
    }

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
        // File-size seema: hadd-badi file tasveer
        // nahi, memory/disk ka jaal hai.
        if (file.length() > MAX_FILE_BYTES) {
            title.text = "Tasveer bahut badi hai: $name"
            return
        }
        // Decode peeche ke thread me — badi/kharab tasveer
        // pehle main thread par screen atka deti thi (ANR
        // ka khatra). Ek hi saajha decode thread
        // (single-flight) + is screen ki apni peedhi
        // jaal: screen baar-baar bane (ghumana) toh har
        // baar naya thread nahi khada hoga, aur band ho
        // chuki screen ka kaam kataar me hi chhoot
        // jayega. Dusri tasveer khulne se is screen ka
        // natija nahi girta. Natija sirf tab lagta hai
        // jab screen abhi zinda ho; band ho chuki ho toh
        // bitmap phenk diya jata hai, mare hue view par
        // kuch nahi lagta.
        val generation = decodeGeneration.incrementAndGet()
        try {
            decodeExecutor.execute {
                if (generation != decodeGeneration.get()) {
                    return@execute
                }
                var failure: String? = null
                val bitmap = try {
                    // Ek hi snapshot: pehle seema-band
                    // bytes padho, bounds aur asal decode
                    // dono usi snapshot se. Pehle file do
                    // baar khulti thi — beech me file
                    // badal jaye toh bounds kisi aur
                    // tasveer ke, decode kisi aur ka.
                    val bytes = readBounded(file)
                        ?: throw IllegalStateException(
                            "tasveer bahut badi hai"
                        )
                    val bounds = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size, bounds
                    )
                    // Decode se theek pehle bounds phir
                    // jaancho: kharab/hadd-bade naap par
                    // asal decode shuru hi nahi hoga.
                    if (bounds.outWidth <= 0 ||
                        bounds.outHeight <= 0 ||
                        bounds.outWidth > MAX_SOURCE_DIMENSION ||
                        bounds.outHeight > MAX_SOURCE_DIMENSION
                    ) {
                        throw IllegalStateException(
                            "tasveer ka naap sahi nahi"
                        )
                    }
                    var sample = 1
                    while (bounds.outWidth / sample > MAX_DIMENSION ||
                        bounds.outHeight / sample > MAX_DIMENSION
                    ) {
                        sample *= 2
                    }
                    BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size,
                        BitmapFactory.Options().apply {
                            inSampleSize = sample
                        }
                    )
                } catch (error: Throwable) {
                    failure = error.message
                        ?: error.javaClass.simpleName
                    null
                }
                try {
                    runOnUiThread {
                        try {
                            if (generation !=
                                decodeGeneration.get() ||
                                isFinishing || isDestroyed ||
                                AppLock.isLocked(this@ImageActivity)
                            ) {
                                bitmap?.recycle()
                                return@runOnUiThread
                            }
                            when {
                                bitmap != null ->
                                    image.setImageBitmap(bitmap)
                                failure != null ->
                                    title.text =
                                        "Tasveer nahi khuli: $failure"
                                else ->
                                    title.text =
                                        "Tasveer khul nahi payi: $name"
                            }
                        } catch (ignored: Throwable) {
                        }
                    }
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
            title.text = "Tasveer khul nahi payi: $name"
        }
    }

    /** Seema-band snapshot; seema paar ho toh null. */
    private fun readBounded(file: File): ByteArray? {
        if (file.length() > MAX_FILE_BYTES) return null
        // Jagah pehle se file ke naap jitni (seema tak)
        // rakho: badhti hui nakal me beech me purani +
        // nayi dono jagah ek saath rehti thi, asthaayi
        // memory lagbhag dugni ho jati thi. File beech
        // me badhe toh seema jaanch neeche waisi hi hai.
        val out = java.io.ByteArrayOutputStream(
            minOf(file.length(), MAX_FILE_BYTES).toInt()
        )
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_FILE_BYTES) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    companion object {
        const val EXTRA_FILE_NAME = "file_name"
        private const val MAX_DIMENSION = 2048
        private const val MAX_SOURCE_DIMENSION = 32768
        private const val MAX_FILE_BYTES = 32L * 1024L * 1024L

        // Process-bhar ek decode thread: screen
        // dobara banne par thread ka dher nahi.
        // Peedhi har screen ki apni hai (upar dekho).
        private val decodeExecutor =
            java.util.concurrent.Executors
                .newSingleThreadExecutor { runnable ->
                    Thread(runnable).apply {
                        isDaemon = true
                        name = "image-decode"
                    }
                }
    }
}
