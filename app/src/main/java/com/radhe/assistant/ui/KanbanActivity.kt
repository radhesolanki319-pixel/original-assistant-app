package com.radhe.assistant.ui

import android.app.Activity
import com.radhe.assistant.core.AppLock
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.kanban.KanbanStore

/**
 * Board screen — Phase 8 Kanban. Teen khane ek ke neeche ek
 * (phone par saaf padhta hai): Karna hai → Chal raha hai →
 * Ho gaya. Card tap karne par agle khane me jata hai; ho gaya
 * wala tap karne par wapas "Karna hai" me. Neeche naya card.
 * Dark, saaf; har path Throwable jaal me.
 */
class KanbanActivity : Activity() {

    /** Anumati dabba sirf yeh screen saamne ho tabhi. */
    private val approvalUi = ApprovalUi(this)

    private lateinit var listBox: LinearLayout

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
        try {
            buildUi()
            refresh()
        } catch (error: Throwable) {
            CrashRecorder.record(this, "KanbanActivity.onCreate", error)
        }
    }

    override fun onResume() {
        super.onResume()
        approvalUi.attach()
        try {
            if (::listBox.isInitialized) refresh()
        } catch (ignored: Throwable) {
        }
    }

    override fun onPause() {
        approvalUi.detach()
        super.onPause()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.background)
            setPadding(32, 24, 32, 24)
        }
        root.addView(TextView(this).apply {
            text = "Kaam board"
            textSize = 20f
            setTextColor(Theme.textPrimary)
        })
        root.addView(TextView(this).apply {
            text = "Card tap karo — agle khane me jayega."
            textSize = 13f
            setTextColor(Theme.textMuted)
            setPadding(0, 4, 0, 8)
        })

        val scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 16)
        }
        scroller.addView(listBox)
        root.addView(scroller)

        val titleInput = EditText(this).apply {
            // Pakki id: bina id ke ghumane (rotation) par
            // likha hua card naam mit jata tha — is screen
            // par configChanges nahi hai.
            id = 910_001
            hint = "Naya kaam"
            setTextColor(Theme.textPrimary)
            setHintTextColor(Theme.textMuted)
            background = Theme.rounded(Theme.surface, 24f)
            setPadding(28, 20, 28, 20)
        }
        root.addView(titleInput)
        root.addView(Button(this).apply {
            text = "CARD LAGAO"
            setTextColor(Theme.onAccent)
            background = Theme.rounded(Theme.accent, 28f)
            setOnClickListener {
                try {
                    val title = titleInput.text.toString().trim()
                    if (title.length > 200) {
                        // Store 200 par kaat deta hai — chup-chaap
                        // kata card nahi; likha waisa hi rahega.
                        Toast.makeText(
                            this@KanbanActivity,
                            "Card ka naam 200 akshar se chhota rakho",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else if (title.isNotBlank()) {
                        val added = KanbanStore.add(
                            this@KanbanActivity, title, "", "todo"
                        )
                        if (added != null) {
                            titleInput.setText("")
                            refresh()
                        } else {
                            // Board bhara/likhai fail: likha hua
                            // mitana nahi, wajah saaf bolo.
                            Toast.makeText(
                                this@KanbanActivity,
                                "Card nahi laga — board bhara hai " +
                                    "ya likhai fail hui",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } catch (error: Throwable) {
                    CrashRecorder.record(this@KanbanActivity, "kanban add", error)
                }
            }
        })
        setContentView(root)
    }

    private fun refresh() {
        listBox.removeAllViews()
        // Kharab suchi khaali board nahi hai — pehle
        // load() khaali dekar screen "Board khaali hai"
        // dikhati thi aur purane card chhupe rehte the
        // (Jobs screen / kanban_list wala hi niyam, §271
        // me yeh screen bachi thi). Neeche se naya card
        // lagane par kharab file kinare jayegi aur bell
        // khabar degi.
        val cards = KanbanStore.loadOrNull(this)
        if (cards == null) {
            listBox.addView(TextView(this).apply {
                text = "Board ki suchi kharab hai — purane " +
                    "card padhe nahi ja rahe. Backup se " +
                    "wapas lao, ya neeche se card dobara " +
                    "lagao; naya card lagte hi kharab suchi " +
                    "kinare rakh di jayegi aur purane card " +
                    "board par nahi dikhenge."
                textSize = 14f
                setTextColor(Theme.textMuted)
            })
            return
        }
        if (cards.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Board khaali hai. Neeche se card lagao, ya " +
                    "chat me bolo: \"board par ... lagao\"."
                textSize = 14f
                setTextColor(Theme.textMuted)
            })
            return
        }
        for (column in KanbanStore.COLUMNS) {
            val inColumn = cards.filter { it.column == column }
            listBox.addView(TextView(this).apply {
                text = KanbanStore.columnLabel(column) + " (${inColumn.size})"
                textSize = 16f
                setTextColor(Theme.textPrimary)
                setPadding(0, 20, 0, 8)
            })
            if (inColumn.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "—"
                    textSize = 14f
                    setTextColor(Theme.textMuted)
                })
            }
            for (card in inColumn) {
                listBox.addView(TextView(this).apply {
                    text = card.title +
                        if (card.note.isBlank()) "" else "\n" + card.note
                    textSize = 15f
                    setTextColor(Theme.textPrimary)
                    background = Theme.rounded(Theme.surface, 24f)
                    setPadding(28, 20, 28, 20)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 12 }
                    setOnClickListener {
                        try {
                            val next = when (card.column) {
                                "todo" -> "doing"
                                "doing" -> "done"
                                else -> "todo"
                            }
                            // Screen purani ho sakti hai: peeche
                            // chat/tool card ko aage (ya hata)
                            // chuka ho toh dikhe hue khane se
                            // andha next use peeche kheench
                            // deta tha (done wala card doing me
                            // wapas). Taaza haalat aur badlav
                            // ek hi taale me: khana wahi ho jo
                            // dikha tha tabhi hilega, warna
                            // sirf suchi taaza hogi aur user
                            // nayi haalat dekh kar tap karega.
                            var stale = false
                            val moved = KanbanStore.locked {
                                val fresh = KanbanStore
                                    .loadOrNull(this@KanbanActivity)
                                    ?.firstOrNull { it.id == card.id }
                                if (fresh == null ||
                                    fresh.column != card.column
                                ) {
                                    stale = true
                                    null
                                } else {
                                    KanbanStore.move(
                                        this@KanbanActivity,
                                        card.id, next
                                    )
                                }
                            }
                            if (moved == null && !stale) {
                                Toast.makeText(
                                    this@KanbanActivity,
                                    "Card nahi hila — likhai fail hui",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            refresh()
                        } catch (error: Throwable) {
                            CrashRecorder.record(
                                this@KanbanActivity, "kanban move", error
                            )
                        }
                    }
                })
            }
        }
    }
}
