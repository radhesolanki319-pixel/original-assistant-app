package com.radhe.assistant.ui

import android.app.Activity
import android.app.AlertDialog
import com.radhe.assistant.tools.ApprovalGate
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

    private val handler: suspend (String, String) -> Boolean =
        { title, detail -> ask(title, detail) }

    fun attach() {
        try {
            ApprovalGate.handler = handler
        } catch (ignored: Throwable) {
        }
    }

    fun detach() {
        try {
            if (ApprovalGate.handler === handler) {
                ApprovalGate.handler = null
            }
        } catch (ignored: Throwable) {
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
                .setPositiveButton("HAAN, KARO") { _, _ ->
                    answer.complete(true)
                }
                .setNegativeButton("NAHI") { _, _ ->
                    answer.complete(false)
                }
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
}
