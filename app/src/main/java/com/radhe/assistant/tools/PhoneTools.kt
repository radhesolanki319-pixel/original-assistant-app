package com.radhe.assistant.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phone ke roz ke kaam — alarm, timer, calendar, share, dial,
 * SMS likhna. Sab intent se hota hai aur sab par anumati lazmi:
 * asli kaam phone ki apni screen par user ke saamne hota hai.
 * Call kabhi seedha nahi lagta (sirf dial screen), SMS kabhi
 * seedha nahi jata (sirf likhne ki screen) — bhejna user ke
 * haath me rehta hai. Anumati dabba chat screen par hi aata
 * hai, isliye intent hamesha aage (foreground) se chalta hai.
 */
private fun launch(context: Context, intent: Intent): String = try {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    ""
} catch (error: Throwable) {
    "Phone par yeh screen nahi khuli: " +
        PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
}

class SetAlarmTool(private val context: Context) : Tool {
    override val name = "set_alarm"
    override val description =
        "Phone me alarm lagao (ghadi app khulegi, user wahi pakka " +
            "karega). hour 0-23, minute 0-59."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"hour":{"type":"integer","description":"0-23"},""" +
            """"minute":{"type":"integer","description":"0-59"},""" +
            """"message":{"type":"string","description":"Alarm ka naam"}},""" +
            """"required":["hour","minute"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val hour = ToolArgs.long(args, "hour", -1)
        val minute = ToolArgs.long(args, "minute", -1)
        // §447: saaf (trim) roop hi dabbe me — pehle
        // kachcha naam jata tha, lakhon space ke peeche
        // asal naam chhup jata tha aur dabba bina-seema
        // phoolta tha (timer wala hi niyam). run() bhi
        // trim karke hi lagata hai.
        val message = dialogOneLine(
            ToolArgs.string(args, "message")
        )
        // Naam seema (100) se bada ho toh run() mana karta
        // hai — dabbe me poora lakhon-akshar naam nahi.
        return "Alarm lagana hai: %02d:%02d".format(hour, minute) +
            if (hour !in 0L..23L || minute !in 0L..59L) {
                " (samay sahi nahi hai — hour 0-23, minute " +
                    "0-59 chahiye, haan par bhi nahi lagega)"
            } else {
                ""
            } +
            when {
                message.isEmpty() -> ""
                message.length > 100 ->
                    " (naam seema 100 akshar se bada hai — " +
                        "haan par bhi nahi lagega: " +
                        message.take(100) + "…)"
                else -> " ($message)"
            }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val args = ToolArgs.parse(argsJson)
            val hour = ToolArgs.int(args, "hour", -1)
            val minute = ToolArgs.int(args, "minute", -1)
            if (hour !in 0..23 || minute !in 0..59) {
                return@withContext "Samay galat hai: hour 0-23, minute 0-59 chahiye."
            }
            if (ToolArgs.string(args, "message").trim().length > 100) {
                return@withContext "Alarm ka naam hadd se lamba " +
                    "hai (seema 100 akshar)."
            }
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                val message = ToolArgs.string(args, "message").trim()
                if (message.isNotEmpty()) {
                    putExtra(AlarmClock.EXTRA_MESSAGE, message)
                }
            }
            val error = launch(context, intent)
            if (error.isNotEmpty()) error
            else "Ghadi app khol diya — %02d:%02d ka alarm wahi pakka kar do."
                .format(hour, minute)
        }
}

class SetTimerTool(private val context: Context) : Tool {
    override val name = "set_timer"
    override val description =
        "Phone me timer lagao (ghadi app khulegi). seconds me samay do."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"seconds":{"type":"integer","description":"1 se 86400 tak"},""" +
            """"message":{"type":"string","description":"Timer ka naam"}},""" +
            """"required":["seconds"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val message = dialogOneLine(
            ToolArgs.string(args, "message")
        )
        val seconds = ToolArgs.long(args, "seconds", 0)
        return "Timer lagana hai: " +
            seconds + " second" +
            if (seconds !in 1..86_400L) {
                " (samay sahi nahi hai — 1 second se 24 " +
                    "ghante ke beech chahiye, haan par bhi " +
                    "nahi lagega)"
            } else {
                ""
            } +
            when {
                message.isEmpty() -> ""
                message.length > 100 ->
                    " (naam seema 100 akshar se bada hai — " +
                        "haan par bhi nahi lagega: " +
                        message.take(100) + "…)"
                else -> " ($message)"
            }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val args = ToolArgs.parse(argsJson)
            val seconds = ToolArgs.int(args, "seconds", 0)
            if (seconds !in 1..86_400) {
                return@withContext "Timer 1 second se 24 ghante ke beech rakho."
            }
            if (ToolArgs.string(args, "message").trim().length > 100) {
                return@withContext "Timer ka naam hadd se lamba " +
                    "hai (seema 100 akshar)."
            }
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                val message = ToolArgs.string(args, "message").trim()
                if (message.isNotEmpty()) {
                    putExtra(AlarmClock.EXTRA_MESSAGE, message)
                }
            }
            val error = launch(context, intent)
            if (error.isNotEmpty()) error
            else "Ghadi app khol diya — $seconds second ka timer wahi chalu kar do."
        }
}

class CalendarEventTool(private val context: Context) : Tool {
    override val name = "calendar_event"
    override val description =
        "Calendar me naya event bhar kar kholo (save user karega). " +
            "delay_minutes = ab se kitni der baad; ya begin_epoch_ms " +
            "pakki tareekh-samay ke liye. duration_minutes default 60."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"title":{"type":"string"},""" +
            """"delay_minutes":{"type":"integer"},""" +
            """"begin_epoch_ms":{"type":"integer"},""" +
            """"duration_minutes":{"type":"integer"},""" +
            """"description":{"type":"string"}},""" +
            """"required":["title"]}"""
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val delay = ToolArgs.long(args, "delay_minutes", 0)
        val duration = ToolArgs.long(args, "duration_minutes", 60)
            .coerceIn(1, 7 * 24 * 60)
        val beginMs = ToolArgs.long(args, "begin_epoch_ms", 0)
        // Asal shuru-samay dabbe me: pehle begin_epoch_ms
        // wale event par sirf "screen par dekh lena" aata
        // tha — galat tareekh par haan ho sakti thi.
        val whenText = when {
            delay < 0 || delay > 525_600L ->
                "delay sahi nahi hai — haan par bhi nahi banega"
            delay > 0 ->
                "$delay minute baad shuru, $duration minute ka"
            beginMs > System.currentTimeMillis() +
                10L * 366 * 24 * 60 * 60_000L ->
                "samay hadd se aage ka hai — haan par bhi " +
                    "nahi banega"
            beginMs > 0 -> {
                val fmt = java.text.SimpleDateFormat(
                    "d MMM yyyy, h:mm a", java.util.Locale.getDefault()
                )
                fmt.format(java.util.Date(beginMs)) +
                    " se shuru, $duration minute ka"
            }
            else ->
                "$duration minute ka (samay calendar screen par " +
                    "dekh lena)"
        }
        val title = ToolArgs.string(args, "title").trim()
        val description = ToolArgs.string(args, "description").trim()
        // Seema se bada title/description run() mana karta
        // hai — dabbe me poora bhar kar screen nahi atkayenge.
        if (title.length > 200 || description.length > 2_000) {
            return "Calendar event seema se bada hai " +
                "(title 200, description 2,000 akshar) — " +
                "haan par bhi nahi banega.\n$whenText\n\n" +
                dialogOneLine(title).take(200) + "\n\n" +
                description.take(2_000)
        }
        if (title.isEmpty()) {
            return "Calendar event ka title khaali hai — " +
                "haan par bhi nahi banega.\n$whenText"
        }
        return "Calendar event banana hai: " +
            dialogOneLine(title) +
            "\n$whenText" +
            if (description.isNotEmpty()) "\n\n$description" else ""
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val args = ToolArgs.parse(argsJson)
            val title = ToolArgs.string(args, "title").trim()
            if (title.isEmpty()) return@withContext "title khaali hai."
            if (title.length > 200 ||
                ToolArgs.string(args, "description").trim().length > 2_000
            ) {
                return@withContext "Title/description hadd se " +
                    "lamba hai (200/2,000 akshar) — chhota karo, " +
                    "chup-chaap kata nahi jayega."
            }
            val delay = ToolArgs.long(args, "delay_minutes", 0)
            if (delay < 0 || delay > 525_600L) {
                // Bada delay guna hokar overflow se samay peeche
                // ja sakta tha.
                return@withContext "delay_minutes sahi nahi hai " +
                    "(0 se 525,600 ke beech rakho)."
            }
            val beginArg = ToolArgs.long(args, "begin_epoch_ms", 0)
            if (delay <= 0L && beginArg > 0 &&
                beginArg > System.currentTimeMillis() +
                    10L * 366 * 24 * 60 * 60_000L
            ) {
                // Hadd se aage ka samay: end = begin + duration
                // overflow hokar peeche ja sakta tha, calendar
                // me ulta event banta. 10 saal se aage mana.
                return@withContext "begin_epoch_ms hadd se aage " +
                    "ka hai — sahi tareekh-samay do."
            }
            val begin = when {
                delay > 0 -> System.currentTimeMillis() + delay * 60_000L
                beginArg > 0 -> beginArg
                else -> System.currentTimeMillis() + 60 * 60_000L
            }
            val duration = ToolArgs.long(args, "duration_minutes", 60)
                .coerceIn(1, 7 * 24 * 60)
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                putExtra(
                    CalendarContract.EXTRA_EVENT_END_TIME,
                    begin + duration * 60_000L
                )
                val description = ToolArgs.string(args, "description").trim()
                if (description.isNotEmpty()) {
                    putExtra(
                        CalendarContract.Events.DESCRIPTION,
                        description
                    )
                }
            }
            val error = launch(context, intent)
            if (error.isNotEmpty()) error
            else "Calendar khol diya, event bhara hua hai — save kar do."
        }
}

class ShareTextTool(private val context: Context) : Tool {
    override val name = "share_text"
    override val description =
        "Text share karne ki screen kholo (WhatsApp aadi chunna " +
            "aur bhejna user ke haath me)."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"text":{"type":"string"}},"required":["text"]}"""
    override val needsApproval = true
    // Poora text dabbe me, yaad wali haan nahi (pehle 80
    // akshar dikhte, 10,000 tak ja sakta tha).
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val text = ToolArgs.string(ToolArgs.parse(argsJson), "text")
        return if (text.isBlank()) {
            "Share text khaali hai — haan par bhi share " +
                "screen nahi khulegi."
        } else if (text.length > 10_000) {
            "Share text seema (10,000 akshar) se bada hai — " +
                "haan par bhi nahi jayega. Shuruaat:\n\n" +
                text.take(2_000)
        } else {
            "Share screen kholni hai, yeh text jayega:\n\n" + text
        }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val text = ToolArgs.string(ToolArgs.parse(argsJson), "text")
            if (text.isBlank()) return@withContext "text khaali hai."
            if (text.length > 10_000) {
                return@withContext "Text hadd se lamba hai " +
                    "(seema 10,000 akshar) — chup-chaap kata " +
                    "nahi jayega."
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(send, "Kahan bhejna hai?")
            val error = launch(context, chooser)
            if (error.isNotEmpty()) error
            else "Share screen khol di — kahan bhejna hai, chun lo."
        }
}

private fun cleanNumber(raw: String): String {
    // "+" sirf shuru me (desh code). Beech wala "+" ya
    // akshar chup-chaap hatne se dabbe me dikha number
    // aur asal me khula number alag ho sakta tha.
    val trimmed = raw.trim()
    val body = trimmed.filter { it.isDigit() || it == '*' || it == '#' }
    return if (trimmed.startsWith("+")) "+$body" else body
}

class DialNumberTool(private val context: Context) : Tool {
    override val name = "dial_number"
    override val description =
        "Number dial screen par bhar kar kholo. Call seedha kabhi " +
            "nahi lagta — call dabana user ke haath me hai."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"number":{"type":"string"}},"required":["number"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        // Dabbe me wahi number jo asal me khulega (saaf
        // kiya hua) — kachcha naam/number nahi. Galat
        // number par saaf bolo ki haan par bhi nahi
        // khulega (pehle kata hua number dikh jata tha).
        val number = cleanNumber(
            ToolArgs.string(ToolArgs.parse(argsJson), "number")
        )
        return "Dial screen kholni hai: " + number.take(40) +
            if (number.count { it.isDigit() } < 3 ||
                number.length > 32
            ) {
                " (number sahi nahi lagta — haan par bhi " +
                    "dial screen nahi khulegi)"
            } else {
                ""
            }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val number = cleanNumber(
                ToolArgs.string(ToolArgs.parse(argsJson), "number")
            )
            if (number.count { it.isDigit() } < 3 ||
                number.length > 32
            ) {
                return@withContext "Number sahi nahi lagta."
            }
            // "#" URI me fragment ban jata hai — dabbe me
            // dikha number (*#06# jaisa) dial screen par
            // kata hua khulta tha. %23 se poora jayega.
            val intent = Intent(
                Intent.ACTION_DIAL,
                Uri.parse("tel:" + number.replace("#", "%23"))
            )
            val error = launch(context, intent)
            if (error.isNotEmpty()) error
            else "Dial screen khol di, number bhara hai — call tum dabao."
        }
}

class SmsComposeTool(private val context: Context) : Tool {
    override val name = "sms_compose"
    override val description =
        "SMS likhne ki screen number aur text bhar kar kholo. " +
            "Bhejna user ke haath me hai, seedha kabhi nahi jata."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"number":{"type":"string"},""" +
            """"text":{"type":"string"}},""" +
            """"required":["number","text"]}"""
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val text = ToolArgs.string(args, "text")
        val number = cleanNumber(ToolArgs.string(args, "number"))
        val head = "SMS screen kholni hai " +
            number.take(40) + " ke liye" +
            if (number.count { it.isDigit() } < 3 ||
                number.length > 32
            ) {
                " (number sahi nahi lagta — haan par bhi " +
                    "SMS screen nahi khulegi)"
            } else if (text.isBlank()) {
                " (text khaali hai — haan par bhi SMS " +
                    "screen nahi khulegi)"
            } else {
                ""
            }
        return if (text.length > 1_000) {
            head + " — text seema (1,000 akshar) se bada " +
                "hai, haan par bhi nahi bharega. " +
                "Shuruaat:\n\n" + text.take(1_000)
        } else {
            head + ", yeh text bhara jayega:\n\n" + text
        }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            val args = ToolArgs.parse(argsJson)
            val number = cleanNumber(ToolArgs.string(args, "number"))
            val text = ToolArgs.string(args, "text")
            if (number.count { it.isDigit() } < 3 ||
                number.length > 32
            ) {
                return@withContext "Number sahi nahi lagta."
            }
            if (text.isBlank()) return@withContext "text khaali hai."
            if (text.length > 1_000) {
                return@withContext "SMS text hadd se lamba hai " +
                    "(seema 1,000 akshar) — chup-chaap kata " +
                    "nahi jayega."
            }
            val intent = Intent(
                Intent.ACTION_SENDTO,
                Uri.parse("smsto:" + number.replace("#", "%23"))
            ).apply {
                putExtra("sms_body", text)
            }
            val error = launch(context, intent)
            if (error.isNotEmpty()) error
            else "SMS screen khol di, sab bhara hai — bhejna tumhare haath me."
        }
}

/**
 * Shizuku haalat — asal binder se, sirf padhna. Taiyaar ho
 * toh uid/version aata hai; na ho toh wajah saaf aati hai
 * (app nahi / service band / anumati nahi). Phone me kuch
 * badalta nahi, isliye anumati dabba nahi.
 */
class ShizukuStatusTool(private val context: Context) : Tool {
    override val name = "shizuku_status"
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
    override val description =
        "Shizuku ki asal haalat dekho — app hai ya nahi, " +
            "service chalu hai ya nahi, anumati mili hai ya " +
            "nahi, aur taiyaar ho toh uid/version. Sirf " +
            "padhna hai, kuch badalta nahi."
    override val parametersJson =
        """{"type":"object","properties":{}}"""
    override val needsApproval = false

    override suspend fun run(argsJson: String): String =
        com.radhe.assistant.service.ShizukuControl.info(context)
}
