package com.radhe.assistant.tools

import com.radhe.assistant.core.BoundedRead

import com.radhe.assistant.memory.SessionStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Baatcheet export/import — apni chat ki copy workspace me
 * JSON file me rakho, ya wahi copy wapas lao.
 *
 * Dono par anumati lazmi: export me poori baatcheet file me
 * jati hai, import se history badalti hai. Peeche (cron/
 * Telegram) handler na hone se dono apne aap mana.
 * Export me sirf session naam + message jate hain — key ya
 * setting kabhi nahi. Import hamesha naye session banata hai,
 * maujooda baatcheet kabhi upar se nahi likhi jati.
 */
private const val MAX_IMPORT_FILE_BYTES = 5_000_000L

class SessionExportTool(
    private val sessions: SessionStore,
    private val workspace: Workspace
) : Tool {
    override val name = "session_export"
    override val description =
        "Poori baatcheet ki copy workspace me JSON file me rakho " +
            "(backup ke liye). Sirf user ke kehne par. path khaali " +
            "chhodo toh exports folder me samay ke naam se banegi."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"path\":" +
            "{\"type\":\"string\",\"description\":" +
            "\"Workspace ke andar ka .json raasta (optional)\"}}}"
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        return if (path.isBlank()) {
            "Poori baatcheet ki copy file me rakhna hai"
        } else {
            "Poori baatcheet ki copy is file me rakhna hai: $path"
        }
    }

    override suspend fun run(argsJson: String): String {
        val requested = ToolArgs.string(ToolArgs.parse(argsJson), "path")
            .trim()
        val path = requested.ifBlank {
            "exports/baatcheet-" + System.currentTimeMillis() + ".json"
        }
        if (!path.endsWith(".json", ignoreCase = true)) {
            return "Export file ka naam .json par khatam hona chahiye."
        }
        val file = workspace.resolve(path)
            ?: return "Raasta workspace ke bahar hai, mana hai: $path"
        if (file.isDirectory) return "Yeh folder hai, file nahi: $path"
        val json = sessions.exportJson()
            ?: return "Baatcheet ki copy nahi bani — database se nahi padhi gayi."
        return withContext(Dispatchers.IO) {
            try {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(json, Charsets.UTF_8)
                if (!temp.renameTo(file)) {
                    temp.delete()
                    return@withContext "Copy file nahi likhi gayi."
                }
                "Baatcheet ki copy rakh di: ${workspace.relative(file)} " +
                    "(${file.length()} bytes). Isme key/setting nahi hai."
            } catch (error: Throwable) {
                "Copy nahi bani: " +
                    (error.message ?: error.javaClass.simpleName)
            }
        }
    }
}

class SessionImportTool(
    private val sessions: SessionStore,
    private val workspace: Workspace
) : Tool {
    override val name = "session_import"
    override val description =
        "session_export se bani JSON copy wapas lao. Naye session " +
            "bante hain, maujooda baatcheet nahi mit ti. Sirf user " +
            "ke kehne par."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"path\":" +
            "{\"type\":\"string\",\"description\":" +
            "\"Workspace ke andar export file ka raasta\"}}," +
            "\"required\":[\"path\"]}"
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String =
        "Is file se purani baatcheet laani hai: " +
            ToolArgs.string(ToolArgs.parse(argsJson), "path")

    override suspend fun run(argsJson: String): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path").trim()
        if (path.isBlank()) return "path khaali hai — kaunsi file lau?"
        val file = workspace.resolve(path)
            ?: return "Raasta workspace ke bahar hai, mana hai: $path"
        if (!file.exists() || file.isDirectory) {
            return "File nahi mili: $path"
        }
        if (file.length() > MAX_IMPORT_FILE_BYTES) {
            return "File bahut badi hai (seema 5 MB) — import nahi hua."
        }
        val text = withContext(Dispatchers.IO) {
            try {
                BoundedRead.fileText(file, MAX_IMPORT_FILE_BYTES.toInt())
            } catch (ignored: Throwable) {
                null
            }
        } ?: return "File nahi padhi gayi: $path"
        val result = sessions.importJson(text)
            ?: return "Yeh is app ki baatcheet copy nahi lagti — import nahi hua."
        val (sessionCount, messageCount) = result
        return if (sessionCount == 0) {
            "File me laane layak baatcheet nahi mili."
        } else {
            "Baatcheet la di: $sessionCount session, " +
                "$messageCount message. Chalu chat waisi ki waisi hai."
        }
    }
}
