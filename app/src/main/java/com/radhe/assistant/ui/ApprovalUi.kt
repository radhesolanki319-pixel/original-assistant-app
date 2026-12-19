package com.radhe.assistant.ui

import android.app.Activity
import android.app.AlertDialog
import com.radhe.assistant.core.AppLock
import com.radhe.assistant.tools.ApprovalGate
import com.radhe.assistant.tools.AskUserGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tap-through jaal kisi bhi view/window par: upar
 * koi aur window (overlay) ho toh tap nahi lagega.
 * Dabbo wala showTapGuarded aur screen/WebView
 * sab yahi ek roop istemal karte hain.
 */
internal fun android.view.View?.guardTouchesWhenObscured() {
    try {
        this?.filterTouchesWhenObscured = true
    } catch (ignored: Throwable) {
    }
}

/**
 * Mitane/badlane wala dabba dikhao, tap-through jaal
 * ke saath: upar koi aur window (overlay) ho toh
 * dabbe par tap nahi lagega — overlay ke peeche se
 * "Remove/Delete/Clear" dabwana (tapjacking) band.
 * ApprovalUi wale dabbo me yahi jaal pehle se hai;
 * yeh unhi ka saanjha roop hai.
 */
internal fun AlertDialog.Builder.showTapGuarded(): AlertDialog {
    val dialog = show()
    try {
        dialog.window?.decorView
            ?.filterTouchesWhenObscured = true
        dialog.getButton(
            android.content.DialogInterface.BUTTON_POSITIVE
        )?.filterTouchesWhenObscured = true
    } catch (ignored: Throwable) {
    }
    return dialog
}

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

    // Khule dabbon ko band karne wale kaam. Screen peeche jaye
    // (detach) toh saare dabbe band aur jawab na — warna user
    // dusri app se wapas aakar purane khatarnak kaam par haan
    // dabaa sakta tha, aur screen mar jaye toh turn 3 minute
    // atka rehta tha. Ek se zyada dabba ek saath khul sakta
    // hai (chat + MCP darwaza), isliye suchi hai, ek nahi —
    // pehle dusra dabba pehle ke band-karne wale ko upar likh
    // deta tha aur pehla dabba peeche khula reh jata tha.
    private val activeCancels =
        java.util.Collections.synchronizedSet(
            mutableSetOf<() -> Unit>()
        )

    // Screen saamne hai ya nahi. Dabba khulne ki baari aane
    // tak screen peeche ja chuki ho toh dabba khulega hi nahi
    // — pehle sirf isFinishing dekha jata tha, isliye kataar
    // me atka dabba peeche wali screen par khul sakta tha.
    @Volatile private var attached = false

    // Peedhi (generation): har attach/detach par badhti
    // hai aur handler har attach par NAYA banta hai.
    // Pehle handler ek hi lambda tha — kataar me atka
    // request screen peeche jaakar wapas aane ke baad
    // bhi wahi handler dekh kar purane context me dabba
    // khol deta tha. Ab peedhi badli toh kataar wala
    // request identity jaanch par hi ruk jata hai, aur
    // dabba khulne se theek pehle peedhi phir jaanchi
    // jati hai.
    @Volatile private var generation = 0L
    private var handler:
        (suspend (String, String) -> Boolean)? = null
    private var askHandler:
        (suspend (String, List<String>, Boolean) -> String?)? =
        null

    private fun lockedNow(): Boolean = try {
        AppLock.isLocked(activity)
    } catch (ignored: Throwable) {
        true
    }

    /**
     * Khula dabba tala lagte hi band: tala peeche
     * jaane ki chhoot beetne / PIN haalat badalne
     * se lag sakta hai, dabba khula rehte hue bhi.
     * Detach (onPause) pehle se band karta hai, par
     * screen saamne rehte tala lage toh yahi pahra
     * dabba band karke jawab na dega. Handler wapas
     * milta hai taaki finally me pahra hate.
     */
    private fun watchLock(
        gen: Long,
        cancel: () -> Unit
    ): android.os.Handler {
        val handler = android.os.Handler(
            android.os.Looper.getMainLooper()
        )
        lateinit var poll: Runnable
        poll = Runnable {
            try {
                if (!attached || gen != generation ||
                    lockedNow()
                ) {
                    cancel()
                } else {
                    handler.postDelayed(poll, 500L)
                }
            } catch (ignored: Throwable) {
            }
        }
        handler.postDelayed(poll, 500L)
        return handler
    }

    private fun newAskHandler(
        gen: Long
    ): suspend (String, List<String>, Boolean) -> String? =
        { question, options, multi ->
            // Chat wala raasta bhi wahi jaanch: kataar me
            // atka sawaal screen peeche jaane / tala lagne
            // ke baad card bankar na khule (dabbe wale
            // raaste me yeh jaanch pehle se thi, yaha nahi).
            if (!attached || gen != generation ||
                AppLock.isLocked(activity) ||
                activity.isFinishing || activity.isDestroyed
            ) {
                null
            } else if (activity is ChatActivity) {
                // Upar wali jaanch tool thread par hai; card
                // main thread par banta hai. Beech me screen
                // peeche chali jaye toh onPause ka card-band
                // pehle chal jata tha (card tab bana hi nahi
                // tha) aur card peeche wali screen par bankar
                // wapas aane par purane sawaal ka jawab le
                // sakta tha. Dabbe wale raasto ki tarah asal
                // jaanch main thread par, card banne se theek
                // pehle — showAskCard ka apna Main jaana yahi
                // se seedha (inline) chalta hai, beech me
                // onPause ghus hi nahi sakta.
                withContext(Dispatchers.Main) {
                    if (!attached || gen != generation ||
                        AppLock.isLocked(activity) ||
                        activity.isFinishing ||
                        activity.isDestroyed
                    ) {
                        null
                    } else {
                        (activity as ChatActivity)
                            .showAskCard(question, options, multi)
                    }
                }
            } else {
                askChoice(question, options, multi, gen)
            }
        }

    fun attach() {
        // Tala laga ho toh anumati dabba kisi ke saamne
        // nahi khulega — handler hi nahi lagega, jawab na.
        // Sirf attached=false kaafi nahi: is screen ka purana
        // handler laga reh jata toh yaad wali haan
        // (oncePerSession) ask() ki tala-jaanch tak pahunche
        // bina hi haan de deti. detach() sirf apna handler
        // hatata aur apne dabbe band karta hai.
        if (AppLock.isLocked(activity)) {
            detach()
            return
        }
        attached = true
        generation++
        val gen = generation
        val newHandler: suspend (String, String) -> Boolean =
            { title, detail -> ask(title, detail, gen) }
        val newAsk = newAskHandler(gen)
        handler = newHandler
        askHandler = newAsk
        try {
            ApprovalGate.handler = newHandler
            AskUserGate.handler = newAsk
        } catch (ignored: Throwable) {
        }
    }

    fun detach() {
        attached = false
        generation++
        try {
            val cancels = synchronized(activeCancels) {
                activeCancels.toList().also { activeCancels.clear() }
            }
            cancels.forEach { cancel ->
                try { cancel.invoke() } catch (ignored: Throwable) {}
            }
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
        multiSelect: Boolean = false,
        gen: Long = generation
    ): String? = withContext(Dispatchers.Main) {
        if (!attached || gen != generation ||
            AppLock.isLocked(activity) ||
            activity.isFinishing ||
            activity.isDestroyed
        ) {
            return@withContext null
        }
        val answer = CompletableDeferred<String?>()
        val picked = BooleanArray(options.size)
        // Tap-through jaal (ask() wala hi): kataar
        // wala dabba pehle wale ki jagah khule toh
        // double-tap seedha kisi option/Submit par
        // na pade — pehle 800ms chunav band.
        var shownAtMs = android.os.SystemClock
            .elapsedRealtime()
        fun tooSoon(): Boolean =
            android.os.SystemClock.elapsedRealtime() -
                shownAtMs < 800L
        val builder = AlertDialog.Builder(
            activity,
            android.R.style.Theme_Material_Dialog_Alert
        ).setTitle(question)
        if (multiSelect) {
            builder.setMultiChoiceItems(
                options.toTypedArray(), picked
            ) { dialog, which, checked ->
                if (tooSoon()) {
                    // Achanak laga tap wapas karo.
                    // §435: sirf dikhai wapas karna
                    // kaafi nahi — Android listener se
                    // pehle picked[] me click likh deta
                    // hai, isliye unchecked dikhne wala
                    // option Submit me chala jata tha.
                    picked[which] = !checked
                    (dialog as? AlertDialog)?.listView
                        ?.setItemChecked(which, !checked)
                } else {
                    picked[which] = checked
                }
            }
            builder.setPositiveButton("Submit") { _, _ ->
                if (tooSoon() || !attached ||
                    gen != generation || lockedNow()
                ) {
                    answer.complete(null)
                    return@setPositiveButton
                }
                val chosen = options.filterIndexed { i, _ -> picked[i] }
                answer.complete(
                    if (chosen.isEmpty()) null
                    else chosen.joinToString(", ")
                )
            }
        } else {
            builder.setItems(options.toTypedArray()) { _, which ->
                // Dabba click par band ho jata hai —
                // jaldi wala tap jawab nahi, null hai
                // (agent phir pooch sakta hai), warna
                // intezaar atka rehta.
                answer.complete(
                    if (tooSoon() || !attached ||
                        gen != generation || lockedNow()
                    ) {
                        null
                    } else {
                        options.getOrNull(which)
                    }
                )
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
        activeCancels.add(cancel)
        var lockWatch: android.os.Handler? = null
        try {
            shownAtMs = android.os.SystemClock
                .elapsedRealtime()
            dialog.show()
            lockWatch = watchLock(gen, cancel)
            try {
                dialog.window?.decorView
                    ?.filterTouchesWhenObscured = true
            } catch (ignored: Throwable) {
            }
            answer.await()
        } finally {
            try {
                lockWatch?.removeCallbacksAndMessages(null)
            } catch (ignored: Throwable) {
            }
            activeCancels.remove(cancel)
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
    private suspend fun ask(
        title: String, detail: String, gen: Long
    ): Boolean =
        withContext(Dispatchers.Main) {
            if (!attached || gen != generation ||
                AppLock.isLocked(activity) ||
            activity.isFinishing ||
                activity.isDestroyed
            ) {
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
                    // Dabba khulne ke baad tala lag gaya
                    // ho toh haan nahi lagegi — khulne
                    // samay ki jaanch kaafi nahi thi.
                    answer.complete(
                        attached && gen == generation &&
                            !lockedNow() &&
                            !activity.isFinishing &&
                            !activity.isDestroyed
                    )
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
            activeCancels.add(cancel)
            var lockWatch: android.os.Handler? = null
            try {
                dialog.show()
                lockWatch = watchLock(gen, cancel)
                // Tap-through jaal: dabba achanak khule
                // ya kataar wala dabba pehle wale ki
                // jagah khule toh neeche wali screen ka
                // tap / double-tap seedha "Yes" par na
                // pade — haan wala button kuch pal band.
                // Upar koi aur window ho (obscured) toh
                // tap bhi nahi lagega.
                try {
                    dialog.window?.decorView
                        ?.filterTouchesWhenObscured = true
                    val yes = dialog.getButton(
                        android.content.DialogInterface
                            .BUTTON_POSITIVE
                    )
                    yes?.isEnabled = false
                    yes?.postDelayed({
                        try {
                            if (dialog.isShowing &&
                                attached &&
                                gen == generation &&
                                !lockedNow()
                            ) {
                                yes.isEnabled = true
                            }
                        } catch (ignored: Throwable) {
                        }
                    }, 800L)
                } catch (ignored: Throwable) {
                }
                answer.await()
            } finally {
                try {
                    lockWatch?.removeCallbacksAndMessages(null)
                } catch (ignored: Throwable) {
                }
                activeCancels.remove(cancel)
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (ignored: Throwable) {
                }
            }
        }
}
