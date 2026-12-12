package com.radhe.assistant.tools

import com.radhe.assistant.accessibility.ScreenControlService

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

class ScreenReadTool : Tool {
    override val name = "screen_read"
    override val description =
        "Phone ki abhi dikh rahi screen padho: text, click-layak " +
            "cheezein aur unke bindu. Kisi app me kuch karne se " +
            "pehle hamesha yahi chalao. Password text kabhi nahi aata."
    override val needsApproval = true
    override val rememberApproval = false
    override fun approvalSummary(argsJson: String) =
        "Phone ki screen padhu?"

    override suspend fun run(argsJson: String): String =
        serviceOrNull()?.readScreen() ?: NOT_ON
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
    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        return if (text.isNotBlank()) {
            "Screen par \"$text\" dabau?"
        } else {
            val x = ToolArgs.long(args, "x", -1)
            val y = ToolArgs.long(args, "y", -1)
            "Screen par bindu ($x, $y) par tap karu?"
        }
    }

    override suspend fun run(argsJson: String): String {
        val service = serviceOrNull() ?: return NOT_ON
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        if (text.isNotBlank()) return service.tapByText(text)
        val x = ToolArgs.long(args, "x", -1).toInt()
        val y = ToolArgs.long(args, "y", -1).toInt()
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
    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        val append = ToolArgs.bool(args, "append")
        return "Screen ke dabbe me yeh likhu" +
            (if (append) " (purane ke aage jod kar)" else "") +
            "?\n\n" + text
    }

    override suspend fun run(argsJson: String): String {
        val service = serviceOrNull() ?: return NOT_ON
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
    override fun approvalSummary(argsJson: String): String {
        val direction = ToolArgs.string(
            ToolArgs.parse(argsJson), "direction"
        ).lowercase()
        return if (direction == "up") {
            "Screen upar ghumau?"
        } else {
            "Screen neeche ghumau?"
        }
    }

    override suspend fun run(argsJson: String): String {
        val service = serviceOrNull() ?: return NOT_ON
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
    override fun approvalSummary(argsJson: String): String {
        val action = ToolArgs.string(ToolArgs.parse(argsJson), "action")
        return "Phone ka $action button dabau?"
    }

    override suspend fun run(argsJson: String): String {
        val service = serviceOrNull() ?: return NOT_ON
        return service.globalAction(
            ToolArgs.string(ToolArgs.parse(argsJson), "action")
        )
    }
}
