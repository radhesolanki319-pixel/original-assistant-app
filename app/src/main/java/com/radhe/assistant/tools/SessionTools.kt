package com.radhe.assistant.tools

import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.StoreGuard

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
        // Lamba raasta dabba atka sakta hai — seema-band dikhao.
        val shown = if (path.length > 300) {
            path.take(300) + "… (kul ${path.length} akshar)"
        } else {
            path
        }
        // Workspace folder khud symlink ho toh copy bahar
        // jayegi — dabbe me saaf kaho, haan par bhi nahi
        // hoga. (Andar ke file/folder link canonical
        // jaanch se pehle se band hain.)
        if (StoreGuard.isSymlink(workspace.root)) {
            return "Poori baatcheet ki copy file me rakhna hai" +
                "\n\n(Workspace folder symlink hai — copy " +
                "nahi banegi.)"
        }
        return if (path.isBlank()) {
            "Poori baatcheet ki copy file me rakhna hai"
        } else {
            // Chuna raasta purani file par likhta hai — dabbe
            // me saaf kaho, chup-chaap upar nahi.
            "Poori baatcheet ki copy is file me rakhna hai " +
                "(purani file ho toh mit jayegi): $shown" +
                workspace.approvalTargetNote(path)
        }
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval {
        val requested = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim()
        // Samay-naam wala raasta run me banta hai, pin
        // nahi; chuna raasta pin hoga taaki link ghum
        // kar dusri file par copy na likhe.
        return pinnedFileApproval(name, {
            approvalSummary(argsJson)
        }, if (requested.isBlank()) {
            null
        } else {
            workspace.pinnedTarget(requested)
        })
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val requested = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim()
        if (pinnedFileChanged(workspace, requested, prepared)) {
            return PINNED_FILE_CHANGED_MSG
        }
        return run(argsJson)
    }

    override suspend fun run(argsJson: String): String {
        val requested = ToolArgs.string(ToolArgs.parse(argsJson), "path")
            .trim()
        if (requested.isNotBlank() &&
            !requested.endsWith(".json", ignoreCase = true)
        ) {
            return "Export file ka naam .json par khatam hona chahiye."
        }
        val json = sessions.exportJson()
            ?: return "Baatcheet ki copy nahi bani — database se nahi padhi gayi."
        return withContext(Dispatchers.IO) {
            // File badlav wale saajhe taale me — file_write
            // ek saath wahi file na badal de.
            synchronized(WorkspaceFileLock.lock) {
                try {
                    if (StoreGuard.isSymlink(workspace.root)) {
                        return@synchronized "Workspace folder " +
                            "symlink hai — copy bahar nahi " +
                            "bhejenge, export mana hai."
                    }
                    val file = if (requested.isNotBlank()) {
                        workspace.resolve(requested)
                            ?: return@synchronized "Raasta workspace ke " +
                                "bahar hai, mana hai: ${PromptFence.strip(requested)}"
                    } else {
                        // Samay-naam takraye toh purani copy par
                        // upar nahi likhenge — -2/-3 se nayi file
                        // naam pehle createNewFile se pakka karke.
                        val stamp = System.currentTimeMillis()
                        var picked: File? = null
                        for (n in 0 until 100) {
                            val suffix = if (n == 0) "" else "-${n + 1}"
                            val candidate = workspace.resolve(
                                "exports/baatcheet-$stamp$suffix.json"
                            ) ?: break
                            candidate.parentFile?.mkdirs()
                            if (candidate.createNewFile()) {
                                picked = candidate
                                break
                            }
                        }
                        picked ?: return@synchronized "Copy file ke liye " +
                            "khaali naam nahi mila."
                    }
                    if (file.isDirectory) {
                        return@synchronized "Yeh folder hai, file nahi: " +
                            PromptFence.strip(workspace.relative(file))
                    }
                    file.parentFile?.mkdirs()
                    // Likhne se thik pehle dobara jaanch:
                    // raasta beech me symlink se bahar ghum
                    // gaya ho (canonical badal gaya) toh
                    // baatcheet bahar nahi likhenge.
                    val recheck = workspace.resolve(
                        workspace.relative(file)
                    )
                    if (StoreGuard.isSymlink(workspace.root) ||
                        recheck == null ||
                        recheck.path != file.path
                    ) {
                        return@synchronized "Raasta badal gaya " +
                            "hai — copy nahi likhi gayi."
                    }
                    if (!AtomicWrite.text(file, json)) {
                        // Naam pakka karne wali khaali file chhod
                        // dena jhoothi copy lagega — saaf karo.
                        if (requested.isBlank() && file.length() == 0L) {
                            try {
                                file.delete()
                            } catch (ignored: Throwable) {
                            }
                        }
                        return@synchronized "Copy file nahi likhi gayi."
                    }
                    "Baatcheet ki copy rakh di: " +
                        "${PromptFence.strip(workspace.relative(file))} " +
                        "(${file.length()} bytes). Isme key/setting nahi hai." +
                        // Seema par kuch purani baat chhodi gayi ho
                        // toh imaandari se batao, chup nahi.
                        if (json.contains("\"exportTruncated\": true")) {
                            " Seema ke kaaran kuch purani baat is copy" +
                                " me nahi aayi — taaza baat poori hai."
                        } else {
                            ""
                        }
                } catch (error: Throwable) {
                    "Copy nahi bani: " +
                        PromptFence.strip(
                            CrashRecorder.cleanMessage(
                                error.message
                                    ?: error.javaClass.simpleName
                            )
                        )
                }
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

    // Dabbe me jo dikha, wahi import hoga: file ka
    // aakar+samay pin, run me badli file par mana.
    @Volatile private var pinnedPath: String? = null
    @Volatile private var pinnedStamp: String? = null

    override fun approvalSummary(argsJson: String): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        val shown = if (path.length > 300) {
            path.take(300) + "… (kul ${path.length} akshar)"
        } else {
            path
        }
        pinnedPath = null
        pinnedStamp = null
        // Workspace folder khud symlink ho toh padhai
        // bahar ki hogi — preview bhi nahi padhenge.
        // (Andar ke file/folder link canonical jaanch se
        // pehle se band hain.)
        if (StoreGuard.isSymlink(workspace.root)) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(Workspace folder symlink hai — import " +
                "nahi hoga.)"
        }
        val file = try {
            workspace.resolve(path.trim())
        } catch (ignored: Throwable) {
            null
        } ?: return "Is file se purani baatcheet laani hai: $shown" +
            "\n\n(Raasta workspace ke bahar hai — import nahi hoga.)"
        if (!file.exists() || file.isDirectory) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(File mili nahi — import nahi hoga.)"
        }
        if (file.length() > MAX_IMPORT_FILE_BYTES) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(File bahut badi hai, seema 5 MB — import nahi hoga.)"
        }
        pinnedPath = path.trim()
        pinnedStamp = file.length().toString() + ":" +
            file.lastModified().toString()
        // Asal ginati dabbe me: header ke number par
        // bharosa nahi, file padh kar gino (seema-band).
        val preview = try {
            val text = BoundedRead.fileText(
                file, MAX_IMPORT_FILE_BYTES.toInt())
            val root = org.json.JSONObject(text)
            if (root.optString("format") !=
                "original-assistant-chat-v1"
            ) {
                null
            } else {
                val arr = root.optJSONArray("sessions")
                var messages = 0
                val titles = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until minOf(arr.length(), 100)) {
                        val session = arr.optJSONObject(i)
                            ?: continue
                        val title = session.optString("title")
                            .trim().take(60)
                        if (title.isNotBlank() && titles.size < 3) {
                            titles.add(title)
                        }
                        val msgs = session.optJSONArray("messages")
                        if (msgs != null) {
                            for (j in 0 until msgs.length()) {
                                val role = msgs.optJSONObject(j)
                                    ?.optString("role")
                                if (role == "user" ||
                                    role == "assistant" ||
                                    role == "note"
                                ) {
                                    messages++
                                }
                            }
                        }
                    }
                }
                Triple(arr?.length() ?: 0, messages, titles)
            }
        } catch (ignored: Throwable) {
            null
        }
        val sizeKb = (file.length() + 1023) / 1024
        return if (preview == null) {
            "Is file se purani baatcheet laani hai: $shown" +
                " ($sizeKb KB)\n\nYeh is app ki baatcheet copy" +
                " nahi lagti — haan par bhi import nahi hoga."
        } else {
            "Is file se purani baatcheet laani hai: $shown" +
                " ($sizeKb KB)\n\n${preview.first} session, " +
                "lagbhag ${preview.second} message aayenge." +
                (if (preview.third.isEmpty()) "" else
                    "\nNaam: " + preview.third.joinToString(", ")) +
                "\nNaye session banenge; chalu chat nahi mitegi."
        }
    }

    override suspend fun run(argsJson: String): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path").trim()
        if (path.isBlank()) return "path khaali hai — kaunsi file lau?"
        if (StoreGuard.isSymlink(workspace.root)) {
            return "Workspace folder symlink hai — bahar se " +
                "import mana hai."
        }
        val file = workspace.resolve(path)
            ?: return "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        // Dabbe ke baad file badli ho toh purani haan par
        // nayi file import nahi hogi — phir se poochho.
        val stamp = pinnedStamp
        if (pinnedPath == path && stamp != null &&
            stamp != file.length().toString() + ":" +
                file.lastModified().toString()
        ) {
            return "File dabbe ke baad badal gayi hai — " +
                "import nahi hua, phir se bolo toh nayi file" +
                " dikha kar poochhungi."
        }
        if (!file.exists() || file.isDirectory) {
            return "File nahi mili: ${PromptFence.strip(path)}"
        }
        if (file.length() > MAX_IMPORT_FILE_BYTES) {
            return "File bahut badi hai (seema 5 MB) — import nahi hua."
        }
        // Padhne se thik pehle dobara jaanch: raasta
        // beech me symlink se bahar ghum gaya ho
        // (canonical badal gaya) toh bahar ka data
        // import nahi hoga.
        val recheck = workspace.resolve(path)
        if (StoreGuard.isSymlink(workspace.root) ||
            recheck == null || recheck.path != file.path
        ) {
            return "Raasta badal gaya hai — import nahi hua."
        }
        val text = withContext(Dispatchers.IO) {
            try {
                BoundedRead.fileText(file, MAX_IMPORT_FILE_BYTES.toInt())
            } catch (ignored: Throwable) {
                null
            }
        } ?: return "File nahi padhi gayi: ${PromptFence.strip(path)}"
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
