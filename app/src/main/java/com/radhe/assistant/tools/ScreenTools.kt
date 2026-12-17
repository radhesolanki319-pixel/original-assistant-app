package com.radhe.assistant.tools

import com.radhe.assistant.accessibility.ScreenControlService
import kotlinx.coroutines.CancellationException

/**
 * Screen control tools (computer_use) — user ki chalu ki hui
 * Accessibility seva se phone ki screen padhna/chalana.
 *
 * Har tool par anumati lazmi hai (screen padhna bhi — uspar
 * niji baat ho sakti hai). Peeche (cron/Telegram) anumati
 * handler nahi hota, isliye wahan yeh apne aap mana hain.
 * Seva band ho toh imaandar wajah + chalu karne ka tareeka.
 */
private fun serviceOrNull(): ScreenControlService? =
    ScreenControlService.instance

private const val NOT_ON =
    "Screen control band hai. User ko bolo: app ki Settings me " +
        "\"Screen control chalu karo\" button dabakar phone ki " +
        "Accessibility settings me is app ko chalu kare. " +
        "Uske bina screen nahi padh/chala sakte."

/**
 * Anumati usi app ke liye hai jo dabbe me dikhi thi.
 * Pehle dabba sirf "Phone ki screen padhu?" bolta tha —
 * kis app ki screen, user ko pata hi nahi tha, aur dabba
 * khula rehne ke beech app badal jaye (split-screen) toh
 * purani haan dusri app par lag jati thi. Taiyaari ke
 * samay saamne wali app + args ka nishan
 * PreparedApproval ke token me bandh jata hai;
 * runPrepared me app badli ho (ya token hi na ho) toh
 * kaam rukta hai aur nayi anumati lagti hai.
 *
 * Pin pehle tool ke saajhe field me tha: taiyaari anumati
 * kataar (gate mutex) se PEHLE hoti hai, isliye chat ka
 * dabba khula rehte MCP/subagent ki dusri taiyaari wahi
 * field badal sakti thi — screen_read ke args khaali {}
 * ek jaise hain, aur ek jaise args par pehli haan dusri
 * taiyaari ki app par lag sakti thi (dabbe me dikhi app
 * aur chali app alag); pehli na/kataav ki safai dusri
 * taiyaari ka pin bhi mita deti thi. Token har taiyaari
 * ka apna hai — saajha haal hi nahi, isliye
 * discardPrepared ki bhi zaroorat nahi. Package naam me
 * nayi line hoti hi nahi, isliye pehli nayi line hi alag
 * karne ka nishan hai.
 *
 * Dabbe wali line aur token ek hi pehchan se bante hain:
 * do alag pehchan me beech me app badal jaye toh dabbe
 * me ek app aur token me dusri bandh sakti thi. Seva
 * band / app anjaan ho toh token khaali — haan par bhi
 * kuch nahi chalega.
 */
private fun appApprovalCapture(
    argsJson: String
): Pair<String, String> {
    val service = serviceOrNull()
        ?: return ("\n\nScreen control band hai — " +
            "haan par bhi kuch nahi hoga.") to ""
    val app = service.foregroundApp()
        ?: return ("\n\nSaamne wali app pehchan nahi paya — " +
            "haan par bhi kuch nahi hoga.") to ""
    return "\n\nApp: ${app.first} (${app.second})" to
        (app.second + "\n" + argsJson.hashCode())
}

private fun appTokenMatchesCurrent(
    token: String?,
    argsJson: String
): Boolean {
    if (token.isNullOrEmpty()) return false
    val packageName = token.substringBefore("\n")
    val argsHash = token.substringAfter("\n", "")
        .toIntOrNull() ?: return false
    val now = serviceOrNull()?.foregroundApp()?.second
    return now != null && packageName == now &&
        argsHash == argsJson.hashCode()
}

private const val OWN_PACKAGE = "com.radhe.assistant"

private const val PREPARE_FAIL_MSG =
    "Kaam ki asal baat anumati dabbe ke liye taiyaar " +
        "nahi ho payi, isliye yeh kaam nahi hua. " +
        "Dobara koshish karo."

/**
 * Dabba khulne se pehle ki jaanch: seva band / app anjaan /
 * saamne Jenna khud ho toh dabba khulta hi nahi. Pehle
 * "haan par bhi kuch nahi hoga" likh kar bhi haan maangi
 * jati thi (jhoothi anumati), aur Jenna saamne hone par
 * screen_tap uske apne UI par padta tha — model apni hi
 * screen padh-daba kar loop me phans sakta tha. Dusri app
 * ke upar anumati dabba dikhane ka raasta (session+overlay)
 * user ke design faisle par hai; tab tak imaandar mana.
 * screen_global (back/home) apni app se bhi kaam ka hai.
 */
private fun screenPrecheck(allowOwnApp: Boolean): String? {
    val service = serviceOrNull() ?: return NOT_ON
    val app = service.foregroundApp()
        ?: return "NAHI: saamne wali app pehchan nahi paya, " +
            "isliye screen ka kaam nahi hoga."
    if (!allowOwnApp && app.second == OWN_PACKAGE) {
        return "NAHI: saamne main khud (Jenna) hu, isliye " +
            "screen padhna/dabana nahi hoga — woh meri apni " +
            "screen hai. Dusri app ke andar kaam karne ka " +
            "anumati-raasta abhi judaa nahi hai; user ko yahi " +
            "imaandari se bolo, screen tool dobara mat chalao."
    }
    return null
}

private const val APP_CHANGED_MSG =
    "NAHI: anumati ke beech saamne wali app badal gayi (ya " +
        "screen control band hai), isliye purani haan yahan " +
        "nahi chalegi. screen_read se nayi screen dekho, " +
        "phir nayi anumati lagegi."

class ScreenReadTool : Tool {
    override val name = "screen_read"
    override val description =
        "Phone ki abhi dikh rahi screen padho: text, click-layak " +
            "cheezein aur unke bindu. Kisi app me kuch karne se " +
            "pehle hamesha yahi chalao. Password text kabhi nahi aata."
    override val needsApproval = true
    override val rememberApproval = false
    // Summary bina side-effect: app sirf dikhti hai,
    // bandhan taiyaari ke token me banta hai. Dabbe wali
    // line aur token ek hi pehchan se (summaryAndToken).
    private fun summaryAndToken(
        argsJson: String
    ): Pair<String, String> {
        val (line, token) = appApprovalCapture(argsJson)
        return "Phone ki screen padhu?" + line to token
    }

    override fun approvalSummary(argsJson: String): String =
        summaryAndToken(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val abort = screenPrecheck(allowOwnApp = false)
        if (abort != null) {
            PreparedApproval(
                dialogDetail = "", abortResult = abort
            )
        } else {
            val (detail, token) = summaryAndToken(argsJson)
            PreparedApproval(
                dialogDetail = detail, token = token
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = PREPARE_FAIL_MSG
        )
    }

    // Dabbe bina seedha run() par koi bandhan nahi —
    // purana vyavhaar yahi tha (pin khaali = mana).
    override suspend fun run(argsJson: String): String =
        if (serviceOrNull() == null) NOT_ON else APP_CHANGED_MSG

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val service = serviceOrNull() ?: return NOT_ON
        if (!appTokenMatchesCurrent(prepared.token, argsJson)) {
            return APP_CHANGED_MSG
        }
        return service.readScreen()
    }
}

class ScreenTapTool : Tool {
    override val name = "screen_tap"
    override val description =
        "Screen par diye text wali cheez par click karo, ya x/y " +
            "bindu par tap karo. text ya (x aur y) me se ek do."
    override val parametersJson =
        """{"type":"object","properties":{"text":{"type":"string"},"x":{"type":"integer"},"y":{"type":"integer"}}}"""
    override val needsApproval = true
    override val rememberApproval = false
    // Summary bina side-effect: app sirf dikhti hai,
    // bandhan taiyaari ke token me banta hai. Dabbe wali
    // line aur token ek hi pehchan se (summaryAndToken).
    private fun summaryAndToken(
        argsJson: String
    ): Pair<String, String> {
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        val head = if (text.isNotBlank()) {
            "Screen par \"${text.take(200)}\" dabau?" +
                if (text.length > 200) {
                    " (text seema 200 akshar se bada hai — " +
                        "haan par bhi nahi dabega)"
                } else {
                    ""
                }
        } else {
            // Dabbe me wahi bindu jo asal me chalega —
            // hadd se bada ank run me -1 bankar mana
            // hota tha, dabba use sahi bindu dikhata tha.
            val x = ToolArgs.int(args, "x", -1)
            val y = ToolArgs.int(args, "y", -1)
            "Screen par bindu ($x, $y) par tap karu?"
        }
        val (line, token) = appApprovalCapture(argsJson)
        return head + line to token
    }

    override fun approvalSummary(argsJson: String): String =
        summaryAndToken(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val abort = screenPrecheck(allowOwnApp = false)
        if (abort != null) {
            PreparedApproval(
                dialogDetail = "", abortResult = abort
            )
        } else {
            val (detail, token) = summaryAndToken(argsJson)
            PreparedApproval(
                dialogDetail = detail, token = token
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = PREPARE_FAIL_MSG
        )
    }

    // Dabbe bina seedha run() par koi bandhan nahi —
    // purana vyavhaar yahi tha (pin khaali = mana).
    override suspend fun run(argsJson: String): String =
        if (serviceOrNull() == null) NOT_ON else APP_CHANGED_MSG

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val service = serviceOrNull() ?: return NOT_ON
        if (!appTokenMatchesCurrent(prepared.token, argsJson)) {
            return APP_CHANGED_MSG
        }
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        if (text.length > 200) {
            return "Click wala text hadd se bada hai " +
                "(200 akshar seema) — chhota shabd do."
        }
        if (text.isNotBlank()) return service.tapByText(text)
        val x = ToolArgs.int(args, "x", -1)
        val y = ToolArgs.int(args, "y", -1)
        if (x < 0 || y < 0) return "text ya x/y bindu do."
        return if (service.tapAt(x, y)) {
            "Bindu ($x,$y) par tap ho gaya."
        } else {
            "Tap nahi ho paya."
        }
    }
}

class ScreenTypeTool : Tool {
    override val name = "screen_type"
    override val description =
        "Chune hue dabbe me text likho. Pehle dabbe par screen_tap " +
            "karke use chuno. Password dabbe me hamesha mana hai. " +
            "append=true toh purane text ke aage judta hai."
    override val parametersJson =
        """{"type":"object","properties":{"text":{"type":"string"},"append":{"type":"boolean"}},"required":["text"]}"""
    override val needsApproval = true
    // Har text alag — poora dabbe me, yaad wali haan nahi
    // (pehle 60 akshar dikhte, 4,000 tak likha ja sakta tha).
    override val rememberApproval = false
    // Summary bina side-effect: app sirf dikhti hai,
    // bandhan taiyaari ke token me banta hai. Dabbe wali
    // line aur token ek hi pehchan se (summaryAndToken).
    private fun summaryAndToken(
        argsJson: String
    ): Pair<String, String> {
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        val append = ToolArgs.bool(args, "append")
        val (line, token) = appApprovalCapture(argsJson)
        // Seema (4,000) se bada text seva mana karti hai —
        // dabbe me poora bhar kar screen nahi atkayenge.
        val detail = "Screen ke dabbe me yeh likhu" +
            (if (append) " (purane ke aage jod kar)" else "") +
            "?" + line + "\n\n" +
            if (text.length > 4_000) {
                text.take(4_000) +
                    "\n… (kul ${text.length} akshar, seema " +
                    "4,000 — haan par bhi nahi likha jayega)"
            } else {
                text
            }
        return detail to token
    }

    override fun approvalSummary(argsJson: String): String =
        summaryAndToken(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val abort = screenPrecheck(allowOwnApp = false)
        if (abort != null) {
            PreparedApproval(
                dialogDetail = "", abortResult = abort
            )
        } else {
            val (detail, token) = summaryAndToken(argsJson)
            PreparedApproval(
                dialogDetail = detail, token = token
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = PREPARE_FAIL_MSG
        )
    }

    // Dabbe bina seedha run() par koi bandhan nahi —
    // purana vyavhaar yahi tha (pin khaali = mana).
    override suspend fun run(argsJson: String): String =
        if (serviceOrNull() == null) NOT_ON else APP_CHANGED_MSG

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val service = serviceOrNull() ?: return NOT_ON
        if (!appTokenMatchesCurrent(prepared.token, argsJson)) {
            return APP_CHANGED_MSG
        }
        val args = ToolArgs.parse(argsJson)
        return service.typeText(
            ToolArgs.string(args, "text"),
            ToolArgs.bool(args, "append")
        )
    }
}

class ScreenScrollTool : Tool {
    override val name = "screen_scroll"
    override val description =
        "Screen ghumao. direction: down (neeche ki cheezein) ya up."
    override val parametersJson =
        """{"type":"object","properties":{"direction":{"type":"string"}},"required":["direction"]}"""
    override val needsApproval = true
    override val rememberApproval = false
    // Summary bina side-effect: app sirf dikhti hai,
    // bandhan taiyaari ke token me banta hai. Dabbe wali
    // line aur token ek hi pehchan se (summaryAndToken).
    private fun summaryAndToken(
        argsJson: String
    ): Pair<String, String> {
        val direction = ToolArgs.string(
            ToolArgs.parse(argsJson), "direction"
        ).lowercase()
        val head = if (direction == "up") {
            "Screen upar ghumau?"
        } else {
            "Screen neeche ghumau?"
        }
        val (line, token) = appApprovalCapture(argsJson)
        return head + line to token
    }

    override fun approvalSummary(argsJson: String): String =
        summaryAndToken(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val abort = screenPrecheck(allowOwnApp = false)
        if (abort != null) {
            PreparedApproval(
                dialogDetail = "", abortResult = abort
            )
        } else {
            val (detail, token) = summaryAndToken(argsJson)
            PreparedApproval(
                dialogDetail = detail, token = token
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = PREPARE_FAIL_MSG
        )
    }

    // Dabbe bina seedha run() par koi bandhan nahi —
    // purana vyavhaar yahi tha (pin khaali = mana).
    override suspend fun run(argsJson: String): String =
        if (serviceOrNull() == null) NOT_ON else APP_CHANGED_MSG

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val service = serviceOrNull() ?: return NOT_ON
        if (!appTokenMatchesCurrent(prepared.token, argsJson)) {
            return APP_CHANGED_MSG
        }
        val direction = ToolArgs.string(
            ToolArgs.parse(argsJson), "direction"
        ).lowercase()
        return service.scrollScreen(direction != "up")
    }
}

class ScreenGlobalTool : Tool {
    override val name = "screen_global"
    override val description =
        "Phone ka bada button dabao: back, home, recents ya notifications."
    override val parametersJson =
        """{"type":"object","properties":{"action":{"type":"string"}},"required":["action"]}"""
    override val needsApproval = true
    override val rememberApproval = false
    // Summary bina side-effect: app sirf dikhti hai,
    // bandhan taiyaari ke token me banta hai. Dabbe wali
    // line aur token ek hi pehchan se (summaryAndToken).
    private fun summaryAndToken(
        argsJson: String
    ): Pair<String, String> {
        val action = ToolArgs.string(ToolArgs.parse(argsJson), "action")
        val (line, token) = appApprovalCapture(argsJson)
        return "Phone ka ${action.take(40)} button dabau?" +
            line to token
    }

    override fun approvalSummary(argsJson: String): String =
        summaryAndToken(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val abort = screenPrecheck(allowOwnApp = true)
        if (abort != null) {
            PreparedApproval(
                dialogDetail = "", abortResult = abort
            )
        } else {
            val (detail, token) = summaryAndToken(argsJson)
            PreparedApproval(
                dialogDetail = detail, token = token
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = PREPARE_FAIL_MSG
        )
    }

    // Dabbe bina seedha run() par koi bandhan nahi —
    // purana vyavhaar yahi tha (pin khaali = mana).
    override suspend fun run(argsJson: String): String =
        if (serviceOrNull() == null) NOT_ON else APP_CHANGED_MSG

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val service = serviceOrNull() ?: return NOT_ON
        if (!appTokenMatchesCurrent(prepared.token, argsJson)) {
            return APP_CHANGED_MSG
        }
        return service.globalAction(
            ToolArgs.string(ToolArgs.parse(argsJson), "action")
        )
    }
}
