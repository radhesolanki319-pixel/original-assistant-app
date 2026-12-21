package com.radhe.assistant.tools

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SecretGuard
import com.radhe.assistant.core.StoreGuard
import com.radhe.assistant.core.UrlGuard
import com.radhe.assistant.core.UsageStore
import com.radhe.assistant.cron.CronScheduler
import com.radhe.assistant.cron.CronStore
import com.radhe.assistant.goals.GoalStore
import com.radhe.assistant.kanban.KanbanStore
import com.radhe.assistant.mcp.McpStore
import com.radhe.assistant.memory.LearningStore
import com.radhe.assistant.memory.MemoryFiles
import com.radhe.assistant.memory.SkillStore
import com.radhe.assistant.plugins.PluginStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Poora backup — yaad, skills, workspace, goals, board,
 * seekh, cron, plugins ek zip me (workspace/backups).
 *
 * Pakke niyam:
 * - Key/settings/session-DB kabhi backup me nahi. Rahasya
 *   jaise naam wali file (.env, *key*, *token*, *secret*,
 *   credentials) bhi chhod di jati hai, ginati batayi jati hai.
 * - Restore anumati se; pehle alag jagah khulta hai, phir
 *   hisso-hisso me badla jata hai — beech me atke toh asal
 *   data aadha-toota nahi rehta.
 * - Zip-slip jaanch canonical raaste se; allowlist ke bahar
 *   ka hissa chup-chaap chhoda jata hai. Asal byte gin kar
 *   seema (zip ka likha size jhootha ho sakta hai).
 * Cron wapas aane par uska folder CronStore ke taale me
 * badalta hai aur alarm wahi phir lag jate hain — purana
 * same-id alarm restored samay ko rokta nahi.
 * Baaki har hissa bhi apne store ke usi taale me badalta
 * hai jo uske aam badlav lete hain (yaad/skills/plugins/
 * MCP/checkpoint folder, goals/board/seekh/usage/todo
 * file, workspace file-dar-file): taale ke bahar swap ho
 * toh beech me chalta badlav (background review, skill
 * save, plugin install, goal progress, usage hisaab)
 * purana data padh kar swap ke baad restored data par
 * wahi purana likh deta tha, ya beech wale pal me folder
 * dobara bana kar fresh rename + rollback dono gira deta
 * tha aur purana data "<item>.old-restore" me atak jata
 * tha. Ek samay me ek hi taala — restore kabhi do taale
 * ek saath nahi leta, isliye deadlock ka raasta nahi.
 * Backup ban-na bhi waisa hi band hai: pehle saare store
 * ke taalo ke andar ek hi pal ki tasveer (snapshot copy)
 * banti hai, zip usi tasveer se banta hai. Pehle zip
 * seedha zinda fileon se banta tha — backup ke beech
 * background review/goal/usage/cron badlav aa jaye toh
 * hisse alag-alag samay ke mix ho jate the, folder
 * aadha badla hua aa sakta tha, aur jo likhai file ko
 * jagah par kaat-ti thi (append/shell) uski aadhi file
 * zip me jaakar backup "poora" lagta tha. Shell kisi
 * taale me nahi chalta, isliye shell aur backup/restore
 * ek saajhe darwaze (ShellBackupGate) se ek saath kabhi
 * nahi chalte.
 */
// Todo/usage/MCP-suchi/checkpoint pehle backup me jaate hi
// nahi the — restore par woh data chup-chaap kho jata tha.
// MCP token tijori me hai, suchi (naam+pata) me nahi; restore
// ke baad token dobara dalna pad sakta hai.
// Chhote zaroori hisse pehle, bada workspace aakhir
// me: visited/aakar seema lage toh cron/goals/mcp
// pehle hi aa chuke hon, workspace ki bheed unhe
// kha na jaye.
private val BACKUP_ITEMS = listOf(
    "memory", "goals.json", "kanban.json",
    "learnings.json", "cron", "jenna-todo.json",
    "usage.json", "mcp", "checkpoints", "skills",
    "plugins", "workspace"
)

// Yeh hisse ek file hain, baaki folder. Restore me aakar
// milna lazmi hai — "goals.json/evil" jaisa entry goals.json
// ko folder bana kar store tod sakta tha.
private val BACKUP_FILE_ITEMS = setOf(
    "goals.json", "kanban.json", "learnings.json",
    "jenna-todo.json", "usage.json"
)

private const val MAX_BACKUP_BYTES = 100L * 1024 * 1024
private const val MAX_ENTRY_BYTES = 50L * 1024 * 1024
private const val MAX_ENTRIES = 5_000
private const val MAX_VISITED = 20_000

// Restore me kul dekhi gayi entry (chhodi gayi samet) ki
// seema — laakhon chhoti entry wala zip bhi CPU nahi khayega.
private const val MAX_SEEN_ENTRIES = 10_000

// §478: ek entry ke naam ki seema. Local header me
// naam 64K akshar tak ho sakta hai aur allowed naam
// seenPaths me jama rehte hain — 5,000 entry x lambe
// naam memory phula kar OOM kar sakte the (zip file
// ki 116 MB seema ke andar bhi). Asal backup raaste
// isse kahin chhote hain; seema paar = peek dabba
// band, restore poora roka — dono ek hi jaanch.
private const val MAX_ENTRY_NAME_CHARS = 2_048

// Anumati dabbe ke liye cron/MCP file padhne ki seema:
// restore-legal sabse badi cron suchi (200 kaam x 4000
// akshar prompt) isse andar hai. Isse badi file dabbe
// me poori dikh hi nahi sakti — restore anumati se
// pehle rukega, kata dikha kar haan nahi hogi.
private const val PEEK_ENTRY_MAX_BYTES = 1_048_576

// Dabbe ka kul text isse bada ho toh bhi restore
// rukega: chalne-wala hissa kata dikhana andhi haan
// hai, aur hadd-bada text dabbe ko atka sakta hai.
private const val MAX_PEEK_DETAIL_CHARS = 1_000_000

// restorePeek ka nishan: andar ka chalne-wala hissa
// dabbe me poora dikh nahi sakta.
private const val PEEK_TOO_BIG = "\u0000PEEK_TOO_BIG"
private val PEEK_TOO_BIG_LIST: List<String> =
    listOf(PEEK_TOO_BIG)

// internal: read_file/search_files bhi yahi naam-jaal
// istemal karte hain (backup exclusion wala hi niyam).
internal fun secretLike(name: String): Boolean {
    // CamelCase seema todo: accessToken/clientSecret
    // shabd-jaal se nikal jate the.
    val lower = name
        .replace(Regex("([a-z0-9])([A-Z])"), "$1-$2")
        .lowercase()
    // Checkpoint copy ke naam me asal raasta chipa hota hai
    // ("123-4567-0-.env", "...-token.txt") — sirf shuru/aakhir
    // dekhne se woh rahasya backup me chala jata tha. Ab
    // seema-band shabd kahin bhi mile toh roko ("tokenizer"
    // jaisa naam nahi rukega, "my-token.txt" rukega).
    // SSH/GPG chaabi ke aam naam bhi: pehle sirf id_rsa
    // tha — .ssh/id_ed25519 aur keystore.txt/privatekey
    // backup zip me chale jate the.
    val word = Regex(
        "(^|[-_.])(env|secret|secrets|credential|credentials|" +
            "password|passwd|passphrase|passcode|token|apikey|api_key|private_key|" +
            "seed[-_.]phrase|seedphrase|recovery[-_.]phrase|mnemonic|" +
            "privatekey|keystore|ssh|gnupg|netrc|npmrc|auth|" +
            "cookie|cookies|bearer|jwt|oauth|" +
            "serviceaccount|service-account|" +
            "id_rsa|id_ed25519|id_ecdsa|id_dsa|key)([-_.]|$)"
    )
    // §477: bina-separator compound naam
    // (githubtoken.txt, dbpassword.txt,
    // masterkey.txt, awscredentials) shabd-jaal
    // se nikal jate the — ant me rahasya-shabd
    // ho toh roko. tokenizer/monkey nahi rukenge
    // (shabd ke baad separator ya naam-ant lazmi).
    val compound = Regex(
        "(token|secret|password|passwd|passphrase|mnemonic|credentials|" +
            "apikey|privatekey|masterkey|signingkey|" +
            "encryptionkey)([-_.]|$)"
    )
    // §483: chaabi-extension ke peeche backup
    // pratyay (release.jks.bak, upload.p12.old)
    // endsWith se nikal jata tha — wahi asal
    // keystore copy backup/Drive par jati thi.
    val keyExt = Regex(
        "\\.(key|pem|p12|keystore|ppk|kdbx|jks|p8|" +
            "pfx|cer|asc|gpg|age)" +
            "(\\.(bak|old|orig|tmp|copy|save|swp)|~)?$"
    )
    return word.containsMatchIn(lower) ||
        compound.containsMatchIn(lower) ||
        keyExt.containsMatchIn(lower)
}

private const val BACKUP_DIR_REFUSAL =
    "backup wali jagah sahi nahi hai — woh ek link " +
        "(symlink) ya folder ki gadbad hai, isliye wahan " +
        "backup likha/padha nahi jayega. Purane backup " +
        "achhute hain; jagah theek karke phir try karo."

/**
 * Backup folder ka ek hi darwaza — create/list/peek/
 * restore/prune sab yahi jaanch paar karke jayenge.
 * Pehle backupDir() bina jaanch mkdirs() karta tha:
 * workspace ya backups khud symlink ho toh naya backup
 * link ke paar (app ke bahar) likha jata tha, suchi
 * bahar ki zip dikhati thi, restore bahar ki zip padh
 * kar data badal deta tha, aur roz-backup bahar ki
 * taaza zip gin kar khud ko "ho gaya" maan leta tha.
 * Prune pehle se band tha, baaki raaste khule the.
 *
 * Symlink mile toh imaandar mana hai, link chup-chaap
 * hata kar naya khaali folder NAHI banta (§260/261 me
 * latka link sirf isliye hatta tha kyunki woh ek
 * hisse ka raasta tha aur target achhuta rehta tha):
 * yaha purane asal backup link ke paar ho sakte hain —
 * naya khaali folder unhe chhupa deta, suchi "koi
 * backup nahi" ka jhooth bolti aur wajah bhi gayab
 * ho jati. Mana par purana sab achhuta rehta hai aur
 * wajah saaf dikhti hai; jagah theek karna user/agent
 * ke haath me rehta hai.
 */
private fun checkedBackupDir(context: Context): File? = try {
    val workspace = File(context.filesDir, "workspace")
    val dir = File(workspace, "backups")
    if (StoreGuard.isSymlink(workspace) ||
        StoreGuard.isSymlink(dir)
    ) {
        null
    } else {
        dir.mkdirs()
        // mkdirs ke baad dobara jaanch + asal raasta wahi
        // hona chahiye jo hona chahiye (filesDir ka
        // canonical roop Android par /data/data hota
        // hai, isliye milan canonical se hi hai).
        val expected = File(
            context.filesDir.canonicalFile, "workspace/backups"
        ).path
        if (StoreGuard.isSymlink(workspace) ||
            StoreGuard.isSymlink(dir) ||
            !dir.isDirectory ||
            dir.canonicalPath != expected
        ) {
            null
        } else {
            dir
        }
    }
} catch (ignored: Throwable) {
    null
}

/**
 * Roz wale (auto) backup ki aakhri mana/fail wajah.
 * Pehle BackupCreateTool ka natija phenk diya jata tha
 * aur bell me hamesha "jagah jaanch lo" aata tha —
 * wajah shell zinda hona, dusra backup, link wali
 * jagah ya seema ho tab bhi wahi galat salah, aur
 * 24-ghante throttle ke baad wajah kahin bachi hi
 * nahi rehti thi. Ab wajah + samay stored state me
 * rehta hai aur backup_list me saaf line dikhti hai.
 * Raw galti/path kabhi store nahi hota — natija
 * pehchani wajah ki ek saaf line me badal kar rakha
 * jata hai, isliye rahasya/path leak ka raasta nahi.
 * Shade notification me yeh text nahi jata (user
 * faisla pending hai); bell wali purani khabar me
 * wahi saaf wajah aati hai.
 */
internal object AutoBackupState {

    private const val PREFS = "backup_state"
    private const val KEY_ERROR = "last_auto_backup_error"
    private const val KEY_ERROR_AT = "last_auto_backup_error_at"
    private const val KEY_OK_AT = "last_auto_backup_ok_at"

    /** BackupCreateTool ke natije se saaf wajah-line.
     *  Pehchan na mile toh imaandar aam line — raw
     *  galti (path samet) kabhi aage nahi jayegi. */
    fun failureLine(result: String): String = when {
        "terminal ka kaam" in result ->
            "terminal ka kaam chal raha tha, isliye roz " +
                "ka backup us baar nahi bana — kaam pura " +
                "hote hi agli koshish me banega."
        "ek backup/restore pehle se" in result ->
            "ek dusra backup/restore pehle se chal raha " +
                "tha, isliye roz ka backup us baar nahi " +
                "bana — agli koshish me banega."
        "link (symlink)" in result ->
            "backup wali jagah ek link (symlink) hai, " +
                "isliye roz ka backup wahan nahi likha " +
                "gaya. Jagah theek karni padegi."
        "asthayi jagah" in result ->
            "backup ki asthayi jagah sahi nahi hai, " +
                "isliye roz ka backup nahi bana."
        "jagah jaancho" in result ||
            "No space" in result ||
            "seema se bad" in result ->
            "phone me jagah kam hai ya data backup ki " +
                "seema se bada hai, isliye roz ka backup " +
                "nahi bana."
        else ->
            "roz ka backup nahi ban paya, pakki wajah " +
                "nahi mili — purane backup achhute hain."
    }

    /** Wajah likho; natija: wajah pehle se badli ya
     *  nahi (badli ho toh bell-throttle saaf karke
     *  nayi wajah ki khabar ja sakti hai). Khaali
     *  line purani wajah kabhi nahi mitayegi. */
    fun recordFailure(context: Context, line: String): Boolean =
        try {
            val clean = line.trim().take(240)
            if (clean.isBlank()) {
                false
            } else {
                val prefs = context.applicationContext
                    .getSharedPreferences(
                        PREFS, Context.MODE_PRIVATE
                    )
                val changed =
                    prefs.getString(KEY_ERROR, "") != clean
                prefs.edit()
                    .putString(KEY_ERROR, clean)
                    .putLong(
                        KEY_ERROR_AT,
                        System.currentTimeMillis()
                    )
                    .commit()
                changed
            }
        } catch (ignored: Throwable) {
            false
        }

    /** Roz ka backup asal me ban gaya — purani wajah
     *  ab haal nahi hai, saaf karo aur samay rakho. */
    fun recordSuccess(context: Context) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ERROR)
                .remove(KEY_ERROR_AT)
                .putLong(KEY_OK_AT, System.currentTimeMillis())
                .commit()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * backup_list ke liye ek saaf line, ya khaali.
     * Wajah ke baad koi naya backup ban gaya ho (haath
     * se ya roz wala) toh purani wajah haal nahi hai —
     * line nahi dikhegi.
     */
    fun failureNote(
        context: Context,
        newestBackupAt: Long
    ): String = try {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val line = prefs.getString(KEY_ERROR, "")?.trim()
            .orEmpty()
        val at = prefs.getLong(KEY_ERROR_AT, 0L)
        if (line.isBlank() || at <= 0L || newestBackupAt > at) {
            ""
        } else {
            val whenText = SimpleDateFormat(
                "d MMM, h:mm a", Locale.getDefault()
            ).format(Date(at))
            "Roz ka backup aakhri baar $whenText par nahi " +
                "bana tha — $line"
        }
    } catch (ignored: Throwable) {
        ""
    }
}

/** Raaste ke kisi bhi hisse ka naam rahasya-jaisa ho toh
 *  roko — sirf file naam dekhne se "credentials/config.txt"
 *  ya ".env/notes.txt" backup me chala jata tha. */
internal fun secretLikePath(relPath: String): Boolean =
    relPath.split('/', '\\').any { secretLike(it) }

/**
 * File ke ANDAR pakka rahasya-aakar hai ya nahi (§371):
 * naam-jaal masoom naam (notes.txt) ke andar likhi key
 * nahi pakadta tha, aur woh key backup zip se Download/
 * Drive tak chali jati thi. Sirf pakke aakar (naam=
 * mulya, Bearer, mashhoor key upasarg, JWT, PEM, cookie,
 * URL-me-chaabi — SecretGuard.scrub wale) ginne hain;
 * aam shabd "token" ya lamba ank akela file nahi
 * rokega. Binary (NUL wala) aur 4 MB se badi file par
 * naam-jaal hi rahega — imaandar seema. Scrub karke
 * bhejna galat hota (backup kharab), file chhodna +
 * ginati batana sahi hai.
 */
internal fun hasSecretContent(file: File): Boolean {
    return try {
        if (!file.isFile) return true
        // §373: pehle 4 MB se badi ya ek bhi NUL
        // wali file bina jaanch "surakshit" mani
        // jati thi — 5 MB notes.txt ya NUL+key
        // wali file seedha backup/Drive chali
        // jati thi. Ab tukdo me jaanch hoti hai
        // (8 KB overlap, taaki tukde ki seema par
        // kata aakar bhi pakda jaye), ISO-8859-1
        // se (byte-waise; NUL ASCII key ko nahi
        // chhupata) aur NUL-hatayi copy se bhi
        // (UTF-16 text). 64 MB se badi file jaanch
        // ke bina surakshit nahi mani jayegi —
        // chhutegi, ginati me dikhegi.
        if (file.length() > 64L * 1024 * 1024) {
            return true
        }
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            var tail = ""
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                val chunk = tail + String(
                    buffer, 0, read,
                    Charsets.ISO_8859_1
                )
                if (SecretGuard.scrub(chunk) != chunk) {
                    return true
                }
                val noNul = chunk.replace("\u0000", "")
                if (noNul.length != chunk.length &&
                    SecretGuard.scrub(noNul) != noNul
                ) {
                    return true
                }
                tail = chunk.takeLast(8192)
            }
        }
        false
    } catch (ignored: Throwable) {
        // Padhai hi fail ho toh file ko surakshit mat
        // maano — chhodna hi sahi hai.
        true
    }
}

/**
 * Ped mitao par symlink ke paar kabhi nahi. Kotlin ka
 * deleteRecursively symlink folder ke andar ghus kar uske
 * asal (bahar wale) data ko mita deta tha — restore-staging
 * ya "<item>.old-restore" symlink ho toh restore kisi aur
 * folder ka data uda sakta tha. Yaha symlink sirf link ke
 * roop me mit-ta hai, uska target chhua nahi jata.
 */
private fun deleteTreeNoFollow(file: File) {
    // §416: recursion + listFiles chaudaai/gehraai dono
    // memory khate the (chaada folder poori suchi pehle
    // laata tha). Heap stack + streaming: mitana pura
    // hoga (ginati seema nahi), memory seema-band.
    // Symlink sirf link ke roop me mit-ta hai.
    // §465: stack par saare bacche ek saath chadhte the
    // — chauda folder phir bhi memory phulata tha. Ab
    // 256 ke batch, zyada hon toh folder phir khulta
    // hai; wahi batch dohra aaye (na-mitne wale) toh
    // ruk jao, ant-heen chakkar nahi.
    val stack = ArrayDeque<Triple<File, Boolean, String>>()
    stack.addLast(Triple(file, false, ""))
    while (stack.isNotEmpty()) {
        val (f, expanded, prevMark) = stack.removeLast()
        try {
            if (java.nio.file.Files.isSymbolicLink(f.toPath()) ||
                !f.isDirectory
            ) {
                f.delete()
                continue
            }
            if (expanded) {
                f.delete()
                continue
            }
            val batch = ArrayList<File>(256)
            var more = false
            java.nio.file.Files.newDirectoryStream(f.toPath())
                .use { entries ->
                    for (entry in entries) {
                        if (batch.size >= 256) {
                            more = true
                            break
                        }
                        batch.add(entry.toFile())
                    }
                }
            val mark = if (batch.isEmpty()) "" else
                batch.first().name + "\u0000" +
                    batch.last().name + "\u0000" + batch.size
            if (more && mark == prevMark) {
                stack.addLast(Triple(f, true, ""))
                continue
            }
            if (more) {
                stack.addLast(Triple(f, false, mark))
            } else {
                stack.addLast(Triple(f, true, ""))
            }
            for (child in batch) {
                stack.addLast(Triple(child, false, ""))
            }
        } catch (ignored: Throwable) {
        }
    }
}

private fun atomicCopyRestore(
    from: File,
    to: File,
    rootPath: String,
    protectedRoot: String? = null
): Boolean {
    var tmpFile: File? = null
    return try {
        val parent = to.parentFile ?: return false
        // mkdirs se pehle: jo hissa pehle se
        // hai uska asal raasta seema ke andar
        // ho, ya seema ka upar wala hissa ho
        // (seema abhi bani hi nahi). Symlink
        // bahar le jaye toh yahi ruk jao —
        // bahar folder bhi nahi banega.
        var existing: File? = parent
        while (existing != null &&
            !existing.exists()
        ) {
            existing = existing.parentFile
        }
        val existingPath =
            existing?.canonicalPath ?: return false
        if (existingPath != rootPath &&
            !existingPath.startsWith(
                rootPath + File.separator
            ) &&
            !rootPath.startsWith(
                existingPath + File.separator
            )
        ) {
            return false
        }
        // Bacha hua hissa (workspace/backups)
        // symlink alias se bhi nahi chhuega:
        // entry "workspace/link/x.zip" staging
        // ki backups-rok se bach jata tha, par
        // link backups ki taraf ho toh restore
        // asal backup file kuchal deta tha.
        // Asal (canonical) raasta hi jaancho,
        // mkdirs se pehle bhi — warna alias ke
        // paar backups me folder ban jata.
        if (protectedRoot != null &&
            (existingPath == protectedRoot ||
                existingPath.startsWith(
                    protectedRoot + File.separator
                ))
        ) {
            return false
        }
        parent.mkdirs()
        val realParent = parent.canonicalFile
        if (realParent.path != rootPath &&
            !realParent.path.startsWith(
                rootPath + File.separator
            )
        ) {
            return false
        }
        if (protectedRoot != null &&
            (realParent.path == protectedRoot ||
                realParent.path.startsWith(
                    protectedRoot + File.separator
                ))
        ) {
            return false
        }
        // Tmp aur asal dono asal folder me —
        // symlink wale raaste se likhai nahi.
        // Asal naam symlink ho toh rename use
        // hi badalta hai, uske paar nahi jata.
        val tmp = WorkspaceFileLock.uniqueTmp(
            realParent, to.name + ".restore"
        ) ?: return false
        tmpFile = tmp
        from.copyTo(tmp, overwrite = true)
        // Rename se pehle fsync: bijli
        // jaye toh renamed khaali/kati
        // file asal ki jagah na le le.
        try {
            java.io.FileOutputStream(
                tmp, true
            ).use { it.fd.sync() }
        } catch (ignored: Throwable) {
        }
        if (tmp.renameTo(File(realParent, to.name))) {
            tmpFile = null
            true
        } else {
            false
        }
    } catch (ignored: Throwable) {
        false
    } finally {
        // Sirf apna banaya tmp saaf karo.
        try {
            tmpFile?.delete()
        } catch (ignored: Throwable) {
        }
    }
}

/**
 * Zip entry ka raasta ek hi aakar me: khaali aur "." hisse
 * hatao, ".." wala poora entry mana. Bina iske
 * "cron//jobs.json" / "cron/./jobs.json" anumati-dabbe ki
 * jaanch (peek) se bach kar asal jagah par land hote the,
 * aur dohra-entry rok bhi raw naam par hone se dusri copy
 * pehli ko chup-chaap badal sakti thi. Peek aur restore
 * dono yahi aakar dekhte hain — dabbe me jo dikha, wahi
 * hoga.
 */
/**
 * Ek folder-hisse ka rename-swap. Bulane wala us store
 * ka taala pakde hue hoga (cron wala hi andaaz) — yaha
 * sirf badlav ka kram hai: purana side, naya jagah par,
 * safal ho toh purana saaf, fail ho toh purana wapas.
 * Live raasta symlink ho toh sirf link hatta hai, uska
 * target achhuta rehta hai — pehle latka (dangling) link
 * exists() me false dikhta tha, fresh rename usi naam
 * par fail hota tha aur woh hissa har restore par
 * hamesha fail rehta tha. Old-restore symlink ho toh
 * deleteTreeNoFollow sirf link mitata hai.
 */
private fun swapRestoreDir(fresh: File, live: File, old: File): Boolean =
    try {
        // §386: pichli restore beech me mari ho toh
        // live gayab aur asal data old me atka hota
        // hai — use pehle wapas rakho, mitao mat.
        // Pehle swap shuru me hi old mit jata tha.
        if (!live.exists() &&
            !StoreGuard.isSymlink(live) && old.exists()
        ) {
            old.renameTo(live)
        }
        if (live.exists() || StoreGuard.isSymlink(live)) {
            deleteTreeNoFollow(old)
        }
        when {
            StoreGuard.isSymlink(live) -> {
                deleteTreeNoFollow(live)
                fresh.renameTo(live)
            }
            live.exists() && !live.renameTo(old) -> false
            fresh.renameTo(live) -> {
                deleteTreeNoFollow(old)
                true
            }
            else -> {
                if (!live.exists() &&
                    !StoreGuard.isSymlink(live) &&
                    old.exists()
                ) {
                    old.renameTo(live)
                }
                false
            }
        }
    } catch (ignored: Throwable) {
        false
    }

/**
 * §387 Restore rollback journal: hisse ek-ek karke
 * badalte hain, isliye beech me cancel ya process ki
 * maut aadha restore chhod deti thi — kuch hisse naye,
 * kuch purane, aur jawab sirf "ruk gaya". Ab apply se
 * pehle badalne wale har hisse ki purani copy
 * restore-rollback/data me aur journal file me uska
 * haal (present/absent/symlink) likha jata hai; har
 * hisse ko chhune se thik pehle "begin" line fsync
 * ke saath judti hai. Cancel/galti par begin hue hisse
 * ulta kram me purane wapas hote hain; process mar
 * jaye toh journal bacha rehta hai aur agli
 * maintenance / agla backup-restore use pehle wapas
 * karke hi aage badhta hai. Safal (aadha-fail samet,
 * jo jawab me saaf bola jata hai) restore par
 * "complete" line ke baad journal mit jata hai —
 * complete wala journal kabhi rollback nahi karega.
 * Raaste journal me Base64 me hain (file naam me tab/
 * newline ho sakta hai). Snapshot copy saare store
 * taalo ke andar banti hai (backup tasveer wala hi
 * kram), isliye purani copy ek hi pal ki hai.
 */
private fun restoreRollbackDir(context: Context): File =
    File(context.filesDir, "restore-rollback")

private fun journalEncode(value: String): String =
    java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

private fun journalDecode(value: String): String? = try {
    String(
        java.util.Base64.getUrlDecoder().decode(value),
        Charsets.UTF_8
    )
} catch (ignored: Throwable) {
    null
}

private fun journalAppend(dir: File, line: String): Boolean =
    try {
        java.io.FileOutputStream(
            File(dir, "journal.txt"), true
        ).use { out ->
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        true
    } catch (ignored: Throwable) {
        false
    }

private fun journalWrite(dir: File, lines: List<String>): Boolean =
    try {
        val tmp = File(dir, "journal.txt.tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(
                (lines.joinToString("\n") + "\n")
                    .toByteArray(Charsets.UTF_8)
            )
            out.fd.sync()
        }
        tmp.renameTo(File(dir, "journal.txt"))
    } catch (ignored: Throwable) {
        false
    }

/** Ped ki copy, symlink ke paar kabhi nahi: link
 *  waisa ka waisa dobara banta hai, target ki copy
 *  nahi aati. Koi file fail ho toh poora false —
 *  aadhi purani copy rollback ke kaam ki nahi. */
/**
 * Copy ke liye byte budget: manzil wali disk ki
 * khaali jagah me se suraksha-kinara chhod kar.
 * Kinara 256MB ya khaali jagah ka 10%, jo chhota
 * ho — bhari disk par bhi chhoti copy bekaar
 * nahi rukegi, aur badi copy disk poori bhar
 * kar app/system nahi girayegi. Jagah maloom hi
 * na ho (usableSpace 0) toh koi bandish nahi —
 * purani fail-wali raah waisi hi hai.
 */
private fun copyByteBudget(to: File): Long {
    var dir: File? = to.absoluteFile
    while (dir != null && !dir.exists()) {
        dir = dir.parentFile
    }
    val usable = dir?.usableSpace ?: 0L
    if (usable <= 0L) return Long.MAX_VALUE
    val margin = minOf(256L * 1024 * 1024, usable / 10)
    return (usable - margin).coerceAtLeast(0L)
}

private fun copyTreeNoFollow(
    from: File,
    to: File,
    // §416: pehle koi ginati/gehraai seema nahi thi —
    // bada live ped saare store-taale pakde bina-seema
    // copy hota tha (chauda folder listFiles se poori
    // suchi memory me). Seema paar = false, snapshot
    // adhura maan kar restore shuru hi nahi hota,
    // live data achhuta rehta hai.
    budget: IntArray = intArrayOf(MAX_VISITED),
    depth: Int = 0,
    byteBudget: LongArray =
        longArrayOf(copyByteBudget(to))
): Boolean =
    try {
        when {
            --budget[0] < 0 || depth > 64 -> false
            StoreGuard.isSymlink(from) -> {
                to.parentFile?.mkdirs()
                val target = java.nio.file.Files
                    .readSymbolicLink(from.toPath())
                java.nio.file.Files.createSymbolicLink(
                    to.toPath(), target
                )
                true
            }
            from.isDirectory -> {
                to.mkdirs()
                if (!to.isDirectory) {
                    false
                } else {
                    var ok = true
                    java.nio.file.Files
                        .newDirectoryStream(from.toPath())
                        .use { entries ->
                            for (entry in entries) {
                                val child = entry.toFile()
                                if (!copyTreeNoFollow(
                                        child,
                                        File(to, child.name),
                                        budget, depth + 1,
                                        byteBudget
                                    )
                                ) {
                                    ok = false
                                    break
                                }
                            }
                        }
                    ok
                }
            }
            from.isFile -> {
                // Byte budget: pehle lambai se, phir
                // copy ke beech gin kar (file beech
                // me badh jaye toh bhi seema nahi
                // tootegi). Paar = false, snapshot
                // adhura maan kar restore shuru hi
                // nahi hota (upar wala niyam).
                if (from.length() > byteBudget[0]) {
                    false
                } else {
                    to.parentFile?.mkdirs()
                    var copied = 0L
                    var withinBudget = true
                    from.inputStream().use { input ->
                        java.io.FileOutputStream(to)
                            .use { out ->
                                val buffer =
                                    ByteArray(64 * 1024)
                                while (true) {
                                    val read =
                                        input.read(buffer)
                                    if (read < 0) break
                                    copied += read
                                    if (copied >
                                        byteBudget[0]
                                    ) {
                                        withinBudget = false
                                        break
                                    }
                                    out.write(
                                        buffer, 0, read
                                    )
                                }
                                if (withinBudget) {
                                    out.fd.sync()
                                }
                            }
                    }
                    if (!withinBudget) {
                        false
                    } else {
                        byteBudget[0] -= copied
                        to.length() == from.length()
                    }
                }
            }
            else -> false
        }
    } catch (ignored: Throwable) {
        false
    }

/** Hissa apne store ke taale me — apply aur rollback
 *  dono yahi darwaza lete hain, taaki taala kabhi
 *  idhar-udhar na ho. Cron ka apna restoreSwap hai
 *  (alarm samet), woh yaha nahi aata. */
private fun <T> withItemLock(
    context: Context,
    item: String,
    block: () -> T
): T = when (item) {
    "memory" -> MemoryFiles(context).locked(block)
    "skills" -> SkillStore(context).locked(block)
    "plugins" -> synchronized(PluginStore.LOCK, block)
    "mcp" -> McpStore.locked(block)
    "checkpoints" -> Checkpoints.locked(block)
    "goals.json" -> GoalStore.locked(block)
    "kanban.json" -> KanbanStore.locked(block)
    "learnings.json" -> LearningStore.locked(block)
    "usage.json" -> UsageStore.locked(block)
    "jenna-todo.json" -> todoLocked(context, block)
    "workspace" -> synchronized(WorkspaceFileLock.lock, block)
    else -> block()
}

/**
 * Journal me begin hue hisse purane wapas karo.
 * Bulane wala ShellBackupGate pakde hoga. Har hisse
 * ke baad "done" line judti hai, isliye beech me
 * rukne par dobara koshish wahi se aage badhti hai
 * (snapshot rename se kharch ho chuka hissa dobara
 * nahi chhuega). Sab ho jaye toh journal saaf;
 * kuch na ho paye toh journal bacha rehta hai aur
 * false jata hai — chup-chaap aadha rollback nahi.
 */
internal fun rollbackRestoreJournal(context: Context): Boolean {
    val dir = restoreRollbackDir(context)
    val journal = File(dir, "journal.txt")
    if (!journal.isFile || StoreGuard.isSymlink(dir) ||
        StoreGuard.isSymlink(journal)
    ) {
        // Journal hi nahi: snapshot bante-bante maut
        // hui hogi, asal data chhua hi nahi gaya tha.
        if (dir.exists() && !journal.exists()) {
            deleteTreeNoFollow(dir)
        }
        return true
    }
    return try {
        // §465: poora journal memory me nahi — bade
        // restore ka journal lakhon line ka ho sakta
        // hai, readLines OOM par recovery hamesha ke
        // liye atak jati thi. Do streaming pass:
        // pehle "complete" nishan, phir parse.
        var complete = false
        journal.bufferedReader(Charsets.UTF_8).useLines { seq ->
            for (line in seq) {
                if (line == "complete") {
                    complete = true
                    break
                }
            }
        }
        if (complete) {
            deleteTreeNoFollow(dir)
            return true
        }
        val itemState = mutableMapOf<String, String>()
        val wsAbsent = mutableListOf<String>()
        val wsSymlink = mutableListOf<Pair<String, String>>()
        val begun = mutableListOf<String>()
        val done = mutableSetOf<String>()
        journal.bufferedReader(Charsets.UTF_8).useLines { seq ->
        for (line in seq) {
            val parts = line.split('\t')
            when (parts.getOrNull(0)) {
                "item" -> if (parts.size == 3) {
                    itemState[parts[1]] = parts[2]
                }
                "ws-absent" -> if (parts.size == 2) {
                    journalDecode(parts[1])
                        ?.let { wsAbsent.add(it) }
                }
                "ws-symlink" -> if (parts.size == 3) {
                    val rel = journalDecode(parts[1])
                    val target = journalDecode(parts[2])
                    if (rel != null && target != null) {
                        wsSymlink.add(rel to target)
                    }
                }
                "begin" -> if (parts.size == 2 &&
                    parts[1] !in begun
                ) {
                    begun.add(parts[1])
                }
                "done" -> if (parts.size == 2) {
                    done.add(parts[1])
                }
            }
        }
        }
        val data = File(dir, "data")
        val filesRoot = context.filesDir.canonicalPath
        var allOk = true
        for (item in begun.asReversed()) {
            if (item in done) continue
            val state = itemState[item]
            val live = File(context.filesDir, item)
            val snapshot = File(data, item)
            val ok = try {
                when {
                    item == "workspace" -> {
                        var wsOk = true
                        val workspaceRoot = filesRoot +
                            File.separator + "workspace"
                        val backupsRoot = File(
                            workspaceRoot, "backups"
                        ).canonicalPath
                        if (snapshot.isDirectory) {
                            snapshot.walkTopDown()
                                .filter { it.isFile }
                                .forEach { file ->
                                    val rel = file
                                        .relativeTo(snapshot).path
                                    val copied = synchronized(
                                        WorkspaceFileLock.lock
                                    ) {
                                        atomicCopyRestore(
                                            file,
                                            File(live, rel),
                                            workspaceRoot,
                                            protectedRoot =
                                                backupsRoot
                                        )
                                    }
                                    if (!copied) wsOk = false
                                }
                        }
                        synchronized(WorkspaceFileLock.lock) {
                            for (rel in wsAbsent) {
                                val target = File(live, rel)
                                // Sirf wahi file mitegi jo
                                // restore ne banayi thi;
                                // folder ban gaya ho toh
                                // haath nahi lagega.
                                if (target.isFile ||
                                    StoreGuard.isSymlink(target)
                                ) {
                                    if (!target.delete() &&
                                        target.exists()
                                    ) {
                                        wsOk = false
                                    }
                                }
                            }
                            for ((rel, target) in wsSymlink) {
                                val link = File(live, rel)
                                deleteTreeNoFollow(link)
                                link.parentFile?.mkdirs()
                                try {
                                    java.nio.file.Files
                                        .createSymbolicLink(
                                            link.toPath(),
                                            java.nio.file.Paths
                                                .get(target)
                                        )
                                } catch (ignored: Throwable) {
                                    wsOk = false
                                }
                            }
                        }
                        wsOk
                    }
                    state == null -> false
                    state == "absent" -> {
                        if (item == "cron") {
                            // Khaali folder swap karke
                            // alarm bhi purane (koi nahi)
                            // par reconcile ho jayenge.
                            val empty = File(data, "cron-empty")
                            empty.mkdirs()
                            val swap = CronStore(context)
                                .restoreSwap(
                                    empty,
                                    File(
                                        context.filesDir,
                                        "cron.old-restore"
                                    )
                                ) { deleteTreeNoFollow(it) }
                            swap.swapped &&
                                CronScheduler
                                    .reconcileAfterRestore(
                                        context.applicationContext,
                                        swap.previousIds,
                                        swap.restoredIds,
                                        swap.restoredCorrupt
                                    )
                        } else {
                            withItemLock(context, item) {
                                deleteTreeNoFollow(live)
                                !live.exists() &&
                                    !StoreGuard.isSymlink(live)
                            }
                        }
                    }
                    state.startsWith("symlink:") -> {
                        val target = journalDecode(
                            state.removePrefix("symlink:")
                        )
                        if (target == null) {
                            false
                        } else {
                            withItemLock(context, item) {
                                deleteTreeNoFollow(live)
                                try {
                                    java.nio.file.Files
                                        .createSymbolicLink(
                                            live.toPath(),
                                            java.nio.file.Paths
                                                .get(target)
                                        )
                                    true
                                } catch (ignored: Throwable) {
                                    false
                                }
                            }
                        }
                    }
                    // Aakar ulta ho (folder-hissa asal me
                    // file tha, ya file-hissa folder):
                    // snapshot asal aakar ki copy hai,
                    // rollback bhi usi aakar se hoga.
                    // Pehle hissa-naam ke aakar se jaanch
                    // hoti thi (cron/folder par
                    // snapshot.isDirectory, file par
                    // isFile) — ulta aakar har baar fail,
                    // journal hamesha atka, agla restore
                    // bhi band. Snapshot copy se kharch
                    // nahi hota, retry wahi se chalegi.
                    snapshot.isFile &&
                        item !in BACKUP_FILE_ITEMS -> {
                        if (item == "cron") {
                            // File copy swap se wapas:
                            // alarm reconcile kharab-suchi
                            // raaste se purane (restored)
                            // alarm band karega; uska
                            // false yaha nakami nahi hai —
                            // purani haalat kharab file hi
                            // thi, wahi wapas aayi hai.
                            val freshCopy = File(
                                context.filesDir,
                                "cron.rollback-tmp"
                            )
                            deleteTreeNoFollow(freshCopy)
                            if (!copyTreeNoFollow(
                                    snapshot, freshCopy
                                )
                            ) {
                                false
                            } else {
                                val swap = CronStore(context)
                                    .restoreSwap(
                                        freshCopy,
                                        File(
                                            context.filesDir,
                                            "cron.old-restore"
                                        )
                                    ) {
                                        deleteTreeNoFollow(it)
                                    }
                                swap.swapped &&
                                    (CronScheduler
                                        .reconcileAfterRestore(
                                            context
                                                .applicationContext,
                                            swap.previousIds,
                                            swap.restoredIds,
                                            swap.restoredCorrupt
                                        ) ||
                                        swap.restoredCorrupt)
                            }
                        } else {
                            withItemLock(context, item) {
                                deleteTreeNoFollow(live)
                                copyTreeNoFollow(
                                    snapshot, live
                                ) && live.isFile
                            }
                        }
                    }
                    snapshot.isDirectory &&
                        item in BACKUP_FILE_ITEMS -> {
                        withItemLock(context, item) {
                            deleteTreeNoFollow(live)
                            copyTreeNoFollow(
                                snapshot, live
                            ) && live.isDirectory
                        }
                    }
                    item == "cron" -> {
                        // Snapshot rename se kharch nahi
                        // hoga: pehle copy, phir swap —
                        // beech me maut par retry wahi
                        // snapshot se phir chalegi.
                        val freshCopy = File(
                            context.filesDir,
                            "cron.rollback-tmp"
                        )
                        deleteTreeNoFollow(freshCopy)
                        if (!snapshot.isDirectory ||
                            !copyTreeNoFollow(
                                snapshot, freshCopy
                            )
                        ) {
                            false
                        } else {
                            val swap = CronStore(context)
                                .restoreSwap(
                                    freshCopy,
                                    File(
                                        context.filesDir,
                                        "cron.old-restore"
                                    )
                                ) { deleteTreeNoFollow(it) }
                            swap.swapped &&
                                CronScheduler
                                    .reconcileAfterRestore(
                                        context.applicationContext,
                                        swap.previousIds,
                                        swap.restoredIds,
                                        swap.restoredCorrupt
                                    )
                        }
                    }
                    item in BACKUP_FILE_ITEMS -> {
                        if (!snapshot.isFile) {
                            false
                        } else {
                            withItemLock(context, item) {
                                atomicCopyRestore(
                                    snapshot, live, filesRoot
                                )
                            }
                        }
                    }
                    else -> {
                        val freshCopy = File(
                            context.filesDir,
                            "$item.rollback-tmp"
                        )
                        deleteTreeNoFollow(freshCopy)
                        if (!snapshot.isDirectory ||
                            !copyTreeNoFollow(
                                snapshot, freshCopy
                            )
                        ) {
                            false
                        } else {
                            withItemLock(context, item) {
                                swapRestoreDir(
                                    freshCopy, live,
                                    File(
                                        context.filesDir,
                                        "$item.old-restore"
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (ignored: Throwable) {
                false
            }
            if (ok) {
                journalAppend(dir, "done\t$item")
            } else {
                allOk = false
            }
        }
        if (allOk) {
            deleteTreeNoFollow(dir)
        }
        allOk
    } catch (ignored: Throwable) {
        false
    }
}

private fun normalizeZipPath(name: String): String? {
    val parts = name.replace('\\', '/').split('/')
        .filter { it.isNotEmpty() && it != "." }
    if (parts.isEmpty() || parts.any { it == ".." }) return null
    return parts.joinToString("/")
}

/**
 * Restore se pehle jaani-pehchani JSON file ki jaanch.
 * Pehle kharab goals/kanban/seekh/todo/usage (ya cron/
 * MCP ki asal file) bina jaanche swap ho jati thi:
 * restore "wapas aa gaya" bolta tha, store use khaali
 * dikhata tha, aur agla badlav kharab file kinare rakh
 * kar taazi suchi shuru kar deta tha — asal data bina
 * khabar ke gaya. Approval dabba bhi in fileon ko
 * padhta hi nahi tha (cron/MCP par sirf "padh nahi
 * paye" aata tha, phir bhi swap ho jata tha).
 * Ab jaanch wahi hai jo store khud lagata hai: wahi
 * parser (goals/kanban/seekh/MCP par sakht kotlinx,
 * cron/todo/usage par org.json), wahi size-seema
 * (seema se badi file store me kat kar kharab banti
 * hai), aur suchi khaali na ho toh kam se kam ek
 * kaam ka element (purane version ke badle field
 * wali file saari element gira kar suchi khaali kar
 * deti thi). Khaali suchi asal haalat ho sakti hai —
 * woh chalegi. Jaanch fail = woh hissa fail, asal
 * data achhuta; baaki hisse aam taur par badlenge.
 */
private fun stagedStrictArray(file: File): JsonArray? = try {
    if (!file.isFile || file.length() > 4_000_000L) {
        null
    } else {
        // §488: jaanch khud jaal na bane — teh
        // jaanch parse se pehle (§479).
        val stagedText =
            BoundedRead.fileText(file, 4_000_000)
        if (jsonTooDeep(stagedText)) {
            null
        } else {
            Json.parseToJsonElement(stagedText)
                as? JsonArray
        }
    }
} catch (ignored: Throwable) {
    null
}

private fun stagedOrgArray(file: File): org.json.JSONArray? =
    try {
        if (!file.isFile || file.length() > 4_000_000L) {
            null
        } else {
            // §488: teh jaanch parse se pehle (§479).
            val stagedText =
                BoundedRead.fileText(file, 4_000_000)
            if (jsonTooDeep(stagedText)) {
                null
            } else {
                org.json.JSONArray(stagedText)
            }
        }
    } catch (ignored: Throwable) {
        null
    }

private fun strictField(
    element: kotlinx.serialization.json.JsonElement,
    name: String
): String {
    val obj = element as? JsonObject ?: return ""
    val prim = obj[name] as? JsonPrimitive ?: return ""
    return prim.contentOrNull ?: ""
}

/** [item] ki staging file store ke layak hai ya nahi.
 *  Folder-hisse (cron/mcp) me asal file hi na ho toh
 *  purana bartav (swap) — woh haalat alag faisla hai. */
private fun stagedItemUsable(item: String, fresh: File): Boolean =
    try {
        when (item) {
            // Seema se badi suchi loader chup-chaap
            // kaat deta tha, agla badlav kataav pakka
            // kar deta tha — hadd se badi file swap
            // hi nahi hogi, purana data achhuta.
            "goals.json", "kanban.json" -> {
                val array = stagedStrictArray(fresh)
                val cap = if (item == "goals.json") {
                    30
                } else {
                    500
                }
                array != null && array.size <= cap &&
                    (array.isEmpty() || array.all {
                        strictField(it, "title").isNotBlank()
                    })
            }
            "learnings.json" -> {
                val array = stagedStrictArray(fresh)
                array != null && array.size <= 200 &&
                    (array.isEmpty() || array.all {
                        strictField(it, "topic").isNotBlank() &&
                            strictField(it, "lesson").isNotBlank()
                    })
            }
            "jenna-todo.json" -> {
                // §455: cron wala hi niyam — ginati/
                // text/id seema + dohri id nahi. Pehle
                // sirf text nonblank tha: restore
                // 100k kaam, hadd-lamba text aur dohri
                // id la sakta tha (done/delete sirf
                // pehle match par lagta tha).
                val array = stagedOrgArray(fresh)
                if (array == null || array.length() > 100) {
                    false
                } else {
                    val ids = HashSet<String>()
                    (0 until array.length()).all { i ->
                        val o = array.optJSONObject(i)
                        val id = o?.opt("id")
                        val text = o?.opt("text")
                        o != null && id is String &&
                            id.isNotBlank() &&
                            id.length <= 64 &&
                            text is String &&
                            text.isNotBlank() &&
                            text.length <= 300 &&
                            ids.add(id)
                    }
                }
            }
            "usage.json" -> {
                if (!fresh.isFile ||
                    fresh.length() > 1_000_000L
                ) {
                    false
                } else {
                    val root = org.json.JSONObject(
                        BoundedRead.fileText(fresh, 1_000_000)
                    )
                    // App ki likhi file me "days" hamesha
                    // hota hai; bina uske hisaab khaali
                    // padha jata aur agla add use kuchal
                    // deta tha. Khaali {} saaf haalat hai.
                    root.length() == 0 ||
                        root.optJSONObject("days") != null
                }
            }
            "cron" -> {
                val jobsFile = File(fresh, "jobs.json")
                if (!jobsFile.exists()) {
                    true
                } else {
                    val array = stagedOrgArray(jobsFile)
                    if (array == null ||
                        array.length() > 200
                    ) {
                        false
                    } else {
                        // Har element loader wali seema
                        // par + dohri id nahi (§373) —
                        // Drive wali jaanch jaisa hi.
                        val ids = HashSet<String>()
                        (0 until array.length()).all { i ->
                            val o =
                                array.optJSONObject(i)
                            val id = o?.opt("id")
                            o != null && id is String &&
                                id.isNotBlank() &&
                                id.length <= 64 &&
                                o.optString("title")
                                    .length <= 120 &&
                                o.optString("prompt")
                                    .length <= 4_000 &&
                                ids.add(id)
                        }
                    }
                }
            }
            "mcp" -> {
                val serversFile = File(fresh, "servers.json")
                if (!serversFile.exists()) {
                    true
                } else {
                    val array = stagedStrictArray(serversFile)
                    array != null && array.size <= 8 &&
                        (array.isEmpty() ||
                        array.all { element ->
                            val url = strictField(element, "url")
                                .trim()
                            strictField(element, "name")
                                .isNotBlank() &&
                                url.length <= 500 &&
                                UrlGuard.parseHttp(url) != null
                        })
                }
            }
            else -> true
        }
    } catch (ignored: Throwable) {
        false
    }

/**
 * Beech me process marne par atki staging copy saaf
 * karo (maintenance bulata hai). Pehle backup-staging/
 * restore-staging ki copy (yaad/skills samet) hamesha
 * ke liye padi rehti thi — jagah bhi, niji data ki
 * dusri copy bhi. Darwaza (ShellBackupGate) pakad kar
 * hi mitegi, isliye chalta backup/restore/shell beech
 * me nahi katega; 24 ghante se purani hi mitegi, taaki
 * haal ki atki haalat par bhi koi jaldbaazi na ho.
 */
internal fun cleanupStaleStaging(context: Context) {
    try {
        if (ShellBackupGate.tryBeginBackupOrRestore() != null) {
            return
        }
        try {
            // §387: beech-restore process mari ho toh
            // journal wala aadha restore pehle purana
            // wapas hoga — umar ki shart nahi, darwaza
            // band hai matlab koi restore chal nahi raha.
            rollbackRestoreJournal(context)
            val cutoff = System.currentTimeMillis() -
                24 * 60 * 60_000L
            for (name in listOf(
                "backup-staging", "restore-staging"
            )) {
                val staging = File(context.filesDir, name)
                if (staging.exists() &&
                    staging.lastModified() in 1 until cutoff
                ) {
                    deleteTreeNoFollow(staging)
                }
            }
        } finally {
            ShellBackupGate.endBackupOrRestore()
        }
    } catch (ignored: Throwable) {
    }
}

/**
 * Backup ki tasveer saare store ke taalo ke andar ek
 * saath: har hissa apne store ke usi taale me band hai
 * jo uske aam badlav lete hain, isliye tasveer ek hi pal
 * ki hai — hisso ke beech samay-mix nahi, folder aadha
 * badla hua nahi, file aadhi kati hui nahi. Taale sirf
 * tasveer-copy tak band rehte hain, zip bante samay
 * khule hain (likhai lambi der nahi atkegi).
 *
 * Kram pakka hai: workspace taala checkpoint taale se
 * pehle (patch/rollback ka bhi yahi kram hai). Baaki
 * store ek dusre ke taale ke andar kabhi nahi ghuste
 * (har badlav sirf apna taala leta hai), isliye is kram
 * se deadlock ka raasta nahi banta. Shell taalo ke
 * bahar hai — use ShellBackupGate rokta hai.
 */
private fun <T> withAllStoreLocks(
    context: Context,
    block: () -> T
): T =
    MemoryFiles(context).locked {
        SkillStore(context).locked {
            synchronized(PluginStore.LOCK) {
                McpStore.locked {
                    CronStore(context).locked {
                        GoalStore.locked {
                            KanbanStore.locked {
                                LearningStore.locked {
                                    UsageStore.locked {
                                        todoLocked(context) {
                                            synchronized(
                                                WorkspaceFileLock.lock
                                            ) {
                                                Checkpoints.locked {
                                                    block()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

class BackupCreateTool(private val context: Context) : Tool {
    override val name = "backup_create"
    override val description =
        "Yaad/skills/workspace/goals/board/cron ka zip backup " +
            "banao. Key aur settings kabhi nahi jati."
    override val needsApproval = true

    // Har backup ka samay/content alag hai — yaad wali
    // haan par model baar-baar 100 MB tak ke backup bana
    // kar jagah bhar sakta tha (prune roz wala chakkar
    // hi karta hai). Baaki khatarnak tool wala hi niyam.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        // Imaandar dabba: smart-backup kadam chat ki
        // copy + surakshit settings bhi zip me jodta
        // hai aur ek copy Download/JennaBackups me
        // bhi rakhta hai — pehle dabba sirf "key/
        // settings nahi jayegi" bolta tha aur mirror
        // chhupa rehta tha. Key ab bhi kabhi nahi.
        val head = "Poora backup banana hai (key kabhi " +
            "nahi jayegi; chat ki copy aur surakshit " +
            "settings judengi, aur ek copy Download/" +
            "JennaBackups me bhi rakhi jayegi)"
        return when {
            checkedBackupDir(context) == null ->
                head + "\n\nNote: $BACKUP_DIR_REFUSAL"
            ShellBackupGate.isBackupOrRestoreActive() ->
                head + "\n\nNote: ek backup/restore pehle se " +
                    "chal raha hai — haan ke baad bhi yeh abhi " +
                    "nahi banega."
            ShellBackupGate.activeShellCount() > 0 ->
                head + "\n\nNote: terminal ka kaam chal raha " +
                    "hai — haan ke baad bhi backup abhi nahi " +
                    "banega, pehle woh kaam pura/roko."
            else -> head
        }
    }

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            // Kataav asal ruke: lambi copy/zip ke beech
            // jaanch na ho toh stop dabane par bhi backup
            // pura banta tha aur darwaza band rehta tha.
            val jobContext = currentCoroutineContext()
            // Shell zinda ho ya dusra backup/restore chal
            // raha ho toh mana: shell taalo ke bahar file
            // kaat sakta tha aur aadhi file zip me jaakar
            // backup "poora" lagta tha; dusra restore beech
            // me hisse badal deta toh zip samay-mix hota.
            val gateRefusal =
                ShellBackupGate.tryBeginBackupOrRestore()
            if (gateRefusal != null) {
                return@withContext "Backup nahi bana: $gateRefusal"
            }
            try {
                // §387: aadha restore atka ho toh pehle
                // purana wapas — mix haalat ka backup
                // "poora" bankar nahi jayega.
                if (!rollbackRestoreJournal(context) ||
                    !com.radhe.assistant.memory
                        .SmartMemoryBackup
                        .recoverInterruptedRestore(context)
                ) {
                    return@withContext "Backup nahi bana: " +
                        "pichla restore beech me ruka tha aur " +
                        "purana data poora wapas nahi ho paya " +
                        "— pehle woh theek hona chahiye."
                }
                // Darwaze ke andar hi jagah jaancho: shell
                // beech me folder ko link se badal nahi
                // sakta, aur link ho toh zip bahar likhne
                // ke bajaye imaandar mana milega.
                val dir = checkedBackupDir(context)
                    ?: return@withContext "Backup nahi bana: " +
                        BACKUP_DIR_REFUSAL
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(Date())
                // Ek hi second me dusra backup pehle ko na kaate
                // aur jhoothi "jagah jaancho" galti bhi na de.
                var suffix = ""
                var attempt = 1
                while (File(
                        dir, "backup-$stamp$suffix.zip"
                    ).exists() && attempt < 100
                ) {
                    attempt++
                    suffix = "-$attempt"
                }
                var target = File(dir, "backup-$stamp$suffix.zip")
                // Khaali tmp naam pakka karke: pehle pakka
                // naam tha — wahan padi user ki file/link
                // outputStream se kat jati thi.
                val tmp = WorkspaceFileLock.uniqueTmp(
                    dir, "backup-$stamp$suffix.zip"
                ) ?: return@withContext "Backup nahi bana — jagah jaancho."
                // Ek hi pal ki tasveer yaha banti hai; zip
                // isi se banta hai, zinda fileon se nahi.
                // Rahasya-jaisi file tasveer me bhi nahi
                // aati (jaanch copy se pehle hai).
                val staging = File(context.filesDir, "backup-staging")
                var files = 0
                var skipped = 0
                var secretSkipped = 0
                var capSkipped = 0
                var total = 0L
                try {
                    deleteTreeNoFollow(staging)
                    staging.mkdirs()
                    // Tasveer wali jagah symlink ho toh copy
                    // bahar jayegi — saaf mana, kuch nahi
                    // likha jayega.
                    if (StoreGuard.isSymlink(staging) ||
                        !staging.isDirectory
                    ) {
                        throw IllegalStateException(
                            "backup ki asthayi jagah sahi nahi hai"
                        )
                    }
                    val stagingRoot = staging.canonicalPath
                    // Saare store-taale ek saath, sirf
                    // tasveer-copy tak: beech me koi badlav
                    // (background review, goal progress,
                    // usage hisaab, cron daawa, skill save)
                    // ghus nahi sakta, isliye hisse ek hi
                    // pal ke hain.
                    withAllStoreLocks(context) {
                    val filesBase = context.filesDir.canonicalFile
                    val seenRel = HashSet<String>()
                    var visited = 0
                    var visitedExceeded = false
                    for (item in BACKUP_ITEMS) {
                        if (visitedExceeded) break
                        // workspace ke andar backups khud na ghuse.
                        val root = File(context.filesDir, item)
                        if (!root.exists()) continue
                        // §416: walkTopDown chaade folder ki
                        // poori suchi (listFiles) pehle memory
                        // me la deta tha — visited seema uske
                        // baad lagti thi, laakhon radd file
                        // wala folder budget se pehle hi
                        // hang/OOM kar sakta tha. Ab streaming
                        // DFS (PowerTools khoj wala niyam):
                        // kataar bhi seema-band, radd folder
                        // (rahasya-naam, backups/exports,
                        // symlink) ke andar ghuste hi nahi —
                        // warna wohi budget kha kar asal hisse
                        // bhooke reh jate the.
                        val stack = mutableListOf(root to 0)
                        val seenDirs = HashSet<String>()
                        while (stack.isNotEmpty()) {
                            val (file, depth) =
                                stack.removeAt(stack.lastIndex)
                            jobContext.ensureActive()
                            if (++visited > MAX_VISITED) {
                                skipped++
                                capSkipped++
                                visitedExceeded = true
                                break
                            }
                            if (file.isDirectory &&
                                !StoreGuard.isSymlink(file)
                            ) {
                                val relDir = try {
                                    file.canonicalFile
                                        .relativeTo(filesBase).path
                                } catch (ignored: Throwable) {
                                    null
                                }
                                val pruned = relDir == null ||
                                    secretLikePath(relDir) ||
                                    relDir == "workspace/backups" ||
                                    relDir == "workspace/exports" ||
                                    relDir.startsWith(
                                        "workspace/backups/"
                                    ) ||
                                    relDir.startsWith(
                                        "workspace/exports/"
                                    )
                                // §461: depth seema par
                                // andar ki filein chup-
                                // chaap chhoot jati thi
                                // aur adhura backup
                                // "poora" bankar mirror/
                                // Drive kuchal deta tha.
                                // Khaali gehra folder
                                // adhura nahi hai.
                                if (!pruned && depth >= 64) {
                                    val hasChild = try {
                                        java.nio.file.Files
                                            .newDirectoryStream(
                                                file.toPath()
                                            ).use { entries ->
                                                entries.iterator()
                                                    .hasNext()
                                            }
                                    } catch (ignored: Throwable) {
                                        true
                                    }
                                    if (hasChild) {
                                        skipped++
                                        capSkipped++
                                    }
                                }
                                if (!pruned && depth < 64 &&
                                    seenDirs.add(
                                        file.canonicalPath
                                    )
                                ) {
                                    try {
                                        java.nio.file.Files
                                            .newDirectoryStream(
                                                file.toPath()
                                            ).use { entries ->
                                                for (entry in entries) {
                                                    if (visited +
                                                        stack.size >=
                                                        MAX_VISITED
                                                    ) {
                                                        visitedExceeded =
                                                            true
                                                        skipped++
                                                        capSkipped++
                                                        break
                                                    }
                                                    stack.add(
                                                        entry.toFile() to
                                                            depth + 1
                                                    )
                                                }
                                            }
                                    } catch (ignored: Throwable) {
                                    }
                                }
                                if (visitedExceeded) break
                                continue
                            }
                            if (!file.isFile) continue
                            // Symlink se app folder ke bahar ki
                            // file backup me nahi jayegi.
                            val canonical = try {
                                file.canonicalFile
                            } catch (ignored: Throwable) {
                                skipped++; continue
                            }
                            if (!canonical.path.startsWith(
                                    filesBase.path + File.separator
                                )
                            ) {
                                skipped++
                                continue
                            }
                            val rel = canonical.relativeTo(filesBase).path
                            // Aakar milna lazmi: symlink app folder
                            // ke andar hi kisi aur hisse (settings/
                            // shared_prefs/key-tijori) ki taraf
                            // ishara kare toh canonical jaanch
                            // (sirf filesDir ke andar) use paas kar
                            // deti thi aur woh file backup zip me
                            // apne asal naam se chali jati thi —
                            // restore use chhodta tha, par zip
                            // baantne par rahasya bahar jata tha.
                            // File-hissa sirf wahi file, folder-
                            // hissa sirf usi folder ke andar.
                            val shapeOk = if (item in BACKUP_FILE_ITEMS) {
                                rel == item
                            } else {
                                rel.startsWith(item + File.separator)
                            }
                            if (!shapeOk) {
                                skipped++
                                continue
                            }
                            // Aadhi bani file (.tmp/.part —
                            // download/recording/video ki)
                            // backup me nahi jayegi, warna
                            // restore par aadhi file asal
                            // lagti thi.
                            // exports bhi staging se bahar:
                            // wahan padi purani chat-export
                            // zip me ghus jati thi aur enrich
                            // use "chat pehle se hai" maan kar
                            // taazi chat jodta hi nahi tha —
                            // backup me purani chat reh jati
                            // thi. Taazi export enrich khud
                            // jodta hai.
                            if (rel.startsWith("workspace/backups/") ||
                                rel.startsWith("workspace/exports/") ||
                                canonical.name.endsWith(".tmp") ||
                                canonical.name.endsWith(".part")
                            ) {
                                continue
                            }
                            if (secretLikePath(rel)) {
                                skipped++
                                continue
                            }
                            // Ek hi asal file do raaston se
                            // (symlink/hardlink) do baar aaye toh
                            // dusri copy zip me dohra entry bana
                            // kar poora backup gira deti thi.
                            if (!seenRel.add(rel)) {
                                skipped++
                                continue
                            }
                            val declared = canonical.length()
                            // Ek file restore-seema se badi ho toh
                            // backup me daalna bekaar hai — restore
                            // use chhod dega. Pehle hi chhodo,
                            // ginati me batao.
                            if (files >= MAX_ENTRIES ||
                                declared > MAX_ENTRY_BYTES ||
                                total + declared > MAX_BACKUP_BYTES
                            ) {
                                skipped++
                                // Kul-seema lagi = baad ke
                                // hisse bhi kate honge;
                                // akeli badi file alag hai.
                                if (declared <=
                                    MAX_ENTRY_BYTES
                                ) {
                                    capSkipped++
                                }
                                continue
                            }
                            val dest = File(staging, rel)
                            dest.parentFile?.mkdirs()
                            // Manzil ya uska folder symlink ho
                            // (purani atki tasveer) toh copy
                            // tasveer-jagah ke bahar nahi
                            // jayegi — woh file chhod do.
                            val destParent = dest.parentFile
                                ?.canonicalPath
                            if (StoreGuard.isSymlink(dest) ||
                                destParent == null ||
                                (destParent != stagingRoot &&
                                    !destParent.startsWith(
                                        stagingRoot + File.separator
                                    ))
                            ) {
                                skipped++
                                continue
                            }
                            // Taalo ke bahar wali likhai (tasveer/
                            // yojana jaisi nayi file jagah par
                            // likhti hai) beech me aa jaye toh
                            // aadhi file tasveer me nahi
                            // jayegi: copy se pehle/baad aakar
                            // aur samay milao, badla ho toh ek
                            // baar phir, phir bhi badle toh
                            // chhod kar ginati me batao.
                            var copied = -1L
                            for (copyAttempt in 0..1) {
                                val beforeSize = canonical.length()
                                val beforeModified =
                                    canonical.lastModified()
                                var attemptCopied = 0L
                                canonical.inputStream().use { input ->
                                    dest.outputStream().buffered()
                                        .use { out ->
                                            val buffer =
                                                ByteArray(64 * 1024)
                                            while (true) {
                                                val read =
                                                    input.read(buffer)
                                                if (read < 0) break
                                                attemptCopied += read
                                                // Asal byte gino —
                                                // file beech me
                                                // badhe toh seema
                                                // phir bhi nahi
                                                // tootegi.
                                                if (attemptCopied >
                                                    MAX_ENTRY_BYTES
                                                ) {
                                                    throw IllegalStateException(
                                                        "ek file backup seema se " +
                                                            "badi ho gayi"
                                                    )
                                                }
                                                if (total +
                                                    attemptCopied >
                                                    MAX_BACKUP_BYTES
                                                ) {
                                                    throw IllegalStateException(
                                                        "backup seema se bada ho gaya"
                                                    )
                                                }
                                                out.write(
                                                    buffer, 0, read
                                                )
                                            }
                                        }
                                }
                                if (attemptCopied == beforeSize &&
                                    canonical.length() == beforeSize &&
                                    canonical.lastModified() ==
                                    beforeModified
                                ) {
                                    copied = attemptCopied
                                    break
                                }
                            }
                            if (copied < 0L) {
                                try {
                                    dest.delete()
                                } catch (ignored: Throwable) {
                                }
                                skipped++
                                continue
                            }
                            // Andar rahasya-aakar wali file
                            // tasveer se hatao (§371) —
                            // naam masoom ho tab bhi key
                            // zip/Download/Drive nahi jayegi.
                            if (hasSecretContent(dest)) {
                                try {
                                    dest.delete()
                                } catch (ignored: Throwable) {
                                }
                                skipped++
                                secretSkipped++
                                continue
                            }
                            files++
                            total += copied
                        }
                    }
                    }
                    // Zip tasveer se banta hai — is dauran
                    // taale khule hain, likhai nahi atkegi,
                    // aur zinda file badle toh bhi zip ek
                    // hi pal ka rehta hai. Likhne se thik
                    // pehle jagah dobara jaancho: beech me
                    // folder link ban gaya ho toh zip link
                    // ke paar nahi jayega.
                    if (checkedBackupDir(context) == null ||
                        StoreGuard.isSymlink(tmp)
                    ) {
                        throw IllegalStateException(
                            BACKUP_DIR_REFUSAL
                        )
                    }
                    ZipOutputStream(tmp.outputStream().buffered())
                        .use { zip ->
                            val buffer = ByteArray(64 * 1024)
                            staging.walkTopDown()
                                .filter { it.isFile }
                                .forEach { file ->
                                    jobContext.ensureActive()
                                    val rel = file
                                        .relativeTo(staging).path
                                    zip.putNextEntry(ZipEntry(rel))
                                    file.inputStream().use { input ->
                                        while (true) {
                                            val read =
                                                input.read(buffer)
                                            if (read < 0) break
                                            zip.write(buffer, 0, read)
                                        }
                                    }
                                    zip.closeEntry()
                                }
                        }
                } catch (error: Throwable) {
                    try { tmp.delete() } catch (ignored: Throwable) { }
                    throw error
                } finally {
                    // Tasveer ka kaam khatam — jagah khaali
                    // karo, safal ho ya fail.
                    deleteTreeNoFollow(staging)
                }
                if (checkedBackupDir(context) == null) {
                    try { tmp.delete() } catch (ignored: Throwable) { }
                    return@withContext "Backup nahi bana: " +
                        BACKUP_DIR_REFUSAL
                }
                // Manzil beech me ban gayi ho (dusra tool)
                // toh rename use kuchal deta tha — bina-
                // badle move, takraav par agla naam.
                var moved = false
                for (moveAttempt in 0 until 100) {
                    try {
                        java.nio.file.Files.move(
                            tmp.toPath(), target.toPath()
                        )
                        moved = true
                        break
                    } catch (ignored: java.nio.file.FileAlreadyExistsException) {
                        attempt++
                        suffix = "-$attempt"
                        target = File(
                            dir, "backup-$stamp$suffix.zip"
                        )
                    } catch (ignored: Throwable) {
                        break
                    }
                }
                if (!moved) {
                    tmp.delete()
                    return@withContext "Backup nahi bana — jagah jaancho."
                }
                // Smart backup pura karo (v174 port):
                // chat export/timeline/safe settings
                // zip me jodo aur Download/JennaBackups
                // me mirror karo. Fail ho toh asal
                // backup waisa hi rehta hai — pehle yeh
                // kadam bina jaal ke tha: enrich gire
                // toh bana hua backup bhi "nahi bana"
                // bolta tha. Ab fail par bhi asal
                // backup safal gina jayega, khabar me
                // imaandari se alag likha jayega.
                // Enrich ka asal natija — pehle
                // return hote hi "judi hain, Download
                // copy rakhi" daawa ho jata tha, andar
                // fail ho tab bhi.
                var enrich: com.radhe.assistant.memory
                    .SmartMemoryBackup.EnrichResult? = null
                try {
                    enrich = com.radhe.assistant.memory
                        .SmartMemoryBackup
                        .enrichAndMirrorFromFile(
                            target,
                            // Seema-kata/khaali backup
                            // Download/Drive ki achhi
                            // copy nahi kuchlega —
                            // sirf local zip banege.
                            allowMirrorAndDrive =
                                capSkipped == 0 && files > 0
                        )
                } catch (error: CancellationException) {
                    throw error
                } catch (ignored: Throwable) {
                }
                val enrichText = when {
                    enrich == null || !enrich.ok ->
                        "; chat/settings jodne wala " +
                            "kadam is baar nahi chala" +
                            (enrich?.problem?.let {
                                " ($it)"
                            } ?: "") +
                            ", asal backup upar wali " +
                            "file me hai."
                    else -> {
                        val parts = ArrayList<String>()
                        if (enrich.chatInZip) {
                            parts.add("chat ki copy judi hai")
                        }
                        if (enrich.settingsInZip) {
                            parts.add(
                                "surakshit settings judi hain"
                            )
                        }
                        if (enrich.mirrorOk) {
                            parts.add(
                                "ek copy Download/" +
                                    "JennaBackups me bhi " +
                                    "rakhi gayi hai"
                            )
                        } else {
                            parts.add(
                                "Download copy is baar " +
                                    "nahi bani"
                            )
                        }
                        if (enrich.secretRemoved > 0) {
                            parts.add(
                                enrich.secretRemoved
                                    .toString() +
                                    " rahasya/badi entry hatayi gayi"
                            )
                        }
                        if (enrich.skippedMemory > 0) {
                            parts.add(
                                enrich.skippedMemory
                                    .toString() +
                                    " yaad/settings file " +
                                    "nahi jud payi"
                            )
                        }
                        if (enrich.chatTruncated) {
                            parts.add(
                                "chat ka kuch hissa seema " +
                                    "ki wajah se nahi aaya"
                            )
                        }
                        // Drive ka asal haal (§376):
                        // chadha/roka gaya/nahi chadha
                        // shabdon me; connect hi na ho
                        // toh zikr hi nahi.
                        enrich.driveNote?.let { note ->
                            parts.add(note)
                        }
                        "; " + parts.joinToString(", ") + "."
                    }
                }
                // Seema se kata/khaali backup safal nahi:
                // roz-backup use safal maan kar purane
                // achhe backup prune kar deta tha.
                (if (capSkipped > 0 || files == 0) {
                    "Backup adhura bana: backups/" +
                        "${target.name} "
                } else {
                    "Backup ban gaya: backups/" +
                        "${target.name} "
                }) +
                    "($files file, ${target.length() / 1024} KB" +
                    if (skipped > 0) {
                        ", $skipped file chhodi gayi " +
                            "(rahasya/badi/shape" +
                            if (secretSkipped > 0) {
                                "; $secretSkipped ke andar " +
                                    "rahasya-aakar mila"
                            } else {
                                ""
                            } + ")"
                    } else {
                        ""
                    } + "). Key isme nahi hai" + enrichText
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Backup nahi bana: " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(error.message)
                    ).ifBlank { error.javaClass.simpleName }
            } finally {
                ShellBackupGate.endBackupOrRestore()
            }
        }
}

class BackupListTool(private val context: Context) : Tool {
    override val name = "backup_list"
    // §376: personal-read — peeche (cron/gateway/
    // MCP) band, saamne waisa hi. Ajnabi text/
    // prompt-injection se yeh data bahar nahi jayega.
    override val backgroundAllowed = false
    override val description = "Bane hue backup ki suchi dekho."

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.IO) {
            try {
                // Link wali jagah ki suchi bahar ki zip
                // dikhati thi — mana imaandar hai, aur
                // roz-backup ki aakhri wajah bhi saath
                // dikhegi taaki haal chhupa na rahe.
                val dir = checkedBackupDir(context)
                if (dir == null) {
                    val note = AutoBackupState
                        .failureNote(context, 0L)
                    "Suchi nahi mili: $BACKUP_DIR_REFUSAL" +
                        if (note.isBlank()) "" else "\n$note"
                } else {
                    // Link wali zip file bhi suchi me nahi
                    // (prune/roz-backup wala hi niyam).
                    // §416: listFiles chaade folder ki poori
                    // suchi memory me laata tha sirf 20
                    // dikhane ke liye — streaming, visited
                    // seema, sirf taaza 20 rakho.
                    val files = mutableListOf<File>()
                    var listVisited = 0
                    try {
                        java.nio.file.Files
                            .newDirectoryStream(dir.toPath())
                            .use { entries ->
                                for (entry in entries) {
                                    if (++listVisited >
                                        MAX_VISITED
                                    ) break
                                    val f = entry.toFile()
                                    if (!f.isFile ||
                                        !f.name.endsWith(".zip") ||
                                        StoreGuard.isSymlink(f)
                                    ) continue
                                    files.add(f)
                                    if (files.size > 40) {
                                        files.sortByDescending {
                                            it.lastModified()
                                        }
                                        while (files.size > 20) {
                                            files.removeAt(
                                                files.lastIndex
                                            )
                                        }
                                    }
                                }
                            }
                    } catch (ignored: Throwable) {
                    }
                    files.sortByDescending { it.lastModified() }
                    while (files.size > 20) {
                        files.removeAt(files.lastIndex)
                    }
                    val base = if (files.isEmpty()) {
                        "Abhi koi backup nahi hai."
                    } else {
                        // Naam bahar se rakhi zip ka bhi ho
                        // sakta hai — nishan saaf.
                        PromptFence.strip(
                            files.take(20).joinToString("\n") {
                                "${it.name} (${it.length() / 1024} KB)"
                            }
                        )
                    }
                    val note = AutoBackupState.failureNote(
                        context,
                        files.firstOrNull()?.lastModified() ?: 0L
                    )
                    if (note.isBlank()) base else "$base\n$note"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                "Suchi nahi mili: " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(error.message)
                    ).ifBlank { error.javaClass.simpleName }
            }
        }
}

class BackupRestoreTool(private val context: Context) : Tool {
    override val name = "backup_restore"
    override val description =
        "Backup zip se yaad/skills/workspace/goals/board/cron " +
            "wapas lao. Maujooda data usi hisse me badal jayega. " +
            "name sirf backup file ka naam."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"name":{"type":"string"}},"required":["name"]}"""
    override val needsApproval = true

    // Har baar ka target/args alag hota hai — ek baar ki
    // haan se agla bina dabbe nahi chalega.
    override val rememberApproval = false

    override fun approvalSummary(argsJson: String): String {
        val name = ToolArgs.string(ToolArgs.parse(argsJson), "name")
        val flatName = dialogOneLine(name)
        val shownName = if (flatName.length > 300) {
            flatName.take(300) +
                "… (kul ${flatName.length} akshar)"
        } else {
            flatName
        }
        val head = "Backup wapas lana hai (maujooda data " +
            "badal jayega): $shownName" +
            // Smart-backup ke chat/settings hisse is
            // tool ke allowlist me nahi hain — woh is
            // restore se wapas nahi aayenge, dabbe me
            // pehle se saaf rahe.
            "\n(Chat/settings wale hisse is restore se " +
            "wapas nahi aate.)" +
            // Workspace restore badlav (merge) hai,
            // poora badalna (replace) nahi: backup ke
            // baad bani nayi file mit ti nahi.
            "\n(Workspace me nayi file nahi mitegi, " +
            "sirf backup wali file badlegi.)"
        // Restore ek hi haan me woh sab le aata hai jinke
        // liye alag-alag anumati lagti hai — samay wale
        // kaam (khud chalenge), plugin/MCP (bahar ke
        // auzaar), skills (vyavhaar badalti hain). Dabbe
        // me andar ka asal haal dikhao, warna kisi aur ka
        // diya backup chup-chaap yeh sab laga dega.
        val detail = try {
            restorePeek(name)
        } catch (ignored: Throwable) {
            ""
        }
        val gateNote = when {
            ShellBackupGate.isBackupOrRestoreActive() ->
                "\n\nNote: ek backup/restore pehle se chal " +
                    "raha hai — haan ke baad bhi yeh restore " +
                    "abhi nahi chalega."
            ShellBackupGate.activeShellCount() > 0 ->
                "\n\nNote: terminal ka kaam chal raha hai — " +
                    "haan ke baad bhi restore abhi nahi " +
                    "chalega, pehle woh kaam pura/roko " +
                    "(shell ki likhai restored data kuchal " +
                    "sakti hai)."
            else -> ""
        }
        return when {
            detail == PEEK_TOO_BIG ->
                head + "\n\nAndar ka chalne-wala hissa " +
                    "(samay-kaam/MCP/plugin) itna bada " +
                    "hai ki dabbe me poora dikh hi " +
                    "nahi sakta — restore roka gaya, " +
                    "phone ka data achhuta hai." +
                    gateNote
            detail.isBlank() ->
                head + "\n\nAndar kya hai, woh padh nahi paya — " +
                    "sirf apna banaya backup hi wapas lao." +
                    gateNote
            else -> head + "\n\n" + detail + gateNote
        }
    }

    /**
     * Dabbe me dikhi zip hi restore hogi: taiyaari file
     * ka aakar+samay token me bandh deti hai (peek se
     * pehle aur baad dono jaanch — beech me badli ho
     * toh token khaali). Pehle pin tha hi nahi: dabba
     * khula rehte zip badal jaye toh purani haan nayi
     * zip par lag jati thi (session_import wala jaal).
     */
    private fun restoreStamp(rawName: String): String {
        val raw = rawName.trim()
            .substringAfterLast('/').substringAfterLast('\\')
        if (!raw.endsWith(".zip")) return ""
        val dir = checkedBackupDir(context) ?: return ""
        val zipFile = File(dir, raw)
        if (StoreGuard.isSymlink(zipFile) || !zipFile.isFile) {
            return ""
        }
        // §408: pin me SHA-256 bhi — sirf aakar+
        // samay par wahi aakar/samay wali dusri
        // zip dabbe ki haan par lag sakti thi.
        if (zipFile.length() >
            MAX_BACKUP_BYTES + 16L * 1024 * 1024
        ) {
            return ""
        }
        val digest = try {
            val md = java.security.MessageDigest
                .getInstance("SHA-256")
            zipFile.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    md.update(buffer, 0, read)
                }
            }
            md.digest().joinToString("") {
                "%02x".format(it)
            }
        } catch (ignored: Throwable) {
            return ""
        }
        return raw + "\n" + zipFile.length() + ":" +
            zipFile.lastModified() + ":" + digest
    }

    override suspend fun prepareApproval(
        argsJson: String
    ): PreparedApproval = try {
        val name = ToolArgs.string(ToolArgs.parse(argsJson), "name")
        val before = restoreStamp(name)
        val detail = approvalSummary(argsJson)
        val after = restoreStamp(name)
        // Chalne-wala hissa dabbe me poora na
        // dikhe toh dabba khule hi nahi: kata
        // dikha kar haan lena andhi anumati hai,
        // chhupa samay-kaam/MCP/plugin bina dekhe
        // lag jata. Kuch badla nahi hai. (Summary
        // nishan ko shabdon me badal deta hai,
        // isliye peek yaha alag se jaancha.)
        val peek = try {
            restorePeek(name)
        } catch (ignored: Throwable) {
            ""
        }
        if (peek == PEEK_TOO_BIG ||
            peek.length > MAX_PEEK_DETAIL_CHARS
        ) {
            PreparedApproval(
                dialogDetail = name,
                abortResult = "Restore nahi hua: backup " +
                    "ke andar ka chalne-wala hissa " +
                    "(samay-kaam/MCP/plugin) itna " +
                    "bada hai ki anumati dabbe me " +
                    "poora dikh hi nahi sakta. " +
                    "Phone ka data achhuta hai."
            )
        } else {
        PreparedApproval(
            dialogDetail = detail,
            token = if (before.isNotEmpty() && before == after) {
                before
            } else {
                ""
            }
        )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (ignored: Throwable) {
        PreparedApproval(
            dialogDetail = name,
            abortResult = "Kaam ki asal baat anumati dabbe " +
                "ke liye taiyaar nahi ho payi, isliye yeh " +
                "kaam nahi hua. Dobara koshish karo."
        )
    }

    override suspend fun runPrepared(
        argsJson: String,
        prepared: PreparedApproval
    ): String {
        val token = prepared.token ?: return run(argsJson)
        val name = ToolArgs.string(ToolArgs.parse(argsJson), "name")
        if (token.isEmpty() || restoreStamp(name) != token) {
            return "Backup file dabbe ke samay wali haalat " +
                "me nahi hai — restore nahi hua, phir se " +
                "bolo toh nayi file dikha kar poochhungi."
        }
        // Pin restore ke andar bhi lagega: yaha ki jaanch
        // aur darwaza band hone ke beech zip badal jaye
        // toh purani haan nayi zip par lag jati thi.
        return runInternal(argsJson, token)
    }

    /** Zip khole bina (sirf suchi + do chhoti file) andar
     *  ke khatarnak hisse gin kar batao. Seema-band. */
    private fun restorePeek(rawName: String): String {
        val raw = rawName.trim()
            .substringAfterLast('/').substringAfterLast('\\')
        if (!raw.endsWith(".zip")) return ""
        // Link wali jagah/file ke paar ki zip dabbe me
        // bhi nahi padhi jayegi — wajah dabbe me saaf
        // dikhegi, "padh nahi paya" ka dhundla jawab
        // nahi.
        val dir = checkedBackupDir(context)
            ?: return "Note: $BACKUP_DIR_REFUSAL"
        val zipFile = File(dir, raw)
        if (StoreGuard.isSymlink(zipFile)) {
            return "Note: yeh backup file ek link " +
                "(symlink) hai — restore nahi chalega, " +
                "purana data achhuta rahega."
        }
        if (!zipFile.isFile) return ""
        // Aakar seema kholne se PEHLE: asal backup kul
        // seema ke andar banta hai; upar header ki
        // gunjaish jod di hai.
        if (zipFile.length() >
            MAX_BACKUP_BYTES + 16L * 1024 * 1024
        ) {
            return ""
        }
        var duplicatePath = false
        var overflow = false
        val plugins = sortedSetOf<String>()
        val skills = sortedSetOf<String>()
        // §480: naam-suchi par kul akshar budget —
        // 5,000 entry x ~2,030-akshar naam seenPaths
        // + set + join copy me ~30MB heap bana dete
        // the, detail cap join ke BAAD lagta tha.
        var peekNameChars = 0
        val presentTops = HashSet<String>()
        var cronJobs: List<String>? = null
        var mcpServers: List<String>? = null
        // Peek bhi restore wala hi sequential
        // ZipInputStream parse: pehle peek ZipFile se
        // central directory padhta tha aur restore
        // local header — banayi zip dono ko alag sach
        // dikha sakti thi (dabbe me masoom suchi,
        // restore me chhupa cron/jobs.json land).
        // Ab entry naam/kram/asal byte dono jagah ek
        // hi hain; entry.size par bharosa nahi (local
        // header me woh -1/jhootha ho sakta hai), asal
        // khule byte gin kar seema lagti hai, restore
        // wali hi.
        ZipInputStream(zipFile.inputStream().buffered())
            .use { zip ->
            var seen = 0
            var accepted = 0
            var decompressed = 0L
            val seenPaths = HashSet<String>()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++seen > MAX_SEEN_ENTRIES ||
                    entry.name.length >
                    MAX_ENTRY_NAME_CHARS
                ) {
                    // Restore yaha poora rukta hai —
                    // dabbe me aadhi suchi dikha kar
                    // haan nahi hogi. Naam-seema
                    // (§478) bhi wahi: restore bhi
                    // wahi rokta hai.
                    overflow = true
                    break
                }
                // Peek wala hi aakar — dabbe me jo
                // dikha wahi land hoga, "//" ya "./"
                // wala chhupa raasta nahi chalega.
                val clean = normalizeZipPath(entry.name)
                    ?: ""
                val top = clean.substringBefore('/')
                val shapeOk = if (top in BACKUP_FILE_ITEMS) {
                    clean == top
                } else {
                    '/' in clean
                }
                // §408: dohra raasta = dabba band,
                // restore bhi wahi rokta hai.
                if (!entry.isDirectory &&
                    top in BACKUP_ITEMS && shapeOk &&
                    clean in seenPaths
                ) {
                    duplicatePath = true
                    break
                }
                // Dabbe me wahi dikhe jo asal me land
                // hoga: restore wala hi allowed-jaal
                // (backups/exports wala hissa samet).
                val allowed = !entry.isDirectory &&
                    top in BACKUP_ITEMS && shapeOk &&
                    clean.split('/').none {
                        it == "backups" || it == "exports"
                    } &&
                    !secretLikePath(clean) &&
                    seenPaths.add(clean)
                val showable = allowed &&
                    accepted < MAX_ENTRIES
                // Cron/MCP text wahi entry se pakdo jo
                // dabbe me dikhegi; seema se bada ho toh
                // pakadna band, ginati jaari (kata text
                // parse karke masoom suchi nahi banegi).
                val capture = if (showable &&
                    (clean == "cron/jobs.json" ||
                        clean == "mcp/servers.json")
                ) {
                    java.io.ByteArrayOutputStream()
                } else {
                    null
                }
                var entryBytes = 0L
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    entryBytes += read
                    decompressed += read
                    if (decompressed > MAX_BACKUP_BYTES) {
                        // Restore yaha poora rukta hai.
                        overflow = true
                        break
                    }
                    if (capture != null &&
                        entryBytes <= PEEK_ENTRY_MAX_BYTES
                    ) {
                        capture.write(buffer, 0, read)
                    }
                }
                if (overflow) break
                zip.closeEntry()
                if (!showable) continue
                // Seema se badi entry restore chhodta
                // hai — dabbe me uska cron/MCP/skill
                // dikhana jhoothi anumati hoti.
                if (entryBytes > MAX_ENTRY_BYTES) continue
                accepted++
                presentTops.add(top)
                val parts = clean.split('/')
                when {
                    parts.size >= 3 && parts[0] == "plugins" &&
                        parts[2] == "plugin.json" -> {
                        // Naam poora: kata naam asal
                        // plugin chhupa sakta tha.
                        peekNameChars += parts[1].length
                        if (peekNameChars > 262_144) {
                            overflow = true
                        } else {
                            plugins.add(parts[1])
                        }
                    }
                    parts.size >= 3 && parts[0] == "skills" &&
                        parts[2] == "SKILL.md" -> {
                        peekNameChars += parts[1].length
                        if (peekNameChars > 262_144) {
                            overflow = true
                        } else {
                            skills.add(parts[1])
                        }
                    }
                    clean == "cron/jobs.json" ->
                        cronJobs = peekCronJobs(
                            if (entryBytes >
                                PEEK_ENTRY_MAX_BYTES
                            ) {
                                null
                            } else {
                                capture?.toString(
                                    Charsets.UTF_8.name()
                                )
                            }
                        )
                    clean == "mcp/servers.json" ->
                        mcpServers = peekMcpServers(
                            if (entryBytes >
                                PEEK_ENTRY_MAX_BYTES
                            ) {
                                null
                            } else {
                                capture?.toString(
                                    Charsets.UTF_8.name()
                                )
                            }
                        )
                }
            }
        }
        // Cron/MCP file dabbe wali seema se badi:
        // andar kya chalega woh poora dikh hi
        // nahi sakta — nishan do, bulane wala
        // restore anumati se pehle rokega.
        // (Pehle "(padh nahi paye)" dikha kar
        // haan mil jati thi aur asal suchi
        // bina dekhe lag jati thi.)
        if (duplicatePath || overflow ||
            cronJobs === PEEK_TOO_BIG_LIST ||
            mcpServers === PEEK_TOO_BIG_LIST
        ) {
            return PEEK_TOO_BIG
        }
        val lines = mutableListOf<String>()
        cronJobs?.let { jobs ->
            if (jobs.isEmpty()) {
                lines.add(
                    "Samay wale kaam: 0 — backup me koi " +
                        "kaam nahi hai, restore par abhi " +
                        "wale saare samay-kaam mit " +
                        "jayenge."
                )
            } else {
                lines.add(
                    "Samay wale kaam: ${jobs.size} — yeh khud " +
                        "samay par chalenge:\n" +
                        jobs.joinToString("\n") { "- $it" }
                )
            }
        }
        mcpServers?.let { servers ->
            if (servers.isEmpty()) {
                lines.add(
                    "MCP server: 0 — backup me koi " +
                        "server nahi hai, restore par " +
                        "abhi wale saare MCP server mit " +
                        "jayenge."
                )
            } else {
                // Saare server poore: pehle sirf 5
                // dikhte the, baaki bina dekhe lag
                // jate the.
                lines.add(
                    "MCP server: ${servers.size} — inke auzaar " +
                        "agent ko milenge:\n" +
                        servers.joinToString("\n") { "- $it" }
                )
            }
        }
        if (plugins.isNotEmpty()) {
            lines.add(
                "Plugin: ${plugins.size} (" +
                    plugins.joinToString(", ") +
                    ") — inke auzaar bahar data bhej sakte hain."
            )
        }
        if (skills.isNotEmpty()) {
            lines.add(
                "Skills: ${skills.size} (" +
                    skills.joinToString(", ") +
                    ") — yeh agent ka vyavhaar badalti hain."
            )
        }
        // Folder hai par asal file nahi: restore woh
        // hissa poora badal dega — zinda cron/MCP/
        // plugin/skill mit sakte hain. Dabbe me
        // "nahi hai" bolna jhoothi anumati thi.
        val wiped = mutableListOf<String>()
        if ("cron" in presentTops && cronJobs == null) {
            wiped.add("samay wale kaam")
        }
        if ("mcp" in presentTops && mcpServers == null) {
            wiped.add("MCP server")
        }
        if ("plugins" in presentTops && plugins.isEmpty()) {
            wiped.add("plugin")
        }
        if ("skills" in presentTops && skills.isEmpty()) {
            wiped.add("skills")
        }
        if (wiped.isNotEmpty()) {
            lines.add(
                "Savdhaan: backup me " +
                    wiped.joinToString(", ") +
                    " ka folder hai par asal suchi nahi — " +
                    "restore par abhi wale woh hisse mit " +
                    "sakte hain."
            )
        }
        if (lines.isEmpty()) {
            return "Andar samay-kaam/plugin/MCP/skill " +
                "nahi hai — sirf yaad/workspace jaisa " +
                "data hai."
        }
        val detail = lines.joinToString("\n\n")
        // Dabbe me poora na samaaye toh nishan:
        // kata dikha kar haan nahi hogi.
        return if (detail.length >
            MAX_PEEK_DETAIL_CHARS
        ) {
            PEEK_TOO_BIG
        } else {
            detail
        }
    }

    // Text sequential parse me pakda hua wahi hai jo
    // restore land karega; null = dabbe wali seema se
    // bada, kata text parse karke masoom suchi nahi
    // banegi.
    private fun peekCronJobs(
        captured: String?
    ): List<String> {
        val text = captured
            ?: return PEEK_TOO_BIG_LIST
        return try {
            val array = org.json.JSONArray(text)
            // Saare kaam, poora prompt: pehle 50 kaam
            // aur har prompt ke 400 akshar hi dikhte
            // the, jabki restore 200 kaam x 4000
            // akshar tak laga deta hai.
            (0 until array.length()).map { i ->
                val job = array.optJSONObject(i)
                    ?: return@map "(kharab entry — " +
                        "restore rukega)"
                val title = job.optString("title").trim()
                val prompt = job.optString("prompt").trim()
                val state = if (job.optBoolean("enabled", true)) {
                    "chalu"
                } else {
                    "band"
                }
                val interval =
                    job.optLong("intervalMinutes", 0L)
                // Sirf title dikhana andhi anumati thi: chalu
                // kaam ka asal prompt dabbe me lazmi hai
                // (cron_create wala hi niyam), warna restore
                // ke turant baad bina dekha prompt chal padta.
                (title.ifBlank { "(bina naam)" } + " [$state]" +
                    if (interval > 0L) {
                        " (har $interval minute)"
                    } else {
                        ""
                    } +
                    if (prompt.isNotBlank()) {
                        "\n  kaam: " + prompt
                    } else {
                        ""
                    })
            }
        } catch (ignored: Throwable) {
            listOf("(samay wale kaam padh nahi paye)")
        }
    }

    private fun peekMcpServers(
        captured: String?
    ): List<String> {
        val text = captured
            ?: return PEEK_TOO_BIG_LIST
        return try {
            val array = org.json.JSONArray(text)
            // Saare server, poora naam+pata: pehle
            // kataar 160 akshar par kat jati thi,
            // jabki restore 8 server (pata 500
            // akshar tak) laga deta hai.
            (0 until array.length()).map { i ->
                val server = array.optJSONObject(i)
                    ?: return@map "(kharab entry — " +
                        "restore rukega)"
                val name = server.optString("name").trim()
                val url = server.optString("url").trim()
                name.ifBlank { "(bina naam)" } +
                    if (url.isNotBlank()) " — $url" else ""
            }
        } catch (ignored: Throwable) {
            listOf("(MCP suchi padh nahi payi)")
        }
    }

    override suspend fun run(argsJson: String): String =
        runInternal(argsJson, null)

    private suspend fun runInternal(
        argsJson: String,
        expectedToken: String?
    ): String =
        withContext(Dispatchers.IO) {
            // Kataav asal ruke: khulne ke beech jaanch na
            // ho toh stop dabane par bhi poora restore
            // ho jata tha.
            val jobContext = currentCoroutineContext()
            val nameArg =
                ToolArgs.string(ToolArgs.parse(argsJson), "name")
            val raw = nameArg
                .trim().substringAfterLast('/').substringAfterLast('\\')
            if (!raw.endsWith(".zip")) {
                return@withContext "Backup ka naam .zip wala do."
            }
            // Shell zinda ho ya dusra backup/restore chal
            // raha ho toh mana: shell kisi store-taale me
            // nahi chalta aur workspace se bahar nikal kar
            // restored file, staging ya backup-zip khud
            // kuchal/mita sakta tha — restore phir bhi
            // "wapas aa gaya" bolta tha. Darwaza pure
            // restore tak band rehta hai; naya shell beech
            // me shuru bhi nahi hoga.
            val gateRefusal =
                ShellBackupGate.tryBeginBackupOrRestore()
            if (gateRefusal != null) {
                return@withContext "Restore nahi hua: $gateRefusal"
            }
            val staging = File(context.filesDir, "restore-staging")
            // §387: journal taiyaar hone ke baad cancel/
            // galti par begin hue hisse purane wapas.
            var journalReady = false
            try {
                // §387: pichla aadha restore atka ho toh
                // pehle purana wapas, tabhi naya shuru.
                if (!rollbackRestoreJournal(context) ||
                    !com.radhe.assistant.memory
                        .SmartMemoryBackup
                        .recoverInterruptedRestore(context)
                ) {
                    return@withContext "Restore nahi hua: " +
                        "pichla restore beech me ruka tha aur " +
                        "purana data poora wapas nahi ho paya."
                }
                // Jagah + zip file ki jaanch darwaze ke
                // andar: shell beech me folder/file ko
                // link se badal kar restore ko bahar ki
                // zip nahi padha sakta. Mana par purana
                // data bilkul achhuta (staging bhi nahi
                // chhua gaya).
                val dir = checkedBackupDir(context)
                    ?: return@withContext "Restore nahi hua: " +
                        BACKUP_DIR_REFUSAL
                val zipFile = File(dir, raw)
                if (StoreGuard.isSymlink(zipFile)) {
                    return@withContext "Restore nahi hua: " +
                        "yeh backup file ek link (symlink) " +
                        "hai — purana data achhuta hai."
                }
                if (!zipFile.isFile) {
                    return@withContext "Backup nahi mila: " +
                        PromptFence.strip(raw)
                }
                // Darwaze ke andar pin phir jaancho — dabbe
                // wali zip hi khulegi.
                if (expectedToken != null &&
                    restoreStamp(nameArg) != expectedToken
                ) {
                    return@withContext "Backup file dabbe ke " +
                        "samay wali haalat me nahi hai — " +
                        "restore nahi hua, phir se bolo toh " +
                        "nayi file dikha kar poochhungi."
                }
                deleteTreeNoFollow(staging)
                staging.mkdirs()
                var entries = 0
                var skipped = 0
                var seen = 0
                // Jin hisso ki koi file seema par chhodi
                // gayi, woh hissa aadha hai — use swap
                // karna asal data mitata tha (51 MB wali
                // cron/jobs.json chhodi, khaali cron folder
                // swap hua, saare kaam gaye, jawab safal).
                val incompleteItems = mutableSetOf<String>()
                // Andar rahasya wali file wala hissa
                // (§371): workspace file-dar-file hai,
                // waha sirf woh file chhutegi; baaki
                // hisse poore badalte hain, isliye woh
                // hissa hi nahi badlega (asal data
                // achhuta) — warna rahasya file land
                // hoti ya usi naam ki asal file mit-ti.
                val secretItems = mutableSetOf<String>()
                var secretSkipped = 0
                // Khule hue kul byte — likhe gaye aur chhodi
                // gayi entry ke bhi. Pehle chhodi entry
                // closeEntry() se bina ginati ke poori khulti
                // thi: chhota zip andar GB khol kar phone ko
                // ghanto phasa sakta tha (zip-bomb), aur
                // seema ginati me aati hi nahi thi.
                var decompressed = 0L
                val seenPaths = HashSet<String>()
                ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                    val buffer = ByteArray(64 * 1024)
                    // Chhodi entry ko gin kar khaali karo;
                    // kul seema toote toh restore wahi roko
                    // (staging saaf ho jayega, aadha data
                    // asal jagah nahi jayega).
                    fun drainSkipped() {
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            decompressed += read
                            if (decompressed > MAX_BACKUP_BYTES) {
                                throw IllegalStateException(
                                    "backup khulne par seema " +
                                        "(${MAX_BACKUP_BYTES / 1024 / 1024} MB) " +
                                        "se bada hai — restore roka gaya"
                                )
                            }
                        }
                    }
                    while (true) {
                        jobContext.ensureActive()
                        val entry = zip.nextEntry ?: break
                        if (++seen > MAX_SEEN_ENTRIES) {
                            throw IllegalStateException(
                                "backup me hadd se zyada file hain " +
                                    "— restore roka gaya"
                            )
                        }
                        // §478: naam-seema peek wali hi —
                        // lambe naam seenPaths me jama
                        // hokar memory phula sakte the.
                        if (entry.name.length >
                            MAX_ENTRY_NAME_CHARS
                        ) {
                            throw IllegalStateException(
                                "backup me hadd se lamba " +
                                    "file naam hai — restore " +
                                    "roka gaya"
                            )
                        }
                        // Peek wala hi aakar — dabbe me jo
                        // dikha wahi land hoga, "//" ya "./"
                        // wala chhupa raasta nahi chalega.
                        val clean = normalizeZipPath(entry.name)
                            ?: ""
                        val top = clean.substringBefore('/')
                        // Aakar milna lazmi: file-hissa sirf wahi
                        // ek file, folder-hissa sirf folder ke
                        // andar ki file.
                        val shapeOk = if (top in BACKUP_FILE_ITEMS) {
                            clean == top
                        } else {
                            '/' in clean
                        }
                        // §408: dohra raasta aate hi poora
                        // restore roko — peek bhi wahi
                        // sequential parse padh kar dabba
                        // band karta hai, dusri copy par
                        // haan kabhi nahi lagegi.
                        if (!entry.isDirectory &&
                            top in BACKUP_ITEMS && shapeOk &&
                            clean in seenPaths
                        ) {
                            throw IllegalStateException(
                                "backup me ek hi file do " +
                                    "baar hai — restore roka " +
                                    "gaya, purana data achhuta hai"
                            )
                        }
                        // Ek hi raasta do baar aaye toh dusri
                        // copy pehli ko chup-chaap nahi badlegi.
                        val allowed = !entry.isDirectory &&
                            top in BACKUP_ITEMS && shapeOk &&
                            // §386: backups/exports kisi
                            // bhi hisse me (aakhri samet)
                            // mana — "workspace/backups"
                            // naam ki file aage ke saare
                            // backup band kar deti thi.
                            clean.split('/').none {
                                it == "backups" ||
                                    it == "exports"
                            } &&
                            !secretLikePath(clean) &&
                            seenPaths.add(clean)
                        if (!allowed || entries >= MAX_ENTRIES) {
                            if (allowed) incompleteItems.add(top)
                            skipped++
                            drainSkipped()
                            zip.closeEntry()
                            continue
                        }
                        val target = File(staging, clean).canonicalFile
                        if (!target.path.startsWith(
                                staging.canonicalFile.path + File.separator
                            )
                        ) {
                            skipped++
                            drainSkipped()
                            zip.closeEntry()
                            continue
                        }
                        target.parentFile?.mkdirs()
                        var entryBytes = 0L
                        var tooBig = false
                        target.outputStream().buffered().use { out ->
                            while (true) {
                                val read = zip.read(buffer)
                                if (read < 0) break
                                entryBytes += read
                                decompressed += read
                                if (decompressed > MAX_BACKUP_BYTES) {
                                    throw IllegalStateException(
                                        "backup khulne par seema " +
                                            "(${MAX_BACKUP_BYTES / 1024 / 1024} MB) " +
                                            "se bada hai — restore roka gaya"
                                    )
                                }
                                if (entryBytes > MAX_ENTRY_BYTES) {
                                    // Badi file likhna band, par
                                    // baaki hissa gin kar khaali
                                    // hoga — bina ginati ke nahi.
                                    tooBig = true
                                    continue
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                        if (tooBig) {
                            target.delete()
                            incompleteItems.add(top)
                            skipped++
                        } else {
                            entries++
                        }
                        zip.closeEntry()
                    }
                }
                // Swap se pehle staging ki har file ka
                // andar-jaanch (§371): kisi aur ki zip
                // me masoom naam ke andar key ho toh
                // woh phone par land nahi hogi.
                staging.walkTopDown()
                    .filter { it.isFile }
                    .toList()
                    .forEach { staged ->
                        if (hasSecretContent(staged)) {
                            val rel = staged
                                .relativeTo(staging).path
                                .replace(File.separatorChar, '/')
                            val top = rel.substringBefore('/')
                            try {
                                staged.delete()
                            } catch (ignored: Throwable) {
                            }
                            entries--
                            skipped++
                            secretSkipped++
                            if (top != "workspace") {
                                secretItems.add(top)
                            }
                        }
                    }
                if (entries == 0) {
                    deleteTreeNoFollow(staging)
                    return@withContext "Backup me kaam ka kuch nahi mila."
                }
                // Khulte-khulte zip badal gayi ho (dusri
                // likhai beech me) toh aadhi purani/aadhi
                // nayi haalat asal data par nahi lagegi.
                if (expectedToken != null &&
                    restoreStamp(nameArg) != expectedToken
                ) {
                    deleteTreeNoFollow(staging)
                    return@withContext "Backup file dabbe ke " +
                        "samay wali haalat me nahi hai — " +
                        "restore nahi hua, phir se bolo toh " +
                        "nayi file dikha kar poochhungi."
                }
                // §387 Rollback taiyaari: badalne wale
                // hisso ki purani copy + journal, apply
                // se pehle. Copy na bane toh restore
                // shuru hi nahi hoga — bina wapas-raaste
                // ke aadha badlav nahi.
                val eligible = BACKUP_ITEMS.filter { item ->
                    val fresh = File(staging, item)
                    fresh.exists() &&
                        item !in secretItems &&
                        item !in incompleteItems &&
                        stagedItemUsable(item, fresh)
                }
                val rollbackDir = restoreRollbackDir(context)
                val journalLines = mutableListOf("v1")
                var snapshotOk = true
                try {
                    deleteTreeNoFollow(rollbackDir)
                    val dataDir = File(rollbackDir, "data")
                    dataDir.mkdirs()
                    if (StoreGuard.isSymlink(rollbackDir) ||
                        !dataDir.isDirectory
                    ) {
                        snapshotOk = false
                    } else {
                        withAllStoreLocks(context) {
                            for (item in eligible) {
                                if (!snapshotOk) break
                                val live =
                                    File(context.filesDir, item)
                                when {
                                    StoreGuard.isSymlink(live) -> {
                                        val target = try {
                                            java.nio.file.Files
                                                .readSymbolicLink(
                                                    live.toPath()
                                                ).toString()
                                        } catch (
                                            ignored: Throwable
                                        ) {
                                            null
                                        }
                                        if (target == null) {
                                            snapshotOk = false
                                        } else {
                                            journalLines.add(
                                                "item\t$item\t" +
                                                    "symlink:" +
                                                    journalEncode(
                                                        target
                                                    )
                                            )
                                        }
                                    }
                                    !live.exists() -> {
                                        journalLines.add(
                                            "item\t$item\tabsent"
                                        )
                                        if (item == "workspace") {
                                            File(staging, item)
                                                .walkTopDown()
                                                .filter {
                                                    it.isFile
                                                }
                                                .forEach { file ->
                                                    val rel = file
                                                        .relativeTo(
                                                            File(
                                                                staging,
                                                                item
                                                            )
                                                        ).path
                                                        .replace(
                                                            File
                                                                .separatorChar,
                                                            '/'
                                                        )
                                                    journalLines.add(
                                                        "ws-absent\t" +
                                                            journalEncode(
                                                                rel
                                                            )
                                                    )
                                                }
                                        }
                                    }
                                    item == "workspace" -> {
                                        journalLines.add(
                                            "item\t$item\tpresent"
                                        )
                                        // Sirf wahi file
                                        // copy hogi jo
                                        // badlegi; nayi
                                        // bane wali absent
                                        // ginati me, link
                                        // wali link ke roop
                                        // me wapas ayegi.
                                        File(staging, item)
                                            .walkTopDown()
                                            .filter { it.isFile }
                                            .forEach { file ->
                                                if (!snapshotOk) {
                                                    return@forEach
                                                }
                                                val rel = file
                                                    .relativeTo(
                                                        File(
                                                            staging,
                                                            item
                                                        )
                                                    ).path
                                                val relSlash = rel
                                                    .replace(
                                                        File
                                                            .separatorChar,
                                                        '/'
                                                    )
                                                val liveFile =
                                                    File(live, rel)
                                                when {
                                                    StoreGuard
                                                        .isSymlink(
                                                            liveFile
                                                        ) -> {
                                                        val target =
                                                            try {
                                                                java.nio
                                                                    .file
                                                                    .Files
                                                                    .readSymbolicLink(
                                                                        liveFile
                                                                            .toPath()
                                                                    )
                                                                    .toString()
                                                            } catch (
                                                                ignored:
                                                                    Throwable
                                                            ) {
                                                                null
                                                            }
                                                        if (target ==
                                                            null
                                                        ) {
                                                            snapshotOk =
                                                                false
                                                        } else {
                                                            journalLines
                                                                .add(
                                                                    "ws-symlink\t" +
                                                                        journalEncode(
                                                                            relSlash
                                                                        ) +
                                                                        "\t" +
                                                                        journalEncode(
                                                                            target
                                                                        )
                                                                )
                                                        }
                                                    }
                                                    liveFile.isFile -> {
                                                        if (!copyTreeNoFollow(
                                                                liveFile,
                                                                File(
                                                                    dataDir,
                                                                    "workspace/" +
                                                                        rel
                                                                )
                                                            )
                                                        ) {
                                                            snapshotOk =
                                                                false
                                                        }
                                                    }
                                                    !liveFile
                                                        .exists() -> {
                                                        journalLines
                                                            .add(
                                                                "ws-absent\t" +
                                                                    journalEncode(
                                                                        relSlash
                                                                    )
                                                            )
                                                    }
                                                    else -> {
                                                        // Folder
                                                        // hai jaha
                                                        // file
                                                        // jayegi:
                                                        // copy wahi
                                                        // fail
                                                        // hogi,
                                                        // rollback
                                                        // ko kuch
                                                        // nahi
                                                        // karna.
                                                    }
                                                }
                                            }
                                    }
                                    else -> {
                                        journalLines.add(
                                            "item\t$item\tpresent"
                                        )
                                        if (!copyTreeNoFollow(
                                                live,
                                                File(dataDir, item)
                                            )
                                        ) {
                                            snapshotOk = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (snapshotOk &&
                        !journalWrite(rollbackDir, journalLines)
                    ) {
                        snapshotOk = false
                    }
                } catch (error: CancellationException) {
                    deleteTreeNoFollow(rollbackDir)
                    throw error
                } catch (ignored: Throwable) {
                    snapshotOk = false
                }
                if (!snapshotOk) {
                    deleteTreeNoFollow(rollbackDir)
                    deleteTreeNoFollow(staging)
                    return@withContext "Restore nahi hua: " +
                        "purane data ki surakshit copy nahi " +
                        "ban payi (jagah jaancho) — purana " +
                        "data achhuta hai."
                }
                journalReady = true
                // Hisso-hisso me badlo: pehle purana side, phir naya,
                // safal ho toh purana saaf. Workspace me backups
                // folder bacha rehta hai (staging me woh hai hi nahi,
                // isliye workspace file-dar-file badalta hai).
                // Aadha restore "poora ho gaya" nahi bolega:
                // jo hissa na badle, uska naam jawab me aayega.
                // File badlav tmp+rename se — beech me atke toh
                // asal file aadhi kati nahi bachegi.
                // Raasta jaanch canonical se: workspace ke
                // andar koi symlink bahar ki taraf ishara
                // kare toh restore usi ke paar likh deta tha
                // (zip-slip jaanch sirf staging tak thi, asal
                // jagah par nahi). Maa-folder ka asal
                // (canonical) raasta seema ke andar ho tabhi
                // likho, warna woh file fail gin kar chhodo.
                // Tmp naam bhi pakka khaali (uniqueTmp) —
                // pehle pakka ".restore-tmp" naam user ki
                // usi naam wali file ko kuchal/mita sakta tha.
                val filesRoot = context.filesDir.canonicalPath
                val failed = mutableListOf<String>()
                var cronRestoreAttempted = false
                var cronAlarmsOk = true
                var workspaceMerged = false
                for (item in BACKUP_ITEMS) {
                    // Kataav hisse ke beech me ruke — agla
                    // hissa purani haan par nahi badlega.
                    jobContext.ensureActive()
                    val fresh = File(staging, item)
                    if (item in secretItems) {
                        failed.add(
                            "$item (rahasya wali file mili, " +
                                "hissa nahi badla)"
                        )
                        continue
                    }
                    if (item in incompleteItems) {
                        failed.add("$item (badi file chhodi gayi)")
                        continue
                    }
                    if (!fresh.exists()) continue
                    // Kharab/purani JSON file swap nahi
                    // hogi — woh hissa fail gina jayega aur
                    // asal data achhuta rahega (wajah
                    // stagedItemUsable par hai).
                    if (!stagedItemUsable(item, fresh)) {
                        failed.add("$item (file kharab)")
                        continue
                    }
                    // §387: hisse ko chhune se thik pehle
                    // journal me nishan (fsync samet).
                    // Nishan na lage toh hissa nahi
                    // badlega — bina wapas-raaste ke nahi.
                    if (!journalAppend(
                            restoreRollbackDir(context),
                            "begin\t$item"
                        )
                    ) {
                        failed.add(
                            "$item (suraksha journal nahi likha)"
                        )
                        continue
                    }
                    val live = File(context.filesDir, item)
                    try {
                        if (item == "workspace" && fresh.isDirectory) {
                            // File-dar-file badlav hai:
                            // backup me na hone wali nayi
                            // workspace file nahi mit ti —
                            // natije me yahi imaandar baat
                            // jayegi.
                            workspaceMerged = true
                            var bad = 0
                            val workspaceRoot =
                                filesRoot + File.separator + "workspace"
                            // Backups ka asal raasta — woh khud
                            // symlink ho toh bhi usi jagah ki
                            // hifazat hogi jahan backup rehte hain.
                            val backupsRoot = File(
                                workspaceRoot, "backups"
                            ).canonicalPath
                            fresh.walkTopDown().filter { it.isFile }
                                .forEach { file ->
                                    jobContext.ensureActive()
                                    val rel = file.relativeTo(fresh).path
                                    // File-dar-file wahi taala jo
                                    // write/patch/delete lete hain:
                                    // patch purani file padh kar
                                    // restore ke baad wahi purana
                                    // text restored file par likh
                                    // deta tha. Poora workspace ek
                                    // taale me nahi — badi copy ke
                                    // beech saari likhai atak jati;
                                    // file ke star par badlav ya
                                    // toh restore se pehle (restore
                                    // use badlega, yahi anumati
                                    // thi) ya baad me (restored
                                    // text par lagega).
                                    val copied = synchronized(
                                        WorkspaceFileLock.lock
                                    ) {
                                        atomicCopyRestore(
                                            file, File(live, rel),
                                            workspaceRoot,
                                            protectedRoot = backupsRoot
                                        )
                                    }
                                    if (!copied) {
                                        bad++
                                    }
                                }
                            if (bad > 0) failed.add("workspace ($bad file)")
                        } else if (fresh.isDirectory) {
                            val old = File(context.filesDir, "$item.old-restore")
                            if (item == "cron") {
                                // Cron folder aam rename se
                                // nahi badlega: swap
                                // CronStore ke taale me hoga
                                // (beech me worker daawa/naya
                                // kaam purani suchi restored
                                // file par nahi likhega), aur
                                // alarm wahi reconcile honge
                                // — same-id ka purana alarm
                                // restored samay ko saal bhar
                                // rokta tha, hata/band kaam ka
                                // alarm bacha rehta tha.
                                cronRestoreAttempted = true
                                val swap = CronStore(context)
                                    .restoreSwap(fresh, old) {
                                        deleteTreeNoFollow(it)
                                    }
                                if (!swap.swapped) {
                                    failed.add(item)
                                }
                                // Swap fail ho toh reconcile
                                // purani suchi par chalta hai,
                                // par jawab "alarm lag gaye"
                                // nahi bolega — cron hissa
                                // fail hua hai.
                                cronAlarmsOk = swap.swapped &&
                                    CronScheduler
                                    .reconcileAfterRestore(
                                        context.applicationContext,
                                        swap.previousIds,
                                        swap.restoredIds,
                                        swap.restoredCorrupt
                                    )
                            } else {
                                // Har folder apne store ke
                                // taale me badlega — wajah
                                // upar wale hisse me likhi hai.
                                // Ek samay me ek taala hi.
                                val swapped = when (item) {
                                    "memory" -> MemoryFiles(context)
                                        .locked {
                                            swapRestoreDir(fresh, live, old)
                                        }
                                    "skills" -> SkillStore(context)
                                        .locked {
                                            swapRestoreDir(fresh, live, old)
                                        }
                                    "plugins" -> synchronized(
                                        PluginStore.LOCK
                                    ) {
                                        swapRestoreDir(fresh, live, old)
                                    }
                                    "mcp" -> McpStore.locked {
                                        swapRestoreDir(fresh, live, old)
                                    }
                                    "checkpoints" -> Checkpoints.locked {
                                        swapRestoreDir(fresh, live, old)
                                    }
                                    else -> swapRestoreDir(fresh, live, old)
                                }
                                if (!swapped) failed.add(item)
                            }
                        } else {
                            // File-hissa bhi apne store ke
                            // monitor me: beech me chalta
                            // badlav purani suchi padh chuka
                            // ho toh woh swap ke baad restored
                            // file ko purani suchi se kuchal
                            // deta tha.
                            val copied = when (item) {
                                "goals.json" -> GoalStore.locked {
                                    atomicCopyRestore(fresh, live, filesRoot)
                                }
                                "kanban.json" -> KanbanStore.locked {
                                    atomicCopyRestore(fresh, live, filesRoot)
                                }
                                "learnings.json" -> LearningStore.locked {
                                    atomicCopyRestore(fresh, live, filesRoot)
                                }
                                "usage.json" -> UsageStore.locked {
                                    atomicCopyRestore(fresh, live, filesRoot)
                                }
                                "jenna-todo.json" -> todoLocked(context) {
                                    atomicCopyRestore(fresh, live, filesRoot)
                                }
                                else -> atomicCopyRestore(fresh, live, filesRoot)
                            }
                            if (!copied) failed.add(item)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (ignored: Throwable) {
                        failed.add(item)
                    }
                }
                // §387: restore apne natije tak pahuncha
                // (aadha-fail jawab me saaf hai) — pehle
                // complete nishan, phir journal saaf,
                // taaki bacha journal kabhi safal
                // restore ko ulta na kare.
                journalAppend(
                    restoreRollbackDir(context), "complete"
                )
                deleteTreeNoFollow(restoreRollbackDir(context))
                journalReady = false
                deleteTreeNoFollow(staging)
                val head = if (failed.isEmpty()) {
                    "Backup wapas aa gaya ($entries file"
                } else {
                    "Backup aadha wapas aaya — yeh hisse nahi " +
                        "badle: ${failed.joinToString(", ")} " +
                        "($entries file"
                }
                head +
                    (if (skipped > 0) {
                        ", $skipped chhodi gayi" +
                            if (secretSkipped > 0) {
                                " ($secretSkipped ke andar " +
                                    "rahasya-aakar mila)"
                            } else {
                                ""
                            }
                    } else {
                        ""
                    }) +
                    "). " +
                    (if (workspaceMerged) {
                        "Workspace me nayi file nahi miti, " +
                            "sirf backup wali file badli. "
                    } else {
                        ""
                    }) +
                    // Alarm restore par hi phir lag gaye —
                    // purani "app band karke kholo" hidayat
                    // ab jhoothi hoti. Kuch alarm na lage
                    // hon toh wahi imaandar baat bolo.
                    when {
                        !cronRestoreAttempted -> ""
                        cronAlarmsOk ->
                            "Samay wale kaam ke alarm phir " +
                                "lag gaye. "
                        else ->
                            "Samay wale kaam ke kuch alarm " +
                                "nahi lag paye — Jobs me " +
                                "dekho. "
                    } +
                    "MCP server ke token backup me nahi " +
                    "hote — zaroorat ho toh dobara dalne padenge."
            } catch (error: CancellationException) {
                // §387: rukna matlab aadha nahi — begin
                // hue hisse purane wapas. Rollback
                // blocking hai, cancel se nahi rukta;
                // na ho paye toh journal bacha rahega
                // aur agli maintenance phir koshish
                // karegi.
                if (journalReady) {
                    try {
                        rollbackRestoreJournal(context)
                    } catch (ignored: Throwable) {
                    }
                }
                try {
                    deleteTreeNoFollow(staging)
                } catch (ignored: Throwable) {
                }
                throw error
            } catch (error: Throwable) {
                var rolledBack = true
                if (journalReady) {
                    rolledBack = try {
                        rollbackRestoreJournal(context)
                    } catch (ignored: Throwable) {
                        false
                    }
                }
                try {
                    deleteTreeNoFollow(staging)
                } catch (ignored: Throwable) {
                }
                "Restore nahi hua: " +
                    PromptFence.strip(
                        CrashRecorder.cleanMessage(error.message)
                    ).ifBlank { error.javaClass.simpleName } +
                    if (journalReady && rolledBack) {
                        " — purana data wapas rakh diya hai."
                    } else if (journalReady) {
                        " — purana data poora wapas nahi ho " +
                            "paya, agli koshish apne aap hogi."
                    } else {
                        ""
                    }
            } finally {
                ShellBackupGate.endBackupOrRestore()
            }
        }
}
