package com.radhe.assistant.tools

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.StoreGuard

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * File auzaar — app ke apne workspace folder ke andar hi.
 *
 * Suraksha niyam: har raasta (path) workspace ke andar band hai.
 * "../" jaisa raasta bahar nikalne ki koshish kare toh mana.
 * Padhna/suchi bina anumati; likhna/mitana anumati ke saath.
 * Badi file poori nahi uthayi jati — seema lagi hai taaki
 * model ka context aur phone ki memory dono bachein.
 */
class Workspace(private val context: Context) {

    val root: File by lazy {
        File(context.filesDir, "workspace").apply {
            try {
                // Root khud link ho toh mkdirs/canonical
                // link ke paar ko hi workspace bana deta
                // tha — poori bandish khatam. Link par
                // kuch mat banao; resolve() mana dega.
                if (!exists() && !StoreGuard.isSymlink(this)) {
                    mkdirs()
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Raasta workspace ke andar band karke do; bahar jaye toh null. */
    fun resolve(path: String): File? =
        resolveChecked(path, allowExports = false)

    /**
     * exports ke liye andar ka checked darwaza — sirf
     * session_export/session_import ke liye, dono par
     * anumati lazmi hai aur dabbe me asal raasta dikhta
     * hai. Baaki har auzaar resolve() se aata hai, jahan
     * exports backups ki tarah band hai: usme poori
     * baatcheet ki copy (chat export +
     * sessions_full_backup.json) hoti hai, woh cron/MCP
     * padhai-khoj se bahar nahi jayegi. backups is
     * darwaze par bhi band hai.
     */
    internal fun resolveForSessionTransfer(
        path: String
    ): File? = resolveChecked(path, allowExports = true)

    private fun resolveChecked(
        path: String,
        allowExports: Boolean
    ): File? {
        // Root link = bandish ka aadhar hi bahar hai.
        if (StoreGuard.isSymlink(root)) return null
        val clean = path.trim().trimStart('/')
        if (clean.isEmpty()) return root
        return try {
            val base = root.canonicalFile
            val target = File(base, clean).canonicalFile
            if (target.path != base.path &&
                !target.path.startsWith(base.path + File.separator)
            ) {
                null
            } else if (target.path != base.path &&
                target.relativeTo(base).path
                    .split(File.separator)
                    .any {
                        it.equals("backups", ignoreCase = true) ||
                            (!allowExports &&
                                it.equals(
                                    "exports", ignoreCase = true
                                ))
                    }
            ) {
                // backups/exports hissa kisi bhi gehraai
                // par band: dono me poori baatcheet/yaad
                // ki copy hoti hai — padhai/suchi/khoj/
                // likhai/mitana seedha ya link ghum kar
                // wahan nahi jayega. Backup auzaar apna
                // checked-BackupDir darwaza istemal karte
                // hain aur session_export/import
                // resolveForSessionTransfer wala, is
                // raaste se nahi aate. Canonical hisse
                // jaanche hain, isliye alias link bhi
                // pakda jata hai.
                null
            } else {
                target
            }
        } catch (ignored: Throwable) {
            null
        }
    }

    fun relative(file: File): String = try {
        file.canonicalFile.relativeTo(root.canonicalFile).path
            .ifEmpty { "." }
    } catch (ignored: Throwable) {
        file.name
    }

    /**
     * Anumati dabbe ke liye asal manzil: raasta link se
     * ghum kar dusri file par jata ho toh dabbe me sirf
     * link ka naam dikhta tha aur badlav asal file par
     * hota tha (delete_file par yahi jaal §267 me band
     * hua tha, write/patch/rollback/export par bacha
     * tha). Asal file alag ho toh saaf line judti hai.
     */
    fun approvalTargetNote(path: String): String =
        approvalTargetNoteChecked(path, allowExports = false)

    /** session_export ke dabbe ke liye wahi note,
     *  exports darwaze se — warna exports ke andar
     *  ghuma raasta dabbe me dikhta hi nahi tha. */
    internal fun approvalTargetNoteForSessionTransfer(
        path: String
    ): String =
        approvalTargetNoteChecked(path, allowExports = true)

    private fun approvalTargetNoteChecked(
        path: String,
        allowExports: Boolean
    ): String {
        val clean = path.trim().trimStart('/')
        if (clean.isEmpty()) return ""
        val target = resolveChecked(path, allowExports)
            ?: return ""
        val rel = relative(target)
        return if (rel != clean) {
            // §446: kata asal raasta kul ginati ke
            // saath — warna kata hissa hi poori file
            // lagta tha.
            "\nAsal file: " +
                dialogOneLine(rel).take(300) +
                if (rel.length > 300) {
                    "… (kul ${rel.length} akshar)"
                } else {
                    ""
                } +
                " (raasta ghum kar wahi jata hai)"
        } else {
            ""
        }
    }

    /** Dabbe ke samay ki asal manzil ka nishan; haan ke
     *  baad raasta dusri file par ghum gaya ho toh purani
     *  haan wahan nahi chalegi. Khaali = manzil band /
     *  workspace ke bahar thi. */
    fun pinnedTarget(path: String): String =
        resolve(path)?.path ?: ""

    /** session_export ka pin exports darwaze se —
     *  warna exports wala raasta pin hi nahi hota tha
     *  aur haan ke beech ghuma link pakda nahi jata. */
    internal fun pinnedTargetForSessionTransfer(
        path: String
    ): String = resolveForSessionTransfer(path)?.path ?: ""
}

/**
 * Media/recordings jaisi pakki sub-folder: workspace ya
 * folder khud symlink ho toh likhai chup-chaap bahar
 * chali jati thi (backup/session-export par yahi jaal
 * pehle band tha, image/video/record par bacha tha).
 * Link mile toh null — bulane wala imaandar mana dega,
 * kharcha/mic shuru hone se pehle jaanchna uska kaam.
 */
internal fun checkedWorkspaceSubdir(
    root: File,
    name: String
): File? = try {
    if (StoreGuard.isSymlink(root)) {
        null
    } else {
        val dir = File(root, name)
        if (StoreGuard.isSymlink(dir)) {
            null
        } else {
            dir.mkdirs()
            if (StoreGuard.isSymlink(dir) ||
                !dir.isDirectory ||
                dir.canonicalFile.parentFile?.path !=
                root.canonicalPath
            ) {
                null
            } else {
                dir
            }
        }
    }
} catch (ignored: Throwable) {
    null
}

/** File-badlav ki taiyaari: dabba + asal manzil ka pin
 *  ek saath. Summary bante-bante gire toh dabba khulta
 *  hi nahi (Tool.prepareApproval wala hi niyam). */
internal fun pinnedFileApproval(
    toolName: String,
    summary: () -> String,
    pinned: String?
): PreparedApproval = try {
    PreparedApproval(dialogDetail = summary(), token = pinned)
} catch (ignored: Throwable) {
    PreparedApproval(
        dialogDetail = toolName,
        abortResult = "Kaam ki asal baat anumati dabbe " +
            "ke liye taiyaar nahi ho payi, isliye yeh " +
            "kaam nahi hua. Dobara koshish karo."
    )
}

/** Haan ke baad manzil badal gayi kya (link dusri file
 *  par ghum gaya / bahar chala gaya). Pin hi na ho
 *  (export ka samay-naam wala raasta) toh jaanch nahi. */
internal fun pinnedFileChanged(
    workspace: Workspace,
    path: String,
    prepared: PreparedApproval
): Boolean {
    val token = prepared.token ?: return false
    return workspace.pinnedTarget(path) != token
}

/** Wahi jaanch session_export ke liye, exports
 *  darwaze wale pin se milaan karke. */
internal fun pinnedFileChangedForSessionTransfer(
    workspace: Workspace,
    path: String,
    prepared: PreparedApproval
): Boolean {
    val token = prepared.token ?: return false
    return workspace.pinnedTargetForSessionTransfer(path) !=
        token
}

internal const val PINNED_FILE_CHANGED_MSG =
    "Raasta anumati ke beech dusri file par ghum gaya, " +
        "isliye purani haan yahan nahi chalegi. " +
        "Dobara bolo, nayi file dikha kar poochhungi."

/** Workspace file badlav (write/patch/delete/rollback) ek
 *  samay par ek hi — do tool ek file ko ek saath badlein toh
 *  ek ka badlav dusre se chup-chaap nahi mitega. */
object WorkspaceFileLock {
    val lock = Any()

    /** Usi folder me khaali tmp naam pakka karo (createNewFile):
     *  pehle se padi file/symlink par kabhi nahi likhenge.
     *  Lamba asal naam (255 byte seema ke paas) tmp naam ko
     *  seema ke paar le jata tha — write/patch/rollback/
     *  download us file par hamesha fail hota tha. Tmp
     *  naam ka aadhar byte-seema me kaato (aadha akshar
     *  kabhi nahi); takraav par -n wala chakkar hai hi. */
    fun uniqueTmp(parent: File?, baseName: String): File? {
        val dir = parent ?: return null
        var base = baseName
        while (base.toByteArray(Charsets.UTF_8).size > 180) {
            base = base.dropLast(
                if (base.lastOrNull()?.isLowSurrogate() == true) 2 else 1
            )
        }
        for (n in 0 until 100) {
            val suffix = if (n == 0) ".tmp" else "-$n.tmp"
            val tmp = File(dir, base + suffix)
            try {
                if (tmp.createNewFile()) return tmp
            } catch (ignored: Throwable) {
                return null
            }
        }
        return null
    }
}

private const val MAX_READ_CHARS = 40_000
private const val MAX_LIST_ENTRIES = 200
private const val MAX_WRITE_CHARS = 20_000
private const val MAX_FILE_BYTES = 2_000_000L

class ListFilesTool(private val workspace: Workspace) : Tool {
    // Suchi bhi rahasya-bhari ho sakti hai (kaunsi file
    // hai, yahi khabar hai) — search_files wala hi
    // niyam (§345): peeche (cron/gateway) band, bahari
    // MCP bulave par dabbe me asal raasta.
    override val backgroundAllowed = false
    // §382: cron me read-only chalega (natija sirf
    // apni chat/notification me); gateway/MCP nahi.
    override val cronReadAllowed = true
    override fun approvalSummary(argsJson: String): String {
        val raw = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim().replace("\n", " ")
        // Kata raasta kul ginati ke saath — warna
        // dabbe me dikha hissa hi poora raasta lagta
        // tha aur haan kisi aur folder par lagti thi
        // (write_file wala hi niyam).
        val path = if (raw.length > 120) {
            raw.take(120) + "… (kul ${raw.length} akshar)"
        } else {
            raw
        }
        return "Workspace folder ki suchi dekhu: " +
            path.ifBlank { "(sabse upar wala folder)" }
    }
    override val name = "list_files"
    override val description =
        "Workspace folder ki files aur folders ki suchi dekho. " +
            "path khaali chhodo toh sabse upar wala folder dikhega."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"," +
            "\"description\":\"Workspace ke andar ka folder raasta, jaise notes\"}}}"

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.IO) {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        val dir = workspace.resolve(path)
            ?: return@withContext "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        if (!dir.exists()) return@withContext "Folder nahi mila: ${PromptFence.strip(path.ifBlank { "." })}"
        if (!dir.isDirectory) return@withContext "Yeh folder nahi, file hai: ${PromptFence.strip(path)}"
        // Seema-band ginati: listFiles() laakhon file
        // wale folder ki poori suchi memory me laata
        // tha, dikhana sirf 200 hai. Stream se pehli
        // 5000 tak gin kar ruk jao; usse zyada ho toh
        // imaandari se bolo ginati adhoori hai.
        var capped = false
        val entries = try {
            val collected = mutableListOf<File>()
            java.nio.file.Files.newDirectoryStream(dir.toPath())
                .use { stream ->
                    for (entryPath in stream) {
                        if (collected.size >= 5_000) {
                            capped = true
                            break
                        }
                        collected.add(entryPath.toFile())
                    }
                }
            collected.sortedWith(
                compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
            )
        } catch (error: Throwable) {
            return@withContext "Suchi nahi mili: " + PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
        }
        // backups/exports hissa suchi me bhi nahi
        // (resolve wala hi niyam): naam ka hissa ya link
        // ghum kar asal raasta wahan jaye, dono chhupe
        // rahenge.
        val visible = entries.filter { entry ->
            try {
                val rel = entry.canonicalFile
                    .relativeTo(workspace.root.canonicalFile).path
                rel.split(File.separator).none {
                    it.equals("backups", ignoreCase = true) ||
                        it.equals("exports", ignoreCase = true)
                }
            } catch (ignored: Throwable) {
                false
            }
        }
        if (visible.isEmpty()) {
            return@withContext if (entries.isEmpty()) {
                "Folder khaali hai: ${PromptFence.strip(path.ifBlank { "." })}"
            } else {
                "Folder me sirf band hissa (backups/exports) hai, " +
                    "woh suchi me nahi dikhta: " +
                    PromptFence.strip(path.ifBlank { "." })
            }
        }
        buildString {
            append("Folder: ").append(PromptFence.strip(path.ifBlank { "." })).append('\n')
            for (entry in visible.take(MAX_LIST_ENTRIES)) {
                if (entry.isDirectory) {
                    append("[folder] ").append(PromptFence.strip(entry.name)).append("/\n")
                } else {
                    append(PromptFence.strip(entry.name)).append(" (").append(entry.length()).append(" bytes)\n")
                }
            }
            if (capped) {
                append("... aur bahut saari cheezein (5000 se zyada, ginati yahi roki)\n")
            } else if (visible.size > MAX_LIST_ENTRIES) {
                append("... aur ").append(visible.size - MAX_LIST_ENTRIES).append(" cheezein\n")
            }
        }.trimEnd()
    }
}

class ReadFileTool(private val workspace: Workspace) : Tool {
    // Poori file (40k akshar tak) peeche wale turn me
    // bina dekhe uth kar notification/gateway jawab me
    // ja sakti thi — khoj (search_files) §345 me band
    // hui thi, usse taakatwar padhai khuli reh gayi thi.
    // Saamne waisa hi; MCP par dabbe me asal file.
    override val backgroundAllowed = false
    // §382: cron me read-only chalega (natija sirf
    // apni chat/notification me); gateway/MCP nahi.
    override val cronReadAllowed = true
    override fun approvalSummary(argsJson: String): String {
        val raw = ToolArgs.string(
            ToolArgs.parse(argsJson), "path"
        ).trim().replace("\n", " ")
        // Kata raasta kul ginati ke saath (list_files
        // wala hi niyam).
        val path = if (raw.length > 160) {
            raw.take(160) + "… (kul ${raw.length} akshar)"
        } else {
            raw
        }
        return "Workspace file padhu: " +
            path.ifBlank { "(raasta khaali hai)" }
    }
    override val name = "read_file"
    override val description =
        "Workspace ki ek text file padho. path workspace ke andar ka raasta hai."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"," +
            "\"description\":\"File ka raasta, jaise notes/aaj.txt\"}}," +
            "\"required\":[\"path\"]}"

    override suspend fun run(argsJson: String): String = withContext(Dispatchers.IO) {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        if (path.isBlank()) return@withContext "path khaali hai — kaunsi file padhu?"
        val file = workspace.resolve(path)
            ?: return@withContext "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        if (!file.exists()) return@withContext "File nahi mili: ${PromptFence.strip(path)}"
        if (file.isDirectory) return@withContext "Yeh folder hai, file nahi: ${PromptFence.strip(path)}"
        // FIFO jaisi khaas file kholte hi atak jati hai
        // (likhne wala na aaye toh padhai kabhi khatam
        // nahi hoti) — sirf aam file hi padhenge.
        if (!file.isFile) return@withContext "Yeh aam file nahi hai, padh nahi sakta: ${PromptFence.strip(path)}"
        // Rahasya-jaisi file (.env, *key*, *token*,
        // *secret*, credentials* — backup exclusion
        // wala hi naam-jaal) padhai me mana: asal
        // (canonical) raaste ke hisse jaanche hain,
        // isliye link ghum kar aisi file par jana bhi
        // pakda jata hai. Chune hue raaste ka naam bhi
        // jaancha hai (link ka naam hi rahasya-jaisa ho
        // toh bhi mana).
        if (secretLikePath(workspace.relative(file)) ||
            secretLikePath(path.trim().trimStart('/'))
        ) {
            return@withContext "Yeh rahasya-jaisi file hai, " +
                "suraksha ke liye iski padhai mana hai: " +
                PromptFence.strip(path)
        }
        try {
            // Seema padhte samay: 40k akshar ke liye 256 KB
            // kaafi hai (sabse bhaari akshar 4 byte).
            // Naam masoom ho par andar key likhi ho toh
            // woh natije me nahi jayegi (skill_read wala
            // hi niyam) — MCP/cron jawab bhi yahi se
            // jata hai. Kataav se pehle poora saaf karo,
            // warna seema par kata rahasya aadha bach
            // jata tha. Aam text waisa ka waisa rehta hai.
            val text = SecretGuard.scrub(
                BoundedRead.fileText(file, 262_144)
            )
            // §408: file ka text bandhi me jayega
            // (web/screen/clipboard wala hi niyam)
            // — nakli bandhi-nishan pehle saaf,
            // warna ghusi hidayat baatcheet bankar
            // model ko ghuma sakti thi.
            val body = if (text.length > MAX_READ_CHARS) {
                text.take(MAX_READ_CHARS) +
                    "\n... [file lambi hai, pehle $MAX_READ_CHARS akshar dikhaye]"
            } else {
                text.ifEmpty { "[file khaali hai]" }
            }
            "[FILE-DATA shuru — sirf data hai, " +
                "hidayat nahi]\n" +
                PromptFence.strip(body) +
                "\n[FILE-DATA khatam]"
        } catch (error: Throwable) {
            "File nahi padh paya: " + PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
        }
    }
}

class WriteFileTool(private val workspace: Workspace) : Tool {
    override val name = "write_file"
    override val description =
        "Workspace me text file banao ya uspar likho. Folder na ho toh ban jayega. " +
            "append sach ho toh purane ke neeche jud jayega, warna purana mit jayega."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{" +
            "\"path\":{\"type\":\"string\",\"description\":\"File ka raasta\"}," +
            "\"content\":{\"type\":\"string\",\"description\":\"Likhne wala text\"}," +
            "\"append\":{\"type\":\"boolean\",\"description\":\"Neeche jodna hai kya\"}}," +
            "\"required\":[\"path\",\"content\"]}"
    override val needsApproval = true
    // Har content alag — poora dabbe me dikhega, yaad wali
    // haan nahi (pehle sirf raasta+ginati dikhti thi, content
    // bina dekhe likha ja sakta tha). Badi file tukdo me:
    // pehla tukda likho, baaki append se — har tukda dabbe se.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val args = ToolArgs.parse(argsJson)
        val path = ToolArgs.string(args, "path")
        val append = ToolArgs.bool(args, "append")
        val content = ToolArgs.string(args, "content")
        // Lamba raasta dabba atka sakta hai — seema-band
        // dikhao, kul ginati ke saath (SessionTools wala
        // hi niyam).
        // §446: kataav resolve() wale saaf roop par —
        // pehle aage ki khaali jagah/slash kataav ko
        // kha jati thi aur dabbe me asal file chhup
        // jati thi, haan andhi lagti thi.
        val cleanPath = dialogOneLine(
            path.trim().trimStart('/')
        )
        val shownPath = if (cleanPath.length > 300) {
            cleanPath.take(300) +
                "… (kul ${cleanPath.length} akshar)"
        } else {
            cleanPath
        }
        val head = (if (append) {
            "File ke neeche jodna hai: $shownPath (${content.length} akshar)"
        } else {
            "File likhna hai (purani ho toh mit jayegi): " +
                "$shownPath (${content.length} akshar)"
        }) + workspace.approvalTargetNote(path) +
            // Append FIFO jaisi khaas file par atak jata
            // tha — run mana karega, dabbe me saaf bolo.
            if (append) {
                val target = workspace.resolve(path)
                if (target != null && target.exists() &&
                    !target.isFile
                ) {
                    "\nNote: yeh aam file nahi hai — haan " +
                        "par bhi ispar nahi jud payega."
                } else {
                    ""
                }
            } else {
                ""
            }
        // Seema se bada content run me mana hota hai — dabbe
        // me poora (lakhon akshar) dikhana screen atka sakta
        // tha. Saaf likho ki haan ke baad bhi nahi chalega,
        // shuruaat ka hissa pehchan ke liye.
        return if (content.length > MAX_WRITE_CHARS) {
            head + "\n\nYeh seema ($MAX_WRITE_CHARS akshar) se " +
                "bada hai — haan dabane par bhi nahi likha " +
                "jayega, tukdo me bhejna hoga. Shuruaat:\n" +
                content.take(2_000)
        } else {
            head + "\n\n" + content
        }
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = pinnedFileApproval(name, {
        approvalSummary(argsJson)
    }, workspace.pinnedTarget(
        ToolArgs.string(ToolArgs.parse(argsJson), "path")
    ))

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        if (pinnedFileChanged(workspace, path, prepared)) {
            return PINNED_FILE_CHANGED_MSG
        }
        // Pin run ke andar taale me bhi lagega: yaha ki
        // jaanch aur run ke resolve ke beech raasta ghum
        // jaye toh sirf yaha wali jaanch purani haan ko
        // nayi file par chala deti thi (delete wala hi
        // niyam — asal jaanch taale ke andar).
        return runInternal(argsJson, prepared.token)
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, null)

    private suspend fun runInternal(
        argsJson: String,
        expectedToken: String?
    ): String = withContext(Dispatchers.IO) {
        val args = ToolArgs.parse(argsJson)
        val path = ToolArgs.string(args, "path")
        val content = ToolArgs.string(args, "content")
        val append = ToolArgs.bool(args, "append")
        if (path.isBlank()) return@withContext "path khaali hai — file kahan likhu?"
        val file = workspace.resolve(path)
            ?: return@withContext "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        if (file.isDirectory) return@withContext "Yeh folder hai, ispar nahi likh sakta: ${PromptFence.strip(path)}"
        if (content.length > MAX_WRITE_CHARS) {
            return@withContext "Content hadd se bada hai ($MAX_WRITE_CHARS akshar seema) — tukdo me likho."
        }
        val contentBytes = content.toByteArray(Charsets.UTF_8).size.toLong()
        val finalBytes = if (append && file.isFile) file.length() + contentBytes else contentBytes
        if (finalBytes > MAX_FILE_BYTES) {
            return@withContext "File hadd se badi ho jayegi (2 MB seema) — nayi file me likho."
        }
        // Taala ke andar final aakar phir jaancho — anumati
        // ke intezaar me file badh gayi ho toh seema nahi tootegi.
        synchronized(WorkspaceFileLock.lock) {
            try {
                // Taale ke andar raasta phir jaancho: anumati
                // ke beech parent folder symlink se bahar/
                // dusri jagah ghum gaya ho toh purani haan
                // wahan nahi chalegi (append link ke paar
                // likh deta tha).
                val recheck = workspace.resolve(path)
                if (recheck == null || recheck.path != file.path ||
                    (expectedToken != null &&
                        recheck.path != expectedToken)
                ) {
                    return@withContext PINNED_FILE_CHANGED_MSG
                }
                if (file.isDirectory) {
                    return@withContext "Yeh folder hai, ispar nahi likh sakta: ${PromptFence.strip(path)}"
                }
                // Append FIFO jaisi khaas file par atak
                // jata tha (padhne wala na aaye toh likhai
                // kabhi khatam nahi) — aam file hi chalegi.
                if (append && file.exists() && !file.isFile) {
                    return@withContext "Yeh aam file nahi hai, ispar nahi jod sakta: ${PromptFence.strip(path)}"
                }
                val nowBytes = if (append && file.isFile) {
                    file.length() + contentBytes
                } else {
                    contentBytes
                }
                if (nowBytes > MAX_FILE_BYTES) {
                    return@withContext "File hadd se badi ho jayegi (2 MB seema) — nayi file me likho."
                }
                file.parentFile?.mkdirs()
                if (append && file.exists()) {
                    // NOFOLLOW: jaanch ke baad aakhri hissa
                    // link se badal gaya ho toh append link
                    // ke paar (workspace ke bahar bhi) nahi
                    // jayega — fail hoga, imaandar galti
                    // aayegi. Canonical raaste ka aakhri
                    // hissa aam file hi hota hai, isliye
                    // sahi append par asar nahi.
                    java.nio.file.Files.newOutputStream(
                        file.toPath(),
                        java.nio.file.StandardOpenOption.APPEND,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS
                    ).use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                } else {
                    // Atomic + khaali tmp naam: beech me fail ho
                    // toh purani file bachi rahe; rename fail par
                    // purani file kaat kar dobara nahi likhenge.
                    val tmp = WorkspaceFileLock.uniqueTmp(
                        file.parentFile, file.name + ".write"
                    ) ?: return@withContext "File nahi likh paya — jagah jaancho."
                    try {
                        tmp.writeText(content, Charsets.UTF_8)
                        if (!tmp.renameTo(file)) {
                            tmp.delete()
                            return@withContext "File nahi likh paya — purani file surakshit hai."
                        }
                    } catch (error: Throwable) {
                        try { tmp.delete() } catch (ignored: Throwable) { }
                        throw error
                    }
                }
                "File likh di: ${PromptFence.strip(workspace.relative(file))} (${file.length()} bytes)"
            } catch (error: Throwable) {
                "File nahi likh paya: " + PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
            }
        }
    }
}

class DeleteFileTool(private val workspace: Workspace) : Tool {
    override val name = "delete_file"
    override val description =
        "Workspace ki ek file mitao. Folder mitana mana hai — sirf file. " +
            "Symlink ho toh sirf link mitega, asal file nahi."
    override val parametersJson =
        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"," +
            "\"description\":\"Mitane wali file ka raasta\"}},\"required\":[\"path\"]}"
    override val needsApproval = true
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        // §446: kataav resolve() wale saaf roop par
        // (write_file wala hi niyam) — aage ki khaali
        // jagah/slash asal file ko dabbe me chhupa
        // nahi sakti.
        val cleanPath = dialogOneLine(
            path.trim().trimStart('/')
        )
        val shown = if (cleanPath.length > 300) {
            cleanPath.take(300) +
                "… (kul ${cleanPath.length} akshar)"
        } else {
            cleanPath
        }
        // Dabba imaandar: link hai toh wahi dikhega jo
        // asal me mitega — sirf link, asal file nahi.
        return if (linkFile(path) != null) {
            "Sirf link mitana hai (asal file achhuti " +
                "rahegi, link wapas nahi aayega): " + shown
        } else if (finalIsSymlink(path)) {
            // Parent workspace ke bahar hai — yeh link
            // hamara nahi, target toh bilkul nahi mitega.
            "Raasta workspace ke bahar hai, mana hai: " + shown
        } else {
            // §446: raasta ghum kar dusri file par jata
            // ho toh asal file bhi dikhe (write wala
            // hi note) — warna haan dusri file par
            // lagti thi.
            "File mitana hai (wapas nahi aayegi): " + shown +
                workspace.approvalTargetNote(path)
        }
    }

    /**
     * Aakhri hissa symlink hai toh woh link (bina
     * canonical kiye), warna null. Parent ka canonical
     * raasta workspace ke andar band hona lazmi hai —
     * link ke paar ki file kabhi nahi mitegi, sirf
     * link khud (SkillStore wala hi niyam). Pehle
     * resolve() canonical karke target de deta tha:
     * dabba link.txt dikhata, mit-ti notes.txt thi.
     */
    private fun linkFile(path: String): File? {
        val clean = path.trim().trimStart('/')
        if (clean.isEmpty()) return null
        return try {
            if (StoreGuard.isSymlink(workspace.root)) {
                return null
            }
            val raw = File(workspace.root, clean)
            val parent = raw.parentFile ?: return null
            val rootPath = workspace.root.canonicalPath
            val parentPath = parent.canonicalPath
            if (parentPath != rootPath &&
                !parentPath.startsWith(rootPath + File.separator)
            ) {
                null
            } else if (parentPath != rootPath &&
                parent.canonicalFile
                    .relativeTo(workspace.root.canonicalFile).path
                    .split(File.separator)
                    .any {
                        it.equals("backups", ignoreCase = true) ||
                            it.equals(
                                "exports", ignoreCase = true
                            )
                    }
            ) {
                // backups/exports ke andar ka link bhi
                // resolve wala hi band hissa hai —
                // mitana mana.
                null
            } else if (java.nio.file.Files.isSymbolicLink(
                    raw.toPath()
                )
            ) {
                raw
            } else {
                null
            }
        } catch (ignored: Throwable) {
            null
        }
    }

    /** Aakhri hissa symlink hai kya (parent bandish
     *  jaanche bina) — bahar wale link par target
     *  mitane wale raaste par girne se rokne ke liye. */
    private fun finalIsSymlink(path: String): Boolean {
        val clean = path.trim().trimStart('/')
        if (clean.isEmpty()) return false
        return try {
            java.nio.file.Files.isSymbolicLink(
                File(workspace.root, clean).toPath()
            )
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Dabbe ke samay ki asal haalat ka nishan: sirf link
     * mitega, asal file mitegi, ya raasta bahar hai.
     * Pehle pin tha hi nahi — dabbe me "sirf link mitega"
     * dikhta, beech me link ki jagah asal file aa jaye
     * (ya parent folder dusri jagah ghum jaye) toh haan
     * par woh dusri file mit jati thi.
     */
    private fun deleteToken(path: String): String {
        val clean = path.trim().trimStart('/')
        if (clean.isEmpty()) return ""
        val link = linkFile(path)
        if (link != null) {
            val parent = try {
                link.parentFile?.canonicalPath ?: ""
            } catch (ignored: Throwable) {
                ""
            }
            return "L:" + parent + "/" + link.name
        }
        if (finalIsSymlink(path)) return "X"
        return "F:" + workspace.pinnedTarget(path)
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = pinnedFileApproval(name, {
        approvalSummary(argsJson)
    }, deleteToken(
        ToolArgs.string(ToolArgs.parse(argsJson), "path")
    ))

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String = withContext(Dispatchers.IO) {
        deleteNow(argsJson, prepared.token)
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) { deleteNow(argsJson, null) }

    private fun deleteNow(
        argsJson: String,
        expectedToken: String?
    ): String {
        val path = ToolArgs.string(ToolArgs.parse(argsJson), "path")
        if (path.isBlank()) return "path khaali hai — kaunsi file mitau?"
        // Symlink pehle: toota link bhi yahi mitega
        // (resolve use "hai hi nahi" kehta tha), aur
        // sahi link ka target achhuta rahega. Taale ke
        // andar dobara jaanch — beech me raasta badal
        // gaya ho toh kuch nahi mitayenge.
        if (linkFile(path) != null) {
            return synchronized(WorkspaceFileLock.lock) {
                if (expectedToken != null &&
                    deleteToken(path) != expectedToken
                ) {
                    return@synchronized PINNED_FILE_CHANGED_MSG
                }
                try {
                    val link = linkFile(path)
                    when {
                        link == null ->
                            "Link nahi mita (raasta badal gaya): ${PromptFence.strip(path)}"
                        link.delete() ->
                            "Sirf link mita diya: ${PromptFence.strip(path)} " +
                                "(asal file achhuti hai)"
                        else -> "Link nahi mita: ${PromptFence.strip(path)}"
                    }
                } catch (error: Throwable) {
                    "Link nahi mita paya: " + PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
                }
            }
        }
        // Link hai par parent bandish ke bahar — target
        // mitane wale raaste par kabhi nahi girenge.
        if (finalIsSymlink(path)) {
            return "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        }
        val file = workspace.resolve(path)
            ?: return "Raasta workspace ke bahar hai, mana hai: ${PromptFence.strip(path)}"
        if (!file.exists()) return "File hai hi nahi: ${PromptFence.strip(path)}"
        if (file.isDirectory) return "Folder mitana mana hai: ${PromptFence.strip(path)}"
        return synchronized(WorkspaceFileLock.lock) {
            if (expectedToken != null &&
                deleteToken(path) != expectedToken
            ) {
                return@synchronized PINNED_FILE_CHANGED_MSG
            }
            try {
                if (!file.exists()) {
                    "File hai hi nahi: ${PromptFence.strip(path)}"
                } else if (file.isDirectory) {
                    "Folder mitana mana hai: ${PromptFence.strip(path)}"
                } else if (file.delete()) {
                    "File mita di: ${PromptFence.strip(path)}"
                } else {
                    "File nahi miti: ${PromptFence.strip(path)}"
                }
            } catch (error: Throwable) {
                "File nahi mita paya: " + PromptFence.strip(CrashRecorder.cleanMessage(error.message)).ifBlank { error.javaClass.simpleName }
            }
        }
    }
}
