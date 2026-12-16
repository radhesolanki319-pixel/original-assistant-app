package com.radhe.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.radhe.assistant.core.PromptFence
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Screen control (computer_use) — Phase 7 ka bacha hissa.
 *
 * Yeh seva tabhi chalti hai jab user khud phone ki Accessibility
 * settings me jaakar ise chalu kare (Settings screen me button
 * hai). App khud ise chalu nahi kar sakti — yahi suraksha hai.
 *
 * Niyam:
 * - Screen ki koi recording/history nahi banti; event aate hi
 *   chhod diye jate hain. Sirf tool bulane par, user ki anumati
 *   ke baad, usi pal ki screen padhi jati hai.
 * - Password/OTP/card jaise rahasya dabbe ka text kabhi nahi
 *   padha jata, aur aise dabbe me type karna hamesha mana hai.
 *   Password dikh raha ho (isPassword band) tab bhi hint/id/
 *   varnan se pehchan kar rok lagti hai.
 * - Har raasta Throwable jaal me — seva app ko kabhi nahi girayegi.
 */
class ScreenControlService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try {
            super.onDestroy()
        } catch (ignored: Throwable) {
        }
    }

    /** Event rakhe nahi jate — koi recording nahi. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    /**
     * Rahasya dabba hai kya. Sirf isPassword kaafi nahi: password
     * dikhane par woh band ho jata hai, aur OTP/card dabbe aam
     * text dabbe hi hote hain. Hint, id aur varnan se pehchano.
     */
    private fun isSensitiveField(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val marks = listOfNotNull(
            try { node.hintText?.toString() } catch (ignored: Throwable) { null },
            try { node.viewIdResourceName } catch (ignored: Throwable) { null },
            node.contentDescription?.toString()
        ).joinToString(" ")
        // CamelCase id ("pinView", "passCode", "etPin",
        // "secretKey") shabd-seema wale jaal se nikal jate
        // the — bade akshar se pehle jagah daal kar wahi
        // jaanch chalao, warna aise dabbe me type bhi ho
        // jata tha aur text bhi dikh jata tha.
        val split = marks.replace(
            Regex("(?<=[a-z0-9])(?=[A-Z])"), " "
        )
        return SENSITIVE_MARK.containsMatchIn(marks) ||
            SENSITIVE_MARK.containsMatchIn(split)
    }

    /** Screen par likha OTP/code jaisa rahasya model tak nahi jayega. */
    private fun looksLikeSecretText(
        text: String,
        editable: Boolean = false
    ): Boolean {
        val clean = text.trim()
        if (SECRET_TEXT.containsMatchIn(clean)) return true
        if (DIGIT_ONLY_SECRET.matches(clean)) return true
        // Alag-alag dabbo wala OTP (har dabbe me ek ank) aur
        // 3-ank CVV: likhne wale dabbe me sirf ank hon toh
        // rahasya maan kar chhupao. Rakam wala dabba bhi
        // chhupega — suraksha ke liye woh keemat theek hai.
        if (editable && EDITABLE_DIGITS.matches(clean)) return true
        if (CARD_LIKE.matches(clean) &&
            clean.count { it.isDigit() } in 13..19
        ) {
            return true
        }
        return false
    }

    override fun onInterrupt() {
    }

    /**
     * Abhi saamne wali app ka (naam, package) — anumati
     * dabbe ke liye, taaki user ko pata ho kis app ki
     * screen padhi/chalayi jayegi. Naam na mile (system
     * window aadi) toh package hi naam ban jata hai.
     * Window hi na ho toh null. Kuch rakha nahi jata —
     * usi pal padha, wahi bhool gaya.
     */
    fun foregroundApp(): Pair<String, String>? = try {
        val pkg = rootInActiveWindow?.packageName
            ?.toString()?.takeIf { it.isNotBlank() }
        if (pkg == null) {
            null
        } else {
            val label = try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info)
                    .toString().takeIf { it.isNotBlank() }
            } catch (ignored: Throwable) {
                null
            }
            (label ?: pkg) to pkg
        }
    } catch (ignored: Throwable) {
        null
    }

    /** Abhi dikh rahi screen ka saaf naksha: text + click-layak cheezein. */
    fun readScreen(): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen padh nahi paya — koi khuli window nahi mili."
            val app = root.packageName?.toString().orEmpty()
            val lines = mutableListOf<String>()
            var seen = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (seen >= MAX_NODES || lines.size >= MAX_LINES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                val rawText = node.text?.toString()?.trim().orEmpty()
                val text = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawText, node.isEditable)
                ) {
                    "[rahasya dabba — text chhupa hai]"
                } else {
                    rawText
                }
                val rawDesc =
                    node.contentDescription?.toString()?.trim().orEmpty()
                // Description bhi text jitna hi rahasya ho sakta
                // hai (OTP/card wala varnan) — wahi mask lagega,
                // warna text chhupa par varnan se rahasya bahar.
                val desc = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawDesc)
                ) {
                    "[rahasya dabba — varnan chhupa hai]"
                } else {
                    rawDesc
                }
                val label = when {
                    text.isNotEmpty() -> text
                    desc.isNotEmpty() -> desc
                    else -> ""
                }
                if (label.isNotEmpty()) {
                    val marks = buildString {
                        if (node.isClickable) append(" [click]")
                        if (node.isEditable) append(" [type]")
                        if (node.isScrollable) append(" [scroll]")
                        if (node.isCheckable) {
                            append(if (node.isChecked) " [chalu]" else " [band]")
                        }
                    }
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    lines.add(
                        "  ".repeat(depth.coerceAtMost(6)) +
                            label.take(160) + marks +
                            " (${bounds.centerX()},${bounds.centerY()})"
                    )
                }
                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (ignored: Throwable) {
                        null
                    } ?: continue
                    walk(child, depth + 1)
                }
            }
            walk(root, 0)
            if (lines.isEmpty()) {
                "Screen par padhne layak text nahi mila (app: $app)."
            } else {
                ("Screen (app: $app):\n" + lines.joinToString("\n"))
                    .take(MAX_CHARS)
            }
        } catch (error: Throwable) {
            "Screen padhne me galti: ${PromptFence.strip(error.message ?: "anjaan wajah")}"
        }
    }

    /** Diye text wali cheez par click — pehle node action, warna tap. */
    suspend fun tapByText(wanted: String): String {
        val target = wanted.trim()
        if (target.isEmpty()) return "Click ke liye text khaali hai."
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — click nahi hua."
            val found = mutableListOf<AccessibilityNodeInfo>()
            var seen = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                // Badi/gehri screen par bina seema khoj thread
                // phasa sakti thi — node + gehraai seema-band.
                if (found.size >= 20 || seen >= MAX_SEARCH_NODES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                val rawText = node.text?.toString().orEmpty()
                val text = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawText, node.isEditable)
                ) "" else rawText
                val rawDesc = node.contentDescription?.toString().orEmpty()
                // Rahasya varnan se node khojna bhi band: warna
                // rahasya value bolkar usi dabbe par click ho
                // sakta tha jo screen_read me chhupaya gaya tha.
                val desc = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawDesc)
                ) "" else rawDesc
                if (text.contains(target, ignoreCase = true) ||
                    desc.contains(target, ignoreCase = true)
                ) {
                    found.add(node)
                }
                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (ignored: Throwable) {
                        null
                    } ?: continue
                    walk(child, depth + 1)
                }
            }
            walk(root, 0)
            if (found.isEmpty()) {
                return "\"${PromptFence.strip(target)}\" screen par nahi mila — pehle screen_read karo."
            }
            // Sabse chhota (sabse theek) match pehle.
            val best = found.minByOrNull {
                (it.text?.length ?: it.contentDescription?.length ?: 999)
            } ?: found.first()
            var node: AccessibilityNodeInfo? = best
            var hops = 0
            while (node != null && hops++ < MAX_DEPTH) {
                if (node.isClickable &&
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    return "\"${PromptFence.strip(target)}\" par click ho gaya."
                }
                node = node.parent
            }
            val bounds = Rect()
            best.getBoundsInScreen(bounds)
            if (tapAt(bounds.centerX(), bounds.centerY())) {
                "\"${PromptFence.strip(target)}\" par tap ho gaya."
            } else {
                "\"${PromptFence.strip(target)}\" mila par click nahi ho paya."
            }
        } catch (error: Throwable) {
            "Click me galti: ${PromptFence.strip(error.message ?: "anjaan wajah")}"
        }
    }

    /** Screen ke diye bindu par tap (gesture). */
    suspend fun tapAt(x: Int, y: Int): Boolean {
        if (x < 0 || y < 0) return false
        return try {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            // Seva beech me mar jaye toh callback kabhi
            // nahi aata tha aur tool hamesha latka rehta
            // tha — seema ke baad imaandar nakami.
            withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val ok = dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(
                                description: GestureDescription?
                            ) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(
                                description: GestureDescription?
                            ) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                    if (!ok && cont.isActive) cont.resume(false)
                }
            } ?: false
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Chune hue (focused) dabbe me text likho. Password/OTP/card
     * jaisa rahasya dabba hamesha mana. append=true toh purane
     * text ke aage judta hai.
     */
    fun typeText(text: String, append: Boolean): String {
        if (text.isEmpty()) return "Type karne ke liye text khaali hai."
        if (text.length > MAX_TYPE_CHARS) {
            return "Text bahut lamba hai (seema $MAX_TYPE_CHARS " +
                "akshar) — tukdo me bhejo."
        }
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — type nahi hua."
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return "Koi dabba chuna hua nahi hai — pehle dabbe par " +
                    "screen_tap karo, phir type karo."
            if (isSensitiveField(focused)) {
                return "Password/OTP/card jaise rahasya dabbe me " +
                    "type karna mana hai — yeh user khud karega."
            }
            if (!focused.isEditable) {
                return "Chuni hui cheez type karne wali nahi hai."
            }
            val old = if (append) {
                focused.text?.toString().orEmpty()
            } else {
                ""
            }
            if (old.length + text.length > MAX_SET_TEXT_CHARS) {
                // Purana text lakhon akshar ka ho toh poora
                // bundle bana kar bhejna transaction seema
                // par girta tha — imaandar mana, kata nahi.
                return "Dabbe me pehle se bahut lamba text " +
                    "hai — append nahi hoga, user khud jode."
            }
            val bundle = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    old + text
                )
            }
            if (focused.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT, bundle
                )
            ) {
                "Text likh diya gaya."
            } else {
                "Text likh nahi paya — app ne mana kiya."
            }
        } catch (error: Throwable) {
            "Type karne me galti: ${PromptFence.strip(error.message ?: "anjaan wajah")}"
        }
    }

    /** Screen ghumao — pehle scrollable node, warna swipe gesture. */
    suspend fun scrollScreen(forward: Boolean): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — scroll nahi hua."
            var scrollable: AccessibilityNodeInfo? = null
            var seen = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (scrollable != null || seen >= MAX_SEARCH_NODES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                if (node.isScrollable) {
                    scrollable = node
                    return
                }
                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (ignored: Throwable) {
                        null
                    } ?: continue
                    walk(child, depth + 1)
                }
            }
            walk(root, 0)
            val action = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scrollable?.performAction(action) == true) {
                return if (forward) "Screen neeche ghum gayi."
                else "Screen upar ghum gayi."
            }
            val bounds = Rect()
            root.getBoundsInScreen(bounds)
            val cx = bounds.centerX().toFloat()
            val fromY = if (forward) bounds.bottom * 0.75f
            else bounds.bottom * 0.25f
            val toY = if (forward) bounds.bottom * 0.25f
            else bounds.bottom * 0.75f
            val path = Path().apply {
                moveTo(cx, fromY)
                lineTo(cx, toY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
                .build()
            // Tap wala hi jaal: callback kho jaye toh
            // scroll tool hamesha latka na rahe.
            val ok = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val started = dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(
                                description: GestureDescription?
                            ) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(
                                description: GestureDescription?
                            ) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                    if (!started && cont.isActive) cont.resume(false)
                }
            } ?: false
            if (ok) "Screen ghum gayi." else "Screen ghum nahi payi."
        } catch (error: Throwable) {
            "Scroll me galti: ${PromptFence.strip(error.message ?: "anjaan wajah")}"
        }
    }

    /** Phone ke bade button: back / home / recents / notifications. */
    fun globalAction(name: String): String {
        val action = when (name.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return "Ajnabi action: ${PromptFence.strip(name)} " +
                "(back/home/recents/notifications me se ek do)."
        }
        return try {
            if (performGlobalAction(action)) {
                "$name ho gaya."
            } else {
                "$name nahi ho paya."
            }
        } catch (error: Throwable) {
            "$name me galti: ${PromptFence.strip(error.message ?: "anjaan wajah")}"
        }
    }

    companion object {
        @Volatile
        var instance: ScreenControlService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        private const val MAX_NODES = 400
        private const val MAX_SEARCH_NODES = 2_000
        private const val MAX_DEPTH = 40
        private const val MAX_TYPE_CHARS = 4_000
        private const val MAX_SET_TEXT_CHARS = 24_000
        private const val GESTURE_TIMEOUT_MS = 5_000L
        private const val MAX_LINES = 160
        private const val MAX_CHARS = 9_000

        private val SENSITIVE_MARK = Regex(
            "(?i)(password|passwd|passcode|one[\\s_-]?time|otp|cvv|cvc|" +
                "credit[\\s_-]?card|cardnumber|cardno|verification|security|" +
                "secret|token|mpin|pincode|upipin|" +
                "(^|[\\s_/-])card($|[\\s_/-])|" +
                "(^|[\\s_/-])(pin|code|auth)($|[\\s_/-]))"
        )
        // Rahasya shabd ank se pehle bhi aata hai ("Your code
        // is 482913") aur baad me bhi ("482913 is your OTP")
        // — dono kram pakdo. Sirf "code"/"pin" bhi kaafi hai.
        private val SECRET_TEXT = Regex(
            "(?i)(\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|password|passcode)\\b[^0-9]{0,40}[0-9]{3,8}" +
                "|[0-9]{3,8}[^0-9]{0,40}\\b(otp|one[\\s-]?time|" +
                "verification|security|code|pin|cvv|cvc|passcode)\\b)"
        )
        private val EDITABLE_DIGITS = Regex("^\\d{1,8}$")
        // Sirf ank wala chhota text (OTP dabbe ka "482913") aur
        // card-aakar (13-19 ank, beech me space/dash ho sakta
        // hai) — hint "Enter code"/"Card" ho tab bhi rahasya.
        private val DIGIT_ONLY_SECRET = Regex("^\\d{4,8}$")
        private val CARD_LIKE = Regex("^\\d[\\d -]{11,21}\\d$")
    }
}
