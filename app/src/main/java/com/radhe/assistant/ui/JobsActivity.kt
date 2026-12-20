package com.radhe.assistant.ui

import android.app.Activity
import com.radhe.assistant.core.AppLock
import android.app.AlertDialog
import android.widget.Toast
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.cron.CronScheduler
import com.radhe.assistant.cron.CronStore
import com.radhe.assistant.gateway.GatewayServer
import com.radhe.assistant.gateway.DiscordGateway
import com.radhe.assistant.gateway.SlackGateway
import com.radhe.assistant.gateway.TelegramGateway
import com.radhe.assistant.gateway.WhatsAppGateway
import com.radhe.assistant.voice.WakeWordEngine
import com.radhe.assistant.accessibility.ScreenControlService
import com.radhe.assistant.tools.formatTime

/**
 * Jobs screen — samay wale kaam aur Engine jaanch (Phase 4).
 * Dark, saaf. Kaam yaha se bhi lag sakta hai, chat se bhi
 * (cron_create tool). Neeche gateway server ki haal-chaal.
 */
class JobsActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    private lateinit var listBox: LinearLayout
    private lateinit var statusView: TextView
    private var engineView: TextView? = null

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
        // Peeche chala kaam / chat se laga kaam wapas aane par
        // dikhe — pehle suchi sirf screen banne par banti thi.
        if (::listBox.isInitialized) refresh()
        // Engine haal (khaas kar wake word) purana snapshot
        // na rahe — wapas aane par taaza banao.
        try {
            engineView?.let { it.text = engineText() }
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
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
            buildUi()
            refresh()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "JobsActivity.onCreate", error)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(32, 24, 32, 24)
        }
        root.addView(TextView(this).apply {
            text = "Samay wale kaam"
            textSize = 20f
            setTextColor(Theme.textPrimary)
        })

        val scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 16, 0, 16)
        }
        scroller.addView(listBox)
        root.addView(scroller)

        val titleInput = input("Kaam ka naam", 910_101)
        val promptInput = input("Kya karna hai (prompt)", 910_102)
        val delayInput = input("Kitne minute baad (jaise 60)", 910_103)
        val intervalInput =
            input("Dohrana: har kitne minute (0 = ek baar)", 910_104)
        root.addView(titleInput)
        root.addView(promptInput)
        root.addView(delayInput)
        root.addView(intervalInput)

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 8, 0, 8)
        }
        root.addView(statusView)

        root.addView(Button(this).apply {
            text = "KAAM LAGAO"
            setTextColor(Theme.onAccent)
            background = Theme.rounded(Theme.accent, 28f)
            setOnClickListener {
                try {
                    val title = titleInput.text.toString().trim()
                    val prompt = promptInput.text.toString().trim()
                    val delay = delayInput.text.toString().trim().toLongOrNull()
                    // Galat dohrana pehle chup-chaap 0 (ek baar)
                    // ban jata tha, chhota interval 15 aur bada
                    // delay ek saal — user ko khabar hi nahi.
                    // Seemayein CronScheduler wali hi hain; yaha
                    // saaf mana, likha hua waisa hi rehta hai.
                    val intervalText = intervalInput.text.toString().trim()
                    val interval = if (intervalText.isEmpty()) 0L
                        else intervalText.toLongOrNull()
                    if (prompt.isBlank() || delay == null ||
                        delay < 1L || delay > 525_600L ||
                        interval == null || interval < 0L ||
                        (interval in 1L..14L) || interval > 525_600L ||
                        title.length > 120 || prompt.length > 4_000
                    ) {
                        statusView.text = "Prompt (adhiktam 4000 akshar), " +
                            "naam (adhiktam 120) aur minute sahi bharo: " +
                            "delay 1–525600, dohrana 0 ya 15–525600."
                        return@setOnClickListener
                    }
                    val job = CronScheduler.create(
                        this@JobsActivity,
                        title = title,
                        prompt = prompt,
                        delayMinutes = delay,
                        intervalMinutes = interval
                    )
                    if (job == null) {
                        statusView.text = "Kaam nahi laga — seema " +
                            "(${CronScheduler.MAX_JOBS}) bhar gayi ya " +
                            "likhai fail hui."
                        return@setOnClickListener
                    }
                    statusView.text = "Lag gaya: '${job.title}' — " +
                        formatTime(job.nextRunAt)
                    titleInput.setText("")
                    promptInput.setText("")
                    delayInput.setText("")
                    intervalInput.setText("")
                    refresh()
                } catch (error: Throwable) {
                    statusView.text = "Kaam nahi laga: " +
                            CrashRecorder.cleanMessage(error.message)
                                .ifBlank { error.javaClass.simpleName }
                }
            }
        })

        engineView = engineBox()
        root.addView(engineView)
        root.addView(Button(this).apply {
            text = "COPY GATEWAY TOKEN"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
            setOnClickListener {
                try {
                    val token = AssistantApp.from(
                        this@JobsActivity
                    ).settings.gatewayToken()
                    if (token.isBlank()) throw IllegalStateException()
                    val clip = android.content.ClipData
                        .newPlainText("gateway token", token)
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        clip.description.extras =
                            android.os.PersistableBundle().apply {
                                putBoolean(
                                    android.content.ClipDescription
                                        .EXTRA_IS_SENSITIVE, true
                                )
                            }
                    }
                    val cm = getSystemService(
                        android.content.ClipboardManager::class.java
                    )
                    cm.setPrimaryClip(clip)
                    Toast.makeText(
                        this@JobsActivity,
                        "Gateway token copy ho gaya",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (ignored: Throwable) {
                    Toast.makeText(
                        this@JobsActivity,
                        "Token copy nahi hua",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        })
        // Gateway token leak ho jaye toh naya banane ka
        // raasta — pehle rotate/delete kuch nahi tha.
        root.addView(Button(this).apply {
            text = "NEW GATEWAY TOKEN"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
            setOnClickListener {
                try {
                    AlertDialog.Builder(this@JobsActivity)
                        .setTitle("New gateway token?")
                        .setMessage(
                            "Purana token turant bekaar ho " +
                                "jayega. Jo app purana token " +
                                "use karti hai, usme naya " +
                                "dalna hoga."
                        )
                        .setPositiveButton("Make new") { _, _ ->
                            // Dabba khulne ke baad tala lag
                            // gaya ho toh token nahi badlega.
                            if (try {
                                    AppLock.isLocked(
                                        this@JobsActivity
                                    )
                                } catch (ignored: Throwable) {
                                    true
                                }
                            ) {
                                return@setPositiveButton
                            }
                            val fresh = try {
                                AssistantApp.from(
                                    this@JobsActivity
                                ).settings.rotateGatewayToken()
                            } catch (ignored: Throwable) {
                                ""
                            }
                            if (fresh.isNotBlank()) {
                                engineView?.text = engineText()
                                Toast.makeText(
                                    this@JobsActivity,
                                    "New gateway token ready",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@JobsActivity,
                                    "Naya token nahi bana — " +
                                        "purana hi chalega",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .showTapGuarded()
                } catch (ignored: Throwable) {
                }
            }
        })

        // §382: MCP darwaza pehle se band, alag token.
        // Chalu karne par hi token banta hai; band
        // haalat me copy/new dabane se chup-chaap token
        // mint nahi hoga. Token screen par kabhi nahi
        // dikhta — sirf copy (gateway wala hi niyam).
        val mcpToggle = Button(this).apply {
            text = if (AssistantApp.from(this@JobsActivity)
                    .settings.mcpEnabled
            ) {
                "MCP BAND KARO"
            } else {
                "MCP CHALU KARO"
            }
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
            setOnClickListener {
                try {
                    val settings = AssistantApp.from(
                        this@JobsActivity
                    ).settings
                    if (settings.mcpEnabled) {
                        // Likhai fail ho toh band ka
                        // jhooth nahi: asal haalat hi
                        // dikhegi, wajah saaf.
                        if (settings.setMcpEnabled(false)) {
                            text = "MCP CHALU KARO"
                            Toast.makeText(
                                this@JobsActivity,
                                "MCP band ho gaya",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            text = "MCP BAND KARO"
                            Toast.makeText(
                                this@JobsActivity,
                                "MCP band nahi hua — " +
                                    "likhai fail, phir try karo",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        // Token asal me bane tabhi chalu —
                        // tijori fail ho toh jhoothi
                        // "chalu" haalat nahi dikhegi.
                        if (settings.mcpToken().isBlank()) {
                            Toast.makeText(
                                this@JobsActivity,
                                "MCP chalu nahi hua — " +
                                    "token nahi bana",
                                Toast.LENGTH_LONG
                            ).show()
                        } else if (
                            settings.setMcpEnabled(true)
                        ) {
                            text = "MCP BAND KARO"
                            Toast.makeText(
                                this@JobsActivity,
                                "MCP chalu — COPY MCP " +
                                    "TOKEN se token lo",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            text = "MCP CHALU KARO"
                            Toast.makeText(
                                this@JobsActivity,
                                "MCP chalu nahi hua — " +
                                    "likhai fail, phir try karo",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    engineView?.text = engineText()
                } catch (ignored: Throwable) {
                    Toast.makeText(
                        this@JobsActivity,
                        "MCP haalat nahi badli",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        root.addView(mcpToggle)
        root.addView(Button(this).apply {
            text = "COPY MCP TOKEN"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
            setOnClickListener {
                try {
                    val settings = AssistantApp.from(
                        this@JobsActivity
                    ).settings
                    if (!settings.mcpEnabled) {
                        Toast.makeText(
                            this@JobsActivity,
                            "Pehle MCP chalu karo",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    val token = settings.mcpToken()
                    if (token.isBlank()) {
                        throw IllegalStateException()
                    }
                    val clip = android.content.ClipData
                        .newPlainText("mcp token", token)
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        clip.description.extras =
                            android.os.PersistableBundle().apply {
                                putBoolean(
                                    android.content.ClipDescription
                                        .EXTRA_IS_SENSITIVE, true
                                )
                            }
                    }
                    val cm = getSystemService(
                        android.content.ClipboardManager::class.java
                    )
                    cm.setPrimaryClip(clip)
                    Toast.makeText(
                        this@JobsActivity,
                        "MCP token copy ho gaya",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (ignored: Throwable) {
                    Toast.makeText(
                        this@JobsActivity,
                        "Token copy nahi hua",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "NEW MCP TOKEN"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
            setOnClickListener {
                try {
                    val settings = AssistantApp.from(
                        this@JobsActivity
                    ).settings
                    if (!settings.mcpEnabled) {
                        Toast.makeText(
                            this@JobsActivity,
                            "Pehle MCP chalu karo",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    AlertDialog.Builder(this@JobsActivity)
                        .setTitle("New MCP token?")
                        .setMessage(
                            "Purana MCP token turant " +
                                "bekaar ho jayega. Jo app " +
                                "purana token use karti " +
                                "hai, usme naya dalna hoga. " +
                                "Gateway token par asar " +
                                "nahi hoga."
                        )
                        .setPositiveButton("Make new") { _, _ ->
                            if (try {
                                    AppLock.isLocked(
                                        this@JobsActivity
                                    )
                                } catch (ignored: Throwable) {
                                    true
                                }
                            ) {
                                return@setPositiveButton
                            }
                            val fresh = try {
                                settings.rotateMcpToken()
                            } catch (ignored: Throwable) {
                                ""
                            }
                            if (fresh.isNotBlank()) {
                                engineView?.text = engineText()
                                Toast.makeText(
                                    this@JobsActivity,
                                    "New MCP token ready",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@JobsActivity,
                                    "Naya token nahi bana — " +
                                        "purana hi chalega",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .showTapGuarded()
                } catch (ignored: Throwable) {
                }
            }
        })

        val jaanchView = TextView(this).apply {
            // Ghumane par screen dobara banti hai: chal rahi
            // jaanch / aakhri report wahi dikhe, khaali nahi.
            text = if (jaanchChalRahi) {
                "Jaanch chal rahi hai…"
            } else {
                jaanchReport
            }
            textSize = 13f
            setTextColor(Theme.textPrimary)
            setPadding(0, 12, 0, 12)
        }
        root.addView(Button(this).apply {
            text = "JAANCH CHALAO (self-test)"
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setOnClickListener {
                // Baar-baar dabane se kai jaanch thread ek saath
                // nahi chalenge. Jhanda process-wide hai:
                // pehle sirf is screen ka tha, ghumane par nayi
                // screen dusri jaanch chala deti thi jab pehli
                // peeche chal rahi hoti thi.
                if (jaanchChalRahi) return@setOnClickListener
                jaanchChalRahi = true
                jaanchView.text = "Jaanch chal rahi hai…"
                Thread {
                    val report = try {
                        kotlinx.coroutines.runBlocking {
                            com.radhe.assistant.core.Diagnostics
                                .run(this@JobsActivity)
                        }
                    } catch (error: Throwable) {
                        "Jaanch fail: " +
                            CrashRecorder.cleanMessage(error.message)
                                .ifBlank { error.javaClass.simpleName }
                    }
                    // Report pehle process me rakho: yeh screen
                    // ghumane se mar chuki ho toh bhi nayi
                    // screen use dikha payegi.
                    jaanchReport = report
                    runOnUiThread {
                        // Jhanda yahi band ho: pehle band karne
                        // par nayi jaanch ka "chal rahi" text
                        // is purani report se upar likh jata tha.
                        jaanchChalRahi = false
                        try {
                            jaanchView.text = report
                        } catch (ignored: Throwable) {
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        })
        root.addView(jaanchView)
        setContentView(root)
    }

    private fun engineBox(): TextView {
        return TextView(this).apply {
            text = engineText()
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 20, 0, 0)
        }
    }

    private fun engineText(): String {
        val app = AssistantApp.from(this)
        // Token screen par kabhi nahi (screenshot leak,
        // chaabi wala hi sabak §374) — COPY button se
        // clipboard me jata hai, dikhai nahi deta.
        val tokenHaal = try {
            if (app.settings.gatewayToken().isNotBlank()) {
                "hai (COPY GATEWAY TOKEN se copy karo)"
            } else "(token nahi bana)"
        } catch (ignored: Throwable) {
            "(token nahi bana)"
        }
        // Bind baki ho toh "shuru ho raha hai" —
        // uth raha server "band" nahi dikhega.
        val haal = GatewayServer.statusWord()
        return "Engine jaanch\n" +
                "Gateway server: $haal — http://127.0.0.1:${GatewayServer.PORT}\n" +
                "Token: $tokenHaal\n" +
                TelegramGateway.statusLine(this@JobsActivity) + "\n" +
                DiscordGateway.statusLine(this@JobsActivity) + "\n" +
                SlackGateway.statusLine(this@JobsActivity) + "\n" +
                WhatsAppGateway.statusLine(this@JobsActivity) + "\n" +
                WakeWordEngine.statusLine(this@JobsActivity) + "\n" +
                "ACP darwaza: POST /acp (gateway token)\n" +
                "MCP server: POST /mcp (alag token, " +
                (if (app.settings.mcpEnabled) "CHALU" else "band") +
                ")\n" +
                "Screen control: " +
                (if (ScreenControlService.isRunning) "CHALU" else "band") +
                "\n" +
                "Model: ${app.settings.model.ifBlank { "(set nahi)" }}"
    }

    private fun input(hintText: String, viewId: Int): EditText =
        EditText(this).apply {
            // Pakki id: bina id ke ghumane (rotation) par
            // likha hua mit jata tha — is screen par
            // configChanges nahi hai.
            id = viewId
            hint = hintText
            setHintTextColor(Theme.textMuted)
            setTextColor(Theme.textPrimary)
            background = Theme.rounded(Theme.surface, 20f)
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
        }

    private fun refresh() {
        try {
            listBox.removeAllViews()
            // Kharab suchi khaali suchi nahi hai — pehle
            // all() khaali dekar screen "koi kaam nahi"
            // dikhati thi aur mare kaam chhupe rehte the
            // (cron_list wala hi niyam, §270 me UI bacha
            // tha). Neeche se naya kaam lagane par kharab
            // file kinare jayegi aur bell khabar degi.
            val jobs = CronStore(this).allOrNull()
            if (jobs == null) {
                listBox.addView(TextView(this).apply {
                    text = "Samay wale kaam ki suchi kharab " +
                        "hai — purane kaam padhe nahi ja " +
                        "rahe, isliye woh chal bhi nahi " +
                        "payenge. Neeche se kaam dobara " +
                        "lagao, ya backup se wapas lao."
                    setTextColor(Theme.textMuted)
                    textSize = 15f
                })
                return
            }
            if (jobs.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "Abhi koi samay wala kaam nahi hai. " +
                        "Chat me bolo: \"kal subah 8 baje mausam batao\" " +
                        "ya neeche se lagao."
                    setTextColor(Theme.textMuted)
                    textSize = 15f
                })
                return
            }
            for (job in jobs) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Theme.rounded(Theme.surface, 20f)
                    setPadding(28, 20, 28, 20)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 14 }
                }
                val dohrana = if (job.intervalMinutes > 0L) {
                    "har ${job.intervalMinutes} minute"
                } else {
                    "ek baar"
                }
                val haal = if (job.enabled) {
                    "Agla: ${formatTime(job.nextRunAt)} ($dohrana)"
                } else {
                    "Pura/band ($dohrana)"
                }
                card.addView(TextView(this).apply {
                    text = job.title
                    textSize = 16f
                    setTextColor(Theme.textPrimary)
                })
                card.addView(TextView(this).apply {
                    text = haal + if (job.lastResult.isNotBlank()) {
                        "\nAakhri natija: ${BoundedRead.takeSafe(job.lastResult, 200)}"
                    } else {
                        ""
                    }
                    textSize = 13f
                    setTextColor(Theme.textMuted)
                })
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                // Button ka matlab wahi jo uspar likha hai:
                // "BAND KARO" = band hi hoga, "CHALU KARO" =
                // chalu hi hoga. Screen purani ho aur kaam
                // peeche pura/band ho chuka ho, toh andha
                // ulta (!cur.enabled) pura hue ek-baar wale
                // kaam ko phir chalu kar deta tha.
                val intendedEnabled = !job.enabled
                row.addView(Button(this).apply {
                    text = if (job.enabled) "BAND KARO" else "CHALU KARO"
                    setTextColor(Theme.textPrimary)
                    background = Theme.rounded(Theme.agentBubble, 20f)
                    setOnClickListener {
                        // §447: likhai + schedule peeche ke
                        // thread par — schedule ki haalat-
                        // jaanch 500ms tak ruk sakti hai,
                        // main thread par screen atakti thi.
                        // Natija/status wahi, sirf thread
                        // badla. Do baar dab jaye toh bhi
                        // haalat button wali hi lagegi
                        // (ulta nahi), dohra nuksan nahi.
                        val appContext =
                            this@JobsActivity.applicationContext
                        val jobId = job.id
                        Thread {
                            var status: String? = null
                            try {
                                // Badlav taaza haalat par, ek hi
                                // taale me: purani screen-copy se
                                // hata hua kaam wapas nahi aayega,
                                // aur likhai fail ho toh alarm bhi
                                // nahi badlega. Haalat button wali
                                // hi lagegi, taaza haalat ka ulta
                                // nahi.
                                val updated = CronStore(appContext)
                                    .updateIfPresent(jobId) { cur ->
                                        cur.copy(
                                            enabled = intendedEnabled,
                                            nextRunAt = if (intendedEnabled &&
                                                !cur.enabled &&
                                                cur.nextRunAt <
                                                System.currentTimeMillis()
                                            ) {
                                                System.currentTimeMillis() +
                                                    60_000L
                                            } else {
                                                cur.nextRunAt
                                            }
                                        )
                                    }
                                if (updated == null) {
                                    status =
                                        "Badlav nahi likha gaya — phir koshish karo."
                                } else if (updated.enabled) {
                                    // Alarm lagna fail ho toh suchi
                                    // "Agla: ..." dikha kar jhoothi
                                    // haan nahi degi (§259 wala hi
                                    // niyam, toggle par bacha tha).
                                    if (!CronScheduler.schedule(
                                            appContext, updated
                                        )
                                    ) {
                                        status =
                                            "Kaam chalu likha gaya, par " +
                                            "alarm nahi laga — Jenna " +
                                            "band karke phir kholo, ya " +
                                            "band karke phir chalu karo."
                                    }
                                } else {
                                    CronScheduler.cancel(
                                        appContext, jobId
                                    )
                                }
                            } catch (error: Throwable) {
                                status = "Badlav nahi hua: " +
                                    CrashRecorder.cleanMessage(error.message)
                                        .ifBlank { error.javaClass.simpleName }
                            }
                            runOnUiThread {
                                try {
                                    if (status != null) {
                                        statusView.text = status
                                    }
                                    refresh()
                                } catch (ignored: Throwable) {
                                }
                            }
                        }.apply { isDaemon = true; start() }
                    }
                })
                row.addView(Button(this).apply {
                    text = "HATAO"
                    setTextColor(Theme.textPrimary)
                    background = Theme.rounded(Theme.agentBubble, 20f)
                    setOnClickListener {
                        try {
                            if (!CronStore(this@JobsActivity).delete(job.id)) {
                                statusView.text =
                                    "Kaam nahi hata — likhai fail hui."
                                refresh()
                                return@setOnClickListener
                            }
                            CronScheduler.cancel(this@JobsActivity, job.id)
                            refresh()
                        } catch (error: Throwable) {
                            statusView.text = "Badlav nahi hua: " +
                                CrashRecorder.cleanMessage(error.message)
                                    .ifBlank { error.javaClass.simpleName }
                        }
                    }
                })
                card.addView(row)
                listBox.addView(card)
            }
        } catch (error: Throwable) {
            CrashRecorder.record(this, "JobsActivity.refresh", error)
        }
    }

    private companion object {
        // Jaanch ki haalat screen se badi hai (rotation par
        // screen dobara banti hai, thread nahi rukta).
        @Volatile var jaanchChalRahi = false
        @Volatile var jaanchReport = ""
    }
}
