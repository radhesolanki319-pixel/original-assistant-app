package com.radhe.assistant.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.service.AssistantService
import com.radhe.assistant.tools.ApprovalGate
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Anumati dabba — agent ke khatarnak tool se pehle user ki haan/na. */
    private val approvalHandler: suspend (String, String) -> Boolean =
        { title, detail -> askApproval(title, detail) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var turnJob: Job? = null

    /**
     * History paint ki peedhi: naya message / nayi chat / purani
     * chat khulne par badh jati hai. Peeche se aayi purani
     * history uske baad paint nahi hogi — warna wake-word ya
     * turant bheje message ke neeche purane bulbule ulta-seedha
     * jud jate the.
     */
    @Volatile
    private var historyGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            Theme.apply(AssistantApp.from(this).settings.skinId)
        } catch (ignored: Throwable) {
        }
        try {
            buildUi()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "ChatActivity.onCreate", error)
        }
        ApprovalGate.handler = approvalHandler
        showLastCrashIfAny()
        loadHistory()
        try {
            AssistantService.start(this)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "AssistantService.start", error)
        }
        handleWakeIntent(intent)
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
            prefs.edit().putBoolean("notif_asked", true).apply()
            window.decorView.postDelayed({
                try {
                    if (!isFinishing && !isDestroyed) {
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
            if (intent != null) handleWakeIntent(intent)
        } catch (ignored: Throwable) {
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
            val command = intent.getStringExtra(EXTRA_WAKE_COMMAND)
            val listen = intent.getBooleanExtra(EXTRA_WAKE_LISTEN, false)
            if (command == null && !listen) return
            intent.removeExtra(EXTRA_WAKE_COMMAND)
            intent.removeExtra(EXTRA_WAKE_LISTEN)
            if (!command.isNullOrBlank()) {
                input.setText(command)
                sendCurrentMessage()
            } else if (listen) {
                // "Haan, bolo" ki awaaz khatm hone ka chhota viram.
                input.postDelayed({ startListening() }, 900L)
            }
        } catch (ignored: Throwable) {
        }
    }

    override fun onDestroy() {
        if (ApprovalGate.handler === approvalHandler) {
            ApprovalGate.handler = null
        }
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

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 24, 32, 24)
        }
        // Jenna ka chehra — user ki asal reference photo se.
        val avatar = ImageView(this).apply {
            try {
                setImageResource(
                    resources.getIdentifier(
                        "jenna_face", "drawable", packageName
                    )
                )
            } catch (ignored: Throwable) {
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(96, 96).apply {
                marginEnd = 24
            }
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
        val title = TextView(this).apply {
            text = "Jenna"
            textSize = 20f
            setTextColor(Theme.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val settingsButton = Button(this).apply {
            text = "SETTINGS"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface)
            setOnClickListener {
                try {
                    startActivity(Intent(this@ChatActivity, SettingsActivity::class.java))
                } catch (error: Throwable) {
                    addBubble("Settings nahi khuli: ${error.message}", fromUser = false)
                }
            }
        }
        val jobsButton = Button(this).apply {
            text = "JOBS"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface)
            setOnClickListener {
                try {
                    startActivity(Intent(this@ChatActivity, JobsActivity::class.java))
                } catch (error: Throwable) {
                    addBubble("Jobs nahi khula: ${'$'}{error.message}", fromUser = false)
                }
            }
        }
        val boardButton = Button(this).apply {
            text = "BOARD"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface)
            setOnClickListener {
                try {
                    startActivity(Intent(this@ChatActivity, KanbanActivity::class.java))
                } catch (error: Throwable) {
                    addBubble("Board nahi khula: ${error.message}", fromUser = false)
                }
            }
        }
        topBar.addView(avatar)
        topBar.addView(title)
        topBar.addView(boardButton)
        topBar.addView(jobsButton)
        topBar.addView(settingsButton)
        root.addView(topBar)

        val sessionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 0, 32, 12)
        }
        val newChatButton = Button(this).apply {
            text = "NAYI CHAT"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { startNewChat() }
        }
        val oldChatsButton = Button(this).apply {
            text = "PURANI BAATCHEET"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { showOldChats(deleteMode = false) }
        }
        sessionRow.addView(newChatButton)
        sessionRow.addView(oldChatsButton)
        root.addView(sessionRow)

        scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        messagesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        scroller.addView(messagesBox)
        root.addView(scroller)

        statusView = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(40, 4, 40, 0)
            visibility = android.view.View.GONE
        }
        root.addView(statusView)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 24)
        }
        input = EditText(this).apply {
            hint = "Message"
            // Lamba message likhne par dabba badhe, phir ghume.
            isSingleLine = false
            maxLines = 4
            setHintTextColor(Theme.textMuted)
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 28f)
            setPadding(36, 28, 36, 28)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val micButton = Button(this).apply {
            text = "BOLO"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 28f)
            setOnClickListener { startListening() }
        }
        val sendButton = Button(this).apply {
            text = "BHEJO"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.accent, 28f)
            setOnClickListener { sendCurrentMessage() }
        }
        inputRow.addView(input)
        inputRow.addView(micButton)
        inputRow.addView(sendButton)
        root.addView(inputRow)

        setContentView(root)
    }

    private fun showLastCrashIfAny() {
        try {
            val report = CrashRecorder.readAndClear(this) ?: return
            addBubble(
                "Pichli baar app band ho gayi thi. Wajah yeh likhi mili " +
                    "(iska screenshot bhej dena):\n\n" + report.take(2000),
                fromUser = false
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Purani baatcheet dikhao — peeche se, jaal ke saath. */
    private fun loadHistory() {
        val generation = ++historyGeneration
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val rows = withContext(Dispatchers.IO) {
                    val sessionId = app.sessions.currentSessionId()
                    app.sessions.recentMessages(sessionId, 50)
                }
                // Beech me naya message/chat ho gaya toh yeh
                // purani paint chhod do — kram nahi bigdega.
                if (generation != historyGeneration) return@launch
                for (row in rows) {
                    if (row.role == "user" || row.role == "assistant") {
                        addBubble(row.content, fromUser = row.role == "user")
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
                // Itihaas na mile toh khaali chat se shuru karo.
            }
        }
    }

    /** Nayi baatcheet: chalta turn roko, screen saaf, naya session. */
    private fun startNewChat() {
        historyGeneration++
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                turnJob?.cancel()
                withContext(Dispatchers.IO) { app.sessions.newSession() }
                messagesBox.removeAllViews()
                paintStatus("")
                addBubble("Nayi baatcheet shuru. Bolo, kya kaam hai?", fromUser = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Nayi chat nahi bani: ${error.message}", fromUser = false)
            }
        }
    }

    /**
     * Purani baatcheeton ki suchi. Tap = woh baatcheet kholo.
     * Neeche wale button se mitane wala roop khulta hai; mitana
     * hamesha pakki haan ke baad hi hota hai.
     */
    private fun showOldChats(deleteMode: Boolean) {
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val sessions = withContext(Dispatchers.IO) {
                    app.sessions.listSessions(50)
                }
                if (sessions.isEmpty()) {
                    addBubble("Abhi koi purani baatcheet nahi hai.", fromUser = false)
                    return@launch
                }
                val activeId = app.sessions.activeSessionId()
                val labels = sessions.map { session ->
                    val name = session.title.ifBlank { "(bina naam ki baatcheet)" }
                    val mark = if (session.id == activeId) "  ● chalu" else ""
                    name + mark
                }.toTypedArray()
                val builder = AlertDialog.Builder(
                    this@ChatActivity,
                    android.R.style.Theme_Material_Dialog_Alert
                )
                    .setTitle(
                        if (deleteMode) "Kaunsi baatcheet mitau?"
                        else "Purani baatcheet"
                    )
                    .setItems(labels) { _, which ->
                        val chosen = sessions[which]
                        if (deleteMode) {
                            confirmDeleteChat(chosen.id, chosen.title)
                        } else {
                            openChat(chosen.id)
                        }
                    }
                    .setNegativeButton("BAND KARO", null)
                if (!deleteMode) {
                    builder.setNeutralButton("MITANA HAI") { _, _ ->
                        showOldChats(deleteMode = true)
                    }
                }
                builder.show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Purani baatcheet nahi khuli: ${error.message}", fromUser = false)
            }
        }
    }

    /** Chuni baatcheet chalu karo aur uske message dikhao. */
    private fun openChat(sessionId: Long) {
        historyGeneration++
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                turnJob?.cancel()
                val opened = withContext(Dispatchers.IO) {
                    app.sessions.switchTo(sessionId)
                }
                if (!opened) {
                    addBubble("Woh baatcheet nahi mili.", fromUser = false)
                    return@launch
                }
                messagesBox.removeAllViews()
                paintStatus("")
                loadHistory()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Baatcheet nahi khuli: ${error.message}", fromUser = false)
            }
        }
    }

    /** Mitane se pehle pakki haan; chalu wali miti toh screen nayi. */
    private fun confirmDeleteChat(sessionId: Long, title: String) {
        try {
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Baatcheet mitau?")
                .setMessage(
                    "\"${title.ifBlank { "Bina naam ki baatcheet" }}\" " +
                        "aur uske saare message hamesha ke liye mit " +
                        "jayenge. Wapas nahi aayenge."
                )
                .setPositiveButton("HAAN, MITAO") { _, _ ->
                    scope.launch {
                        try {
                            val app = AssistantApp.from(this@ChatActivity)
                            val wasActive =
                                app.sessions.activeSessionId() == sessionId
                            if (wasActive) {
                                turnJob?.cancel()
                            }
                            val done = withContext(Dispatchers.IO) {
                                app.sessions.deleteSession(sessionId)
                            }
                            if (done && wasActive) {
                                messagesBox.removeAllViews()
                                paintStatus("")
                                loadHistory()
                            }
                            addBubble(
                                if (done) "Baatcheet mita di."
                                else "Baatcheet nahi miti.",
                                fromUser = false
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            addBubble(
                                "Baatcheet nahi miti: ${error.message}",
                                fromUser = false
                            )
                        }
                    }
                }
                .setNegativeButton("NAHI", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun sendCurrentMessage() {
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        historyGeneration++
        input.setText("")
        addBubble(text, fromUser = true)

        val app = AssistantApp.from(this)
        // Naya message chat ke purane turn ko rok deta hai.
        // Global cancel nahi — peeche ka cron/Telegram turn
        // isse nahi marega; naya turn mutex par intezaar karega.
        turnJob?.cancel()

        val replyBubble = addBubble("…", fromUser = false)
        // Cold-start par server jagte ek minute lag sakta hai —
        // pehle se batao, warna user dobara bhej kar turn rok deta hai.
        paintStatus("Soch rahi hu… server jag raha ho toh ek minute lag sakta hai")
        val streamed = StringBuilder()
        var firstPieceSeen = false
        var lastPaintAt = 0L

        turnJob = scope.launch {
            try {
                val reply = withContext(Dispatchers.IO) {
                    app.agent.reply(
                        text,
                        onStatus = { status ->
                            runOnUiThread { paintStatus(status) }
                        }
                    ) { piece ->
                        if (!firstPieceSeen) {
                            firstPieceSeen = true
                            runOnUiThread { paintStatus("") }
                        }
                        synchronized(streamed) { streamed.append(piece) }
                        val now = System.currentTimeMillis()
                        if (now - lastPaintAt >= 80) {
                            lastPaintAt = now
                            val snapshot = synchronized(streamed) { streamed.toString() }
                            runOnUiThread { paintBubble(replyBubble, snapshot) }
                        }
                    }
                }
                paintStatus("")
                paintBubble(replyBubble, reply)
                try {
                    if (app.settings.voiceReply) {
                        VoiceEngine.speak(this@ChatActivity, reply)
                    }
                } catch (ignored: Throwable) {
                }
            } catch (error: CancellationException) {
                paintStatus("")
                val partial = synchronized(streamed) { streamed.toString() }
                paintBubble(
                    replyBubble,
                    if (partial.isBlank()) "(roka gaya)" else partial + "\n(roka gaya)"
                )
            } catch (error: Throwable) {
                paintStatus("")
                CrashRecorder.record(this@ChatActivity, "sendCurrentMessage", error)
                paintBubble(replyBubble, errorText(error))
            }
        }
    }


    /** Mic: phone ki apni sunne wali screen; suna hua seedha bhejo. */
    private fun startListening() {
        try {
            WakeWordEngine.pauseFor(30_000L)
            VoiceEngine.stop()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolo, sun rahi hu…")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_SPEECH)
        } catch (error: Throwable) {
            addBubble(
                "Mic nahi khula — phone me awaaz pehchan (Google app) " +
                    "chahiye. Wajah: ${error.message}",
                fromUser = false
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        try {
            if (requestCode != REQUEST_SPEECH || resultCode != RESULT_OK) return
            val heard = data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (heard.isNotEmpty()) {
                input.setText(heard)
                sendCurrentMessage()
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun paintStatus(status: String) {
        try {
            val view = statusView ?: return
            view.text = status
            view.visibility =
                if (status.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Anumati dabba dikhao aur user ke jawab ka intezaar karo.
     * Turn ruke (naya message) toh dabba band, jawab na.
     * Dabba band karna bhi na hi hai — chuppi haan kabhi nahi.
     */
    private suspend fun askApproval(title: String, detail: String): Boolean =
        withContext(Dispatchers.Main) {
            val answer = CompletableDeferred<Boolean>()
            val dialog = AlertDialog.Builder(
                this@ChatActivity,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle(title)
                .setMessage(detail)
                .setPositiveButton("HAAN, KARO") { _, _ -> answer.complete(true) }
                .setNegativeButton("NAHI") { _, _ -> answer.complete(false) }
                .setOnCancelListener { answer.complete(false) }
                .create()
            try {
                dialog.show()
                answer.await()
            } finally {
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (ignored: Throwable) {
                }
            }
        }

    private fun errorText(error: Throwable): String = buildString {
        append("Jawab nahi aaya — galti: ")
        append(error.javaClass.simpleName)
        append(": ").append(error.message ?: "")
        error.cause?.let { cause ->
            append("\nCaused by: ")
            append(cause.javaClass.simpleName)
            append(": ").append(cause.message ?: "")
        }
    }

    private fun paintBubble(bubble: TextView?, text: String) {
        try {
            bubble?.text = text
            scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
        } catch (ignored: Throwable) {
        }
    }

    private fun addBubble(text: String, fromUser: Boolean): TextView? {
        return try {
            val bubble = TextView(this).apply {
                this.text = text
                textSize = 16f
                // Der tak dabao toh bulbula copy — galti ki
                // wajah ya jawab aage bhejne ke kaam aayega.
                setOnLongClickListener { view ->
                    try {
                        val clipboard = getSystemService(
                            android.content.ClipboardManager::class.java
                        )
                        clipboard?.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "Jenna", (view as TextView).text
                            )
                        )
                        paintStatus("Copy ho gaya.")
                        view.postDelayed({ paintStatus("") }, 1500L)
                    } catch (ignored: Throwable) {
                    }
                    true
                }
                setTextColor(Theme.textPrimary)
                background = Theme.bubble(
                    if (fromUser) Theme.userBubble else Theme.agentBubble
                )
                setPadding(36, 24, 36, 24)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = if (fromUser) Gravity.END else Gravity.START
                    topMargin = 10
                    bottomMargin = 10
                    if (fromUser) marginStart = 120 else marginEnd = 120
                }
            }
            messagesBox.addView(bubble)
            scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
            bubble
        } catch (ignored: Throwable) {
            null
        }
    }

    companion object {
        private const val REQUEST_SPEECH = 77
        private const val REQUEST_NOTIFICATIONS = 78
        const val EXTRA_WAKE_COMMAND = "wake_command"
        const val EXTRA_WAKE_LISTEN = "wake_listen"
    }
}
