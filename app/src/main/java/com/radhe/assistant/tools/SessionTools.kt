package com.radhe.assistant.tools

import com.radhe.assistant.core.AtomicWrite
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.StoreGuard

import com.radhe.assistant.memory.SessionStore
import java.io.File
import kotlinx.coroutines.CancellationException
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

/**
 * Import file ek hi baar seema-band padho: hash aur
 * asal import/preview ek hi bytes par honge. Pehle
 * hash alag padhai se aur import dusri padhai se hota
 * tha — beech me file badal jaye (link ghum jaye) toh
 * dabbe me dikhi/haan wali file aur import hui file
 * alag ho sakti thi. Seema paar/gair-aam file/galti
 * par null.
 */
private fun readCappedImportBytes(file: File): ByteArray? = try {
    if (!file.isFile) {
        null
    } else {
        val bytes = BoundedRead.fileBytes(
            file, (MAX_IMPORT_FILE_BYTES + 1).toInt()
        )
        if (bytes.size.toLong() > MAX_IMPORT_FILE_BYTES) {
            null
        } else {
            bytes
        }
    }
} catch (ignored: Throwable) {
    null
}

private fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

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
                workspace.approvalTargetNoteForSessionTransfer(path)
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
            workspace.pinnedTargetForSessionTransfer(requested)
        })
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val requested = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim()
        if (pinnedFileChangedForSessionTransfer(
                workspace, requested, prepared
            )
        ) {
            return PINNED_FILE_CHANGED_MSG
        }
        // Pin run ke andar taale me bhi lagega: yaha ki
        // jaanch aur asal likhai ke beech exportJson()
        // lamba chalta hai, usi beech link ghum jaye toh
        // sirf yaha wali jaanch purani haan ko nayi file
        // par chala deti thi (write_file wala hi niyam).
        return runInternal(argsJson, prepared.token)
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, null)

    private suspend fun runInternal(
        argsJson: String,
        expectedToken: String?
    ): String {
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
                    // Taale ke andar pin dobara milao:
                    // exportJson() ke beech raasta ghum
                    // gaya ho toh copy dusri file par
                    // nahi likhegi.
                    if (expectedToken != null &&
                        requested.isNotBlank() &&
                        workspace.pinnedTargetForSessionTransfer(
                            requested
                        ) != expectedToken
                    ) {
                        return@synchronized PINNED_FILE_CHANGED_MSG
                    }
                    if (StoreGuard.isSymlink(workspace.root)) {
                        return@synchronized "Workspace folder " +
                            "symlink hai — copy bahar nahi " +
                            "bhejenge, export mana hai."
                    }
                    // exports aam auzaaron ke liye band
                    // hai; export/import apne checked
                    // andar-wale darwaze se jate hain
                    // (backups wahan bhi band hai).
                    val file = if (requested.isNotBlank()) {
                        workspace.resolveForSessionTransfer(requested)
                            ?: return@synchronized "Raasta workspace ke " +
                                "bahar hai, mana hai: ${PromptFence.strip(requested)}"
                    } else {
                        // exports khud link ho toh copy
                        // chup-chaap dusre (padhne layak)
                        // folder me chali jati thi aur
                        // dabbe me raasta dikhta hi nahi
                        // tha — checked folder hi chalega
                        // (backup/media wala hi niyam).
                        if (checkedWorkspaceSubdir(
                                workspace.root, "exports"
                            ) == null
                        ) {
                            return@synchronized "exports folder " +
                                "sahi nahi hai (link/file hai) — " +
                                "copy wahan nahi rakhenge, " +
                                "export mana hai."
                        }
                        // Samay-naam takraye toh purani copy par
                        // upar nahi likhenge — -2/-3 se nayi file
                        // naam pehle createNewFile se pakka karke.
                        val stamp = System.currentTimeMillis()
                        var picked: File? = null
                        for (n in 0 until 100) {
                            val suffix = if (n == 0) "" else "-${n + 1}"
                            val candidate =
                                workspace.resolveForSessionTransfer(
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
                    val recheck =
                        workspace.resolveForSessionTransfer(
                            workspace.relative(file)
                        )
                    if (StoreGuard.isSymlink(workspace.root) ||
                        recheck == null ||
                        recheck.path != file.path ||
                        (expectedToken != null &&
                            requested.isNotBlank() &&
                            workspace
                                .pinnedTargetForSessionTransfer(
                                    requested
                                ) != expectedToken)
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

    // Dabbe me jo dikha, wahi import hoga: taiyaari
    // file ka hash+asal raasta PreparedApproval
    // ke token me bandh deti hai, runPrepared usi se
    // milaan karke badli file par mana karta hai. Pin
    // pehle tool ke saajhe field me tha aur
    // discardPrepared tha hi nahi: na/kataav par pin
    // atka rehta tha, aur chat + MCP ek saath taiyaari
    // karein toh dusri taiyaari pin badal deti thi —
    // pehli haan par jaanch ya toh chup-chaap chhoot
    // jati thi (raasta alag) ya dusri file ke nishan
    // se milti thi (dabbe me dikhi file aur import
    // hui file alag ho sakti thi). Token har taiyaari
    // ka apna hai — saajha haal hi nahi (open_app
    // wala hi pattern).

    /**
     * Dabbe ka text + pin token ek saath, bina koi
     * saajha haal badle. Khaali token = dabbe ke samay
     * file import layak thi hi nahi (symlink/bahar/
     * mili nahi/badi) — haan par bhi import nahi hoga.
     * Token me pehle content-hash (usme nayi line hoti
     * hi nahi), phir asal canonical raasta — raaste me
     * nayi line ho bhi toh pehli nayi line hi alag
     * karne ka nishan hai.
     */
    private fun summaryWithPin(
        argsJson: String
    ): Pair<String, String> {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        val shown = if (path.length > 300) {
            path.take(300) + "… (kul ${path.length} akshar)"
        } else {
            path
        }
        // Workspace folder khud symlink ho toh padhai
        // bahar ki hogi — preview bhi nahi padhenge.
        // (Andar ke file/folder link canonical jaanch se
        // pehle se band hain.)
        if (StoreGuard.isSymlink(workspace.root)) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(Workspace folder symlink hai — import " +
                "nahi hoga.)" to ""
        }
        val file = try {
            // Import bhi exports darwaze se (export
            // wala hi niyam); dabbe me file ki asal
            // ginati/naam dikh kar haan hoti hai.
            workspace.resolveForSessionTransfer(path.trim())
        } catch (ignored: Throwable) {
            null
        } ?: return "Is file se purani baatcheet laani hai: $shown" +
            "\n\n(Raasta workspace ke bahar hai — import nahi hoga.)" to ""
        if (!file.exists() || file.isDirectory) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(File mili nahi — import nahi hoga.)" to ""
        }
        if (file.length() > MAX_IMPORT_FILE_BYTES) {
            return "Is file se purani baatcheet laani hai: $shown" +
                "\n\n(File bahut badi hai, seema 5 MB — import nahi hoga.)" to ""
        }
        // Ek hi padhai taale ke andar, raasta dobara
        // jaanch kar: nishan (content hash) aur preview
        // ek hi bytes par honge — pehle hash alag aur
        // preview alag padhai se tha, beech me file
        // badle toh dabbe me ek file dikhti aur nishan
        // dusri ka bandhta tha.
        val importBytes = synchronized(WorkspaceFileLock.lock) {
            val recheck =
                workspace.resolveForSessionTransfer(path.trim())
            if (StoreGuard.isSymlink(workspace.root) ||
                recheck == null || recheck.path != file.path
            ) {
                null
            } else {
                readCappedImportBytes(file)
            }
        }
        val token = importBytes
            ?.let { sha256Hex(it) + "\n" + file.path } ?: ""
        // Asal ginati dabbe me: header ke number par
        // bharosa nahi, wahi bytes gin kar (seema-band).
        val preview = try {
            val text = String(
                importBytes ?: throw IllegalStateException(),
                Charsets.UTF_8
            )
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
        val detail = if (preview == null) {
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
        return detail to token
    }

    // Sirf dabbe ka text — koi pin nahi bandhta, koi
    // saajha haal nahi badalta. Pin sirf taiyaari
    // (prepareApproval) token me bandhti hai.
    override fun approvalSummary(argsJson: String): String =
        summaryWithPin(argsJson).first

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val (detail, token) = summaryWithPin(argsJson)
        PreparedApproval(dialogDetail = detail, token = token)
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        // Summary bante-bante gire toh dabbe me sirf tool
        // ka naam dikha kar haan lena jhoothi anumati hai
        // (asal file user ne dekhi hi nahi) — kaam roko,
        // nayi koshish par taaza dabba bane (Tool wala
        // hi niyam).
        PreparedApproval(
            dialogDetail = name,
            abortResult = "Kaam ki asal baat anumati dabbe " +
                "ke liye taiyaar nahi ho payi, isliye yeh " +
                "kaam nahi hua. Dobara koshish karo."
        )
    }

    // Pin token me hai, tool me saajha kuch atka hi
    // nahi — na/kataav par saaf karne ko kuch nahi,
    // token taiyaari ke saath hi khatam ho jata hai.
    override suspend fun discardPrepared(
        prepared: PreparedApproval
    ) {
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val token = prepared.token ?: return run(argsJson)
        // Khaali token = dabbe ke samay file import
        // layak thi hi nahi; beech me aa gayi ho toh
        // bhi purani haan uspar nahi chalegi — nayi
        // anumati lagegi.
        if (token.isEmpty()) {
            return "File dabbe ke samay import layak nahi " +
                "thi — import nahi hua, phir se bolo toh " +
                "nayi file dikha kar poochhungi."
        }
        return importFile(argsJson, token)
    }

    override suspend fun run(argsJson: String): String {
        // Dabba bina chale (user ka auto mode) tabhi
        // bina pin taaza jaanch; dabbe wala raasta
        // runPrepared hai, wahi token wala pin laata hai.
        return importFile(argsJson, null)
    }

    private suspend fun importFile(
        argsJson: String,
        pinToken: String?
    ): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path").trim()
        if (path.isBlank()) return "path khaali hai — kaunsi file lau?"
        if (StoreGuard.isSymlink(workspace.root)) {
            return "Workspace folder symlink hai — bahar se " +
                "import mana hai."
        }
        val file = workspace.resolveForSessionTransfer(path)
            ?: return "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        // Ek hi padhai taale ke andar, raasta dobara
        // jaanch kar; pin ka hash usi bytes par milega
        // jo import hoga. Pehle hash jaanch aur padhai
        // alag-alag, taale ke bahar thi — beech me file
        // badal/link ghum jaye toh haan wali file ki
        // jagah dusri file import ho jati thi.
        val importBytes = withContext(Dispatchers.IO) {
            synchronized(WorkspaceFileLock.lock) {
                val recheck =
                    workspace.resolveForSessionTransfer(path)
                if (StoreGuard.isSymlink(workspace.root) ||
                    recheck == null ||
                    recheck.path != file.path
                ) {
                    null
                } else {
                    readCappedImportBytes(file)
                }
            }
        }
        if (pinToken != null) {
            val pinnedHash = pinToken.substringBefore("\n")
            val pinnedFile = pinToken.substringAfter("\n", "")
            if (pinnedFile != file.path ||
                pinnedHash.isEmpty() ||
                importBytes == null ||
                pinnedHash != sha256Hex(importBytes)
            ) {
                return "File dabbe ke baad badal gayi hai — " +
                    "import nahi hua, phir se bolo toh nayi file" +
                    " dikha kar poochhungi."
            }
        }
        if (!file.exists() || file.isDirectory) {
            return "File nahi mili: ${PromptFence.strip(path)}"
        }
        if (file.length() > MAX_IMPORT_FILE_BYTES) {
            return "File bahut badi hai (seema 5 MB) — import nahi hua."
        }
        val text = importBytes?.let {
            String(it, Charsets.UTF_8)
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
