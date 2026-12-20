package com.radhe.assistant.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.agent.JennaPersona
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.voice.VoiceEngine
import com.radhe.assistant.voice.WakeWordEngine
import android.speech.RecognizerIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Chat screen — app ka chehra. Saaf bulbule, saada Message dabba.
 * Code/terminal yaha kabhi nahi aayega.
 *
 * Sabak: send path Throwable jaal me hai. Agent bante ya chalte
 * samay koi bhi galti (Error samet) aaye toh wajah bulbule me
 * dikhegi, app band nahi hogi. Jawab stream hota hai — tukde
 * aate hi bulbula badhta hai. Naya message purane turn ko rok
 * deta hai.
 */
class ChatActivity : Activity() {

    private lateinit var messagesBox: LinearLayout
    private lateinit var scroller: ScrollView
    private lateinit var input: EditText
    private var statusView: TextView? = null
    private var sendButton: GlyphView? = null
    private var plusButton: GlyphView? = null

    /** Bhejne ke liye taiyaar tasveer (chhoti JPEG, base64). */
    @Volatile
    private var pendingImageBase64: String? = null

    /** Bhejne ke liye taiyaar text file (naam + seema-band content). */
    @Volatile
    private var pendingFileName: String? = null

    @Volatile
    private var pendingFileText: String? = null

    /** Anumati dabba — sirf yeh screen saamne ho tabhi (ApprovalUi). */
    private val approvalUi = ApprovalUi(this)

    /**
     * Khule ask-card band karne wale kaam (sirf Main thread).
     * ApprovalUi ke dabbe detach par band hote hain, par ask-card
     * yahi banta hai — pehle woh is jaal se bahar tha: screen
     * peeche/marne par card jawab ke intezaar me atka rehta
     * (DialogGateMutex 3 minute band), aur wapas aakar purane
     * sawaal ka jawab bhi diya ja sakta tha.
     */
    private val pendingAskCancels = mutableSetOf<() -> Unit>()

    private fun cancelPendingAskCards() {
        if (pendingAskCancels.isEmpty()) return
        val cancels = pendingAskCancels.toList()
        pendingAskCancels.clear()
        for (cancel in cancels) {
            try {
                cancel()
            } catch (ignored: Throwable) {
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var turnJob: Job? = null
    @Volatile private var micInFlight = false

    /**
     * Chat badalna (nayi/purani/copy/clear/mitana) chal raha hai.
     * Us beech bheja message purani chat me save hokar screen
     * saaf hone par kho sakta tha — isliye bhejna chat badalne
     * ke baad apne aap hota hai, sahi chat me. Sirf Main thread.
     */
    private var chatSwitching = false
    private var sendAfterSwitch = false

    /** History abhi aa rahi hai — us beech bheja message history
     *  ke baad jayega, warna purani baatcheet screen se gayab
     *  ho jati thi (data DB me surakshit rehta tha). */
    private var historyLoading = true
    private var sendAfterHistory = false

    /** Attachment taiyaar ho raha hai + uski peedhi: der se aaya
     *  purana photo/file agle message me chupke se nahi ghusega.
     *  Photo/file ki peedhi alag hai — pehle saajhi peedhi thi:
     *  photo taiyaar hote hue file chunne par photo chup-chaap
     *  kho jata tha, aur taiyaari ke beech attachment hatane par
     *  peedhi badal jane se "taiyaar ho raha hai" hamesha atka
     *  rehta tha (bhejna band, sirf naya attachment/clear bachaata). */
    private var photoPreparing = false
    private var filePreparing = false
    private var photoGeneration = 0
    private var fileGeneration = 0
    private val attachmentPreparing: Boolean
        get() = photoPreparing || filePreparing

    /** Screen saamne hai kya (sirf Main thread) — peeche hote
     *  hue ask-card/mic/notification maang nahi khulegi. */
    private var resumed = false

    /** Status line ki peedhi — purana timer nayi khabar na mitaye. */
    private var statusGeneration = 0

    /** Aakhri send ka samay — galti se double-tap jawab na roke. */
    private var lastSendAtMillis = 0L

    /** Chat badalna khatm: ruka hua send ab sahi chat me jaye. */
    private fun endChatSwitch() {
        chatSwitching = false
        if (isFinishing || isDestroyed) {
            sendAfterSwitch = false
            return
        }
        if (sendAfterSwitch) {
            sendAfterSwitch = false
            sendCurrentMessage()
        }
    }

    /** Aakhri bheja sawaal — jawab fail ho toh ek-tap dobara. */
    private var lastSentText: String? = null

    /** Screen par laga "Try again" button — ek hi rahega,
     *  naya bhejte hi purana hat jayega (warna purana button
     *  purana sawaal dobara bhej deta tha). */
    private var retryButton: Button? = null

    /**
     * Wake/retry ne aadha draft hatakar apna text bheja, par
     * send kataar me atka (history/chat badalna) — draft yaha
     * rakho, asal send ke baad dabbe me wapas aayega. Pehle
     * kataar wale raaste par draft kho jata tha.
     */
    private var draftAfterQueuedSend: String? = null

    /** Kataar wala send ho gaya / fizzled — rakha draft
     *  khaali dabbe me wapas rakho. */
    private fun restoreQueuedDraft() {
        val draft = draftAfterQueuedSend ?: return
        draftAfterQueuedSend = null
        if (draft.isBlank()) return
        // Dabbe me kuch bacha ho (fizzle par sirf khaali jagah
        // bhi) toh draft uske upar jodo — pehle draft chup-chaap
        // gir jata tha jab dabba bilkul khaali na ho.
        val current = input.text?.toString().orEmpty()
        input.setText(
            if (current.isBlank()) draft else draft + "\n" + current
        )
        input.setSelection(input.text.length)
    }

    /**
     * Wake/retry ka text bhejo, aadha draft bachakar. Send
     * kataar me atke toh draft [draftAfterQueuedSend] me
     * rehta hai; send ruk jaye (attachment taiyaar ho raha)
     * toh draft + text dono dabbe me wapas — kuch khoye nahi.
     */
    private fun sendPreservingDraft(text: String) {
        val savedDraft = input.text?.toString().orEmpty()
        // Pehle wala kataar-send abhi baki ho toh uska rakha
        // draft mitana nahi hai — dusra wake/retry pehle draft
        // ko upar likh kar kho deta tha. Dono rakho.
        val existingDraft = draftAfterQueuedSend
        input.setText(text)
        if (savedDraft.isNotBlank()) {
            draftAfterQueuedSend =
                if (existingDraft.isNullOrBlank()) savedDraft
                else existingDraft + "\n" + savedDraft
        }
        if (!sendCurrentMessage() &&
            (savedDraft.isNotBlank() || !existingDraft.isNullOrBlank())
        ) {
            draftAfterQueuedSend = null
            input.setText(
                listOfNotNull(
                    existingDraft?.takeIf { it.isNotBlank() },
                    savedDraft.takeIf { it.isNotBlank() },
                    text
                ).joinToString("\n")
            )
            input.setSelection(input.text.length)
        }
    }

    /**
     * History paint ki peedhi: naya message / nayi chat / purani
     * chat khulne par badh jati hai. Peeche se aayi purani
     * history uske baad paint nahi hogi — warna wake-word ya
     * turant bheje message ke neeche purane bulbule ulta-seedha
     * jud jate the.
     */
    @Volatile
    private var historyGeneration = 0
    private var appliedSkinId = ""

    /** Screen par dikh raha sabse purana message — usse pehle
     *  wale "Load older messages" se aate hain. */
    private var oldestShownId: Long? = null
    private var loadOlderButton: Button? = null
    private var loadingOlder = false

    /** Sabse upar wali din-pill — purana hissa judne par dohari
     *  pill (ek hi din ki do) rokne ke liye. */
    private var firstPillView: android.view.View? = null
    private var firstPillLabel: String? = null

    /**
     * dp naap ko asal pixel me badlo. Pehle saare naap kacche
     * pixel the — bade phone par sab chipka-chhota lagta tha
     * (user screenshot 2026-12-11: "bohot gandi dikh rahi hai").
     */
    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun dpF(value: Float): Float =
        value * resources.displayMetrics.density

    /**
     * ChatGPT jaise saaf outline icon — haath se bane, emoji
     * nahi (emoji cartoon lagte the). Plus, mic, voice bars,
     * send teer, roko, copy, like, dislike, awaaz, share,
     * gear, teen bindu, bijli — sab ek hi andaaz me.
     */
    inner class GlyphView(
        var glyph: String,
        var glyphColor: Int,
        var filledCircle: Boolean = false
    ) : android.view.View(this@ChatActivity) {
        init {
            isClickable = true
            isFocusable = true
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val u = minOf(w, h) / 24f
            val paint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG
            ).apply {
                color = glyphColor
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.8f * u
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            if (filledCircle) {
                val bg = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                ).apply { color = Theme.sendBlue }
                canvas.drawCircle(cx, cy, minOf(w, h) / 2f, bg)
            }
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
                canvas.drawLine(
                    cx + x1 * u, cy + y1 * u,
                    cx + x2 * u, cy + y2 * u, paint
                )
            }
            fun rect(
                l: Float, t: Float, r: Float, b: Float,
                radius: Float, filled: Boolean = false
            ) {
                val old = paint.style
                if (filled) paint.style =
                    android.graphics.Paint.Style.FILL
                canvas.drawRoundRect(
                    android.graphics.RectF(
                        cx + l * u, cy + t * u,
                        cx + r * u, cy + b * u
                    ),
                    radius * u, radius * u, paint
                )
                paint.style = old
            }
            when (glyph) {
                "plus" -> {
                    line(-6f, 0f, 6f, 0f)
                    line(0f, -6f, 0f, 6f)
                }
                "mic" -> {
                    rect(-3.2f, -8f, 3.2f, 2.5f, 3.2f)
                    val arc = android.graphics.RectF(
                        cx - 6f * u, cy - 4f * u,
                        cx + 6f * u, cy + 6f * u
                    )
                    canvas.drawArc(arc, 15f, 150f, false, paint)
                    line(0f, 6f, 0f, 9f)
                }
                "voice" -> {
                    val heights = floatArrayOf(4f, 8f, 12f, 8f, 4f)
                    for (i in heights.indices) {
                        val x = -6f + i * 3f
                        val half = heights[i] / 2f
                        line(x, -half, x, half)
                    }
                }
                "send" -> {
                    line(0f, 6.5f, 0f, -6.5f)
                    line(-4.5f, -2.5f, 0f, -7f)
                    line(4.5f, -2.5f, 0f, -7f)
                }
                "stop" -> rect(-4.5f, -4.5f, 4.5f, 4.5f, 1.5f, true)
                "copy" -> {
                    rect(-7f, -4f, 3f, 7f, 2f)
                    rect(-3f, -7f, 7f, 4f, 2f)
                }
                "like", "dislike" -> {
                    canvas.save()
                    if (glyph == "dislike") {
                        canvas.scale(1f, -1f, cx, cy)
                    }
                    val path = android.graphics.Path().apply {
                        moveTo(cx - 7f * u, cy + 7f * u)
                        lineTo(cx - 7f * u, cy - 1f * u)
                        lineTo(cx - 2f * u, cy - 1f * u)
                        lineTo(cx + 1f * u, cy - 8f * u)
                        lineTo(cx + 4f * u, cy - 8f * u)
                        lineTo(cx + 3f * u, cy - 2f * u)
                        lineTo(cx + 8f * u, cy - 2f * u)
                        lineTo(cx + 6.5f * u, cy + 7f * u)
                        close()
                    }
                    canvas.drawPath(path, paint)
                    canvas.restore()
                }
                "speak" -> {
                    val path = android.graphics.Path().apply {
                        moveTo(cx - 7f * u, cy - 2.5f * u)
                        lineTo(cx - 3.5f * u, cy - 2.5f * u)
                        lineTo(cx + 1.5f * u, cy - 7f * u)
                        lineTo(cx + 1.5f * u, cy + 7f * u)
                        lineTo(cx - 3.5f * u, cy + 2.5f * u)
                        lineTo(cx - 7f * u, cy + 2.5f * u)
                        close()
                    }
                    canvas.drawPath(path, paint)
                    val arc = android.graphics.RectF(
                        cx + 1f * u, cy - 5f * u,
                        cx + 9f * u, cy + 5f * u
                    )
                    canvas.drawArc(arc, -55f, 110f, false, paint)
                }
                "share" -> {
                    line(0f, 3f, 0f, -7f)
                    line(-4f, -3.5f, 0f, -7.5f)
                    line(4f, -3.5f, 0f, -7.5f)
                    line(-7f, -1f, -7f, 7f)
                    line(-7f, 7f, 7f, 7f)
                    line(7f, 7f, 7f, -1f)
                }
                "gear" -> {
                    canvas.drawCircle(cx, cy, 3.4f * u, paint)
                    for (i in 0 until 8) {
                        val angle = Math.toRadians(i * 45.0)
                        val x1 = (kotlin.math.cos(angle) * 5.6).toFloat()
                        val y1 = (kotlin.math.sin(angle) * 5.6).toFloat()
                        val x2 = (kotlin.math.cos(angle) * 8.2).toFloat()
                        val y2 = (kotlin.math.sin(angle) * 8.2).toFloat()
                        line(x1, y1, x2, y2)
                    }
                }
                "dots" -> {
                    val old = paint.style
                    paint.style = android.graphics.Paint.Style.FILL
                    for (dy in floatArrayOf(-6f, 0f, 6f)) {
                        canvas.drawCircle(cx, cy + dy * u, 1.5f * u, paint)
                    }
                    paint.style = old
                }
                "powers" -> {
                    val path = android.graphics.Path().apply {
                        moveTo(cx + 2f * u, cy - 9f * u)
                        lineTo(cx - 5f * u, cy + 1f * u)
                        lineTo(cx - 0.5f * u, cy + 1f * u)
                        lineTo(cx - 2f * u, cy + 9f * u)
                        lineTo(cx + 5f * u, cy - 1f * u)
                        lineTo(cx + 0.5f * u, cy - 1f * u)
                        close()
                    }
                    val old = paint.style
                    paint.style = android.graphics.Paint.Style.FILL
                    canvas.drawPath(path, paint)
                    paint.style = old
                }
            }
        }
    }

    private fun glyphButton(
        glyph: String,
        desc: String,
        sizeDp: Int = 40,
        color: Int = Theme.textPrimary,
        filledCircle: Boolean = false,
        action: () -> Unit
    ): GlyphView = GlyphView(glyph, color, filledCircle).apply {
        contentDescription = desc
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        setOnClickListener {
            try {
                action()
            } catch (error: Throwable) {
                addBubble(
                    "arre, yeh khul nahi paya 🙈 ek baar phir try karo na",
                    fromUser = false
                )
            }
        }
    }

    /**
     * Message dabbe ki haalat: khaali = neela voice button,
     * likha hai = neela send teer, jawab chal raha = roko.
     * Attachment laga ho toh "+" neela ho jata hai.
     */
    private fun refreshComposer() {
        try {
            val running = turnJob?.isActive == true
            val hasText = input.text?.toString()
                ?.isNotBlank() == true
            val hasAttachment = pendingImageBase64 != null ||
                pendingFileText != null
            sendButton?.glyph = when {
                running -> "stop"
                hasText || hasAttachment -> "send"
                else -> "voice"
            }
            sendButton?.contentDescription = when {
                running -> "Stop"
                hasText || hasAttachment -> "Send"
                else -> "Voice"
            }
            sendButton?.invalidate()
            plusButton?.glyphColor =
                if (hasAttachment) Theme.accent
                else Theme.textPrimary
            plusButton?.invalidate()
        } catch (ignored: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Tala laga ho toh data/UI banne se pehle hi
        // Jenna (PIN) par — central guard resume par
        // hai, par onCreate usse pehle chalta tha.
        if (try {
                AppLock.isLocked(this)
            } catch (ignored: Throwable) {
                true
            }
        ) {
            try {
                startActivity(
                    android.content.Intent(
                        this, JennaActivity::class.java
                    ).addFlags(
                        android.content.Intent
                            .FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent
                                .FLAG_ACTIVITY_SINGLE_TOP
                    )
                )
            } catch (ignored: Throwable) {
            }
            finish()
            return
        }
        // Tapjacking jaal: overlay ke peeche se is
        // screen par tap nahi lagega.
        window.decorView.guardTouchesWhenObscured()
        try {
            appliedSkinId = AssistantApp.from(this).settings.skinId
            Theme.apply(appliedSkinId)
        } catch (ignored: Throwable) {
        }
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ChatActivity.onCreate", error)
        }
        showLastCrashIfAny()
        loadHistory()
        try {
            AssistantService.start(this)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "AssistantService.start", error)
        }
        // Restore (process death / recreate) par system asal
        // intent dobara deta hai — extras saaf karna sirf yaad
        // me tha, isliye share/wake dobara chal sakta tha
        // (wake command dobara bhej jata). Sirf taaza khulne par.
        if (savedInstanceState == null) {
            handleShareIntent(intent)
            handleWakeIntent(intent)
        }
        askNotificationPermissionOnce()
    }

    /**
     * Android 13+ par notification anumati runtime par maangni
     * padti hai — sirf manifest se cron natija / service
     * notification dikhegi hi nahi. Ek baar hi maango (chat
     * dikhne ke baad); na mile toh baar-baar tang nahi karenge,
     * Settings se kabhi bhi chalu ho sakti hai.
     */
    private fun askNotificationPermissionOnce() {
        try {
            if (Build.VERSION.SDK_INT < 33) return
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) return
            val prefs = getSharedPreferences("ui_flags", MODE_PRIVATE)
            if (prefs.getBoolean("notif_asked", false)) return
            window.decorView.postDelayed({
                try {
                    // Peeche chale gaye ho toh maang mat jalao —
                    // nishan lag jata aur anumati kabhi asal me
                    // maangi hi nahi jati thi. Wapas aane par
                    // onResume phir koshish karega; dohre timer
                    // nishan dobara jaanch kar ruk jate hain.
                    if (!isFinishing && !isDestroyed && resumed &&
                        !prefs.getBoolean("notif_asked", false)
                    ) {
                        // Nishan asal maang ke pal hi lagao —
                        // pehle lag jane se 900ms ke andar app
                        // band karne par anumati kabhi maangi
                        // hi nahi jati thi.
                        prefs.edit().putBoolean("notif_asked", true)
                            .apply()
                        requestPermissions(
                            arrayOf(
                                android.Manifest.permission
                                    .POST_NOTIFICATIONS
                            ),
                            REQUEST_NOTIFICATIONS
                        )
                    }
                } catch (ignored: Throwable) {
                }
            }, 900L)
        } catch (ignored: Throwable) {
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        try {
            setIntent(intent)
            if (intent != null) { handleShareIntent(intent); handleWakeIntent(intent) }
        } catch (ignored: Throwable) {
        }
    }

    /** Shortcut/widget extras kabhi string "true" bankar aate hain. */
    private fun boolExtra(intent: Intent, name: String): Boolean =
        intent.getBooleanExtra(name, false) ||
            intent.getStringExtra(name) == "true"

    /** Naya text draft ke neeche jodo — aadha likha message
     *  share/prefill aane par khoye nahi. */
    private fun appendToInput(text: String) {
        val old = input.text?.toString().orEmpty()
        val joined = when {
            old.isBlank() -> text
            old.endsWith("\n") -> old + text
            else -> old + "\n" + text
        }
        input.setText(joined)
        input.setSelection(input.text.length)
    }

    /**
     * Dusri app se Share: text Message dabbe me taiyaar (bhejna
     * user ke haath me — apne aap kabhi nahi), photo attach ho
     * jati hai. Extra saaf, taaki ghumne par dohra na ho.
     */
    private fun handleShareIntent(intent: Intent?) {
        try {
            if (intent == null) return
            // Recents se wapas khulne par purana share
            // intent dobara aata hai — draft/photo dobara
            // nahi judega.
            if (intent.flags and
                Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            ) {
                return
            }
            if (intent.action != Intent.ACTION_SEND) return
            val type = intent.type ?: return
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
            @Suppress("DEPRECATION")
            val stream = intent.getParcelableExtra<android.net.Uri>(
                Intent.EXTRA_STREAM
            )
            intent.action = null
            intent.removeExtra(Intent.EXTRA_TEXT)
            intent.removeExtra(Intent.EXTRA_SUBJECT)
            intent.removeExtra(Intent.EXTRA_STREAM)
            val caption = listOfNotNull(
                subject?.trim()?.takeIf { it.isNotEmpty() },
                sharedText?.trim()?.takeIf { it.isNotEmpty() }
            ).joinToString("\n").take(8000)
            if (type.startsWith("image/") && stream != null) {
                if (!AssistantApp.from(this).settings
                        .isPowerEnabled("photo")
                ) {
                    // Saath aaya caption dabbe me rakho — pehle
                    // woh photo ke saath chup-chaap kho jata tha.
                    if (caption.isNotEmpty()) {
                        appendToInput(caption)
                    }
                    addBubble(
                        "The Photos power is off. Turn it on in " +
                            "Powers, then share the photo again.",
                        fromUser = false
                    )
                    return
                }
                if (caption.isNotEmpty()) {
                    appendToInput(caption)
                }
                preparePhoto(stream)
                return
            }
            if (caption.isNotEmpty()) {
                appendToInput(caption)
                input.requestFocus()
                paintStatus("Shared text is ready — tap send.")
            }
        } catch (error: Throwable) {
            try {
                addBubble(
                    "arre, bheji hui cheez khul nahi payi 🙈 ek baar phir bhej kar dekho na",
                    fromUser = false
                )
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Wake word se khule toh: saath suna kaam seedha bhejo,
     * warna mic kholo taaki user bol sake. Ek baar hi chale —
     * extra saaf kar dete hain, ghumne par dohra nahi hoga.
     */
    private fun handleWakeIntent(intent: Intent?) {
        try {
            if (intent == null) return
            // Tala laga ho toh wake/mic/prefill kuch nahi
            // chalega (JennaActivity wala hi niyam) —
            // extra saaf karke chhod do, PIN khulne par
            // purana kaam apne aap nahi chalega.
            if (AppLock.isLocked(this)) {
                intent.removeExtra(EXTRA_WAKE_COMMAND)
                intent.removeExtra(EXTRA_WAKE_LISTEN)
                intent.removeExtra(EXTRA_PREFILL)
                intent.removeExtra(EXTRA_INTERNAL_TOKEN)
                return
            }
            // Recents se wapas khulne par purana wake
            // intent dobara aata hai — purana kaam/mic
            // dobara nahi chalega.
            if (intent.flags and
                Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            ) {
                return
            }
            val command = intent.getStringExtra(EXTRA_WAKE_COMMAND)
            val listen = boolExtra(intent, EXTRA_WAKE_LISTEN)
            val prefill = intent.getStringExtra(EXTRA_PREFILL)
            // Ek hi chat hai (user order 2026-12-11) — purane
            // new/old chat extra aayein toh bas ignore karo,
            // data waisa ka waisa rehta hai.
            intent.removeExtra(EXTRA_NEW_CHAT)
            intent.removeExtra(EXTRA_OLD_CHATS)
            if (command == null && !listen &&
                prefill.isNullOrBlank()
            ) return
            val trusted = isInternal(this, intent)
            intent.removeExtra(EXTRA_WAKE_COMMAND)
            intent.removeExtra(EXTRA_WAKE_LISTEN)
            intent.removeExtra(EXTRA_PREFILL)
            intent.removeExtra(EXTRA_INTERNAL_TOKEN)
            if (!prefill.isNullOrBlank() && command.isNullOrBlank()) {
                // Prefill bahar ki app se bhi aa sakta hai —
                // command wali hi 8,000 seema, dabba lakhon
                // akshar se atke nahi.
                appendToInput(prefill.take(8000))
                input.requestFocus()
                return
            }
            if (!command.isNullOrBlank() && !trusted) {
                // Bahar ki app ka bheja command apne aap nahi
                // jayega — draft me rakho, bhejna user ke haath me.
                appendToInput(command.take(8000))
                input.requestFocus()
                paintStatus("Message is ready — tap send.")
            } else if (!command.isNullOrBlank()) {
                // Aadha likha draft wake command se na mite:
                // command bhej kar draft dabbe me wapas rakho.
                sendPreservingDraft(command)
            } else if (listen) {
                // Mic sirf apne token wale raaste se
                // khulega — ACTION_VIEW nakli ban sakta hai.
                if (trusted) {
                    // "Haan, bolo" ki awaaz ka chhota viram.
                    input.postDelayed({
                        // Viram ke beech user peeche chala gaya
                        // ho toh mic uske upar nahi khulega.
                        if (!isFinishing && !isDestroyed && resumed) {
                            startListening()
                        } else if (!isFinishing && !isDestroyed) {
                            paintStatus("Tap the mic to talk.")
                        }
                    }, 900L)
                } else {
                    paintStatus("Tap the mic to talk.")
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        try {
            if (AppLock.isLocked(this)) VoiceEngine.stop()
        } catch (ignored: Throwable) {
        }
        approvalUi.attach()
        askNotificationPermissionOnce()
        // Settings me skin badli ho toh bane hue view purane rang
        // liye rehte hain — turn band ho toh screen taaza banao.
        // Chalta jawab kabhi nahi katega; skin agle khulne par lagegi.
        // Attachment laga/taiyaar ho raha ho toh bhi nahi —
        // recreate me photo/file chup-chaap kho jata tha.
        try {
            val skinNow = AssistantApp.from(this).settings.skinId
            if (appliedSkinId.isNotEmpty() && skinNow != appliedSkinId &&
                turnJob?.isActive != true && !chatSwitching &&
                !historyLoading &&
                pendingImageBase64 == null && pendingFileText == null &&
                !attachmentPreparing
            ) {
                recreate()
            }
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        resumed = false
        // Peeche jaate hi boli band: jawab ki awaaz
        // dusri app/tala ke peeche nahi bajegi.
        try { VoiceEngine.stop() } catch (ignored: Throwable) {}
        approvalUi.detach()
        // Ask-card bhi anumati dabbe wala hi niyam: screen
        // peeche = jawab na, card band.
        cancelPendingAskCards()
        super.onPause()
    }

    override fun onDestroy() {
        if (micInFlight) {
            micInFlight = false
            WakeWordEngine.resumeMic(this, 300L)
        }
        approvalUi.detach()
        cancelPendingAskCards()
        chatSwitching = false
        sendAfterSwitch = false
        // Sirf chat ka apna turn rukega — peeche chalta cron/
        // Telegram turn chat band hone se nahi marega.
        turnJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
        }

        // ChatGPT jaisi saaf upar wali patti: Jenna photo +
        // naam bayein, Powers / Settings / menu dayein.
        // Koi side list nahi, ek hi chat hai.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
        }
        val avatar = jennaAvatar(38).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10)
        }
        topBar.addView(avatar)
        topBar.addView(TextView(this).apply {
            text = "Jenna"
            textSize = 18f
            setTextColor(Theme.textPrimary)
        })
        // Rin wala gehra hara pill — model/provider switch
        // nahi hai (user ne hataya), sirf haalat dikhta hai.
        topBar.addView(TextView(this).apply {
            text = "Online"
            textSize = 13f
            setTextColor(android.graphics.Color.parseColor("#CDE6BE"))
            background = Theme.rounded(Theme.pillGreen, dpF(18f))
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
        })
        topBar.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, dp(1), 1f
            )
        })
        topBar.addView(glyphButton("powers", "Powers") {
            startActivity(Intent(this, PowersActivity::class.java))
        })
        topBar.addView(glyphButton("gear", "Settings") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        topBar.addView(glyphButton("dots", "Menu") {
            showChatMenu()
        })
        root.addView(topBar)

        scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isVerticalScrollBarEnabled = false
            // Keyboard khulne par aakhri message dabbe ke peeche
            // na chhupe — neeche the toh neeche hi raho.
            addOnLayoutChangeListener { _, _, top, _, bottom,
                    _, oldTop, _, oldBottom ->
                val newHeight = bottom - top
                val oldHeight = oldBottom - oldTop
                if (oldHeight > 0 && newHeight < oldHeight - dp(80)) {
                    scrollDown(force = true)
                }
            }
        }
        messagesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(16))
        }
        scroller.addView(messagesBox)
        root.addView(scroller)

        statusView = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Theme.textMuted)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(2), dp(20), dp(2))
            visibility = android.view.View.GONE
        }
        root.addView(statusView)

        // ChatGPT jaisa bada gol Message dabba: upar likhne ki
        // jagah, neeche bayein "+", dayein mic aur neela gol
        // voice button (likhne par send teer ban jata hai).
        val composerWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
        }
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Theme.pillOutline(dpF(32f))
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        input = EditText(this).apply {
            hint = "Message..."
            textSize = 16f
            isSingleLine = false
            maxLines = 4
            setHintTextColor(Theme.textMuted)
            setTextColor(Theme.textPrimary)
            background = null
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        // Draft bachao: likha hua message app band/phone kill
        // par na khoye. Bhejte hi dabba khaali hota hai, draft
        // bhi saaf ho jata hai (watcher khaali likh deta hai).
        try {
            val draft = getSharedPreferences("ui_flags", MODE_PRIVATE)
                .getString(KEY_DRAFT, "").orEmpty()
            if (draft.isNotEmpty()) {
                input.setText(draft)
                input.setSelection(input.text.length)
            }
        } catch (ignored: Throwable) {
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {
            }

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
            }

            override fun afterTextChanged(s: android.text.Editable?) {
                try {
                    getSharedPreferences("ui_flags", MODE_PRIVATE)
                        .edit()
                        .putString(KEY_DRAFT, s?.toString()?.take(8000) ?: "")
                        .apply()
                } catch (ignored: Throwable) {
                }
                refreshComposer()
            }
        })
        val composerRow = composer
        val plusBtn = glyphButton("plus", "Add photo or file") {
            showPlusMenu()
        }
        plusButton = plusBtn
        composerRow.addView(plusBtn)
        composerRow.addView(input)
        composerRow.addView(glyphButton("mic", "Mic") {
            startListening()
        })
        val sendBtn = glyphButton(
            "voice", "Voice",
            sizeDp = 44,
            color = android.graphics.Color.BLACK,
            filledCircle = true
        ) {
            val running = turnJob
            if (running != null && running.isActive) {
                // Bhejne ke turant baad ka dusra tap aksar
                // galti wala double-tap hota hai — jawab
                // rokne ka asal tap ek pal baad bhi chalega.
                if (System.currentTimeMillis() - lastSendAtMillis >= 700L) {
                    running.cancel()
                }
            } else if (input.text?.toString()?.isNotBlank() == true ||
                pendingImageBase64 != null || pendingFileText != null
            ) {
                sendCurrentMessage()
            } else {
                // Khaali dabba: neela button awaaz se baat hai.
                startListening()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
        }
        sendButton = sendBtn
        composerRow.addView(sendBtn)
        composerWrap.addView(composer)
        root.addView(composerWrap)

        setContentView(root)
        refreshComposer()
    }

    private fun showLastCrashIfAny() {
        try {
            // Raw crash report chat me kabhi nahi — sirf
            // Jenna ki boli me ek chhoti line. Poori detail
            // andar ki file me rehti hai.
            if (!CrashRecorder.takeCrashNote(this)) return
            addBubble(
                "Arre, pichli baar main beech me band ho gayi " +
                    "thi 🥺 Ab theek hu, batao kya karna hai?",
                fromUser = false
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Purani baatcheet dikhao — peeche se, jaal ke saath. */
    private fun loadHistory() {
        // Tala laga ho toh purani baatcheet paint nahi
        // hogi (JennaActivity wala hi niyam).
        if (AppLock.isLocked(this)) {
            historyLoading = false
            return
        }
        scope.launch { loadHistoryNow() }
    }

    /**
     * History paint pura karke laut-ta hai. Chat badalne wale
     * kaam ise andar hi chalate hain, taaki ruka hua send
     * history ke baad jaye — purane bulbule naye message ke
     * neeche ulta kram me na judein, aur history gire bhi na.
     */
    private suspend fun loadHistoryNow() {
        val generation = ++historyGeneration
        try {
            val app = AssistantApp.from(this@ChatActivity)
            val rows = withContext(Dispatchers.IO) {
                val sessionId = app.sessions.currentSessionId()
                app.sessions.recentMessages(sessionId, 50)
            }
            // Beech me naya message/chat ho gaya toh yeh
            // purani paint chhod do — kram nahi bigdega.
            // Padhte-padhte tala lag gaya ho toh bhi paint
            // nahi hogi.
            if (generation != historyGeneration) return
            if (AppLock.isLocked(this@ChatActivity)) return
            // Shuru wali "Today" pill hatao — asal din-pill
            // har din ke pehle message ke upar lagegi.
            firstPillView?.let { messagesBox.removeView(it) }
            firstPillView = null
            firstPillLabel = null
            oldestShownId = rows.firstOrNull()?.id
            var lastDay: String? = null
            for (row in rows) {
                if (row.role == "user" || row.role == "assistant" ||
                    row.role == "note") {
                    val day = dayLabel(row.createdAt)
                    if (day != lastDay) {
                        val pill = addDatePill(day)
                        if (firstPillView == null) {
                            firstPillView = pill
                            firstPillLabel = day
                        }
                        lastDay = day
                    }
                    val shown = historyShown(row.role, row.content)
                    addBubble(shown.second, fromUser = shown.first == "user", atMillis = row.createdAt, forceScroll = true, messageId = row.id, showActions = shown.first == "assistant")
                }
            }
            if (rows.size >= 50) showLoadOlderButton()
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            // Itihaas na mile toh khaali chat se shuru karo.
        } finally {
            historyLoading = false
            if (sendAfterHistory && !isFinishing && !isDestroyed &&
                !AppLock.isLocked(this@ChatActivity)) {
                sendAfterHistory = false
                sendCurrentMessage()
            }
        }
    }

    /**
     * @return true = message gaya ya kataar me pakka hai;
     * false = ruka, dabbe ka text waisa hi hai (wake/retry
     * draft bachane ke liye yahi dekhta hai).
     */
    private fun sendCurrentMessage(): Boolean {
        // Lambai jaanch sabse pehle (JennaActivity
        // wala niyam): lamba message kataar/chalte
        // turn ko haath lagaye bina rukega, likha
        // text dabbe me waisa hi rahega.
        val typedNow = input.text?.toString()?.trim().orEmpty()
        if (typedNow.length > MAX_MESSAGE_CHARS) {
            paintStatus(
                "Message bahut lamba hai — chhota karke bhejo"
            )
            return false
        }
        if (historyLoading) {
            sendAfterHistory = true
            paintStatus("Ek pal, purani baatcheet aa rahi hai…")
            return true
        }
        if (attachmentPreparing) {
            paintStatus("Attachment taiyaar ho raha hai — ek pal ruko…")
            return false
        }
        if (chatSwitching) {
            // Message dabbe me waisa hi rehta hai; chat badalte
            // hi apne aap sahi chat me bhej diya jayega.
            sendAfterSwitch = true
            paintStatus("Ek pal, chat badal rahi hai… message uske baad jayega")
            return true
        }
        val typed = input.text?.toString()?.trim().orEmpty()
        var image = pendingImageBase64
        if (image != null &&
            !AssistantApp.from(this).settings.isPowerEnabled("photo")
        ) {
            // Photo attach ke baad Powers me Photos band kiya ho
            // toh photo nahi jayegi — band power ka matlab band.
            image = null
            pendingImageBase64 = null
            refreshComposer()
            paintStatus("Photos power is off — photo not sent.")
            if (typed.isEmpty() && pendingFileText == null) {
                restoreQueuedDraft()
                return false
            }
        }
        val fileName = pendingFileName
        val fileText = pendingFileText
        if (typed.isEmpty() && image == null && fileText == null) {
            // Kataar wala send fizzle ho gaya (user ne dabba
            // saaf kar diya) — rakha draft wapas rakho.
            restoreQueuedDraft()
            return false
        }
        lastSendAtMillis = System.currentTimeMillis()
        val text = when {
            typed.isNotEmpty() -> typed
            fileText != null -> "Is file ko padho aur batao isme kya hai."
            else -> "Is tasveer ko dekho aur batao isme kya hai."
        }
        historyGeneration++
        input.setText("")
        // Wake/retry ka rakha draft ab dabbe me wapas.
        restoreQueuedDraft()
        photoGeneration++
        fileGeneration++
        pendingImageBase64 = null
        pendingFileName = null
        pendingFileText = null
        // Purana Try again ab bekaar hai — naya message ja raha hai.
        retryButton?.let { messagesBox.removeView(it) }
        retryButton = null
        refreshComposer()
        val marks = buildString {
            if (image != null) append("[Tasveer] ")
            if (fileText != null) {
                append("[File: ").append(fileName ?: "file").append("] ")
            }
        }
        addBubble(marks + text, fromUser = true)
        // Tasveer/file wala sawaal Try again se bina attachment
        // dobara jata — isliye us par retry nahi milega.
        lastSentText = if (image == null && fileText == null) text else null

        val app = AssistantApp.from(this)
        // Naya message chat ke purane turn ko rok deta hai.
        // Global cancel nahi — peeche ka cron/Telegram turn
        // isse nahi marega; naya turn mutex par intezaar karega.
        turnJob?.cancel()

        val replyBubble = addBubble("…", fromUser = false)
        // Cold-start par server jagte ek minute lag sakta hai —
        // pehle se batao, warna user dobara bhej kar turn rok deta hai.
        paintStatus("Thinking… the server may take a minute to wake up")
        val streamed = StringBuilder()
        var firstPieceSeen = false
        var lastPaintAt = 0L
        var lastPaintedLen = -1

        turnJob = scope.launch {
            // Apni pehchan: naya message is turn ko rok de toh
            // iske der se aaye status/stream paint naye turn ki
            // khabar na mitayein, aur galti par Try again naye
            // sawaal ka na bane. Apna bulbula phir bhi banta hai.
            val ownJob = currentCoroutineContext()[Job]
            try {
                // Turn seema (JennaActivity wali 20
                // minute): atka server "Thinking"
                // hamesha nahi latkayega.
                val reply = withTimeoutOrNull(TURN_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    app.agent.reply(
                        text,
                        onStatus = { status ->
                            runOnUiThread {
                                if (turnJob === ownJob) {
                                    paintStatus(status)
                                }
                            }
                        },
                        imageBase64 = image,
                        attachmentName = fileName,
                        attachmentText = fileText
                    ) { piece ->
                        if (!firstPieceSeen) {
                            firstPieceSeen = true
                            runOnUiThread {
                                if (turnJob === ownJob) paintStatus("")
                            }
                        }
                        // Stream seema-band: bina seema
                        // StringBuilder lamba jawab memory
                        // me phulata rehta tha, paint
                        // seema ke baad bhi.
                        synchronized(streamed) {
                            val room = MAX_STREAM_CHARS -
                                streamed.length
                            if (room > 0) {
                                if (piece.length <= room) {
                                    streamed.append(piece)
                                } else {
                                    streamed.append(
                                        piece, 0, room
                                    )
                                }
                            }
                        }
                        // Agent saaf tukde hi bhejta hai —
                        // paint par poora text Main thread
                        // par dobara saaf karna (darjanon
                        // regex, har 80ms) lamba jawab
                        // atka deta tha. Copy seema-band,
                        // lambai na badle toh paint nahi,
                        // antar lambai ke saath badhta hai.
                        val totalLen = synchronized(streamed) {
                            streamed.length
                        }
                        val now = System.currentTimeMillis()
                        val paintGap = maxOf(
                            80L, minOf(600L, totalLen / 200L)
                        )
                        if (totalLen != lastPaintedLen &&
                            now - lastPaintAt >= paintGap
                        ) {
                            lastPaintAt = now
                            lastPaintedLen = totalLen
                            val snapshot = synchronized(streamed) {
                                if (streamed.length >=
                                    MAX_STREAM_CHARS
                                ) {
                                    streamed.substring(
                                        0, MAX_STREAM_CHARS
                                    ) +
                                        "\n\n(Jawab bahut lamba tha, " +
                                        "yaha kata hua dikh raha hai.)"
                                } else {
                                    streamed.toString()
                                }
                            }
                            runOnUiThread {
                                if (turnJob === ownJob) {
                                    paintBubble(
                                        replyBubble, snapshot,
                                        alreadyClean = true
                                    )
                                }
                            }
                        }
                    }
                }
                }
                paintStatus("")
                if (reply == null) {
                    val partial = synchronized(streamed) {
                        streamed.toString()
                    }
                    paintBubble(
                        replyBubble,
                        if (partial.isBlank()) {
                            "Jawab me bahut der ho gayi, " +
                                "isliye ruk gayi. Dobara " +
                                "bolo, phir try karti hu."
                        } else {
                            partial + "\n\n(Jawab me " +
                                "bahut der ho gayi, isliye " +
                                "yahi ruk gayi.)"
                        },
                        alreadyClean = true
                    )
                    if (partial.isNotBlank()) {
                        attachReplyActions(replyBubble)
                    }
                    if (turnJob === ownJob) addRetryButton()
                } else {
                    paintBubble(
                        replyBubble, reply, alreadyClean = true
                    )
                    attachReplyActions(replyBubble)
                    try {
                        // Boli sirf saamne + tala khula ho
                        // tabhi — peeche pura hua jawab
                        // achanak nahi bolega.
                        if (app.settings.voiceReply &&
                            resumed &&
                            !AppLock.isLocked(this@ChatActivity)
                        ) {
                            VoiceEngine.speak(
                                this@ChatActivity, reply
                            )
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (error: CancellationException) {
                if (turnJob === ownJob) paintStatus("")
                val partial = synchronized(streamed) { streamed.toString() }
                paintBubble(
                    replyBubble,
                    if (partial.isBlank()) "(roka gaya)"
                    else partial + "\n(roka gaya)",
                    alreadyClean = true
                )
                if (partial.isNotBlank()) attachReplyActions(replyBubble)
            } catch (error: Throwable) {
                if (turnJob === ownJob) paintStatus("")
                CrashRecorder.record(this@ChatActivity, "sendCurrentMessage", error)
                paintBubble(replyBubble, errorText(error))
                // Naya turn chal raha ho toh Try again uske
                // sawaal (lastSentText badal chuka) ka ban jata.
                if (turnJob === ownJob) addRetryButton()
            } finally {
                // Sirf apna turn button wapas kare — naya turn
                // chal raha ho toh uska ROKO na mite.
                if (turnJob === currentCoroutineContext()[Job]) {
                    // Finally ke pal job abhi active dikhta hai —
                    // button stop par atka reh jata tha. Agle pal
                    // refresh karo, tab job asal me khatm hoga.
                    sendButton?.post { refreshComposer() }
                }
            }
        }
        refreshComposer()
        return true
    }

    /**
     * "+" menu ChatGPT andaaz me — sirf asal kaam wale item:
     * photo, file, image banana, web search, emoji.
     */
    private fun showPlusMenu() {
        try {
            val items = mutableListOf<Pair<String, () -> Unit>>()
            // Taiyaari chal rahi ho tab bhi hatane ka raasta
            // rahe — warna atki taiyaari bhejna band rakhti thi.
            if (pendingImageBase64 != null || pendingFileText != null ||
                attachmentPreparing
            ) {
                items.add("Remove attachment" to {
                    photoGeneration++
                    fileGeneration++
                    photoPreparing = false
                    filePreparing = false
                    pendingImageBase64 = null
                    pendingFileName = null
                    pendingFileText = null
                    refreshComposer()
                    paintStatus("Attachment removed.")
                })
            }
            items.add(
                (if (pendingImageBase64 != null) "Remove photo"
                else "Add photo") to { pickPhoto() }
            )
            items.add(
                (if (pendingFileText != null) "Remove file"
                else "Add file") to { pickFile() }
            )
            items.add("Create image" to {
                prefillInput("Image banao: ")
            })
            items.add("Search the web" to {
                prefillInput("Web par khojo: ")
            })
            items.add("Emoji" to { showEmojiPicker() })
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                    try {
                        items[which].second()
                    } catch (ignored: Throwable) {
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /** Message dabbe me shuruaat bhar do, aage user likhega. */
    private fun prefillInput(prefix: String) {
        try {
            val old = input.text?.toString().orEmpty()
            if (!old.startsWith(prefix)) {
                input.setText(prefix + old)
            }
            input.setSelection(input.text?.length ?: 0)
            input.requestFocus()
        } catch (ignored: Throwable) {
        }
    }

    private fun pickPhoto() {
        try {
            // Powers screen me Photo band hai toh yaha bhi band.
            if (!AssistantApp.from(this).settings.isPowerEnabled("photo")) {
                addBubble(
                    "The Photos power is off. Turn it on in ⚡ Powers " +
                        "above, then send the photo.",
                    fromUser = false
                )
                return
            }
            if (pendingImageBase64 != null) {
                // Dobara dabao = tasveer hata do.
                photoGeneration++
                pendingImageBase64 = null
                refreshComposer()
                paintStatus("Photo removed.")
                return
            }
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_PHOTO)
        } catch (error: Throwable) {
            addBubble(
                "arre, photo chunne wali screen khuli nahi 🙈 ek baar phir try karo na",
                fromUser = false
            )
        }
    }

    /**
     * Chuni tasveer ko chhota karke (adhiktam 1280 kinara, JPEG)
     * base64 banao — asal badi photo model ko bhejna mehenga aur
     * dheema hai, screenshot ke akshar 1280 par bhi padhe jate hain.
     * Ghumav (EXIF) bhi seedha karo. Har raasta Throwable jaal me.
     */
    private fun preparePhoto(uri: android.net.Uri) {
        val generation = ++photoGeneration
        photoPreparing = true
        paintStatus("Preparing photo…")
        scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) {
                    encodePhoto(uri)
                }
                if (generation != photoGeneration) return@launch
                if (encoded == null) {
                    paintStatus("")
                    addBubble(
                        "Could not read that photo — try another one.",
                        fromUser = false
                    )
                } else {
                    pendingImageBase64 = encoded
                    refreshComposer()
                    paintStatus(
                        "Photo attached — write your question and tap send."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (generation == photoGeneration) {
                    paintStatus("")
                    addBubble(
                        "yeh photo padh nahi payi 🙈 dusri photo bhej kar dekho na",
                        fromUser = false
                    )
                }
            } finally {
                if (generation == photoGeneration) {
                    photoPreparing = false
                }
            }
        }
    }

    private fun encodePhoto(uri: android.net.Uri): String? {
        // Pehle aakar dekho, phir sample karke padho — badi
        // photo poori memory me kabhi nahi aati.
        var decodedOrNull: android.graphics.Bitmap? = null
        var rotation = 0f
        fun exifRotation(stream: java.io.InputStream): Float {
            val exif = android.media.ExifInterface(stream)
            return when (
                exif.getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL
                )
            ) {
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }
        fun rotationFromFreshStream(): Float = try {
            contentResolver.openInputStream(uri)
                ?.use { stream -> exifRotation(stream) } ?: 0f
        } catch (ignored: Throwable) {
            0f
        }
        fun sampleFor(
            bounds: android.graphics.BitmapFactory.Options
        ): Int {
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1280 ||
                bounds.outHeight / (sample * 2) >= 1280
            ) {
                sample *= 2
            }
            return sample
        }
        // Ek hi file descriptor: bounds/decode/EXIF
        // teeno padhai channel rewind karke — pehle
        // har padhai par naya openInputStream khulta
        // tha (provider round-trip x3). Seek na ho
        // (pipe wala provider) toh neeche purana
        // teen-open wala raasta waisa hi chalega.
        // Stream/channel alag se band nahi karte:
        // pfd.use() hi asal fd band karega.
        try {
            contentResolver.openFileDescriptor(uri, "r")
                ?.use { pfd ->
                    val channel = java.io.FileInputStream(
                        pfd.fileDescriptor
                    ).channel
                    val stream = java.nio.channels.Channels
                        .newInputStream(channel)
                    val bounds =
                        android.graphics.BitmapFactory
                            .Options().apply {
                                inJustDecodeBounds = true
                            }
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, bounds)
                    if (bounds.outWidth <= 0 ||
                        bounds.outHeight <= 0
                    ) {
                        return null
                    }
                    val options =
                        android.graphics.BitmapFactory
                            .Options().apply {
                                inSampleSize = sampleFor(bounds)
                            }
                    channel.position(0)
                    decodedOrNull = android.graphics
                        .BitmapFactory.decodeStream(
                            stream, null, options
                        )
                    if (decodedOrNull == null) return null
                    rotation = try {
                        channel.position(0)
                        exifRotation(stream)
                    } catch (ignored: Throwable) {
                        rotationFromFreshStream()
                    }
                }
        } catch (ignored: Exception) {
            // Open/seek fail — decodedOrNull khaali
            // rahe toh purana raasta chalega.
        }
        if (decodedOrNull == null) {
            val bounds = android.graphics.BitmapFactory
                .Options().apply {
                    inJustDecodeBounds = true
                }
            contentResolver.openInputStream(uri)
                ?.use { stream ->
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, bounds)
                } ?: return null
            if (bounds.outWidth <= 0 ||
                bounds.outHeight <= 0
            ) {
                return null
            }
            val options = android.graphics.BitmapFactory
                .Options().apply {
                    inSampleSize = sampleFor(bounds)
                }
            decodedOrNull = contentResolver
                .openInputStream(uri)?.use { stream ->
                    android.graphics.BitmapFactory
                        .decodeStream(stream, null, options)
                } ?: return null
            rotation = rotationFromFreshStream()
        }
        var bitmap = decodedOrNull ?: return null
        try {
            try {
                if (rotation != 0f) {
                    val matrix = android.graphics.Matrix()
                        .apply { postRotate(rotation) }
                    val rotated = android.graphics.Bitmap
                        .createBitmap(
                            bitmap, 0, 0, bitmap.width,
                            bitmap.height, matrix, true
                        )
                    if (rotated !== bitmap) {
                        bitmap.recycle()
                        bitmap = rotated
                    }
                }
            } catch (ignored: Throwable) {
            }
            // Aakhri seema: lamba kinara 1280 se zyada na ho.
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest > 1280) {
                val scale = 1280f / longest
                val scaled = android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }
            var quality = 82
            var bytes: ByteArray
            do {
                val out = java.io.ByteArrayOutputStream()
                bitmap.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG,
                    quality, out
                )
                bytes = out.toByteArray()
                quality -= 18
            } while (bytes.size > 1_500_000 && quality >= 40)
            if (bytes.isEmpty()) return null
            return android.util.Base64.encodeToString(
                bytes, android.util.Base64.NO_WRAP
            )
        } finally {
            try {
                bitmap.recycle()
            } catch (ignored: Throwable) {
            }
        }
    }


    /** Text file chuno — phone ki apni file screen se. */
    private fun pickFile() {
        try {
            if (pendingFileText != null) {
                // Dobara dabao = file hata do.
                fileGeneration++
                pendingFileName = null
                pendingFileText = null
                refreshComposer()
                paintStatus("File removed.")
                return
            }
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_FILE)
        } catch (error: Throwable) {
            addBubble(
                "arre, file chunne wali screen khuli nahi 🙈 ek baar phir try karo na",
                fromUser = false
            )
        }
    }

    /**
     * Chuni file padho — sirf text wali (txt/md/json/csv/log/
     * code aadi). PDF/photo jaisi binary file par imaandar mana:
     * unka text yaha nahi nikalta. Seema: 512 KB padhna,
     * 30,000 akshar bhejna — zyada ho toh kata hua saaf likha
     * jata hai, chup-chaap nahi.
     */
    private fun prepareFile(uri: android.net.Uri) {
        val generation = ++fileGeneration
        filePreparing = true
        paintStatus("Reading file…")
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    readTextFile(uri)
                }
                if (generation != fileGeneration) return@launch
                paintStatus("")
                if (prepared == null) {
                    addBubble(
                        "That file does not look like text — I cannot read " +
                            "PDF or photo text from here. Use the attach " +
                            "button for a photo, or pick a text file " +
                            "(txt, md, json, csv, log, code).",
                        fromUser = false
                    )
                } else {
                    pendingFileName = prepared.first
                    pendingFileText = prepared.second
                    refreshComposer()
                    paintStatus(
                        "File attached (${prepared.first}) — write your " +
                            "question and tap send."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (generation == fileGeneration) {
                    paintStatus("")
                    addBubble(
                        "yeh file padh nahi payi 🙈 ek baar phir try karo na",
                        fromUser = false
                    )
                }
            } finally {
                if (generation == fileGeneration) {
                    filePreparing = false
                }
            }
        }
    }

    /** (naam, content) ya null agar file text wali nahi hai. */
    private fun readTextFile(uri: android.net.Uri): Pair<String, String>? {
        var name = "file"
        try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                        ?.let { name = it.take(80) }
                }
            }
        } catch (ignored: Throwable) {
        }
        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            var total = 0
            while (total <= 512_000) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                total += read
            }
            out.toByteArray()
        } ?: return null
        if (bytes.isEmpty()) return null
        // Binary pehchan: NUL byte ya bahut saare control akshar.
        val probe = bytes.copyOf(minOf(bytes.size, 8192))
        var control = 0
        for (byte in probe) {
            val value = byte.toInt() and 0xFF
            if (value == 0) return null
            if (value < 9 || (value in 14..31)) control++
        }
        if (control > probe.size / 20) return null
        val decoded = String(bytes, Charsets.UTF_8)
        val text = if (decoded.length > 30_000) {
            decoded.take(30_000) +
                "\n\n[File lambi thi — aage ka hissa kata gaya hai.]"
        } else {
            decoded
        }
        if (text.isBlank()) return null
        return name to text
    }

    /** Mic: phone ki apni sunne wali screen; suna hua seedha bhejo. */
    private fun startListening() {
        try {
            if (turnJob?.isActive == true) {
                paintStatus(
                    "Jawab chal raha hai — pehle use rukne do, " +
                        "ya neele button se roko."
                )
                return
            }
            if (micInFlight) return
            micInFlight = true
            WakeWordEngine.pauseMic(this, 300_000L)
            VoiceEngine.stop()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now…")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_SPEECH)
        } catch (error: Throwable) {
            micInFlight = false
            WakeWordEngine.resumeMic(this, 300L)
            addBubble(
                "arre, mic khula nahi 🙈 phone me awaaz pehchanne wala " +
                    "Google app chahiye hota hai. Likh kar bhej do na",
                fromUser = false
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        try {
            // Tala laga ho toh picker/mic natija chhod do
            // (JennaActivity mic wala hi niyam) — PIN
            // khulne par purana natija apne aap nahi
            // chalega.
            if (AppLock.isLocked(this)) {
                if (requestCode == REQUEST_SPEECH) {
                    micInFlight = false
                    WakeWordEngine.resumeMic(this, 700L)
                }
                return
            }
            if (requestCode == REQUEST_PHOTO) {
                if (resultCode == RESULT_OK) {
                    data?.data?.let { uri -> preparePhoto(uri) }
                }
                return
            }
            if (requestCode == REQUEST_FILE) {
                if (resultCode == RESULT_OK) {
                    data?.data?.let { uri -> prepareFile(uri) }
                }
                return
            }
            if (requestCode != REQUEST_SPEECH) return
            micInFlight = false
            WakeWordEngine.resumeMic(this, 700L)
            if (resultCode != RESULT_OK) return
            val heard = data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (heard.isNotEmpty()) {
                // Aadha likha draft mic se na mite — suna hua
                // uske aage jud kar jayega.
                val draft = input.text?.toString()?.trim().orEmpty()
                input.setText(
                    if (draft.isEmpty()) heard else draft + " " + heard
                )
                input.setSelection(input.text.length)
                sendCurrentMessage()
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Thodi der baad status saaf — par beech me nayi khabar
     *  aayi ho toh use purana timer nahi mitayega. */
    private fun clearStatusLater() {
        val generation = statusGeneration
        statusView?.postDelayed({
            if (generation == statusGeneration) paintStatus("")
        }, 1500L)
    }

    private fun paintStatus(status: String) {
        statusGeneration++
        try {
            val view = statusView ?: return
            view.text = status
            view.visibility =
                if (status.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        } catch (ignored: Throwable) {
        }
    }

    // Raw exception bulbule me nahi — wajah-wali saaf
    // line (Jenna chat wala hi jaal). Asal wajah crash
    // record me rehti hai.
    private fun errorText(error: Throwable): String =
        com.radhe.assistant.agent.JennaPersona.errorLine(
            (error.message ?: "") + " " +
                (error.cause?.message ?: "")
        )

    /**
     * Form card (GenUI, user order 2026-12-11): Jenna sawal
     * puche toh chat ke andar saaf card — sawal, gole radio
     * (ek chunna) ya tick checkbox (kai chunna), Submit button.
     * Submit par jawab agent ko milta hai, kaam aage badhta hai.
     */
    suspend fun showAskCard(
        question: String,
        options: List<String>,
        multiSelect: Boolean
    ): String? = withContext(Dispatchers.Main) {
        // Screen peeche ho (Settings/Home) toh card wahi atka
        // rehta tha aur jawab ka intezaar pura samay band
        // rakhta tha — onPause pehle hi nikal chuka hota hai,
        // use band karne wala koi nahi aata tha.
        if (isFinishing || isDestroyed || !resumed ||
            try {
                AppLock.isLocked(this@ChatActivity)
            } catch (ignored: Throwable) {
                true
            }
        ) {
            return@withContext null
        }
        val shownAtMs = android.os.SystemClock.elapsedRealtime()
        val answer = CompletableDeferred<String?>()
        lateinit var cardRef: LinearLayout
        lateinit var submitRef: Button
        var cancelAsk: (() -> Unit)? = null
        var lockWatch: android.os.Handler? = null
        try {
            val card = LinearLayout(this@ChatActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = Theme.card(dpF(18f))
                setPadding(dp(18), dp(16), dp(18), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(6)
                    bottomMargin = dp(6)
                    marginEnd = dp(32)
                }
            }
            card.addView(TextView(this@ChatActivity).apply {
                text = question
                textSize = 18f
                setTextColor(Theme.textPrimary)
            })
            card.addView(TextView(this@ChatActivity).apply {
                text = if (multiSelect) {
                    "Pick one or more"
                } else {
                    "Pick one"
                }
                textSize = 13f
                setTextColor(Theme.textMuted)
                setPadding(0, dp(4), 0, dp(8))
            })
            val picked = BooleanArray(options.size)
            var pickedOne = -1
            val submit = Button(this@ChatActivity).apply {
                text = "Submit"
                isAllCaps = false
                textSize = 17f
                isEnabled = false
                alpha = 0.5f
                setTextColor(Theme.onAccent)
                background = Theme.rounded(Theme.accent, dpF(16f))
                setPadding(dp(16), dp(13), dp(16), dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            val cardDoneRef = booleanArrayOf(false)
            fun refreshSubmit() {
                if (cardDoneRef[0]) return
                val ready = if (multiSelect) {
                    picked.any { it }
                } else {
                    pickedOne >= 0
                }
                submit.isEnabled = ready
                submit.alpha = if (ready) 1f else 0.5f
            }
            if (multiSelect) {
                options.forEachIndexed { index, option ->
                    card.addView(CheckBox(this@ChatActivity).apply {
                        Theme.tintCompound(this)
                        text = option
                        textSize = 17f
                        setTextColor(Theme.textPrimary)
                        setPadding(dp(4), dp(9), dp(4), dp(9))
                        setOnCheckedChangeListener { _, checked ->
                            picked[index] = checked
                            refreshSubmit()
                        }
                    })
                }
            } else {
                val group = RadioGroup(this@ChatActivity).apply {
                    orientation = RadioGroup.VERTICAL
                }
                options.forEachIndexed { index, option ->
                    group.addView(RadioButton(this@ChatActivity).apply {
                        Theme.tintCompound(this)
                        text = option
                        textSize = 17f
                        setTextColor(Theme.textPrimary)
                        setPadding(dp(4), dp(9), dp(4), dp(9))
                        id = index + 1
                    })
                }
                group.setOnCheckedChangeListener { _, checkedId ->
                    pickedOne = checkedId - 1
                    refreshSubmit()
                }
                card.addView(group)
            }
            var cardDone = false
            fun disableCard() {
                cardDone = true
                cardDoneRef[0] = true
                fun walk(view: android.view.View) {
                    view.isEnabled = false
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) {
                            walk(view.getChildAt(i))
                        }
                    }
                }
                walk(card)
            }
            submit.setOnClickListener {
                if (cardDone) return@setOnClickListener
                // Tap-through jaal (ApprovalUi wala):
                // card achanak khule toh neeche ka tap
                // seedha Submit par na pade — pehle
                // 800ms submit nahi lagega, card waisa
                // hi rahega.
                if (android.os.SystemClock.elapsedRealtime() -
                    shownAtMs < 800L
                ) {
                    return@setOnClickListener
                }
                // Tala lag gaya ho toh jawab nahi jayega.
                if (try {
                        AppLock.isLocked(this@ChatActivity)
                    } catch (ignored: Throwable) {
                        true
                    }
                ) {
                    disableCard()
                    submit.text = "Cancelled"
                    answer.complete(null)
                    return@setOnClickListener
                }
                val chosen = if (multiSelect) {
                    options.filterIndexed { i, _ -> picked[i] }
                } else {
                    listOfNotNull(options.getOrNull(pickedOne))
                }
                if (chosen.isEmpty()) return@setOnClickListener
                disableCard()
                submit.text = "Submitted: " + chosen.joinToString(", ")
                answer.complete(chosen.joinToString(", "))
            }
            card.addView(submit)
            val cancel = Button(this@ChatActivity).apply {
                text = "Cancel"
                isAllCaps = false
                textSize = 15f
                setTextColor(Theme.textMuted)
                background = null
                setOnClickListener {
                    if (cardDone) return@setOnClickListener
                    disableCard()
                    submit.text = "Cancelled"
                    answer.complete(null)
                }
            }
            card.addView(cancel)
            cardRef = card
            submitRef = submit
            messagesBox.addView(card)
            // Screen peeche/mare toh onPause/onDestroy isse
            // card band karke jawab na dega — anumati dabbe
            // wala hi niyam (ApprovalUi.detach).
            val cancelCard = {
                if (!cardDone) {
                    disableCard()
                    submit.text = "Cancelled"
                    answer.complete(null)
                }
                Unit
            }
            cancelAsk = cancelCard
            pendingAskCancels.add(cancelCard)
            // Tala lagte hi card band (ApprovalUi
            // dabbe wala hi pahra): screen saamne
            // rehte tala lage toh purana sawaal
            // jawab nahi lega.
            val watchHandler = android.os.Handler(
                android.os.Looper.getMainLooper()
            )
            lockWatch = watchHandler
            lateinit var poll: Runnable
            poll = Runnable {
                try {
                    if (answer.isCompleted) {
                        // Jawab mil gaya, pahra khatm.
                    } else if (!resumed || isFinishing ||
                        isDestroyed ||
                        try {
                            AppLock.isLocked(this@ChatActivity)
                        } catch (ignored: Throwable) {
                            true
                        }
                    ) {
                        cancelCard()
                    } else {
                        watchHandler.postDelayed(poll, 500L)
                    }
                } catch (ignored: Throwable) {
                }
            }
            watchHandler.postDelayed(poll, 500L)
            scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
        } catch (error: Throwable) {
            CrashRecorder.record(this@ChatActivity, "Chat.askCard", error)
            return@withContext null
        }
        try {
            answer.await()
        } catch (error: CancellationException) {
            // Samay khatm ya turn ruka: card band karo, warna
            // baad me Submit dabane par "Submitted" dikhta par
            // jawab kahin jata hi nahi — jhoothi khabar hoti.
            try {
                fun walk(view: android.view.View) {
                    view.isEnabled = false
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) {
                            walk(view.getChildAt(i))
                        }
                    }
                }
                walk(cardRef)
                submitRef.text = "No answer sent (time out)"
            } catch (ignored: Throwable) {
            }
            throw error
        } finally {
            try {
                lockWatch?.removeCallbacksAndMessages(null)
            } catch (ignored: Throwable) {
            }
            cancelAsk?.let { pendingAskCancels.remove(it) }
        }
    }

    /** Jenna ki gol anime photo — header aur bulbule ke saath. */
    private fun jennaAvatar(sizeDp: Int): ImageView =
        ImageView(this).apply {
            try {
                setImageResource(
                    resources.getIdentifier(
                        "jenna_face", "drawable", packageName
                    )
                )
            } catch (ignored: Throwable) {
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: android.view.View,
                    outline: android.graphics.Outline
                ) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            contentDescription = "Jenna"
        }

    /**
     * Chalu baatcheet saada text me Share karo — sirf aakhri
     * 200 message, kul 60k akshar seema. Key/setting kabhi nahi
     * jati; bhejna kahan hai, woh user chooser me tay karta hai.
     */
    private fun shareCurrentChat() {
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val info = withContext(Dispatchers.IO) {
                    app.sessions.currentChatInfo()
                }
                // Sirf user/Jenna ke message share hon — note/
                // tool/system wali kataar "Jenna:" bankar bahar
                // ja sakti thi (history paint bhi unhe chhanta hai).
                val messages = withContext(Dispatchers.IO) {
                    app.sessions.recentMessages(info?.first?.id, 200)
                }.filter { it.role == "user" || it.role == "assistant" }
                if (messages.isEmpty()) {
                    addBubble(
                        "This chat is empty — nothing to share yet.",
                        fromUser = false
                    )
                    return@launch
                }
                val title = info?.first?.title?.ifBlank { null }
                    ?: "Chat with Jenna"
                val body = StringBuilder()
                body.append(title).append("\n\n")
                if ((info?.second ?: 0) > messages.size) {
                    body.append("(last ").append(messages.size)
                        .append(" messages)\n\n")
                }
                for (message in messages) {
                    val who = if (message.role == "user") "You" else "Jenna"
                    body.append(who).append(": ")
                        .append(message.content.trim()).append("\n\n")
                }
                var text = body.toString().trim()
                if (text.length > 60_000) {
                    text = "…\n\n" + text.takeLast(59_990)
                }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                // IO ke beech screen peeche chali gayi
                // ho / tala lag gaya ho toh chooser
                // peeche se nahi khulega — chup-chaap ruk.
                if (!resumed || isFinishing || isDestroyed ||
                    AppLock.isLocked(this@ChatActivity)
                ) {
                    return@launch
                }
                startActivity(Intent.createChooser(send, "Share this chat"))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble(
                    "arre, chat share nahi ho payi 🙈 ek baar phir try karo na",
                    fromUser = false
                )
            }
        }
    }

    /** Chalu baatcheet ki jaankari — naam, ginati, kab shuru hui. */
    private fun showChatInfo() {
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val info = withContext(Dispatchers.IO) {
                    app.sessions.currentChatInfo()
                }
                if (info == null) {
                    addBubble("Chat info is not available.", fromUser = false)
                    return@launch
                }
                val (session, count) = info
                val name = session.title.ifBlank { "(untitled chat)" }
                if (!resumed || isFinishing || isDestroyed ||
                    AppLock.isLocked(this@ChatActivity)
                ) {
                    return@launch
                }
                AlertDialog.Builder(
                    this@ChatActivity,
                    android.R.style.Theme_Material_Dialog_Alert
                )
                    .setTitle("Chat info")
                    .setMessage(
                        "Name: $name\n" +
                            "Messages: $count\n" +
                            "Started: ${dayLabel(session.createdAt)}\n" +
                            "Last message: ${dayLabel(session.updatedAt)}"
                    )
                    .setPositiveButton("Close", null)
                    .show()
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Chalu baatcheet ke message mitao (naam bana rahega).
     * Pakki haan ke baad hi; chalta turn pehle rukta hai taaki
     * aadha jawab mitne ke baad phir na jud jaye.
     */
    private fun confirmClearChat() {
        try {
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Clear this chat?")
                .setMessage(
                    "All messages in this chat will be deleted " +
                        "forever. The chat name will stay."
                )
                .setPositiveButton("Clear") { _, _ ->
                    if (chatSwitching) return@setPositiveButton
                    chatSwitching = true
                    historyGeneration++
                    scope.launch {
                        try {
                            val app = AssistantApp.from(this@ChatActivity)
                            // Turn rukne tak ruko — warna mitne ke
                            // baad aadha jawab wapas jud jata tha.
                            // Join seema-band (JennaActivity
                            // wali 5 second): seema paar ho
                            // toh delete hoga hi nahi aur
                            // imaandar fail dikhega, chat
                            // badalna hamesha ke liye atka
                            // nahi rahega (finally).
                            val joined = withTimeoutOrNull(
                                5_000L
                            ) {
                                turnJob?.cancelAndJoin()
                                true
                            } ?: false
                            val done = if (!joined) {
                                false
                            } else {
                                withContext(Dispatchers.IO) {
                                    app.sessions.clearCurrentChat()
                                }
                            }
                            if (done) {
                                historyGeneration++
                                photoGeneration++
                                fileGeneration++
                                photoPreparing = false
                                filePreparing = false
                                pendingImageBase64 = null
                                pendingFileName = null
                                pendingFileText = null
                                lastSentText = null
                                retryButton = null
                                refreshComposer()
                                // Card screen se ja raha hai —
                                // peeche wale turn ka ask-card
                                // jawab ke intezaar me atka na rahe.
                                cancelPendingAskCards()
                                messagesBox.removeAllViews()
                                resetHistoryPaging()
                                paintStatus("")
                                addBubble(
                                    "Chat cleared. What can I do for you?",
                                    fromUser = false
                                )
                            } else {
                                addBubble(
                                    "Chat could not be cleared.",
                                    fromUser = false
                                )
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            addBubble(
                                "arre, chat saaf nahi ho payi 🙈 ek baar phir try karo na",
                                fromUser = false
                            )
                        } finally {
                            endChatSwitch()
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .showTapGuarded()
        } catch (ignored: Throwable) {
        }
    }

    /** Teen-bindu menu — ek hi chat, new/old wala koi item nahi. */
    private fun showChatMenu() {
        try {
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Jenna")
                .setItems(
                    arrayOf(
                        "Powers", "Settings",
                        "Share this chat", "Chat info",
                        "Clear this chat"
                    )
                ) { _, which ->
                    try {
                        when (which) {
                            0 -> startActivity(
                                Intent(this, PowersActivity::class.java)
                            )
                            1 -> startActivity(
                                Intent(this, SettingsActivity::class.java)
                            )
                            2 -> shareCurrentChat()
                            3 -> showChatInfo()
                            else -> confirmClearChat()
                        }
                    } catch (error: Throwable) {
                        addBubble(
                            "arre, yeh khul nahi paya 🙈 ek baar phir try karo na",
                            fromUser = false
                        )
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /** Emoji button: chuna emoji Message dabbe me jud jata hai. */
    private fun showEmojiPicker() {
        try {
            val emojis = arrayOf(
                "😊", "😄", "😂", "🥰", "😍", "😘", "😉", "😎",
                "🤔", "😅", "🙏", "👍", "❤️", "🔥", "🎉", "😴",
                "😢", "😡", "🤗", "👏", "💯", "✨", "🌙", "☕"
            )
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Emoji")
                .setItems(emojis) { _, which ->
                    try {
                        val at = input.selectionStart
                            .coerceIn(0, input.text?.length ?: 0)
                        input.text?.insert(at, emojis[which])
                    } catch (ignored: Throwable) {
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * "Today" pill chat ke andar sabse upar — pehle yeh screen
     * par chipki rehti thi aur uske neeche kata bulbula neeli
     * patti jaisa lagta tha. Ab baatcheet ke saath ghumti hai.
     */
    private fun addTodayPill() {
        val pill = addDatePill("Today")
        firstPillView = pill
        firstPillLabel = "Today"
    }

    /** Din-pill (Today / Yesterday / taareekh) — [insertAt] ho
     *  toh wahi jagah, warna sabse neeche. */
    private fun addDatePill(
        label: String,
        insertAt: Int = -1
    ): android.view.View? = try {
        val pill = TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Theme.textMuted)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(4)
                bottomMargin = dp(10)
            }
        }
        if (insertAt >= 0) messagesBox.addView(pill, insertAt)
        else messagesBox.addView(pill)
        pill
    } catch (ignored: Throwable) {
        null
    }

    /** Message ke din ka naam — aaj/kal shabd me, baaki taareekh. */
    /**
     * History me kya dikhega: note waisa hi, purana
     * peeche wala kachcha prompt (cron/Telegram aadi)
     * chhota note bankar — user-bulbula kabhi nahi.
     */
    private fun historyShown(
        role: String,
        content: String
    ): Pair<String, String> {
        if (role != "user") return role to content
        val match = Regex(
            "^\\[(Samay wala kaam|Telegram|Discord|Slack)" +
                "(?: se)?:?\\s*([^\\]]*)\\]"
        ).find(content.trim()) ?: return role to content
        val kind = match.groupValues[1]
        val rest = match.groupValues[2].trim()
        val label = if (kind == "Samay wala kaam") {
            "⏰ Samay wala kaam" +
                if (rest.isBlank()) "" else ": " + rest
        } else {
            "📩 " + kind + " se aaya kaam"
        }
        return "note" to label
    }

    private fun dayLabel(atMillis: Long): String = try {
        val cal = java.util.Calendar.getInstance()
        val today = cal.get(java.util.Calendar.DAY_OF_YEAR) to
            cal.get(java.util.Calendar.YEAR)
        cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
        val yesterday = cal.get(java.util.Calendar.DAY_OF_YEAR) to
            cal.get(java.util.Calendar.YEAR)
        cal.timeInMillis = atMillis
        val day = cal.get(java.util.Calendar.DAY_OF_YEAR) to
            cal.get(java.util.Calendar.YEAR)
        when (day) {
            today -> "Today"
            yesterday -> "Yesterday"
            else -> java.text.SimpleDateFormat(
                "d MMM yyyy", java.util.Locale.US
            ).format(java.util.Date(atMillis))
        }
    } catch (ignored: Throwable) {
        "Today"
    }

    private fun resetHistoryPaging() {
        oldestShownId = null
        loadOlderButton = null
        loadingOlder = false
        firstPillView = null
        firstPillLabel = null
    }

    /** Lambi baatcheet me sirf taaza 50 dikhte hain — upar yeh
     *  button purane 50 aur laata hai, jagah wahi rehti hai. */
    private fun showLoadOlderButton() {
        try {
            if (loadOlderButton != null) return
            val button = Button(this).apply {
                text = "Load older messages"
                isAllCaps = false
                textSize = 14f
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(20f))
                setPadding(dp(18), dp(8), dp(18), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(4)
                    bottomMargin = dp(10)
                }
                setOnClickListener { loadOlderMessages() }
            }
            loadOlderButton = button
            messagesBox.addView(button, 0)
        } catch (ignored: Throwable) {
        }
    }

    private fun loadOlderMessages() {
        val beforeId = oldestShownId ?: return
        if (loadingOlder || chatSwitching) return
        loadingOlder = true
        val generation = historyGeneration
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val rows = withContext(Dispatchers.IO) {
                    val sessionId = app.sessions.currentSessionId()
                    app.sessions.olderMessages(sessionId, beforeId, 50)
                }
                if (generation != historyGeneration || chatSwitching) {
                    return@launch
                }
                if (rows.isEmpty()) {
                    loadOlderButton?.let { messagesBox.removeView(it) }
                    loadOlderButton = null
                    return@launch
                }
                oldestShownId = rows.first().id
                // Jagah yaad rakho — purane judne par screen
                // wahi message dikhati rahe, neeche na kude.
                val oldScrollY = scroller.scrollY
                val oldHeight = messagesBox.height
                var insertAt = 1 // button ke theek neeche
                var lastDay: String? = null
                var chunkFirstPill: android.view.View? = null
                var chunkFirstLabel: String? = null
                for (row in rows) {
                    if (row.role != "user" &&
                        row.role != "assistant" &&
                        row.role != "note") {
                        continue
                    }
                    val day = dayLabel(row.createdAt)
                    if (day != lastDay) {
                        val pill = addDatePill(day, insertAt++)
                        if (chunkFirstPill == null) {
                            chunkFirstPill = pill
                            chunkFirstLabel = day
                        }
                        lastDay = day
                    }
                    val shown = historyShown(row.role, row.content)
                    addBubble(
                        shown.second,
                        fromUser = shown.first == "user",
                        atMillis = row.createdAt,
                        forceScroll = false,
                        insertAt = insertAt++,
                        messageId = row.id,
                        showActions = shown.first == "assistant"
                    )
                }
                // Judne wale hisse ka aakhri din wahi ho jo neeche
                // wali pehli pill ka hai toh dohari pill hatao.
                if (lastDay != null && lastDay == firstPillLabel) {
                    firstPillView?.let { messagesBox.removeView(it) }
                }
                if (chunkFirstPill != null) {
                    firstPillView = chunkFirstPill
                    firstPillLabel = chunkFirstLabel
                }
                if (rows.size < 50) {
                    loadOlderButton?.let { messagesBox.removeView(it) }
                    loadOlderButton = null
                }
                messagesBox.post {
                    try {
                        val delta = messagesBox.height - oldHeight
                        if (delta > 0) {
                            scroller.scrollTo(0, oldScrollY + delta)
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                // Purane na aayein toh chat waisi ki waisi.
            } finally {
                loadingOlder = false
            }
        }
    }

    /** User neeche ke paas hai kya — upar purana padh raha ho toh
     *  streaming jawab screen ko neeche kheench kar tang na kare. */
    private fun nearBottom(): Boolean = try {
        val child = scroller.getChildAt(0)
        child == null || scroller.scrollY + scroller.height >=
            child.height - dp(320)
    } catch (ignored: Throwable) {
        true
    }

    private fun scrollDown(force: Boolean) {
        try {
            if (force || nearBottom()) {
                scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Jawab fail ho toh sawaal ke neeche ek-tap "Try again". */
    private fun addRetryButton() {
        try {
            val question = lastSentText ?: return
            val button = Button(this).apply {
                text = "↻  Try again"
                isAllCaps = false
                textSize = 15f
                setTextColor(Theme.textPrimary)
                background = Theme.rounded(Theme.surface, dpF(20f))
                setPadding(dp(18), dp(8), dp(18), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.START
                    topMargin = dp(2)
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    try {
                        if (turnJob?.isActive == true) {
                            paintStatus(
                                "Wait for this reply, then try again."
                            )
                            return@setOnClickListener
                        }
                        messagesBox.removeView(this)
                        if (retryButton === this) retryButton = null
                        sendPreservingDraft(question)
                    } catch (ignored: Throwable) {
                    }
                }
            }
            // Ek hi Try again rahe — purana hatao, warna do
            // button alag-alag sawaal bhejte the.
            retryButton?.let { messagesBox.removeView(it) }
            retryButton = button
            messagesBox.addView(button)
            scrollDown(force = false)
        } catch (ignored: Throwable) {
        }
    }

    /** Bulbula der tak dabao: Copy / Share / Speak / Send again
     *  / Delete (sirf yaad me rakhe message par). */
    private fun showBubbleMenu(
        text: String,
        fromUser: Boolean,
        bubble: TextView? = null,
        messageId: Long? = null
    ) {
        try {
            val plain = text.startsWith("[Tasveer]") ||
                text.startsWith("[File:")
            val base = if (fromUser) {
                arrayOf("Copy", "Share", "Edit and send again")
            } else {
                arrayOf("Copy", "Share", "Speak")
            }
            val items = if (messageId != null) {
                base + "Delete message"
            } else {
                base
            }
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setItems(items) { _, which ->
                    try {
                        when (which) {
                            0 -> {
                                val clipboard = getSystemService(
                                    android.content.ClipboardManager::class.java
                                )
                                clipboard?.setPrimaryClip(
                                    android.content.ClipData
                                        .newPlainText("Jenna", text)
                                )
                                paintStatus("Copied.")
                                clearStatusLater()
                            }
                            1 -> {
                                val share = Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, text)
                                startActivity(
                                    Intent.createChooser(share, "Share")
                                )
                            }
                            3 -> confirmDeleteMessage(bubble, messageId)
                            else -> if (fromUser) {
                                // Tasveer/file wala sawaal dobara
                                // attach ke bina seedha nahi jayega —
                                // dabbe me bhar do, user tay kare.
                                if (!plain) {
                                    appendToInput(text)
                                }
                                input.requestFocus()
                                if (plain) {
                                    paintStatus(
                                        "Attach the photo/file again, " +
                                            "then write your question."
                                    )
                                }
                            } else {
                                if (VoiceEngine.isSpeaking()) {
                                    VoiceEngine.stop()
                                    paintStatus("Voice stopped.")
                                } else {
                                    paintStatus(
                                        VoiceEngine.speak(this, text)
                                    )
                                }
                                clearStatusLater()
                            }
                        }
                    } catch (ignored: Throwable) {
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /** Ek message mitana — pakki haan ke baad, yaad se bhi. */
    private fun confirmDeleteMessage(bubble: TextView?, messageId: Long?) {
        if (messageId == null) return
        try {
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Delete this message?")
                .setMessage("Yeh message chat aur yaad dono se mit jayega.")
                .setPositiveButton("Delete") { _, _ ->
                    scope.launch {
                        try {
                            val app = AssistantApp.from(this@ChatActivity)
                            val ok = withContext(Dispatchers.IO) {
                                app.sessions.deleteMessage(messageId)
                            }
                            if (ok) {
                                val row = bubble?.tag
                                    as? android.view.View
                                if (row != null) {
                                    messagesBox.removeView(row)
                                }
                                paintStatus("Message deleted.")
                                clearStatusLater()
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (ignored: Throwable) {
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .showTapGuarded()
        } catch (ignored: Throwable) {
        }
    }

    private fun paintBubble(
        bubble: TextView?,
        text: String,
        alreadyClean: Boolean = false
    ) {
        try {
            // Mood tag kabhi dikhega nahi — streaming/history
            // dono par jaal. Streaming/antim jawab agent se
            // saaf hokar hi aata hai, waha dobara safai
            // sirf Main thread ka bojh thi.
            bubble?.text = if (alreadyClean) {
                text
            } else {
                JennaPersona.cleanForChat(text)
            }
            scrollDown(force = false)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * ChatGPT andaaz: user ka message dayein gehre neele gol
     * bulbule me; Jenna ka jawab bina dabbe ke saaf text,
     * neeche chhote grey button (copy/like/dislike/awaaz/share).
     * Koi avatar, koi samay, koi tick nahi.
     */
    private fun addBubble(
        text: String,
        fromUser: Boolean,
        atMillis: Long = System.currentTimeMillis(),
        forceScroll: Boolean = fromUser,
        insertAt: Int = -1,
        messageId: Long? = null,
        showActions: Boolean = false
    ): TextView? {
        return try {
            val bubble = TextView(this).apply {
                this.text = if (fromUser) text
                else JennaPersona.cleanForChat(text)
                textSize = 16f
                setOnLongClickListener { view ->
                    showBubbleMenu(
                        (view as TextView).text?.toString().orEmpty(),
                        fromUser,
                        bubble = view,
                        messageId = messageId
                    )
                    true
                }
                setTextColor(Theme.textPrimary)
                setLineSpacing(dpF(3f), 1.25f)
                if (fromUser) {
                    background = Theme.bubble(
                        Theme.userBubble,
                        radiusPx = dpF(24f),
                        fromUser = true
                    )
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.END
                        marginStart = dp(64)
                    }
                } else {
                    setPadding(0, dp(2), 0, dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
            }
            val outer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (fromUser) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = if (fromUser) dp(12) else dp(16)
                    bottomMargin = dp(2)
                }
            }
            outer.addView(bubble)
            if (!fromUser && showActions) {
                outer.addView(replyActionRow(bubble))
            }
            bubble.tag = outer
            if (insertAt >= 0) {
                messagesBox.addView(outer, insertAt)
            } else {
                messagesBox.addView(outer)
                scrollDown(force = forceScroll)
            }
            bubble
        } catch (ignored: Throwable) {
            null
        }
    }

    /** Pura jawab aane par hi copy/like/share wali patti —
     *  aadhe stream ya khabar-bulbule par nahi. */
    private fun attachReplyActions(bubble: TextView?) {
        try {
            val outer = bubble?.tag as? LinearLayout ?: return
            outer.addView(replyActionRow(bubble))
        } catch (ignored: Throwable) {
        }
    }

    /** Jawab ke neeche wale chhote button — sab asal kaam ke.
     *  Like/dislike phone par save hota hai, history me wapas
     *  aane par wahi rang dikhta hai. */
    private fun replyActionRow(bubble: TextView): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        fun currentText(): String =
            bubble.text?.toString().orEmpty()
        row.addView(glyphButton(
            "copy", "Copy", sizeDp = 36, color = Theme.textMuted
        ) {
            val clipboard = getSystemService(
                android.content.ClipboardManager::class.java
            )
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "Jenna", currentText()
                )
            )
            paintStatus("Copied.")
            clearStatusLater()
        })
        // Feedback phone par save: jawab ke text ki pehchan se.
        // History me wahi jawab wapas aaye toh wahi rang dikhega.
        fun feedbackKey(): String {
            val text = currentText()
            return "fb_" + text.length + "_" + text.hashCode()
        }
        fun savedFeedback(): String? = try {
            getSharedPreferences("reply_feedback", MODE_PRIVATE)
                .getString(feedbackKey(), null)
        } catch (ignored: Throwable) {
            null
        }
        fun saveFeedback(value: String?) {
            try {
                val editor = getSharedPreferences(
                    "reply_feedback", MODE_PRIVATE
                ).edit()
                if (value == null) editor.remove(feedbackKey())
                else editor.putString(feedbackKey(), value)
                editor.apply()
            } catch (ignored: Throwable) {
            }
        }
        lateinit var likeBtn: GlyphView
        lateinit var dislikeBtn: GlyphView
        fun paintFeedback() {
            val saved = savedFeedback()
            likeBtn.glyphColor =
                if (saved == "like") Theme.accent else Theme.textMuted
            dislikeBtn.glyphColor =
                if (saved == "dislike") Theme.accent else Theme.textMuted
            likeBtn.contentDescription =
                if (saved == "like") "Good reply (chosen)"
                else "Good reply"
            dislikeBtn.contentDescription =
                if (saved == "dislike") "Bad reply (chosen)"
                else "Bad reply"
            likeBtn.invalidate()
            dislikeBtn.invalidate()
        }
        likeBtn = glyphButton(
            "like", "Good reply", sizeDp = 36, color = Theme.textMuted
        ) {
            val on = savedFeedback() != "like"
            saveFeedback(if (on) "like" else null)
            paintFeedback()
            if (on) {
                paintStatus("Feedback saved on this phone.")
                clearStatusLater()
            }
        }
        dislikeBtn = glyphButton(
            "dislike", "Bad reply", sizeDp = 36, color = Theme.textMuted
        ) {
            val on = savedFeedback() != "dislike"
            saveFeedback(if (on) "dislike" else null)
            paintFeedback()
            if (on) {
                paintStatus("Feedback saved on this phone.")
                clearStatusLater()
            }
        }
        paintFeedback()
        row.addView(likeBtn)
        row.addView(dislikeBtn)
        row.addView(glyphButton(
            "speak", "Read aloud", sizeDp = 36, color = Theme.textMuted
        ) {
            if (VoiceEngine.isSpeaking()) {
                VoiceEngine.stop()
                paintStatus("Voice stopped.")
            } else {
                paintStatus(VoiceEngine.speak(this, currentText()))
            }
            clearStatusLater()
        })
        row.addView(glyphButton(
            "share", "Share", sizeDp = 36, color = Theme.textMuted
        ) {
            val share = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, currentText())
            startActivity(Intent.createChooser(share, "Share"))
        })
        return row
    }

    companion object {
        // JennaActivity wali hi seemaen: message
        // 20k, stream paint 100k, turn 20 minute.
        private const val MAX_MESSAGE_CHARS = 20_000
        private const val MAX_STREAM_CHARS = 100_000
        private const val TURN_TIMEOUT_MS = 20 * 60_000L
        private const val REQUEST_SPEECH = 77
        private const val REQUEST_NOTIFICATIONS = 78
        private const val REQUEST_PHOTO = 79
        private const val REQUEST_FILE = 80
        private const val KEY_DRAFT = "chat_draft"
        const val EXTRA_WAKE_COMMAND = "wake_command"
        const val EXTRA_WAKE_LISTEN = "wake_listen"
        const val EXTRA_PREFILL = "prefill"
        const val EXTRA_OPEN_URL = "open_url"
        const val EXTRA_NEW_CHAT = "new_chat"
        const val EXTRA_OLD_CHATS = "old_chats"
        const val EXTRA_INTERNAL_TOKEN = "internal_token"

        /**
         * JennaActivity bahar ke liye khuli hai (launcher + Share),
         * isliye wake_command jaisa extra koi bhi app bhej sakti
         * hai. Apne andar ke raaste (wake word, widget, Home)
         * yeh rahasya token lagate hain — bina iske command
         * apne aap kabhi nahi bhejti, sirf draft me rehti hai
         * (bhejna user ke haath me), mic bhi nahi khulta.
         *
         * Token app-private prefs me pakka rakha hai, sirf
         * process ki yaad me nahi: widget ka PendingIntent
         * process marne ke baad bhi launcher ke paas rehta
         * hai, aur har-process wala token badal jane se
         * widget ka awaaz button chup-chaap mar jata tha
         * (Jenna khulti, mic nahi). Prefs backup/transfer
         * se bahar hai (backup_rules/data_extraction_rules),
         * dusri app use padh nahi sakti. Purana intent
         * recents se dobara chalne ka jaal alag hai —
         * FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY par wake/
         * share handle hi nahi hota.
         */
        private const val TOKEN_PREFS = "internal_token"
        private const val TOKEN_KEY = "token"

        @Volatile
        private var cachedToken: String? = null

        private fun internalToken(context: Context): String? {
            cachedToken?.let { return it }
            return try {
                synchronized(this) {
                    cachedToken?.let { return it }
                    val prefs = context.applicationContext
                        .getSharedPreferences(
                            TOKEN_PREFS, Context.MODE_PRIVATE
                        )
                    var token = prefs.getString(TOKEN_KEY, null)
                    if (token.isNullOrBlank() ||
                        token.length < 32
                    ) {
                        token = java.util.UUID.randomUUID()
                            .toString()
                        // commit (apply nahi): widget
                        // PendingIntent launcher ko jane se
                        // pehle token disk par pakka ho,
                        // process turant mar jaye toh bhi
                        // wahi token milega.
                        prefs.edit().putString(TOKEN_KEY, token)
                            .commit()
                    }
                    cachedToken = token
                    token
                }
            } catch (ignored: Throwable) {
                null
            }
        }

        fun markInternal(
            context: Context,
            intent: Intent
        ): Intent {
            try {
                internalToken(context)?.let { token ->
                    intent.putExtra(EXTRA_INTERNAL_TOKEN, token)
                }
            } catch (ignored: Throwable) {
            }
            return intent
        }

        fun isInternal(
            context: Context,
            intent: Intent
        ): Boolean = try {
            val given = intent.getStringExtra(EXTRA_INTERNAL_TOKEN)
            val token = internalToken(context)
            given != null && token != null &&
                java.security.MessageDigest.isEqual(
                    given.toByteArray(Charsets.UTF_8),
                    token.toByteArray(Charsets.UTF_8)
                )
        } catch (ignored: Throwable) {
            false
        }
    }
}
