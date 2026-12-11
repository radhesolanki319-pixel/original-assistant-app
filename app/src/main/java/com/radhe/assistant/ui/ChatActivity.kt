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
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.radhe.assistant.AssistantApp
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
    private var sendButton: Button? = null
    private var photoButton: Button? = null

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var turnJob: Job? = null

    /**
     * Chat badalna (nayi/purani/copy/clear/mitana) chal raha hai.
     * Us beech bheja message purani chat me save hokar screen
     * saaf hone par kho sakta tha — isliye bhejna chat badalne
     * ke baad apne aap hota hai, sahi chat me. Sirf Main thread.
     */
    private var chatSwitching = false
    private var sendAfterSwitch = false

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

    /**
     * History paint ki peedhi: naya message / nayi chat / purani
     * chat khulne par badh jati hai. Peeche se aayi purani
     * history uske baad paint nahi hogi — warna wake-word ya
     * turant bheje message ke neeche purane bulbule ulta-seedha
     * jud jate the.
     */
    @Volatile
    private var historyGeneration = 0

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
        showLastCrashIfAny()
        loadHistory()
        try {
            AssistantService.start(this)
        } catch (error: Throwable) {
            CrashRecorder.record(this, "AssistantService.start", error)
        }
        handleShareIntent(intent)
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
            if (intent != null) { handleShareIntent(intent); handleWakeIntent(intent) }
        } catch (ignored: Throwable) {
        }
    }

    /** Shortcut/widget extras kabhi string "true" bankar aate hain. */
    private fun boolExtra(intent: Intent, name: String): Boolean =
        intent.getBooleanExtra(name, false) ||
            intent.getStringExtra(name) == "true"

    /**
     * Dusri app se Share: text Message dabbe me taiyaar (bhejna
     * user ke haath me — apne aap kabhi nahi), photo attach ho
     * jati hai. Extra saaf, taaki ghumne par dohra na ho.
     */
    private fun handleShareIntent(intent: Intent?) {
        try {
            if (intent == null) return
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
                    addBubble(
                        "The Photos power is off. Turn it on in " +
                            "Powers, then share the photo again.",
                        fromUser = false
                    )
                    return
                }
                if (caption.isNotEmpty()) {
                    input.setText(caption)
                    input.setSelection(input.text.length)
                }
                preparePhoto(stream)
                return
            }
            if (caption.isNotEmpty()) {
                input.setText(caption)
                input.setSelection(input.text.length)
                input.requestFocus()
                paintStatus("Shared text is ready — tap send.")
            }
        } catch (error: Throwable) {
            try {
                addBubble(
                    "Shared item could not open: ${error.message}",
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
            val command = intent.getStringExtra(EXTRA_WAKE_COMMAND)
            val listen = boolExtra(intent, EXTRA_WAKE_LISTEN)
            val prefill = intent.getStringExtra(EXTRA_PREFILL)
            val newChat = boolExtra(intent, EXTRA_NEW_CHAT)
            val oldChats = boolExtra(intent, EXTRA_OLD_CHATS)
            if (command == null && !listen && prefill.isNullOrBlank() &&
                !newChat && !oldChats
            ) return
            intent.removeExtra(EXTRA_NEW_CHAT)
            intent.removeExtra(EXTRA_OLD_CHATS)
            if (newChat) {
                startNewChat()
                return
            }
            if (oldChats) {
                showOldChats(deleteMode = false)
                return
            }
            intent.removeExtra(EXTRA_WAKE_COMMAND)
            intent.removeExtra(EXTRA_WAKE_LISTEN)
            intent.removeExtra(EXTRA_PREFILL)
            if (!prefill.isNullOrBlank() && command.isNullOrBlank()) {
                input.setText(prefill)
                input.setSelection(input.text.length)
                input.requestFocus()
                return
            }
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

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    override fun onDestroy() {
        approvalUi.detach()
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

        // Design (user photo 2026-12-11, full dark black):
        // gol avatar, Jenna + green Online, dahine call wala
        // nishaan (awaaz se baat) aur teen-bindu menu.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        fun roundButton(
            glyph: String,
            desc: String,
            action: () -> Unit
        ) = Button(this).apply {
            text = glyph
            textSize = 19f
            contentDescription = desc
            setTextColor(Theme.textPrimary)
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginStart = dp(2)
            }
            setOnClickListener {
                try {
                    action()
                } catch (error: Throwable) {
                    addBubble("$desc could not open: ${error.message}", fromUser = false)
                }
            }
        }
        // Jenna ka chehra — hamari anime wali photo hi.
        val avatar = jennaAvatar(46).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        titleBox.addView(TextView(this).apply {
            text = "Jenna"
            textSize = 19f
            setTextColor(Theme.textPrimary)
        })
        titleBox.addView(TextView(this).apply {
            // Hara bindu asal hara, "Online" halka — saaf header.
            val online = android.text.SpannableString("● Online")
            online.setSpan(
                android.text.style.ForegroundColorSpan(
                    android.graphics.Color.parseColor("#3DDC84")
                ),
                0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            text = online
            textSize = 13f
            setTextColor(Theme.textMuted)
        })
        topBar.addView(avatar)
        topBar.addView(titleBox)
        // Call wala nishaan: awaaz se baat shuru (mic khulta hai,
        // suna hua seedha Jenna ko jata hai).
        topBar.addView(roundButton("📞", "Voice call") {
            startListening()
        })
        topBar.addView(roundButton("⋮", "Menu") {
            showChatMenu()
        })
        root.addView(topBar)
        // Header ke neeche halki si lakeer — screen saaf bante.
        root.addView(android.view.View(this).apply {
            setBackgroundColor(Theme.surface)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            )
        })

        scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            // Ghumne wali patti bulbule ke upar neeli lakeer
            // jaisi lagti thi — band rakho.
            isVerticalScrollBarEnabled = false
        }
        messagesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        scroller.addView(messagesBox)
        addTodayPill()
        root.addView(scroller)

        statusView = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(dp(20), dp(2), dp(20), 0)
            visibility = android.view.View.GONE
        }
        root.addView(statusView)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        input = EditText(this).apply {
            hint = "Type a message..."
            textSize = 16f
            // Lamba message likhne par dabba badhe, phir ghume.
            isSingleLine = false
            maxLines = 4
            setHintTextColor(Theme.textMuted)
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, dpF(28f))
            setPadding(dp(18), dp(13), dp(18), dp(13))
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
            }
        })
        // Design photo jaisa: emoji | dabba | pin | send.
        val emojiButton = Button(this).apply {
            text = "😊"
            textSize = 20f
            contentDescription = "Emoji"
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { showEmojiPicker() }
        }
        val photoBtn = Button(this).apply {
            text = "📎"
            textSize = 19f
            contentDescription = "Attach photo or file"
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginStart = dp(2)
            }
            setOnClickListener { pickAttachment() }
        }
        photoButton = photoBtn
        val sendBtn = Button(this).apply {
            text = "➤"
            textSize = 20f
            contentDescription = "Send"
            // Safed gol send, kala nishaan — full black andaaz.
            setTextColor(Theme.onAccent)
            background = Theme.circle(Theme.sendBlue)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                // Jawab chal raha ho toh yahi button ROKO hai.
                val running = turnJob
                if (running != null && running.isActive) {
                    // Bhejne ke turant baad ka dusra tap aksar
                    // galti wala double-tap hota hai — jawab
                    // rokne ka asal tap ek pal baad bhi chalega.
                    if (System.currentTimeMillis() - lastSendAtMillis >= 700L) {
                        running.cancel()
                    }
                } else {
                    sendCurrentMessage()
                }
            }
        }
        sendButton = sendBtn
        inputRow.addView(emojiButton)
        inputRow.addView(input)
        inputRow.addView(photoBtn)
        inputRow.addView(sendBtn)
        root.addView(inputRow)
        root.addView(NavBar.bar(this, "chat"))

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
            if (generation != historyGeneration) return
            // Shuru wali "Today" pill hatao — asal din-pill
            // har din ke pehle message ke upar lagegi.
            firstPillView?.let { messagesBox.removeView(it) }
            firstPillView = null
            firstPillLabel = null
            oldestShownId = rows.firstOrNull()?.id
            var lastDay: String? = null
            for (row in rows) {
                if (row.role == "user" || row.role == "assistant") {
                    val day = dayLabel(row.createdAt)
                    if (day != lastDay) {
                        val pill = addDatePill(day)
                        if (firstPillView == null) {
                            firstPillView = pill
                            firstPillLabel = day
                        }
                        lastDay = day
                    }
                    addBubble(row.content, fromUser = row.role == "user", atMillis = row.createdAt, forceScroll = true, messageId = row.id)
                }
            }
            if (rows.size >= 50) showLoadOlderButton()
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            // Itihaas na mile toh khaali chat se shuru karo.
        }
    }

    /** Nayi baatcheet: chalta turn roko, screen saaf, naya session. */
    private fun startNewChat() {
        if (chatSwitching) return
        chatSwitching = true
        historyGeneration++
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                // Sirf cancel kaafi nahi — turn asal me rukne tak
                // ruko, warna aadha jawab nayi chat me jud sakta hai.
                turnJob?.cancelAndJoin()
                withContext(Dispatchers.IO) { app.sessions.newSession() }
                messagesBox.removeAllViews()
                resetHistoryPaging()
                addTodayPill()
                paintStatus("")
                addBubble("New chat started. What can I do for you?", fromUser = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("New chat could not start: ${error.message}", fromUser = false)
            } finally {
                endChatSwitch()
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
                    addBubble("No old chats yet.", fromUser = false)
                    return@launch
                }
                val counts = withContext(Dispatchers.IO) {
                    app.sessions.messageCounts(sessions.map { it.id })
                }
                val activeId = app.sessions.activeSessionId()
                val labels = sessions.map { session ->
                    val name = session.title.ifBlank { "(untitled chat)" }
                    val mark = if (session.id == activeId) "  ● current" else ""
                    val count = counts[session.id] ?: 0
                    val countLabel = if (count == 1) {
                        "1 message"
                    } else {
                        "$count messages"
                    }
                    name + mark + "\n" + dayLabel(session.updatedAt) +
                        " • " + countLabel
                }.toTypedArray()
                val builder = AlertDialog.Builder(
                    this@ChatActivity,
                    android.R.style.Theme_Material_Dialog_Alert
                )
                    .setTitle(
                        if (deleteMode) "Delete which chat?"
                        else "Old chats"
                    )
                    .setItems(labels) { _, which ->
                        val chosen = sessions[which]
                        if (deleteMode) {
                            confirmDeleteChat(chosen.id, chosen.title)
                        } else {
                            openChat(chosen.id)
                        }
                    }
                    .setNegativeButton("Close", null)
                if (!deleteMode) {
                    builder.setNeutralButton("Delete") { _, _ ->
                        showOldChats(deleteMode = true)
                    }
                    builder.setPositiveButton("Search") { _, _ ->
                        askSearchChats()
                    }
                }
                builder.show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Old chats could not open: ${error.message}", fromUser = false)
            }
        }
    }

    /** Khoj ka shabd maango, phir saari baatcheeton me dhoondo. */
    private fun askSearchChats() {
        try {
            val field = EditText(this).apply {
                hint = "Search chats"
                setTextColor(Theme.textPrimary)
                setHintTextColor(Theme.textMuted)
            }
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Search chats")
                .setView(field)
                .setPositiveButton("Search") { _, _ ->
                    val query = field.text?.toString()?.trim().orEmpty()
                    if (query.isNotEmpty()) searchChats(query)
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Naam + message dono me khoj (FTS5 ho toh usse, warna LIKE —
     * SessionStore sambhalta hai). Natija tap karne par woh
     * baatcheet khulti hai.
     */
    private fun searchChats(query: String) {
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val (sessions, hits) = withContext(Dispatchers.IO) {
                    app.sessions.listSessions(100) to
                        app.sessions.search(query, 30)
                }
                val byId = sessions.associateBy { it.id }
                // Ek baatcheet ek hi baar, pehla mila tukda saath.
                val found = LinkedHashMap<Long, String>()
                for (session in sessions) {
                    if (session.title.contains(query, ignoreCase = true)) {
                        found[session.id] = session.title
                    }
                }
                for (hit in hits) {
                    if (hit.sessionId !in found) {
                        val title = byId[hit.sessionId]?.title
                            ?.ifBlank { null }
                        // Tukda mile hue shabd ke aas-paas ka —
                        // message ke shuru ka nahi, warna khoja
                        // shabd dikhai hi nahi deta tha.
                        val flat = hit.content
                            .replace(Regex("\\s+"), " ")
                        val at = flat.indexOf(query, ignoreCase = true)
                        val start = if (at < 0) 0 else maxOf(0, at - 25)
                        val end = minOf(flat.length, start + 80)
                        val snippet = (if (start > 0) "…" else "") +
                            flat.substring(start, end) +
                            (if (end < flat.length) "…" else "")
                        found[hit.sessionId] =
                            (title ?: "(untitled chat)") +
                            "\n$snippet"
                    }
                }
                if (found.isEmpty()) {
                    addBubble(
                        "No chat found for \"$query\".",
                        fromUser = false
                    )
                    return@launch
                }
                val ids = found.keys.toList()
                val labels = found.values.toTypedArray()
                AlertDialog.Builder(
                    this@ChatActivity,
                    android.R.style.Theme_Material_Dialog_Alert
                )
                    .setTitle("\"$query\" — ${ids.size} chats found")
                    .setItems(labels) { _, which -> openChat(ids[which]) }
                    .setNegativeButton("Close", null)
                    .show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Search failed: ${error.message}", fromUser = false)
            }
        }
    }

    /** Chuni baatcheet chalu karo aur uske message dikhao. */
    private fun openChat(sessionId: Long) {
        if (chatSwitching) return
        chatSwitching = true
        historyGeneration++
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                turnJob?.cancelAndJoin()
                val opened = withContext(Dispatchers.IO) {
                    app.sessions.switchTo(sessionId)
                }
                if (!opened) {
                    addBubble("That chat was not found.", fromUser = false)
                    return@launch
                }
                messagesBox.removeAllViews()
                resetHistoryPaging()
                addTodayPill()
                paintStatus("")
                loadHistoryNow()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble("Chat could not open: ${error.message}", fromUser = false)
            } finally {
                endChatSwitch()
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
                .setTitle("Delete this chat?")
                .setMessage(
                    "\"${title.ifBlank { "Untitled chat" }}\" and all its " +
                        "messages will be deleted forever."
                )
                .setPositiveButton("Delete") { _, _ ->
                    if (chatSwitching) return@setPositiveButton
                    chatSwitching = true
                    scope.launch {
                        try {
                            val app = AssistantApp.from(this@ChatActivity)
                            val wasActive =
                                app.sessions.activeSessionId() == sessionId
                            if (wasActive) {
                                turnJob?.cancelAndJoin()
                            }
                            val done = withContext(Dispatchers.IO) {
                                app.sessions.deleteSession(sessionId)
                            }
                            if (done && wasActive) {
                                messagesBox.removeAllViews()
                                resetHistoryPaging()
                                addTodayPill()
                                paintStatus("")
                                loadHistoryNow()
                            }
                            addBubble(
                                if (done) "Chat deleted."
                                else "Chat could not be deleted.",
                                fromUser = false
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            addBubble(
                                "Chat could not be deleted: ${error.message}",
                                fromUser = false
                            )
                        } finally {
                            endChatSwitch()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun sendCurrentMessage() {
        if (chatSwitching) {
            // Message dabbe me waisa hi rehta hai; chat badalte
            // hi apne aap sahi chat me bhej diya jayega.
            sendAfterSwitch = true
            paintStatus("Ek pal, chat badal rahi hai… message uske baad jayega")
            return
        }
        val typed = input.text?.toString()?.trim().orEmpty()
        val image = pendingImageBase64
        val fileName = pendingFileName
        val fileText = pendingFileText
        if (typed.isEmpty() && image == null && fileText == null) return
        lastSendAtMillis = System.currentTimeMillis()
        val text = when {
            typed.isNotEmpty() -> typed
            fileText != null -> "Is file ko padho aur batao isme kya hai."
            else -> "Is tasveer ko dekho aur batao isme kya hai."
        }
        historyGeneration++
        input.setText("")
        pendingImageBase64 = null
        pendingFileName = null
        pendingFileText = null
        photoButton?.text = "📎"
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

        sendButton?.text = "■"
        turnJob = scope.launch {
            try {
                val reply = withContext(Dispatchers.IO) {
                    app.agent.reply(
                        text,
                        onStatus = { status ->
                            runOnUiThread { paintStatus(status) }
                        },
                        imageBase64 = image,
                        attachmentName = fileName,
                        attachmentText = fileText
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
                addRetryButton()
            } finally {
                // Sirf apna turn button wapas kare — naya turn
                // chal raha ho toh uska ROKO na mite.
                if (turnJob === currentCoroutineContext()[Job]) {
                    sendButton?.text = "➤"
                }
            }
        }
    }

    /** Tasveer chuno — phone ki apni gallery screen se. */
    /** Attach button: photo ya text file — chat screen par sirf ek gol button. */
    private fun pickAttachment() {
        try {
            if (pendingImageBase64 != null || pendingFileText != null) {
                pendingImageBase64 = null
                pendingFileName = null
                pendingFileText = null
                photoButton?.text = "📎"
                paintStatus("Attachment removed.")
                return
            }
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Attach")
                .setItems(arrayOf("Photo", "Text file")) { _, which ->
                    if (which == 0) pickPhoto() else pickFile()
                }
                .setNegativeButton("Cancel", null)
                .show()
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
                pendingImageBase64 = null
                photoButton?.text = "📎"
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
                "Photo picker could not open: ${error.message}",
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
        paintStatus("Preparing photo…")
        scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) {
                    encodePhoto(uri)
                }
                if (encoded == null) {
                    paintStatus("")
                    addBubble(
                        "Could not read that photo — try another one.",
                        fromUser = false
                    )
                } else {
                    pendingImageBase64 = encoded
                    photoButton?.text = "✓"
                    paintStatus(
                        "Photo attached — write your question and tap send."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                paintStatus("")
                addBubble(
                    "Photo could not be prepared: ${error.message}",
                    fromUser = false
                )
            }
        }
    }

    private fun encodePhoto(uri: android.net.Uri): String? {
        // Pehle aakar dekho, phir sample karke padho — badi
        // photo poori memory me kabhi nahi aati.
        val bounds = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        contentResolver.openInputStream(uri)?.use { stream ->
            android.graphics.BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 1280 ||
            bounds.outHeight / (sample * 2) >= 1280
        ) {
            sample *= 2
        }
        val options = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample
        }
        var bitmap = contentResolver.openInputStream(uri)?.use { stream ->
            android.graphics.BitmapFactory.decodeStream(stream, null, options)
        } ?: return null
        try {
            // EXIF ghumav seedha karo (camera photo tedhi na jaye).
            try {
                val rotation = contentResolver.openInputStream(uri)
                    ?.use { stream ->
                        val exif = android.media.ExifInterface(stream)
                        when (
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
                    } ?: 0f
                if (rotation != 0f) {
                    val matrix = android.graphics.Matrix().apply {
                        postRotate(rotation)
                    }
                    val rotated = android.graphics.Bitmap.createBitmap(
                        bitmap, 0, 0, bitmap.width, bitmap.height,
                        matrix, true
                    )
                    if (rotated !== bitmap) {
                        bitmap.recycle()
                        bitmap = rotated
                    }
                }
            } catch (ignored: Throwable) {
                // Ghumav na mile toh tasveer jaisi hai waisi jayegi.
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
                pendingFileName = null
                pendingFileText = null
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
                "File picker could not open: ${error.message}",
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
        paintStatus("Reading file…")
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    readTextFile(uri)
                }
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
                    photoButton?.text = "✓"
                    paintStatus(
                        "File attached (${prepared.first}) — write your " +
                            "question and tap send."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                paintStatus("")
                addBubble(
                    "File could not be read: ${error.message}",
                    fromUser = false
                )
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
            WakeWordEngine.pauseFor(30_000L)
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
            addBubble(
                "Mic could not open — speech recognition (Google app) " +
                    "is needed. Reason: ${error.message}",
                fromUser = false
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        try {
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

    private fun errorText(error: Throwable): String = buildString {
        append("No reply — error: ")
        append(error.javaClass.simpleName)
        append(": ").append(error.message ?: "")
        error.cause?.let { cause ->
            append("\nCaused by: ")
            append(cause.javaClass.simpleName)
            append(": ").append(cause.message ?: "")
        }
    }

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
        if (isFinishing || isDestroyed) return@withContext null
        val answer = CompletableDeferred<String?>()
        lateinit var cardRef: LinearLayout
        lateinit var submitRef: Button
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
            fun refreshSubmit() {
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
            submit.setOnClickListener {
                val chosen = if (multiSelect) {
                    options.filterIndexed { i, _ -> picked[i] }
                } else {
                    listOfNotNull(options.getOrNull(pickedOne))
                }
                if (chosen.isEmpty()) return@setOnClickListener
                for (i in 0 until card.childCount) {
                    card.getChildAt(i).isEnabled = false
                }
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
                    for (i in 0 until card.childCount) {
                        card.getChildAt(i).isEnabled = false
                    }
                    submit.text = "Cancelled"
                    answer.complete(null)
                }
            }
            card.addView(cancel)
            cardRef = card
            submitRef = submit
            messagesBox.addView(card)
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
                for (i in 0 until cardRef.childCount) {
                    cardRef.getChildAt(i).isEnabled = false
                }
                submitRef.text = "No answer sent (time out)"
            } catch (ignored: Throwable) {
            }
            throw error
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

    /** Chalu baatcheet ka naam badlo — purana naam bhara milega. */
    private fun askRenameChat() {
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val current = withContext(Dispatchers.IO) {
                    app.sessions.currentSession()
                }
                val field = EditText(this@ChatActivity).apply {
                    hint = "Chat name"
                    setText(current?.title.orEmpty())
                    setSelection(text?.length ?: 0)
                    setTextColor(Theme.textPrimary)
                    setHintTextColor(Theme.textMuted)
                }
                AlertDialog.Builder(
                    this@ChatActivity,
                    android.R.style.Theme_Material_Dialog_Alert
                )
                    .setTitle("Rename this chat")
                    .setView(field)
                    .setPositiveButton("Save") { _, _ ->
                        val name = field.text?.toString().orEmpty()
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    app.sessions.renameCurrentSession(name)
                                }
                                paintStatus(
                                    if (ok) "Chat name saved."
                                    else "Name khaali hai, kuch likho."
                                )
                                statusView?.postDelayed(
                                    { paintStatus("") }, 2000L
                                )
                            } catch (error: CancellationException) {
                                throw error
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } catch (error: CancellationException) {
                throw error
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Chalu baatcheet ki copy banao aur copy kholo — asal
     * baatcheet waisi ki waisi rehti hai. Chalta turn pehle
     * rukta hai taaki aadha jawab copy me na ghuse.
     */
    private fun duplicateCurrentChat() {
        if (chatSwitching) return
        chatSwitching = true
        historyGeneration++
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                // Turn rukne tak ruko — aadha jawab copy me na ghuse
                // aur copy ke baad asal chat me bhi na jude.
                turnJob?.cancelAndJoin()
                val newId = withContext(Dispatchers.IO) {
                    app.sessions.duplicateCurrentChat()
                }
                if (newId == null) {
                    addBubble(
                        "This chat is empty — nothing to copy yet.",
                        fromUser = false
                    )
                    return@launch
                }
                messagesBox.removeAllViews()
                resetHistoryPaging()
                addTodayPill()
                paintStatus("Chat copy ban gayi — yeh copy khuli hai.")
                statusView?.postDelayed({ paintStatus("") }, 3000L)
                loadHistoryNow()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble(
                    "Chat copy could not be made: ${error.message}",
                    fromUser = false
                )
            } finally {
                endChatSwitch()
            }
        }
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
                val messages = withContext(Dispatchers.IO) {
                    app.sessions.recentMessages(info?.first?.id, 200)
                }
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
                startActivity(Intent.createChooser(send, "Share this chat"))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                addBubble(
                    "Chat could not be shared: ${error.message}",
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
                            turnJob?.cancelAndJoin()
                            val done = withContext(Dispatchers.IO) {
                                app.sessions.clearCurrentChat()
                            }
                            if (done) {
                                messagesBox.removeAllViews()
                                resetHistoryPaging()
                                addTodayPill()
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
                                "Chat could not be cleared: ${error.message}",
                                fromUser = false
                            )
                        } finally {
                            endChatSwitch()
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    /** Teen-bindu menu — saare asal kaam, dikhawa nahi. */
    private fun showChatMenu() {
        try {
            AlertDialog.Builder(
                this,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle("Jenna")
                .setItems(
                    arrayOf(
                        "⚡ Powers", "⚙ Settings",
                        "New chat", "Old chats", "Rename this chat",
                        "Duplicate this chat", "Share this chat",
                        "Chat info", "Clear this chat"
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
                            2 -> startNewChat()
                            3 -> showOldChats(deleteMode = false)
                            4 -> askRenameChat()
                            5 -> duplicateCurrentChat()
                            6 -> shareCurrentChat()
                            7 -> showChatInfo()
                            else -> confirmClearChat()
                        }
                    } catch (error: Throwable) {
                        addBubble(
                            "Could not open: ${error.message}",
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
            background = Theme.rounded(Theme.surface, dpF(20f))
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
        if (loadingOlder) return
        loadingOlder = true
        val generation = historyGeneration
        scope.launch {
            try {
                val app = AssistantApp.from(this@ChatActivity)
                val rows = withContext(Dispatchers.IO) {
                    val sessionId = app.sessions.currentSessionId()
                    app.sessions.olderMessages(sessionId, beforeId, 50)
                }
                if (generation != historyGeneration) return@launch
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
                    if (row.role != "user" && row.role != "assistant") {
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
                    addBubble(
                        row.content,
                        fromUser = row.role == "user",
                        atMillis = row.createdAt,
                        forceScroll = false,
                        insertAt = insertAt++,
                        messageId = row.id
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
                    marginStart = dp(40)
                    topMargin = dp(2)
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    try {
                        messagesBox.removeView(this)
                        input.setText(question)
                        sendCurrentMessage()
                    } catch (ignored: Throwable) {
                    }
                }
            }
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
                                statusView?.postDelayed(
                                    { paintStatus("") }, 1500L
                                )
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
                                input.setText(
                                    if (plain) "" else text
                                )
                                input.setSelection(
                                    input.text?.length ?: 0
                                )
                                if (plain) {
                                    paintStatus(
                                        "Attach the photo/file again, " +
                                            "then write your question."
                                    )
                                }
                            } else {
                                VoiceEngine.speak(this, text)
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
                                // bulbula -> column -> row hatao
                                val row = bubble?.parent?.parent
                                    as? android.view.View
                                if (row != null) {
                                    messagesBox.removeView(row)
                                }
                                paintStatus("Message deleted.")
                                statusView?.postDelayed(
                                    { paintStatus("") }, 1500L
                                )
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (ignored: Throwable) {
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (ignored: Throwable) {
        }
    }

    private fun paintBubble(bubble: TextView?, text: String) {
        try {
            // Mood tag kabhi dikhega nahi — streaming/history dono par jaal.
            bubble?.text = JennaPersona.cleanForChat(text)
            scrollDown(force = false)
        } catch (ignored: Throwable) {
        }
    }

    private fun addBubble(
        text: String,
        fromUser: Boolean,
        atMillis: Long = System.currentTimeMillis(),
        forceScroll: Boolean = fromUser,
        insertAt: Int = -1,
        messageId: Long? = null
    ): TextView? {
        return try {
            val bubble = TextView(this).apply {
                this.text = if (fromUser) text
                else JennaPersona.cleanForChat(text)
                textSize = 16f
                // Der tak dabao toh menu: Copy/Share/Speak,
                // apne sawaal par Edit and send again.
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
                // Line ke beech saans — text chipka na lage.
                setLineSpacing(dpF(3f), 1.15f)
                background = Theme.bubble(
                    if (fromUser) Theme.userBubble else Theme.agentBubble,
                    radiusPx = dpF(22f),
                    fromUser = fromUser
                )
                setPadding(dp(16), dp(12), dp(16), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            // Design photo jaisa: Jenna ke bulbule ke saath
            // chhota gol avatar, neeche halka samay; user ke
            // bulbule ke neeche samay + tick.
            val timeText = java.text.SimpleDateFormat(
                "h:mm a", java.util.Locale.US
            ).format(java.util.Date(atMillis))
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (fromUser) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            column.addView(bubble)
            column.addView(TextView(this).apply {
                this.text = if (fromUser) "$timeText  ✓✓" else timeText
                textSize = 11f
                setTextColor(Theme.textMuted)
                setPadding(dp(6), dp(3), dp(6), 0)
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (fromUser) {
                    Gravity.END or Gravity.BOTTOM
                } else {
                    Gravity.START or Gravity.BOTTOM
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(5)
                    bottomMargin = dp(5)
                    // Dusri taraf khaali jagah — bulbula poori
                    // chaudai ka dabba na bane.
                    if (fromUser) marginStart = dp(56)
                    else marginEnd = dp(40)
                }
            }
            if (!fromUser) {
                row.addView(jennaAvatar(32).apply {
                    (layoutParams as LinearLayout.LayoutParams)
                        .marginEnd = dp(8)
                })
            }
            row.addView(column)
            if (insertAt >= 0) {
                // Purane message upar judte hain — screen nahi hilti.
                messagesBox.addView(row, insertAt)
            } else {
                messagesBox.addView(row)
                scrollDown(force = forceScroll)
            }
            bubble
        } catch (ignored: Throwable) {
            null
        }
    }

    companion object {
        private const val REQUEST_SPEECH = 77
        private const val REQUEST_NOTIFICATIONS = 78
        private const val REQUEST_PHOTO = 79
        private const val REQUEST_FILE = 80
        private const val KEY_DRAFT = "chat_draft"
        const val EXTRA_WAKE_COMMAND = "wake_command"
        const val EXTRA_WAKE_LISTEN = "wake_listen"
        const val EXTRA_PREFILL = "prefill"
        const val EXTRA_NEW_CHAT = "new_chat"
        const val EXTRA_OLD_CHATS = "old_chats"
    }
}
