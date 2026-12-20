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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    // Mutating kaam (tap/type/scroll/global) ek
    // samay par ek hi: pehle do maang ek saath
    // chal sakti thi — ek ka gesture dusre ke
    // type/scroll ke beech ghus kar galat dabbe/
    // screen par asar kar sakta tha. Mutex
    // coroutine wala hai, thread-band taala nahi:
    // saare caller suspend ya runBlocking me hain
    // (ScreenTools/MusicTools/MuseDoor), isliye
    // intezaar me thread nahi phansta, aur gesture
    // ke paar coroutine thread badal jaye tab bhi
    // taala sahi khulta hai (ReentrantLock wahan
    // girta). tapByText ke andar wala tapAt
    // unlocked internal raasta leta hai — dohra
    // taala deadlock nahi banega.
    private val mutationMutex = Mutex()

    /**
     * Perform/dispatch se thik pehle taaza root par
     * package+fingerprint dobara jaancho: khoj/walk
     * ke dauraan screen badal gayi ho toh purana
     * node/bindoo nayi screen par nahi chalega.
     * Taaza root na mile/gire toh badli hui maano
     * (fail-closed).
     */
    private fun freshScreenChanged(
        expectedPackage: String?,
        expectedFingerprint: String?
    ): Boolean = try {
        val fresh = rootInActiveWindow
        fresh == null ||
            appChanged(fresh, expectedPackage) ||
            screenChanged(fresh, expectedFingerprint)
    } catch (ignored: Throwable) {
        true
    }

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

    /**
     * Refresh ke baad node ka label ab bhi wahi
     * nishana hai kya (rahasya dabba kabhi nahi).
     * Khoj wala hi niyam: exactOnly par pakka
     * barabar, warna substring.
     */
    private fun nodeMatchesTarget(
        node: AccessibilityNodeInfo,
        target: String,
        exactOnly: Boolean,
        pattern: Regex? = null,
        viewIdPattern: Regex? = null
    ): Boolean = try {
        if (isSensitiveField(node)) {
            false
        } else {
            val rawText = cappedText(node.text, 8_192)
            val text = if (
                looksLikeSecretText(rawText, node.isEditable)
            ) "" else rawText
            val rawDesc =
                cappedText(node.contentDescription, 8_192)
            val desc = if (looksLikeSecretText(rawDesc)) {
                ""
            } else {
                rawDesc
            }
            if (pattern != null || viewIdPattern != null) {
                val viewId = try {
                    node.viewIdResourceName.orEmpty()
                } catch (ignored: Throwable) {
                    ""
                }
                (pattern != null &&
                    (pattern.matches(text.trim()) ||
                        pattern.matches(desc.trim()))) ||
                    (viewIdPattern != null &&
                        viewIdPattern.containsMatchIn(viewId) &&
                        !viewId.lowercase().contains("playlist"))
            } else if (exactOnly) {
                text.trim().equals(target, true) ||
                    desc.trim().equals(target, true)
            } else {
                text.contains(target, ignoreCase = true) ||
                    desc.contains(target, ignoreCase = true)
            }
        }
    } catch (ignored: Throwable) {
        false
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

    /** Ek hi root se app + screen pehchan (anumati bandhan). */
    class ForegroundCapture(
        val label: String,
        val packageName: String,
        val fingerprint: String,
        val focusedDescriptor: String?,
        val focusedSensitive: Boolean
    )

    /**
     * Anumati dabbe ke liye ek hi pal ki pehchan: app ka
     * naam/package, screen ka structural fingerprint aur
     * (type ke liye) chune hue dabbe ki pehchan — sab ek
     * hi root se. Alag-alag pal me lene se dabbe me ek
     * screen aur token me dusri bandh sakti thi.
     * Fingerprint me text/varnan bilkul nahi: ghadi, badge,
     * message, vigyapan ka text badalne se woh nahi
     * badlega; layout/screen badalne se badlega.
     * Seema imaandari se: ek-jaise layout wali dusri
     * screen (chat A -> chat B, WebView page) skeleton
     * se nahi pakdi jayegi.
     */
    fun foregroundCapture(): ForegroundCapture? = try {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
            ?.takeIf { it.isNotBlank() }
        if (root == null || pkg == null) {
            null
        } else {
            val label = try {
                val info =
                    packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info)
                    .toString().takeIf { it.isNotBlank() }
            } catch (ignored: Throwable) {
                null
            }
            val focused = try {
                root.findFocus(
                    AccessibilityNodeInfo.FOCUS_INPUT
                )
            } catch (ignored: Throwable) {
                null
            }
            ForegroundCapture(
                label ?: pkg,
                pkg,
                screenFingerprint(root),
                focused?.let { nodeDescriptor(it) },
                focused?.let { isSensitiveField(it) } ?: false
            )
        }
    } catch (ignored: Throwable) {
        null
    }

    /** Node ki structural pehchan — text kabhi nahi. */
    private fun nodeDescriptor(
        node: AccessibilityNodeInfo
    ): String {
        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (ignored: Throwable) {
        }
        // 8px quantization: chhoti hil-dul (scroll ki
        // halki sarak) fingerprint nahi todegi, asal
        // layout badlav todegi.
        fun q(value: Int): Int = value shr 3
        return buildString {
            append(node.className?.toString().orEmpty())
            append('|')
            append(
                try {
                    node.viewIdResourceName.orEmpty()
                } catch (ignored: Throwable) {
                    ""
                }
            )
            append('|')
            append(q(bounds.left)).append(',')
            append(q(bounds.top)).append(',')
            append(q(bounds.right)).append(',')
            append(q(bounds.bottom)).append('|')
            if (node.isClickable) append('c')
            if (node.isEditable) append('e')
            if (node.isScrollable) append('s')
            if (node.isCheckable) append('k')
            if (node.isEnabled) append('n')
            if (node.isVisibleToUser) append('v')
        }
    }

    /**
     * Screen ka structural fingerprint: sirf interactive
     * node (click/type/scroll/check) ke descriptor +
     * root window bounds, seema-band walk me.
     */
    private fun screenFingerprint(
        root: AccessibilityNodeInfo
    ): String {
        val parts = StringBuilder()
        val rootBounds = Rect()
        try {
            root.getBoundsInScreen(rootBounds)
        } catch (ignored: Throwable) {
        }
        parts.append(rootBounds.left).append(',')
            .append(rootBounds.top).append(',')
            .append(rootBounds.right).append(',')
            .append(rootBounds.bottom).append(';')
        var seen = 0
        // §483: getChild koshish bhi gino — null
        // bachon wala vishaal childCount seen
        // badhata hi nahi tha, loop arabon IPC
        // tak phasa rehta tha.
        var attempts = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (seen >= MAX_SEARCH_NODES ||
                depth > MAX_DEPTH
            ) return
            seen++
            val interactive = try {
                node.isClickable || node.isEditable ||
                    node.isScrollable || node.isCheckable
            } catch (ignored: Throwable) {
                false
            }
            if (interactive) {
                parts.append(nodeDescriptor(node))
                    .append(';')
            }
            for (i in 0 until node.childCount) {
                if (seen >= MAX_SEARCH_NODES ||
                    ++attempts > MAX_SEARCH_NODES * 4
                ) break
                val child = try {
                    node.getChild(i)
                } catch (ignored: Throwable) {
                    null
                } ?: continue
                walk(child, depth + 1)
            }
        }
        try {
            walk(root, 0)
        } catch (ignored: Throwable) {
        }
        val digest = try {
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(
                    parts.toString()
                        .toByteArray(Charsets.UTF_8)
                )
        } catch (ignored: Throwable) {
            return parts.toString().hashCode().toString()
        }
        return digest.take(8).joinToString("") {
            "%02x".format(it)
        }
    }

    /** Anumati wali screen hi hai kya (usi root par). */
    private fun screenChanged(
        root: AccessibilityNodeInfo,
        expectedFingerprint: String?
    ): Boolean = !expectedFingerprint.isNullOrBlank() &&
        screenFingerprint(root) != expectedFingerprint

    /**
     * Bindu ke upar koi dusri window (PiP, keyboard,
     * heads-up, overlay) hai kya. Gesture screen ke
     * bindu par sabse upar wali window ko jata hai —
     * anumati wali app ke bounds ke andar hona kaafi
     * nahi tha. Windows suchi khaali mile (kuch OEM)
     * toh purana vyavhaar: anjaan = rok nahi, warna
     * coordinate tap us phone par mar jayega. Jaanch
     * aur dispatch ke beech girti heads-up phir bhi
     * lag sakti hai — pal chhota hai, pura band nahi.
     */
    private fun occluderAt(
        x: Int,
        y: Int,
        activeWindowId: Int
    ): Boolean = try {
        val list = windows.orEmpty()
        if (list.isEmpty()) {
            false
        } else {
            val activeLayer = list.firstOrNull {
                it.id == activeWindowId
            }?.layer
            list.any { window ->
                if (window.id == activeWindowId) {
                    false
                } else {
                    val bounds = Rect()
                    try {
                        window.getBoundsInScreen(bounds)
                    } catch (ignored: Throwable) {
                    }
                    val covers = x >= bounds.left &&
                        x < bounds.right &&
                        y >= bounds.top &&
                        y < bounds.bottom
                    covers && if (activeLayer == null) {
                        window.type !=
                            android.view.accessibility
                                .AccessibilityWindowInfo
                                .TYPE_APPLICATION
                    } else {
                        window.layer > activeLayer
                    }
                }
            }
        }
    } catch (ignored: Throwable) {
        false
    }

    /** Abhi dikh rahi screen ka saaf naksha: text + click-layak cheezein. */
    fun readScreen(
        expectedPackage: String? = null,
        expectedFingerprint: String? = null
    ): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen padh nahi paya — koi khuli window nahi mili."
            if (appChanged(root, expectedPackage) ||
                screenChanged(root, expectedFingerprint)
            ) {
                return "Saamne wali app/screen badal gayi — " +
                    "screen nahi padhi, nayi anumati lagegi."
            }
            val app = root.packageName?.toString().orEmpty()
            val lines = mutableListOf<String>()
            // Har line ka label sirf 1-2 ank hai kya —
            // alag-alag dabbo wala display OTP har
            // node par alag jaanch paar kar jata tha
            // aur model ank jod leta tha. Kataar
            // baad me ek saath mask hogi.
            val digitOnlyLine = mutableListOf<Int>()
            // Alag dabbo wala akshar+ank code ("A1","B2"
            // ya "AB","12","CD"): har line ka chhota
            // (1-3) akshar-ank token, separator ke liye
            // khaali-nishan, warna "". Kataar baad me
            // ank-OTP wali hi tarah mask hogi.
            val alnumLine = mutableListOf<String>()
            var seen = 0
            // Kuch kata hai kya — kata ho toh jawab ke
            // ant me nishan lagega, warna aadhi screen
            // poori lagti thi aur model usi par faisla
            // kar leta tha. Nishan sirf tab jab asal me
            // kuch chhoota ho: seema theek ant par puri
            // ho aur aage kuch bacha hi na ho toh nahi.
            var kata = false
            var attempts = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (seen >= MAX_NODES || lines.size >= MAX_LINES ||
                    depth > MAX_DEPTH
                ) {
                    // Yeh node bina padhe chhoota —
                    // screen ka hissa kata hai.
                    kata = true
                    return
                }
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
                // Sirf dikh rahi screen (§384): anumati
                // dikh rahi screen ki hai, par tree me
                // off-screen list item / band drawer /
                // chhupa fragment bhi aata hai — unka
                // text model tak jata tha. Na-dikhne
                // wale node ka label nahi jayega; bache
                // phir bhi padhe jayenge (kuch container
                // khud na-dikhne wale hote hain, bache
                // dikhte hain). Tap raaste par yahi
                // jaanch pehle se thi.
                val visible = depth == 0 ||
                    node.isVisibleToUser
                if (label.isNotEmpty() && visible) {
                    if (label.length > 160) kata = true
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
                    // §388: 1-3 ank wale dabbe (2+2+2
                    // aur 3+3 OTP roop bhi) — asal ank
                    // ginati rakho, dabbe nahi.
                    digitOnlyLine.add(
                        if (label.length in 1..3 &&
                            label.all { it.isDigit() }
                        ) {
                            label.length
                        } else if (label.length in 1..2 &&
                            label.none { it.isDigit() } &&
                            label.none { it.isLetter() }
                        ) {
                            // §401: dabbo ke beech ka
                            // separator ("-"/"•") kataar
                            // nahi todega — warna har
                            // ank alag line me nikal
                            // jata tha.
                            -1
                        } else {
                            0
                        }
                    )
                    alnumLine.add(
                        when {
                            label.length in 1..3 &&
                                label.all {
                                    it.isLetterOrDigit()
                                } -> label
                            label.length in 1..2 &&
                                label.none { it.isDigit() } &&
                                label.none {
                                    it.isLetter()
                                } -> "\u0000"
                            else -> ""
                        }
                    )
                }
                for (i in 0 until node.childCount) {
                    // Seema puri ho toh bhai-behen ginna
                    // bhi band: pehle walk turant lautta
                    // tha par getChild har bache par
                    // chalta rehta tha (lakhon bache =
                    // thread phasa, seema bekaar).
                    if (seen >= MAX_NODES ||
                        lines.size >= MAX_LINES ||
                        ++attempts > MAX_NODES * 4
                    ) {
                        // Bache hue bhai-behen bina padhe
                        // chhoote — kata nishan lagega.
                        kata = true
                        break
                    }
                    val child = try {
                        node.getChild(i)
                    } catch (ignored: Throwable) {
                        null
                    } ?: continue
                    walk(child, depth + 1)
                }
            }
            walk(root, 0)
            // Walk ke baad bhi taaza jaanch: walk ke
            // dauraan screen badal gayi ho toh purani
            // screen ka text nayi anumati ke naam par
            // model tak nahi jayega.
            if (freshScreenChanged(
                    expectedPackage, expectedFingerprint
                )
            ) {
                return "Saamne wali app/screen badal gayi — " +
                    "screen nahi padhi, nayi anumati lagegi."
            }
            // Lage hue 1-3 ank wale dabbo ki kataar
            // (kul 4+ ank) ek hi OTP hai — poori
            // kataar mask karo, ank alag-alag
            // model tak nahi jayenge. Akele chhote
            // ank (ginti/badge) waise hi dikhenge.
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
                val digits =
                    digitOnlyLine.getOrElse(i) { 0 }
                if (digits > 0) {
                    if (runStart < 0) runStart = i
                    // §388: pehle har dabba 1 gina
                    // jata tha — 2+2+2 (kul 6 ank)
                    // kataar 3 gin kar mask se bach
                    // jati thi. Ab asal ank judte hain.
                    runDigits += digits
                } else if (digits < 0 && runStart >= 0) {
                    // Separator kataar ke andar hai —
                    // mask hoga toh woh bhi saath.
                    continue
                } else {
                    maskRun(i)
                }
            }
            maskRun(lines.size)
            // Baanta hua akshar+ank code: lage hue
            // chhote token (kam se kam 2 dabbe, kul
            // 4+ akshar-ank, kataar me akshar bhi aur
            // ank bhi) ek hi code hai — poori kataar
            // mask, tukde jod kar model code nahi
            // banayega. Sirf-akshar ya sirf-ank kataar
            // yaha nahi (ank wali upar mask hoti hai).
            var aStart = -1
            var aTokens = 0
            var aTotal = 0
            var aLetter = false
            var aDigit = false
            var aLastEnd = -1
            fun maskAlnumRun() {
                if (aStart >= 0 && aTokens >= 2 &&
                    aTotal >= 4 && aLetter && aDigit
                ) {
                    for (i in aStart until aLastEnd) {
                        lines[i] =
                            "[rahasya dabba — text chhupa hai]"
                    }
                }
                aStart = -1
                aTokens = 0
                aTotal = 0
                aLetter = false
                aDigit = false
                aLastEnd = -1
            }
            for (i in lines.indices) {
                val tok = alnumLine.getOrElse(i) { "" }
                when {
                    tok.isNotEmpty() && tok != "\u0000" -> {
                        if (aStart < 0) aStart = i
                        aTokens++
                        aTotal += tok.length
                        if (tok.any { it.isLetter() }) {
                            aLetter = true
                        }
                        if (tok.any { it.isDigit() }) {
                            aDigit = true
                        }
                        aLastEnd = i + 1
                    }
                    tok == "\u0000" && aStart >= 0 -> {
                        // Separator kataar ke andar hai.
                        continue
                    }
                    else -> maskAlnumRun()
                }
            }
            maskAlnumRun()
            if (lines.isEmpty()) {
                "Screen par padhne layak text nahi mila (app: $app)."
            } else {
                val full =
                    "Screen (app: $app):\n" + lines.joinToString("\n")
                if (full.length > MAX_CHARS) kata = true
                if (kata) {
                    // Nishan seema ke andar hi rahe —
                    // nishan khud kat jaye toh baat wahi
                    // chhup jayegi jo batani thi.
                    val marker = "\n… (screen lambi thi, " +
                        "aage ka hissa kata hai — scroll " +
                        "karke phir read karo)"
                    full.take(MAX_CHARS - marker.length) + marker
                } else {
                    full
                }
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
        exactOnly: Boolean = false,
        expectedFingerprint: String? = null,
        // §385: perform se thik pehle revoke jaanch.
        stillValid: () -> Boolean = { true }
    ): String = mutationMutex.withLock {
        tapByTextLocked(
            wanted, expectedPackage, exactOnly,
            expectedFingerprint, stillValid
        )
    }

    /**
     * §411: anchored label regex ya resource-id
     * pattern se tap (music play button — exact
     * label fragile tha). Wahi suraksha: visible/
     * enabled, package bandha, dohra exact mana,
     * perform se pehle taaza jaanch.
     */
    suspend fun tapByPattern(
        pattern: Regex,
        viewIdPattern: Regex? = null,
        expectedPackage: String? = null,
        stillValid: () -> Boolean = { true }
    ): String = mutationMutex.withLock {
        tapByTextLocked(
            "Play", expectedPackage, exactOnly = true,
            expectedFingerprint = null,
            stillValid = stillValid,
            pattern = pattern,
            viewIdPattern = viewIdPattern
        )
    }

    private suspend fun tapByTextLocked(
        wanted: String,
        expectedPackage: String? = null,
        exactOnly: Boolean = false,
        expectedFingerprint: String? = null,
        stillValid: () -> Boolean = { true },
        pattern: Regex? = null,
        viewIdPattern: Regex? = null
    ): String {
        val target = wanted.trim()
        if (target.isEmpty()) return "Click ke liye text khaali hai."
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — click nahi hua."
            if (appChanged(root, expectedPackage) ||
                screenChanged(root, expectedFingerprint)
            ) {
                return "Saamne wali app/screen badal gayi — " +
                    "click nahi hua, nayi anumati lagegi."
            }
            val found = mutableListOf<Triple<AccessibilityNodeInfo, Boolean, Int>>()
            // Sirf resource-id se mile match (§432):
            // woh exact kabhi nahi bante the, isliye
            // dohra-jaanch unhe dekhti hi nahi thi aur
            // ped ka pehla id-match chup-chaap dab
            // jata tha (galat row/gaana mumkin).
            val idOnlyFound =
                mutableListOf<AccessibilityNodeInfo>()
            var seen = 0
            var attempts = 0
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
                val viewId = try {
                    node.viewIdResourceName.orEmpty()
                } catch (ignored: Throwable) {
                    ""
                }
                val idHit = viewIdPattern != null &&
                    viewIdPattern.containsMatchIn(viewId) &&
                    !viewId.lowercase().contains("playlist")
                val textHit = if (pattern != null) {
                    pattern.matches(text.trim())
                } else if (exactOnly) {
                    text.trim().equals(target, true)
                } else {
                    text.contains(target, ignoreCase = true)
                }
                val descHit = if (pattern != null) {
                    pattern.matches(desc.trim())
                } else if (exactOnly) {
                    desc.trim().equals(target, true)
                } else {
                    desc.contains(target, ignoreCase = true)
                }
                if (tappableShape && (textHit || descHit || idHit)) {
                    // Pakka barabar wala match pehle:
                    // "Delete" khojne par chhota substring
                    // match "Do not delete" jeet jata tha
                    // aur galat cheez dab jati thi. Lambai
                    // bhi usi hisse ki jis se match hua —
                    // dusre (chhupe) hisse ki nahi.
                    // §414: substring mode me textHit/
                    // descHit contains par hi true hai —
                    // use exact ginne se "Settings" button
                    // ke saath "Settings & privacy" row
                    // bhi exact ban kar sahi tap refuse
                    // ho jata tha. Pattern mode me match
                    // poora hai, wahi exact ginega.
                    val exact =
                        text.trim().equals(target, true) ||
                            desc.trim().equals(target, true) ||
                            (pattern != null &&
                                (textHit || descHit))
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
                    if (idHit && !textHit && !descHit &&
                        idOnlyFound.size < 20
                    ) {
                        idOnlyFound.add(node)
                    }
                }
                for (i in 0 until node.childCount) {
                    if (seen >= MAX_SEARCH_NODES ||
                        ++attempts > MAX_SEARCH_NODES * 4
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
            if (found.isEmpty()) {
                return "\"${PromptFence.strip(target)}\" screen par nahi mila — pehle screen_read karo."
            }
            // Ek jaise do exact button alag jagah hon
            // toh pehla chup-chaap nahi dabega (§345)
            // — konsa wala, user ko pata hi nahi
            // chalta tha. Ek hi button ke parent/
            // child node ek hi bindu par hote hain,
            // woh dohra nahi gina jayega.
            fun distinctCenters(
                nodes: List<AccessibilityNodeInfo>
            ): List<Pair<Int, Int>> = nodes
                .map { item ->
                    val b = Rect()
                    try {
                        item.getBoundsInScreen(b)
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
            val exactCenters = distinctCenters(
                found.filter { it.second }.map { it.first }
            )
            if (exactCenters.size > 1) {
                return "\"${PromptFence.strip(target)}\" " +
                    "screen par ${exactCenters.size} jagah " +
                    "hai — konsa wala dabau, pakka nahi. " +
                    "screen_read karke bindu (x,y) do."
            }
            // Exact label match na ho aur sirf-id match
            // alag-alag jagah hon toh wahi dohra-mana
            // (§432) — pehle ped ka pehla id-match
            // chup-chaap dab jata tha. Exact match ho
            // toh bartav waisa hi: container-id +
            // icon-desc ek hi button dohra nahi.
            if (exactCenters.isEmpty()) {
                val idCenters = distinctCenters(idOnlyFound)
                if (idCenters.size > 1) {
                    return "\"${PromptFence.strip(target)}\" " +
                        "screen par ${idCenters.size} jagah " +
                        "hai — konsa wala dabau, pakka nahi. " +
                        "screen_read karke bindu (x,y) do."
                }
            }
            // §435: exact na ho aur sabse theek
            // substring match ek jaise do alag jagah
            // hon toh bhi dohra-mana — pehle ped ka
            // pehla chup-chaap dab jata tha (galat
            // row delete), jabki haan me sirf text
            // tha. Exact wala raasta upar band hai.
            if (exactCenters.isEmpty() &&
                found.isNotEmpty()
            ) {
                val bestLen = found.minOf { it.third }
                val tiedCenters = distinctCenters(
                    found.filter { it.third == bestLen }
                        .map { it.first }
                )
                if (tiedCenters.size > 1) {
                    return "\"${PromptFence.strip(target)}\" " +
                        "screen par ${tiedCenters.size} jagah " +
                        "hai — konsa wala dabau, pakka nahi. " +
                        "screen_read karke bindu (x,y) do."
                }
            }
            // Pakka barabar match ho toh wahi, warna
            // sabse chhota (sabse theek) substring match.
            val exactFound = found.filter { it.second }
            val best = (exactFound.ifEmpty { found })
                .minByOrNull { it.third }?.first
                ?: found.first().first
            // Pehla clickable purvaj hi asal nishana
            // hai — usi par ruko. Pehle perform fail
            // ho toh upar ke bade container par chadh
            // kar click ho jata tha, jo dusra hi kaam
            // kar sakta tha.
            var clickable: AccessibilityNodeInfo? = null
            var node: AccessibilityNodeInfo? = best
            var hops = 0
            while (node != null && hops++ < MAX_DEPTH) {
                if (node.isClickable) {
                    clickable = node
                    break
                }
                node = node.parent
            }
            val clickNode = clickable
            if (clickNode != null) {
                // Perform se thik pehle sab taaza:
                // root par package+fingerprint, best
                // aur purvaj refresh karke dikhai/
                // chalu haalat, aur best ka label ab
                // bhi wahi hai kya. Khoj ke baad
                // screen/node badla ho toh purana
                // node nayi cheez par nahi dabega.
                if (!stillValid()) {
                    return "Darwaza band ho gaya ya " +
                        "chaabi badal gayi — click " +
                        "nahi hua."
                }
                if (freshScreenChanged(
                        expectedPackage,
                        expectedFingerprint
                    )
                ) {
                    return "Saamne wali app/screen " +
                        "badal gayi — click nahi hua, " +
                        "nayi anumati lagegi."
                }
                val bestAlive = try {
                    best.refresh() &&
                        best.isVisibleToUser &&
                        best.isEnabled &&
                        nodeMatchesTarget(
                            best, target, exactOnly,
                            pattern, viewIdPattern
                        )
                } catch (ignored: Throwable) {
                    false
                }
                val ancestorAlive = try {
                    clickNode.refresh() &&
                        clickNode.isClickable &&
                        clickNode.isVisibleToUser &&
                        clickNode.isEnabled
                } catch (ignored: Throwable) {
                    false
                }
                if (!bestAlive || !ancestorAlive) {
                    return "\"${PromptFence.strip(target)}\" " +
                        "screen par hil gaya ya band " +
                        "hai — click nahi hua, " +
                        "screen_read karke dobara karo."
                }
                if (!stillValid()) {
                    return "Darwaza band ho gaya ya " +
                        "chaabi badal gayi — click " +
                        "nahi hua."
                }
                if (clickNode.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK
                    )
                ) {
                    return "\"${PromptFence.strip(target)}\" par click ho gaya."
                }
                // Perform fail: upar mat chadho.
                // Neeche gesture fallback usi best
                // ke bindu par hai — wahi nishana,
                // bada container nahi.
            }
            // Gesture fallback se pehle bhi taaza
            // jaanch: best refresh, label wahi,
            // dikhai+chalu, bounds asal. Khoj ke
            // baad node hil gaya ho (list
            // auto-scroll) toh purana bindu dusri
            // cheez par padta tha.
            if (freshScreenChanged(
                    expectedPackage, expectedFingerprint
                )
            ) {
                return "Saamne wali app/screen badal " +
                    "gayi — click nahi hua, nayi " +
                    "anumati lagegi."
            }
            val bounds = Rect()
            val stillVisible = try {
                val alive = best.refresh() &&
                    best.isVisibleToUser && best.isEnabled &&
                    nodeMatchesTarget(
                        best, target, exactOnly,
                        pattern, viewIdPattern
                    )
                if (alive) best.getBoundsInScreen(bounds)
                alive && bounds.width() > 0 &&
                    bounds.height() > 0
            } catch (ignored: Throwable) {
                false
            }
            if (!stillVisible) {
                return "\"${PromptFence.strip(target)}\" " +
                    "screen par hil gaya — click nahi hua, " +
                    "screen_read karke dobara karo."
            }
            // Unlocked internal raasta: taala pehle
            // se tapByText ke paas hai, dohra taala
            // deadlock banata.
            val (tapped, tapReason) = tapAtLocked(
                bounds.centerX(), bounds.centerY(),
                expectedPackage, expectedFingerprint,
                stillValid
            )
            if (tapped) {
                "\"${PromptFence.strip(target)}\" par tap ho gaya."
            } else if (tapReason.isNotBlank()) {
                tapReason
            } else {
                "\"${PromptFence.strip(target)}\" mila par click nahi ho paya."
            }
        } catch (error: Throwable) {
            "Click me galti: ${PromptFence.strip(
                    CrashRecorder.cleanMessage(error.message)
                ).ifBlank { "anjaan wajah" }}"
        }
    }

    /**
     * Screen ke diye bindu par tap (gesture).
     * Natija (hua, wajah): wajah khaali ho toh aam
     * nakami; upar dusri window ho toh imaandar wajah
     * taaki bulane wala wahi tap na dohraye.
     */
    suspend fun tapAt(
        x: Int,
        y: Int,
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        stillValid: () -> Boolean = { true }
    ): Pair<Boolean, String> = mutationMutex.withLock {
        tapAtLocked(
            x, y, expectedPackage,
            expectedFingerprint, stillValid
        )
    }

    private suspend fun tapAtLocked(
        x: Int,
        y: Int,
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        stillValid: () -> Boolean = { true }
    ): Pair<Boolean, String> {
        if (x < 0 || y < 0) return false to ""
        return try {
            // Bindu anumati wali window ke andar hi ho:
            // split-screen me dusri app ke hisse par tap
            // us app ki bina-anumati click thi, aur
            // screen se bahar ka bindu "tap ho gaya"
            // jhootha bhi ban sakta tha.
            val root = rootInActiveWindow
                ?: return false to ""
            if (appChanged(root, expectedPackage) ||
                screenChanged(root, expectedFingerprint)
            ) {
                return false to
                    "Saamne wali app/screen badal gayi — " +
                    "tap nahi hua, nayi anumati lagegi."
            }
            val bounds = Rect()
            root.getBoundsInScreen(bounds)
            if (x < bounds.left || x >= bounds.right ||
                y < bounds.top || y >= bounds.bottom
            ) {
                return false to ""
            }
            // Bindu ke upar PiP/keyboard/overlay ho toh
            // gesture use jayega, anumati wali app ko
            // nahi — tap rok kar wajah do.
            if (occluderAt(x, y, root.windowId)) {
                return false to
                    "Bindu ke upar dusri window hai " +
                    "(PiP, keyboard ya overlay) — tap " +
                    "nahi hua. Use hatao/band karo, " +
                    "phir screen_read karke dobara karo."
            }
            if (!stillValid()) {
                return false to
                    "Darwaza band ho gaya ya chaabi " +
                    "badal gayi — tap nahi hua."
            }
            // Dispatch se thik pehle taaza root:
            // jaanch ke baad app/screen badli ho
            // ya bindu ke upar nayi window aa gayi
            // ho toh gesture nayi screen par nahi
            // jayega.
            val freshRoot = rootInActiveWindow
            if (freshRoot == null ||
                appChanged(freshRoot, expectedPackage) ||
                screenChanged(
                    freshRoot, expectedFingerprint
                )
            ) {
                return false to
                    "Saamne wali app/screen badal gayi — " +
                    "tap nahi hua, nayi anumati lagegi."
            }
            val freshBounds = Rect()
            freshRoot.getBoundsInScreen(freshBounds)
            if (x < freshBounds.left ||
                x >= freshBounds.right ||
                y < freshBounds.top ||
                y >= freshBounds.bottom
            ) {
                return false to ""
            }
            if (occluderAt(x, y, freshRoot.windowId)) {
                return false to
                    "Bindu ke upar dusri window hai " +
                    "(PiP, keyboard ya overlay) — tap " +
                    "nahi hua. Use hatao/band karo, " +
                    "phir screen_read karke dobara karo."
            }
            if (!stillValid()) {
                return false to
                    "Darwaza band ho gaya ya chaabi " +
                    "badal gayi — tap nahi hua."
            }
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            // Seva beech me mar jaye toh callback kabhi
            // nahi aata tha aur tool hamesha latka rehta
            // tha — seema ke baad imaandar nakami.
            (withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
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
            } ?: false) to ""
        } catch (ignored: Throwable) {
            false to ""
        }
    }

    /**
     * Chune hue (focused) dabbe me text likho. Password/OTP/card
     * jaisa rahasya dabba hamesha mana. append=true toh purane
     * text ke aage judta hai.
     */
    suspend fun typeText(
        text: String,
        append: Boolean,
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        expectedFocused: String? = null,
        stillValid: () -> Boolean = { true }
    ): String = mutationMutex.withLock {
        typeTextLocked(
            text, append, expectedPackage,
            expectedFingerprint, expectedFocused,
            stillValid
        )
    }

    private fun typeTextLocked(
        text: String,
        append: Boolean,
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        expectedFocused: String? = null,
        stillValid: () -> Boolean = { true }
    ): String {
        if (text.isEmpty()) return "Type karne ke liye text khaali hai."
        if (text.length > MAX_TYPE_CHARS) {
            return "Text bahut lamba hai (seema $MAX_TYPE_CHARS " +
                "akshar) — tukdo me bhejo."
        }
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — type nahi hua."
            if (appChanged(root, expectedPackage) ||
                screenChanged(root, expectedFingerprint)
            ) {
                return "Saamne wali app/screen badal gayi — " +
                    "type nahi hua, nayi anumati lagegi."
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return "Koi dabba chuna hua nahi hai — pehle dabbe par " +
                    "screen_tap karo, phir type karo."
            // Anumati jis dabbe ke liye thi, likhai usi
            // me ho: beech me focus dusre dabbe par
            // chala jaye toh purani haan wahan nahi
            // lagegi.
            if (!expectedFocused.isNullOrBlank() &&
                nodeDescriptor(focused) != expectedFocused
            ) {
                return "Chuna hua dabba badal gaya — type " +
                    "nahi hua, nayi anumati lagegi."
            }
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
            // §401: replace me bhi purana text rakho —
            // anumati ke baad user/autofill ne jo likha
            // woh bina jaanch kuchla nahi jayega.
            val oldSeq = focused.text
            val oldLen = oldSeq?.length ?: 0
            if (append && oldLen + text.length >
                MAX_SET_TEXT_CHARS
            ) {
                // Purana text lakhon akshar ka ho toh poora
                // bundle bana kar bhejna transaction seema
                // par girta tha — imaandar mana, kata nahi.
                return "Dabbe me pehle se bahut lamba text " +
                    "hai — append nahi hoga, user khud jode."
            }
            // Hadd se lamba purana text copy nahi hoga;
            // taaza jaanch me sirf lambai milegi.
            val old = if (oldLen <= MAX_SET_TEXT_CHARS) {
                oldSeq?.toString().orEmpty()
            } else {
                ""
            }
            val bundle = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    if (append) old + text else text
                )
            }
            // Perform se thik pehle taaza jaanch:
            // root par package+fingerprint, aur
            // chuna dabba ab bhi wahi hai kya
            // (taaza root se focus phir pakdo,
            // pehchan milao, rahasya/editable
            // dobara). Beech me focus badla ho toh
            // purani haan naye dabbe par nahi
            // lagegi; append me purana text bhi
            // wahi ho, warna beech me likha text
            // kuchla jayega.
            val freshRoot = rootInActiveWindow
            if (freshRoot == null ||
                appChanged(freshRoot, expectedPackage) ||
                screenChanged(
                    freshRoot, expectedFingerprint
                )
            ) {
                return "Saamne wali app/screen badal " +
                    "gayi — type nahi hua, nayi " +
                    "anumati lagegi."
            }
            val freshFocused = try {
                freshRoot.findFocus(
                    AccessibilityNodeInfo.FOCUS_INPUT
                )
            } catch (ignored: Throwable) {
                null
            }
            val focusedAlive = try {
                freshFocused != null &&
                    nodeDescriptor(freshFocused) ==
                        nodeDescriptor(focused) &&
                    !isSensitiveField(freshFocused) &&
                    freshFocused.isEditable &&
                    freshFocused.isEnabled &&
                    if (oldLen <= MAX_SET_TEXT_CHARS) {
                        freshFocused.text?.toString()
                            .orEmpty() == old
                    } else {
                        (freshFocused.text?.length ?: 0) ==
                            oldLen
                    }
            } catch (ignored: Throwable) {
                false
            }
            if (!focusedAlive) {
                return "Chuna hua dabba badal gaya — " +
                    "type nahi hua, nayi anumati " +
                    "lagegi."
            }
            if (!stillValid()) {
                return "Darwaza band ho gaya ya " +
                    "chaabi badal gayi — type " +
                    "nahi hua."
            }
            // §401: perform taaza dabbe par hi —
            // jaanch taaze ki, likhai purane node par
            // hoti thi (focus badla ho toh galat dabba).
            if (freshFocused != null &&
                freshFocused.performAction(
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
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        stillValid: () -> Boolean = { true }
    ): String = mutationMutex.withLock {
        scrollScreenLocked(
            forward, expectedPackage,
            expectedFingerprint, stillValid
        )
    }

    private suspend fun scrollScreenLocked(
        forward: Boolean,
        expectedPackage: String? = null,
        expectedFingerprint: String? = null,
        stillValid: () -> Boolean = { true }
    ): String {
        return try {
            val root = rootInActiveWindow
                ?: return "Screen nahi mili — scroll nahi hua."
            if (appChanged(root, expectedPackage) ||
                screenChanged(root, expectedFingerprint)
            ) {
                return "Saamne wali app/screen badal gayi — " +
                    "scroll nahi hua, nayi anumati lagegi."
            }
            var scrollable: AccessibilityNodeInfo? = null
            var seen = 0
            var attempts = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (scrollable != null || seen >= MAX_SEARCH_NODES ||
                    depth > MAX_DEPTH
                ) return
                seen++
                // Chhupa/band container scroll nahi
                // hoga (§384) — sirf dikh raha, chalu
                // scrollable hi chuna jayega; na mile
                // toh neeche swipe wala raasta hai.
                if (node.isScrollable &&
                    (depth == 0 ||
                        (node.isVisibleToUser &&
                            node.isEnabled))
                ) {
                    scrollable = node
                    return
                }
                for (i in 0 until node.childCount) {
                    if (scrollable != null ||
                        seen >= MAX_SEARCH_NODES ||
                        ++attempts > MAX_SEARCH_NODES * 4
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
            if (!stillValid()) {
                return "Darwaza band ho gaya ya " +
                    "chaabi badal gayi — scroll " +
                    "nahi hua."
            }
            // Perform se thik pehle taaza jaanch:
            // khoj ke baad screen badli ho toh
            // purana container nayi screen par
            // nahi ghumega; container refresh
            // karke dikhai/chalu bhi dobara
            // (root khud scrollable ho toh woh
            // chhoot waisi hi jo khoj me thi).
            val scrollNode = scrollable
            if (scrollNode != null) {
                if (freshScreenChanged(
                        expectedPackage,
                        expectedFingerprint
                    )
                ) {
                    return "Saamne wali app/screen " +
                        "badal gayi — scroll nahi " +
                        "hua, nayi anumati lagegi."
                }
                val scrollAlive = try {
                    scrollNode.refresh() &&
                        scrollNode.isScrollable &&
                        (scrollNode === root ||
                            (scrollNode.isVisibleToUser &&
                                scrollNode.isEnabled))
                } catch (ignored: Throwable) {
                    false
                }
                if (!scrollAlive) {
                    return "Screen hil gayi — scroll " +
                        "nahi hua, screen_read karke " +
                        "dobara karo."
                }
                if (!stillValid()) {
                    return "Darwaza band ho gaya ya " +
                        "chaabi badal gayi — scroll " +
                        "nahi hua."
                }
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
            // Swipe rekha ke upar PiP/keyboard/overlay
            // ho toh swipe use jayega — rok kar wajah do.
            val midY = (fromY + toY) / 2f
            if (occluderAt(
                    cx.toInt(), fromY.toInt(), root.windowId
                ) || occluderAt(
                    cx.toInt(), midY.toInt(), root.windowId
                ) || occluderAt(
                    cx.toInt(), toY.toInt(), root.windowId
                )
            ) {
                return "Screen ke upar dusri window hai " +
                    "(PiP, keyboard ya overlay) — scroll " +
                    "nahi hua. Use hatao/band karo, phir " +
                    "screen_read karke dobara karo."
            }
            if (!stillValid()) {
                return "Darwaza band ho gaya ya " +
                    "chaabi badal gayi — scroll " +
                    "nahi hua."
            }
            // Dispatch se thik pehle taaza root:
            // swipe nayi app/screen par nahi jayega.
            if (freshScreenChanged(
                    expectedPackage, expectedFingerprint
                )
            ) {
                return "Saamne wali app/screen badal " +
                    "gayi — scroll nahi hua, nayi " +
                    "anumati lagegi."
            }
            if (!stillValid()) {
                return "Darwaza band ho gaya ya " +
                    "chaabi badal gayi — scroll " +
                    "nahi hua."
            }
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
    suspend fun globalAction(
        name: String,
        expectedPackage: String? = null,
        stillValid: () -> Boolean = { true }
    ): String = mutationMutex.withLock {
        globalActionLocked(name, expectedPackage, stillValid)
    }

    private fun globalActionLocked(
        name: String,
        expectedPackage: String? = null,
        stillValid: () -> Boolean = { true }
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
            if (!stillValid()) {
                return "Darwaza band ho gaya ya " +
                    "chaabi badal gayi — button " +
                    "nahi daba."
            }
            // Perform se thik pehle taaza package
            // jaanch dobara: beech me app badli ho
            // toh button nayi app par nahi dabega.
            if (expectedPackage != null) {
                val freshPkg = try {
                    rootInActiveWindow?.packageName
                        ?.toString()
                } catch (ignored: Throwable) {
                    null
                }
                if (freshPkg != expectedPackage) {
                    return "Saamne wali app badal " +
                        "gayi — button nahi daba, " +
                        "nayi anumati lagegi."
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
            // §401: api key/passphrase/private key/seed
            // phrase dabba rahasya nahi mana jata tha —
            // text model tak jata tha, type bhi hota tha.
            "(?i)(password|passwd|passcode|passphrase|" +
                "api[\\s_-]?key|private[\\s_-]?key|" +
                "seed[\\s_-]?phrase|mnemonic|" +
                "recovery[\\s_-]?phrase|" +
                "expiry|exp\\.?[\\s_-]?date|mm/yy|" +
                "iban|credential|access[\\s_-]?key|" +
                "one[\\s_-]?time|otp|cvv|cvc|" +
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
        // Khidki 160 akshar: lamba bank vaakya ("482913 —
        // please do not share this with anyone, it is your
        // OTP") pehle 40 wali khidki se bahar nikal kar
        // OTP model tak bhej deta tha. Rahasya shabd wale
        // node me hi lagta hai, aam ank wale node par nahi.
        private val SECRET_TEXT = Regex(
            "(?i)(\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|password|passcode|token|secret|" +
                "api[\\s-]?key|authentication|" +
                "authenticator|login|2fa|totp)\\b[^0-9]{0,160}" +
                "(?:[0-9][ -]?){3,8}" +
                "|(?:[0-9][ -]?){3,8}[^0-9]{0,160}" +
                "\\b(otp|one[\\s-]?time|" +
                "verification|security|code|pin|cvv|cvc|passcode|" +
                "authentication|authenticator|login|2fa|totp)\\b)"
        )
        private val ALNUM_SECRET_TEXT = Regex(
            "(?i)(\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|passcode|token|secret|" +
                "api[\\s-]?key|authentication|" +
                "authenticator|login|2fa|totp)\\b[^0-9]{0,160}" +
                "(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])" +
                "[A-Za-z0-9]{4,8}\\b" +
                "|\\b(?=[A-Za-z0-9]*[0-9])" +
                "(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,8}" +
                "[^0-9]{0,160}" +
                "\\b(otp|one[\\s-]?time|verification|security|" +
                "code|pin|cvv|cvc|passcode|token|secret|" +
                "api[\\s-]?key|authentication|" +
                "authenticator|login|2fa|totp)\\b)"
        )
        private val VALID_DIGIT_SECRET = Regex(
            "(?i)(?:[0-9][ -]?){3,8}[^0-9]{0,160}" +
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
