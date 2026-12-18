package com.radhe.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.radhe.assistant.core.CrashRecorder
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

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // User seva band kare toh instance saaf: warna
        // isRunning jhootha chalu dikhata rehta tha aur
        // tool band seva par kaam ki koshish karte the.
        if (instance === this) instance = null
        return try {
            super.onUnbind(intent)
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Anumati wali app hi saamne hai kya (root usi pal ka). */
    private fun appChanged(
        root: AccessibilityNodeInfo,
        expectedPackage: String?
    ): Boolean = expectedPackage != null &&
        root.packageName?.toString() != expectedPackage

    private fun cappedText(
        value: CharSequence?,
        cap: Int
    ): String = value?.let {
        it.subSequence(0, minOf(it.length, cap)).toString()
    }.orEmpty()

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
        // inputType ki pehchan (§345): "show password"
        // par isPassword band ho jata hai, par dabbe
        // ka inputType password-variation hi rehta
        // hai (visible/web/number password samet).
        // Hint/id generic hon tab bhi yahi pakdega.
        try {
            val inputType = node.inputType
            val variation = inputType and
                android.text.InputType.TYPE_MASK_VARIATION
            if (variation ==
                android.text.InputType
                    .TYPE_TEXT_VARIATION_PASSWORD ||
                variation ==
                android.text.InputType
                    .TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation ==
                android.text.InputType
                    .TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation ==
                android.text.InputType
                    .TYPE_NUMBER_VARIATION_PASSWORD
            ) {
                return true
            }
        } catch (ignored: Throwable) {
        }
        // Nishan seema-band: dusri app ka lakhon-akshar
        // varnan har node par regex me ghusna thread
        // phasa sakta tha; pehchan shuru me hi hoti hai.
        val marks = listOfNotNull(
            try { cappedText(node.hintText, 256) } catch (ignored: Throwable) { null },
            try { node.viewIdResourceName?.take(256) } catch (ignored: Throwable) { null },
            cappedText(node.contentDescription, 256)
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
        // Aas-paas ke viram-chinh ("482913.",
        // "(482913)") bandhe jaal ko chooka dete
        // the — pehle woh hatao, phir jaancho.
        val clean = text.trim().trim(
            '.', ',', ':', ';', '(', ')', '[', ']',
            '{', '}', '<', '>', '"', '\'', '!', '?',
            '।', '…'
        ).trim()
        if (SECRET_TEXT.containsMatchIn(clean)) return true
        // Akshar+ank wala code ("A1B2C3 is your code")
        // aur bina-shabd wala OTP ("482913 is valid for
        // 10 minutes") ank-wale jaal se nikal jata tha.
        if (ALNUM_SECRET_TEXT.containsMatchIn(clean)) return true
        if (VALID_DIGIT_SECRET.containsMatchIn(clean)) return true
        if (DIGIT_ONLY_SECRET.matches(clean)) return true
        // Jagah/dash se baanta OTP ("48 29 13",
        // "4 8 2 9 1 3", "482-913") ank-only jaal se
        // nikal jata tha aur screen_read me dikhta tha.
        if (SPACED_DIGIT_SECRET.matches(clean)) return true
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
        // Vaakya ke beech ghusa card/Aadhaar number
        // ("Card 4111 1111 1111 1111 expires…",
        // "Aadhaar 1234 5678 9012") upar wale bandhe
        // jaal se nikal jata tha aur screen_read me
        // poora dikhta tha. 12-19 ank ka lagatar
        // samooh (space/dash ke saath) rahasya hai —
        // lamba order number bhi chhupega, woh keemat
        // suraksha ke liye theek hai.
        if (LONG_DIGIT_RUN.containsMatchIn(clean)) {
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
    fun readScreen(expectedPackage: String? = null): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen padh nahi paya — koi khuli window nahi mili."
            if (appChanged(root, expectedPackage)) {
                return "Saamne wali app badal gayi — screen " +
                    "nahi padhi, nayi anumati lagegi."
            }
            val app = root.packageName?.toString().orEmpty()
            val lines = mutableListOf<String>()
            // Har line ka label sirf 1-2 ank hai kya —
            // alag-alag dabbo wala display OTP har
            // node par alag jaanch paar kar jata tha
            // aur model ank jod leta tha. Kataar
            // baad me ek saath mask hogi.
            val digitOnlyLine = mutableListOf<Boolean>()
            var seen = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (seen >= MAX_NODES || lines.size >= MAX_LINES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                // Dikhna 160 akshar hai; jaanch ke liye
                // 512 kaafi — lakhon-akshar text regex/
                // copy me thread nahi phasayega.
                val rawText = cappedText(node.text, 512).trim()
                val text = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawText, node.isEditable)
                ) {
                    "[rahasya dabba — text chhupa hai]"
                } else {
                    rawText
                }
                val rawDesc =
                    cappedText(node.contentDescription, 512).trim()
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
                    digitOnlyLine.add(
                        label.length in 1..2 &&
                            label.all { it.isDigit() }
                    )
                }
                for (i in 0 until node.childCount) {
                    // Seema puri ho toh bhai-behen ginna
                    // bhi band: pehle walk turant lautta
                    // tha par getChild har bache par
                    // chalta rehta tha (lakhon bache =
                    // thread phasa, seema bekaar).
                    if (seen >= MAX_NODES ||
                        lines.size >= MAX_LINES
                    ) break
                    val child = try {
                        node.getChild(i)
                    } catch (ignored: Throwable) {
                        null
                    } ?: continue
                    walk(child, depth + 1)
                }
            }
            walk(root, 0)
            // Lage hue 1-2 ank wale dabbo ki kataar
            // (kul 4+ ank) ek hi OTP hai — poori
            // kataar mask karo, ank alag-alag
            // model tak nahi jayenge. Akele 1-2 ank
            // (ginti/badge) waisi hi dikhegi.
            var runStart = -1
            var runDigits = 0
            fun maskRun(endExclusive: Int) {
                if (runStart >= 0 && runDigits >= 4) {
                    for (i in runStart until endExclusive) {
                        lines[i] =
                            "[rahasya dabba — text chhupa hai]"
                    }
                }
                runStart = -1
                runDigits = 0
            }
            for (i in lines.indices) {
                if (digitOnlyLine.getOrElse(i) { false }) {
                    if (runStart < 0) runStart = i
                    // Label 1-2 ank ka hai; line se
                    // ank ginna coordinates bhi gin
                    // lega, isliye kataar ki lambai
                    // hi kam-se-kam ank hai (har
                    // dabba kam se kam 1 ank).
                    runDigits++
                } else {
                    maskRun(i)
                }
            }
            maskRun(lines.size)
            if (lines.isEmpty()) {
                "Screen par padhne layak text nahi mila (app: $app)."
            } else {
                ("Screen (app: $app):\n" + lines.joinToString("\n"))
                    .take(MAX_CHARS)
            }
        } catch (error: Throwable) {
            "Screen padhne me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
        }
    }

    /** Diye text wali cheez par click — pehle node action, warna tap. */
    suspend fun tapByText(
        wanted: String,
        expectedPackage: String? = null,
        exactOnly: Boolean = false
    ): String {
        val target = wanted.trim()
        if (target.isEmpty()) return "Click ke liye text khaali hai."
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — click nahi hua."
            if (appChanged(root, expectedPackage)) {
                return "Saamne wali app badal gayi — click " +
                    "nahi hua, nayi anumati lagegi."
            }
            val found = mutableListOf<Triple<AccessibilityNodeInfo, Boolean, Int>>()
            var seen = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                // Badi/gehri screen par bina seema khoj thread
                // phasa sakti thi — node + gehraai seema-band.
                // Substring match 20 bhar jayein toh bhi
                // exact khoj aage chalegi (§345): pehle
                // baad wala asal "Delete" button khoj me
                // aata hi nahi tha, substring dab jata tha.
                if (seen >= MAX_SEARCH_NODES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                val rawText = cappedText(node.text, 8_192)
                val text = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawText, node.isEditable)
                ) "" else rawText
                val rawDesc = cappedText(node.contentDescription, 8_192)
                // Rahasya varnan se node khojna bhi band: warna
                // rahasya value bolkar usi dabbe par click ho
                // sakta tha jo screen_read me chhupaya gaya tha.
                val desc = if (isSensitiveField(node) ||
                    looksLikeSecretText(rawDesc)
                ) "" else rawDesc
                // Chhupa/band node match nahi hoga
                // (§345): pehle dikhai na dene wala ya
                // disabled node milkar uske clickable
                // purvaj ko daba deta tha.
                val nodeBounds = Rect()
                try {
                    node.getBoundsInScreen(nodeBounds)
                } catch (ignored: Throwable) {
                }
                val tappableShape = try {
                    node.isVisibleToUser && node.isEnabled &&
                        nodeBounds.width() > 0 &&
                        nodeBounds.height() > 0
                } catch (ignored: Throwable) {
                    false
                }
                // exactOnly: "Play" khojte hue
                // "Playlists" dab jata tha (music
                // ladder) — wahan substring band.
                val textHit = if (exactOnly) {
                    text.trim().equals(target, true)
                } else {
                    text.contains(target, ignoreCase = true)
                }
                val descHit = if (exactOnly) {
                    desc.trim().equals(target, true)
                } else {
                    desc.contains(target, ignoreCase = true)
                }
                if (tappableShape && (textHit || descHit)) {
                    // Pakka barabar wala match pehle:
                    // "Delete" khojne par chhota substring
                    // match "Do not delete" jeet jata tha
                    // aur galat cheez dab jati thi. Lambai
                    // bhi usi hisse ki jis se match hua —
                    // dusre (chhupe) hisse ki nahi.
                    val exact =
                        text.trim().equals(target, true) ||
                            desc.trim().equals(target, true)
                    val matchLen = minOf(
                        if (textHit) {
                            text.trim().length
                        } else {
                            Int.MAX_VALUE
                        },
                        if (descHit) {
                            desc.trim().length
                        } else {
                            Int.MAX_VALUE
                        }
                    )
                    if (exact || found.size < 20) {
                        found.add(Triple(node, exact, matchLen))
                    }
                }
                for (i in 0 until node.childCount) {
                    if (seen >= MAX_SEARCH_NODES) break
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
            // Ek jaise do exact button alag jagah hon
            // toh pehla chup-chaap nahi dabega (§345)
            // — konsa wala, user ko pata hi nahi
            // chalta tha. Ek hi button ke parent/
            // child node ek hi bindu par hote hain,
            // woh dohra nahi gina jayega.
            val exactCenters = found.filter { it.second }
                .map { item ->
                    val b = Rect()
                    try {
                        item.first.getBoundsInScreen(b)
                    } catch (ignored: Throwable) {
                    }
                    b.centerX() to b.centerY()
                }
                .fold(mutableListOf<Pair<Int, Int>>()) { acc, c ->
                    if (acc.none {
                            kotlin.math.abs(it.first - c.first) <= 24 &&
                                kotlin.math.abs(it.second - c.second) <= 24
                        }
                    ) {
                        acc.add(c)
                    }
                    acc
                }
            if (exactCenters.size > 1) {
                return "\"${PromptFence.strip(target)}\" " +
                    "screen par ${exactCenters.size} jagah " +
                    "hai — konsa wala dabau, pakka nahi. " +
                    "screen_read karke bindu (x,y) do."
            }
            // Pakka barabar match ho toh wahi, warna
            // sabse chhota (sabse theek) substring match.
            val exactFound = found.filter { it.second }
            val best = (exactFound.ifEmpty { found })
                .minByOrNull { it.third }?.first
                ?: found.first().first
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
            if (tapAt(
                    bounds.centerX(), bounds.centerY(),
                    expectedPackage
                )
            ) {
                "\"${PromptFence.strip(target)}\" par tap ho gaya."
            } else {
                "\"${PromptFence.strip(target)}\" mila par click nahi ho paya."
            }
        } catch (error: Throwable) {
            "Click me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
        }
    }

    /** Screen ke diye bindu par tap (gesture). */
    suspend fun tapAt(
        x: Int,
        y: Int,
        expectedPackage: String? = null
    ): Boolean {
        if (x < 0 || y < 0) return false
        return try {
            // Bindu anumati wali window ke andar hi ho:
            // split-screen me dusri app ke hisse par tap
            // us app ki bina-anumati click thi, aur
            // screen se bahar ka bindu "tap ho gaya"
            // jhootha bhi ban sakta tha.
            val root = rootInActiveWindow ?: return false
            if (appChanged(root, expectedPackage)) return false
            val bounds = Rect()
            root.getBoundsInScreen(bounds)
            if (x < bounds.left || x >= bounds.right ||
                y < bounds.top || y >= bounds.bottom
            ) {
                return false
            }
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
    fun typeText(
        text: String,
        append: Boolean,
        expectedPackage: String? = null
    ): String {
        if (text.isEmpty()) return "Type karne ke liye text khaali hai."
        if (text.length > MAX_TYPE_CHARS) {
            return "Text bahut lamba hai (seema $MAX_TYPE_CHARS " +
                "akshar) — tukdo me bhejo."
        }
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — type nahi hua."
            if (appChanged(root, expectedPackage)) {
                return "Saamne wali app badal gayi — type " +
                    "nahi hua, nayi anumati lagegi."
            }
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
            // Lambai pehle, copy baad me: lakhon-akshar
            // purana text toString karke memory me
            // laana hi galti thi, seema baad me lagti thi.
            val oldSeq = if (append) focused.text else null
            if ((oldSeq?.length ?: 0) + text.length >
                MAX_SET_TEXT_CHARS
            ) {
                // Purana text lakhon akshar ka ho toh poora
                // bundle bana kar bhejna transaction seema
                // par girta tha — imaandar mana, kata nahi.
                return "Dabbe me pehle se bahut lamba text " +
                    "hai — append nahi hoga, user khud jode."
            }
            val old = oldSeq?.toString().orEmpty()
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
            "Type karne me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
        }
    }

    /** Screen ghumao — pehle scrollable node, warna swipe gesture. */
    suspend fun scrollScreen(
        forward: Boolean,
        expectedPackage: String? = null
    ): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — scroll nahi hua."
            if (appChanged(root, expectedPackage)) {
                return "Saamne wali app badal gayi — scroll " +
                    "nahi hua, nayi anumati lagegi."
            }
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
                    if (scrollable != null ||
                        seen >= MAX_SEARCH_NODES
                    ) break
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
            if (bounds.width() <= 0 || bounds.height() <= 0) {
                return "Screen ghum nahi payi."
            }
            // Upar wala kinara jodo: split-screen ke
            // neeche wale hisse me purana hisaab swipe
            // ko upar wali app me le jata tha.
            val cx = bounds.centerX().toFloat()
            val top = bounds.top.toFloat()
            val height = bounds.height().toFloat()
            val fromY = top +
                if (forward) height * 0.75f else height * 0.25f
            val toY = top +
                if (forward) height * 0.25f else height * 0.75f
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
            "Scroll me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
        }
    }

    /** Phone ke bade button: back / home / recents / notifications. */
    fun globalAction(
        name: String,
        expectedPackage: String? = null
    ): String {
        val action = when (name.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return "Ajnabi action: " +
                "${PromptFence.strip(name.take(40))} " +
                "(back/home/recents/notifications me se ek do)."
        }
        return try {
            if (expectedPackage != null) {
                val pkg = try {
                    rootInActiveWindow?.packageName?.toString()
                } catch (ignored: Throwable) {
                    null
                }
                if (pkg != expectedPackage) {
                    return "Saamne wali app badal gayi — " +
                        "button nahi daba, nayi anumati lagegi."
                }
            }
            if (performGlobalAction(action)) {
                "$name ho gaya."
            } else {
                "$name nahi ho paya."
            }
        } catch (error: Throwable) {
            "$name me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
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
                // Aadhaar/PAN/UPI/bank dabbe (§345):
                // pehle suchi me the hi nahi, text
                // dikh bhi jata tha aur type bhi.
                "aadhaar|aadhar|ifsc|bank[\\s_-]?account|" +
                "account[\\s_-]?(number|no)|" +
                "(^|[\\s_/-])(pan|upi|vpa)($|[\\s_/-])|" +
                "(^|[\\s_/-])card($|[\\s_/-])|" +
                // "etPass"/"user_pwd" jaise naam: pass/pwd
                // shabd-seema par hi, "passenger" par nahi.
                "(^|[\\s_/-])(pin|code|auth|pass|pwd)($|[\\s_/-]))"
        )
        // Rahasya shabd ank se pehle bhi aata hai ("Your code
        // is 482913") aur baad me bhi ("482913 is your OTP")
        // — dono kram pakdo. Sirf "code"/"pin" bhi kaafi hai.
        private val SECRET_TEXT = Regex(
            "(?i)(\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|password|passcode|authentication|" +
                "authenticator|login|2fa|totp)\\b[^0-9]{0,40}" +
                "(?:[0-9][ -]?){3,8}" +
                "|(?:[0-9][ -]?){3,8}[^0-9]{0,40}" +
                "\\b(otp|one[\\s-]?time|" +
                "verification|security|code|pin|cvv|cvc|passcode|" +
                "authentication|authenticator|login|2fa|totp)\\b)"
        )
        private val ALNUM_SECRET_TEXT = Regex(
            "(?i)(\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|passcode|authentication|" +
                "authenticator|login|2fa|totp)\\b[^0-9]{0,40}" +
                "(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])" +
                "[A-Za-z0-9]{4,8}\\b" +
                "|\\b(?=[A-Za-z0-9]*[0-9])" +
                "(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,8}" +
                "[^0-9]{0,40}" +
                "\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|passcode|authentication|" +
                "authenticator|login|2fa|totp)\\b)"
        )
        private val VALID_DIGIT_SECRET = Regex(
            "(?i)(?:[0-9][ -]?){3,8}[^0-9]{0,40}" +
                "\\b(valid|expires|expiry)\\b"
        )
        private val SPACED_DIGIT_SECRET = Regex(
            "^(?:\\d[ -]){3,7}\\d$" +
                "|^\\d{2}(?:[ -]\\d{2}){2,3}$" +
                "|^\\d{3}(?:[ -]\\d{3}){1,2}$"
        )
        private val EDITABLE_DIGITS = Regex("^\\d{1,8}$")
        // Sirf ank wala chhota text (OTP dabbe ka "482913") aur
        // card-aakar (13-19 ank, beech me space/dash ho sakta
        // hai) — hint "Enter code"/"Card" ho tab bhi rahasya.
        private val DIGIT_ONLY_SECRET = Regex("^\\d{4,8}$")
        private val CARD_LIKE = Regex("^\\d[\\d -]{11,21}\\d$")
        // 12-19 ank, beech me ek-ek space/dash chalega.
        // Ank se pehle/peeche ank ya dash-space wala
        // ank ho toh woh aur lamba samooh hai — wahi
        // ginati asal hai, aadha tukda nahi.
        private val LONG_DIGIT_RUN = Regex(
            "(?<!\\d)(?:\\d[ -]?){11,18}\\d(?!\\d)(?![ -]\\d)"
        )
    }
}
