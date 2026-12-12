package com.radhe.assistant.ui

import android.app.Activity
import android.app.AlertDialog
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.AskUserGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Anumati dabba, sirf saamne wali (resumed) screen se.
 *
 * Pehle handler ChatActivity ke bante hi lag jata tha aur band
 * hone tak rehta tha — chat peeche ho (user dusri app me, ya
 * Settings/Browser screen par) tab bhi peeche chalta cron/
 * Telegram turn khatarnak tool par dabba kholne ki koshish
 * karta tha: dabba dikhta nahi, turn atka rehta, aur "bina
 * dekhe khatarnak kaam nahi" wala niyam bhi kamzor padta tha.
 *
 * Ab har screen onResume par attach, onPause par detach karti
 * hai. Koi screen saamne nahi = handler nahi = jawab na.
 * Browser screen saamne ho toh browser_click ki anumati wahi
 * dikhti hai.
 */
class ApprovalUi(private val activity: Activity) {

    // Khule dabbe ko band karne wala kaam. Screen peeche jaye
    // (detach) toh dabba band aur jawab na — warna user dusri
    // app se wapas aakar purane khatarnak kaam par haan dabaa
    // sakta tha, aur screen mar jaye toh turn 3 minute atka
    // rehta tha.
    @Volatile private var activeCancel: (() -> Unit)? = null

    private val handler: suspend (String, String) -> Boolean =
        { title, detail -> ask(title, detail) }

    private val askHandler:
        suspend (String, List<String>, Boolean) -> String? =
        { question, options, multi ->
            val chat = activity as? ChatActivity
            if (chat != null) {
                chat.showAskCard(question, options, multi)
            } else {
                askChoice(question, options, multi)
            }
        }

    fun attach() {
        try {
            ApprovalGate.handler = handler
            AskUserGate.handler = askHandler
        } catch (ignored: Throwable) {
        }
    }

    fun detach() {
        try {
            val cancel = activeCancel
            activeCancel = null
            cancel?.invoke()
        } catch (ignored: Throwable) {
        }
        try {
            if (ApprovalGate.handler === handler) {
                ApprovalGate.handler = null
            }
            if (AskUserGate.handler === askHandler) {
                AskUserGate.handler = null
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Sawaal-dabba (ask_user): chune hue jawab suchi me, tap =
     * chunav. Dabba band karna = koi jawab nahi (null).
     */
    private suspend fun askChoice(
        question: String,
        options: List<String>,
        multiSelect: Boolean = false
    ): String? = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) {
            return@withContext null
        }
        val answer = CompletableDeferred<String?>()
        val picked = BooleanArray(options.size)
        val builder = AlertDialog.Builder(
            activity,
            android.R.style.Theme_Material_Dialog_Alert
        ).setTitle(question)
        if (multiSelect) {
            builder.setMultiChoiceItems(
                options.toTypedArray(), picked
            ) { _, which, checked -> picked[which] = checked }
            builder.setPositiveButton("Submit") { _, _ ->
                val chosen = options.filterIndexed { i, _ -> picked[i] }
                answer.complete(
                    if (chosen.isEmpty()) null
                    else chosen.joinToString(", ")
                )
            }
        } else {
            builder.setItems(options.toTypedArray()) { _, which ->
                answer.complete(options.getOrNull(which))
            }
        }
        val dialog = builder
            .setNegativeButton("Cancel") { _, _ ->
                answer.complete(null)
            }
            .setOnCancelListener { answer.complete(null) }
            .create()
        val cancel = {
            answer.complete(null)
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (ignored: Throwable) {
            }
            Unit
        }
        activeCancel = cancel
        try {
            dialog.show()
            answer.await()
        } finally {
            if (activeCancel === cancel) activeCancel = null
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Dabba dikhao aur jawab ka intezaar karo. Dabba band
     * karna bhi na hai — chuppi haan kabhi nahi. Samay-seema
     * ApprovalGate me hai; turn ruke toh dabba band ho jata hai.
     */
    private suspend fun ask(title: String, detail: String): Boolean =
        withContext(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) {
                return@withContext false
            }
            val answer = CompletableDeferred<Boolean>()
            val dialog = AlertDialog.Builder(
                activity,
                android.R.style.Theme_Material_Dialog_Alert
            )
                .setTitle(title)
                .setMessage(detail)
                .setPositiveButton("Yes, do it") { _, _ ->
                    answer.complete(true)
                }
                .setNegativeButton("No") { _, _ ->
                    answer.complete(false)
                }
                .setOnCancelListener { answer.complete(false) }
                .create()
            val cancel = {
                answer.complete(false)
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (ignored: Throwable) {
                }
                Unit
            }
            activeCancel = cancel
            try {
                dialog.show()
                answer.await()
            } finally {
                if (activeCancel === cancel) activeCancel = null
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (ignored: Throwable) {
                }
            }
        }
}
