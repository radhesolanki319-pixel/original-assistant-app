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
            // report (tool natija) me nahi jayegi. scrub
            // sirf pakke rahasya-aakar kaat-ta hai; aam
            // (bina-naam wali) key-aakar shrinkhala bhi
            // looksSecret se pehle hi chhup jayegi.
            fun safeModel(name: String, blank: String): String =
                when {
                    name.isBlank() -> blank
                    SecretGuard.looksSecret(name) ->
                        "(chhupa hua)"
                    else -> PromptFence.strip(
                        SecretGuard.scrub(name)
                    )
                }
            safeModel(app.settings.model, "(set nahi)") +
                ", chhota: " +
                safeModel(app.settings.auxModelOrMain(), "")
        }
        check("API key") {
            // Haalat wahi jo isConfigured()/teen-dimag
            // kataar maanti hai: login wale raaste par key
            // nahi chahiye, asal key khaali ho par backup
            // key ho toh wahi chalti hai, aur asal raasta
            // khaali ho par kataar ka dusra dimag (login/
            // key) taiyaar ho toh agent taiyaar hai —
            // "nahi hai" bolna jhooth tha. Mulya kabhi
            // nahi, sirf hai/nahi.
            val s = app.settings
            val kind = s.providerKind()
            val google = com.radhe.assistant.providers
                .ProviderKind.GOOGLE_LOGIN
            val chatGpt = com.radhe.assistant.providers
                .ProviderKind.CHATGPT_LOGIN
            val gemini = com.radhe.assistant.providers
                .ProviderKind.GEMINI
            val hasKey = s.apiKey.isNotBlank()
            val hasBackup = s.backupApiKeys().isNotEmpty()
            val backupNote =
                if (hasBackup) ", backup bhi hai" else ""
            // Kataar ka dusra taiyaar dimag (asal ke alawa).
            val fallback = when {
                kind != google && s.isGoogleLoggedIn() ->
                    "Google login wala dusra raasta taiyaar hai"
                kind != chatGpt && s.isChatGptLoggedIn() ->
                    "ChatGPT login wala dusra raasta taiyaar hai"
                hasKey -> "key wala dusra raasta taiyaar hai"
                hasBackup ->
                    "backup key hai, wahi chalegi"
                else -> ""
            }
            val threeBrains = kind == google ||
                kind == chatGpt || kind == gemini
            when {
                kind == google && s.isGoogleLoggedIn() ->
                    "Google login laga hai (key nahi chahiye)" +
                        backupNote
                kind == chatGpt && s.isChatGptLoggedIn() ->
                    "ChatGPT login laga hai (key nahi chahiye)" +
                        backupNote
                kind == google && fallback.isNotBlank() ->
                    "Google login nahi hai, par $fallback"
                kind == chatGpt && fallback.isNotBlank() ->
                    "ChatGPT login nahi hai, par $fallback"
                kind == google ->
                    "Google login nahi hai — Settings me login karo"
                kind == chatGpt ->
                    "ChatGPT login nahi hai — Settings me login karo"
                hasKey -> "hai (tijori me)" + backupNote
                hasBackup ->
                    "asal key nahi hai, par backup key hai — " +
                        "wahi chalegi"
                threeBrains && fallback.isNotBlank() ->
                    "key nahi hai, par $fallback"
                else -> "nahi hai — Settings me dalo"
            }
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
            val store = SkillStore(context)
            val unreadable = store.unreadableNames()
                ?: throw IllegalStateException(
                    "skills suchi kharab hai"
                )
            // Symlink wali skill ginati se chup-chaap
            // gayab nahi hogi — skill_list wali hi
            // imaandar line yaha bhi.
            "${store.list().size} skills" +
                if (unreadable.isEmpty()) {
                    ""
                } else {
                    ". Na padhi jaane wali skill (raasta " +
                        "symlink hai): " +
                        PromptFence.strip(
                            unreadable.take(20)
                                .joinToString(", ") {
                                    it.take(60)
                                }
                        ) + ". skill_delete se link hata " +
                        "kar dobara banao, ya backup se " +
                        "wapas lao"
                }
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
        // report me nahi jayega: har hissa looksSecret
        // se jaancho (scrub sirf pakke aakar kaat-ta
        // hai, aam key-aakar hissa bach jata tha),
        // scrub aakhri jaal hai. Aam raasta (v1,
        // chat/completions) waisa hi dikhega.
        val gated = safeUrlInner(trimmed)
            .split('/')
            .joinToString("/") { segment ->
                if (segment.isNotBlank() &&
                    SecretGuard.looksSecret(segment)
                ) {
                    "(chhupa hua)"
                } else {
                    segment
                }
            }
        return SecretGuard.scrub(gated)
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
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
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
