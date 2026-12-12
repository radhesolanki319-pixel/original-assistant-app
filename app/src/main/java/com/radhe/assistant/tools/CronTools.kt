package com.radhe.assistant.tools

import android.content.Context
import com.radhe.assistant.cron.CronScheduler
import com.radhe.assistant.cron.CronStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Samay wale kaam ke auzaar — Phase 4.
 * cron_create / cron_delete anumati se (aage ka kaam pakka karna
 * user ki haan se ho), cron_list bina anumati.
 */
class CronCreateTool(context: Context) : Tool {
    private val appContext = context.applicationContext
    override val name = "cron_create"
    override val description =
        "Samay wala kaam lagao: delay_minutes baad prompt chalega. " +
            "interval_minutes 0 matlab ek baar; zyada matlab har utne " +
            "minute dohrana (kam se kam 15). Roz subah wala kaam ho " +
            "toh delay pehle samay tak ka aur interval 1440 rakho."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"title\":{\"type\":\"string\"}," +
            "\"prompt\":{\"type\":\"string\",\"description\":" +
            "\"Samay par agent ko kya karna hai\"}," +
            "\"delay_minutes\":{\"type\":\"integer\"}," +
            "\"interval_minutes\":{\"type\":\"integer\"}}," +
            "\"required\":[\"prompt\",\"delay_minutes\"]}"
    override val needsApproval = true

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val title = ToolArgs.string(args, "title")
            .ifBlank { ToolArgs.string(args, "prompt").take(40) }
        val delay = ToolArgs.long(args, "delay_minutes", 0L)
        val interval = ToolArgs.long(args, "interval_minutes", 0L)
        return if (interval > 0L) {
            "Samay wala kaam '$title' lagau? Pehli baar $delay minute " +
                "baad, phir har $interval minute."
        } else {
            "Samay wala kaam '$title' lagau? $delay minute baad ek baar chalega."
        }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val args = ToolArgs.parse(argsJson)
            val prompt = ToolArgs.string(args, "prompt").trim()
            if (prompt.isBlank()) {
                "Prompt khaali hai, kaam nahi laga."
            } else if (CronStore(appContext).all().size >=
                CronScheduler.MAX_JOBS
            ) {
                "Samay wale kaam bhar gaye (${CronScheduler.MAX_JOBS}) " +
                    "— pehle kuch hatao, phir naya lagao."
            } else {
                val job = CronScheduler.create(
                    appContext,
                    title = ToolArgs.string(args, "title").trim(),
                    prompt = prompt,
                    delayMinutes = ToolArgs.long(args, "delay_minutes", 1L),
                    intervalMinutes = ToolArgs.long(args, "interval_minutes", 0L)
                )
                "Kaam lag gaya (id ${job.id}): '${job.title}' — pehli baar " +
                    formatTime(job.nextRunAt) +
                    if (job.intervalMinutes > 0L) {
                        ", phir har ${job.intervalMinutes} minute."
                    } else {
                        ", ek baar."
                    }
            }
        }
}

class CronListTool(context: Context) : Tool {
    private val appContext = context.applicationContext
    override val name = "cron_list"
    override val description = "Lage hue samay wale kaamon ki suchi dekho."
    override val parametersJson = "{\"type\":\"object\",\"properties\":{}}"

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val jobs = CronStore(appContext).all()
            if (jobs.isEmpty()) {
                "Koi samay wala kaam nahi laga hai."
            } else {
                jobs.joinToString("\n") { job ->
                    val haal = if (job.enabled) {
                        "agla: ${formatTime(job.nextRunAt)}"
                    } else {
                        "band/pura"
                    }
                    val dohrana = if (job.intervalMinutes > 0L) {
                        ", har ${job.intervalMinutes} minute"
                    } else {
                        ", ek baar"
                    }
                    "- [${job.id}] ${job.title} ($haal$dohrana)"
                }
            }
        }
}

class CronDeleteTool(context: Context) : Tool {
    private val appContext = context.applicationContext
    override val name = "cron_delete"
    override val description = "Samay wala kaam hatao (id cron_list se lo)."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"id\":" +
            "{\"type\":\"string\"}},\"required\":[\"id\"]}"
    override val needsApproval = true

    override fun approvalSummary(argsJson: String): String =
        "Samay wala kaam '${ToolArgs.string(ToolArgs.parse(argsJson), "id")}' hata du?"

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            val id = ToolArgs.string(ToolArgs.parse(argsJson), "id").trim()
            val removed = CronStore(appContext).delete(id)
            if (removed) {
                CronScheduler.cancel(appContext, id)
                "Kaam hat gaya: $id"
            } else {
                "Is id ka koi kaam nahi mila: $id"
            }
        }
}

internal fun formatTime(millis: Long): String =
    SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(millis))
