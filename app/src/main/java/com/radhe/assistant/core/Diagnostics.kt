package com.radhe.assistant.core

import android.content.Context
import com.radhe.assistant.AssistantApp
import com.radhe.assistant.cron.CronStore
import com.radhe.assistant.gateway.GatewayServer
import com.radhe.assistant.gateway.TelegramGateway
import com.radhe.assistant.goals.GoalStore
import com.radhe.assistant.kanban.KanbanStore
import com.radhe.assistant.memory.SkillStore
import com.radhe.assistant.tools.Tool
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * Self-test jaanch — phone par "kya chal raha hai, kya atka hai"
 * ek hi jagah, imaandari se. Har jaanch apne jaal me: ek gire
 * toh baaki phir bhi aati hain. Key/token ka asal mulya kabhi
 * nahi dikhta — sirf hai/nahi. Network yaha nahi lagta (model
 * server ki jaanch list_models tool se hoti hai).
 */
object Diagnostics {

    suspend fun run(context: Context): String {
        val app = AssistantApp.from(context)
        val lines = mutableListOf<String>()
        fun check(label: String, block: () -> String) {
            lines.add(
                try {
                    "✓ $label: ${block()}"
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    "✗ $label: fail — " +
                        PromptFence.strip(
                            CrashRecorder.cleanMessage(
                                error.message
                                    ?: error.javaClass.simpleName
                            )
                        )
                }
            )
        }

        check("Provider") {
            val s = app.settings
            // Pata tool-natije me jata hai (model + chat tak).
            // User ne pate me hi key/token chipkaya ho
            // (?key=… ya user:pass@) toh woh yaha se bahar
            // nahi jayega — sirf host + raasta dikhega.
            val url = safeUrlForReport(s.providerUrl)
            "${PromptFence.strip(url)}, prakar ${s.providerKind().label}"
        }
        check("Model") {
            // Model khane me galti se key chipki ho toh woh
            // report (tool natija) me nahi jayegi.
            PromptFence.strip(
                SecretGuard.scrub(
                    app.settings.model.ifBlank { "(set nahi)" }
                )
            ) +
                ", chhota: " +
                PromptFence.strip(
                    SecretGuard.scrub(app.settings.auxModelOrMain())
                )
        }
        check("API key") {
            if (app.settings.providerKind() ==
                com.radhe.assistant.providers.ProviderKind
                    .GOOGLE_LOGIN
            ) {
                if (app.settings.isGoogleLoggedIn()) {
                    "Google login laga hai (key nahi chahiye)"
                } else {
                    "Google login nahi hai — Settings me login karo"
                }
            } else if (app.settings.apiKey.isBlank()) "nahi hai — Settings me dalo"
            else "hai (tijori me)" +
                if (app.settings.backupApiKey.isBlank()) ""
                else ", backup bhi hai"
        }
        // Session DB suspend hai — alag se, wahi jaal.
        lines.add(
            try {
                // 201 maango taaki "200" ka matlab "200 ya
                // zyada" imaandari se kaha ja sake.
                val count = app.sessions.listSessions(201).size
                val shown = if (count > 200) "200+" else "$count"
                "✓ Baatcheet DB: $shown baatcheet rakhi hain"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "✗ Baatcheet DB: fail — " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(error.message)
                    )
            }
        )
        check("Yaad") {
            val mem = app.memory.read("memory").length
            val user = app.memory.read("user").length
            "MEMORY $mem akshar, USER $user akshar"
        }
        check("Skills") {
            // Kharab/symlink suchi "0 skills" nahi hai.
            if (SkillStore(context).unreadableNames() == null) {
                throw IllegalStateException("skills suchi kharab hai")
            }
            "${SkillStore(context).list().size} skills"
        }
        check("Auzaar") { "${app.tools.all().size} tools taiyaar" }
        check("Goals") {
            val goals = GoalStore.loadOrNull(context)
                ?: throw IllegalStateException("goals suchi kharab hai")
            "${goals.count { !it.done }} chalu, " +
                "${goals.count { it.done }} pure"
        }
        check("Board") {
            val cards = KanbanStore.loadOrNull(context)
                ?: throw IllegalStateException("board suchi kharab hai")
            "${cards.size} card"
        }
        check("Samay wale kaam") {
            val jobs = CronStore(context).allOrNull()
                ?: throw IllegalStateException("kaam suchi kharab hai")
            "${jobs.count { it.enabled }} chalu / ${jobs.size} kul"
        }
        check("Gateway") {
            when (GatewayServer.statusWord()) {
                "chal raha hai" ->
                    "chal raha hai (127.0.0.1:${GatewayServer.PORT}, " +
                        "chat + ACP + MCP darwaze)"
                "shuru ho raha hai" -> "shuru ho raha hai"
                else -> "band hai — service uthne par chalu hota hai"
            }
        }
        check("Telegram") {
            // Wahi asal haalat jo Jobs/Engine jaanch
            // dikhati hai (intezaar/band/chalu) — sirf
            // token/pairing se "malik juda hai" polling
            // ruki hone par bhi bol deta tha.
            TelegramGateway.statusLine(context)
                .removePrefix("Telegram: ")
        }
        check("Jagah") {
            val freeMb = File(context.filesDir.absolutePath)
                .usableSpace / (1024 * 1024)
            "$freeMb MB khaali"
        }
        return lines.joinToString("\n")
    }

    /**
     * Report ke liye surakshit pata: userinfo (user:pass@),
     * query (?key=…) aur fragment (#…) hata kar. Pata samajh
     * na aaye toh bhi wahi kata hua roop — kachcha kabhi nahi.
     */
    internal fun safeUrlForReport(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "(set nahi)"
        // Raaste me chipka token (host/path/<key>) bhi
        // report me nahi jayega — scrub aakhri jaal hai.
        return SecretGuard.scrub(safeUrlInner(trimmed))
    }

    private fun safeUrlInner(trimmed: String): String {
        return try {
            val uri = java.net.URI(trimmed)
            val host = uri.host
            if (host.isNullOrBlank()) {
                trimmed.substringBefore('?').substringBefore('#')
                    .substringAfterLast('@')
            } else {
                buildString {
                    append(uri.scheme ?: "https")
                    append("://")
                    append(host)
                    if (uri.port in 1..65535) {
                        append(":").append(uri.port)
                    }
                    append(uri.path.orEmpty())
                }
            }
        } catch (ignored: Throwable) {
            trimmed.substringBefore('?').substringBefore('#')
                .substringAfterLast('@')
        }
    }
}

/** Agent tool: apni haal-chaal khud jaancho, saaf shabdon me batao. */
class SelfTestTool(private val context: Context) : Tool {
    override val name = "self_test"
    override val description =
        "App ki apni jaanch chalao: provider/model/key, baatcheet DB, " +
            "yaad, skills, auzaar, goals, board, cron, gateway. " +
            "User puche 'sab theek hai?' ya kuch atka lage tab use karo. " +
            "Natija saaf shabdon me samjhao, kachchi linein chat me mat dalo."

    override suspend fun run(argsJson: String): String = try {
        Diagnostics.run(context)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        "Jaanch fail hui: " +
            PromptFence.strip(
                CrashRecorder.cleanMessage(
                    error.message ?: error.javaClass.simpleName
                )
            )
    }
}
