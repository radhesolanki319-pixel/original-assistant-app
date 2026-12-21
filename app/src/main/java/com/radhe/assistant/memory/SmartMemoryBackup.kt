package com.radhe.assistant.memory

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.radhe.assistant.core.AtomicWrite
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
import com.radhe.assistant.plugins.PluginStore
import com.radhe.assistant.tools.Checkpoints
import com.radhe.assistant.tools.hasSecretContent
import com.radhe.assistant.tools.ShellBackupGate
import com.radhe.assistant.tools.rollbackRestoreJournal
import com.radhe.assistant.tools.WorkspaceFileLock
import com.radhe.assistant.tools.todoLocked
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Smart backup — Antigravity v165-v174 wala kaam local
 * source me port (2026-12-17). Chat (session DB se
 * export), yaad (memory/MEMORY.md, USER.md samet poora
 * memory folder), skills, workspace, goals, board,
 * seekh, cron, plugins, todo, usage, MCP suchi,
 * checkpoints aur safe settings ek zip me.
 *
 * Pakke niyam (v174 wale hi, aur sakht):
 * - API key, login token, password kabhi backup me
 *   nahi. Safe settings sirf allowlist wali key
 *   (SAFE_PREF_KEYS + power_on_) leti hai, aur naam
 *   me api_key/token/secret/password/cipher/_iv/
 *   verify/email wali key hamesha rukti hai.
 * - Rahasya-jaisi file (.env, *.key, *token* aadi)
 *   zip me nahi jati, workspace/backups aur
 *   workspace/exports ke andar ka purana backup
 *   bhi nahi ghusta.
 * - Har ~30 minute auto-snapshot (AssistantAgent
 *   turn ke baad bulata hai): zip banta hai,
 *   Download/JennaBackups me Jenna-Latest-Backup.zip
 *   + Jenna-Chats-Latest.json mirror hota hai, aur
 *   Drive juda ho toh wahi zip Drive par chadhta
 *   hai (DriveSyncManager).
 * - Restore allowlist se hi: upar ke hisse wahi jo
 *   snapshot me jate hain, zip-slip (..) mana,
 *   entry/size seema pakki. Chat DB me merge hota
 *   hai (title+createdAt se dohra session nahi
 *   banta), safe settings allowlist se hi lagti
 *   hain — key/token kabhi nahi badalte.
 */
object SmartMemoryBackup {

    private const val AUTO_SNAPSHOT_INTERVAL_MS =
        30L * 60L * 1000L
    private const val MAX_JSON_CONTENT_CHARS = 32_768
    private const val MAX_RESTORE_ENTRIES = 5_000
    // §479: entry-naam seema (BackupTools §478 wala
    // hi mulya) — yaha saare zip loop bina seema ke
    // the, 5,000 x ~64K naam set me jama hokar
    // heap gira sakte the (Drive restore raasta).
    private const val MAX_ENTRY_NAME_CHARS = 2_048
    private const val MAX_RESTORE_ENTRY_BYTES =
        50L * 1024L * 1024L
    private const val MAX_TREE_FILES = 3_000
    // Ek folder ke bacche / kul folder seema (§462):
    // listFiles bina seema ke tha — lakhon file wala
    // folder array + sorted copy se memory phula
    // deta tha, aur khaali folderon ki chaudi phail
    // seen-seema ko chhuti hi nahi thi.
    private const val MAX_DIR_CHILDREN = 4_000
    private const val MAX_TREE_DIRS = 4_000
    private const val MAX_TREE_FILE_BYTES =
        16L * 1024L * 1024L
    // Restore/enrich me kul likhai ki seema — per-entry
    // seema akeli zip-bomb (5000 x 50MB) nahi rokti thi.
    private const val MAX_RESTORE_TOTAL_BYTES =
        512L * 1024L * 1024L
    // Chat export RAM me banta hai — kul content seema,
    // paar ho toh exportTruncated sach bolta hai.
    private const val MAX_EXPORT_TOTAL_CHARS =
        64 * 1024 * 1024
    // Chat JSON export 64M akshar tak ja sakta
    // hai — restore ki aam 50MB entry seema use
    // chup-chaap chhod deti thi.
    private const val MAX_CHAT_RESTORE_BYTES =
        128L * 1024L * 1024L
    // Export ka byte-budget restore seema se neeche:
    // pehle sirf akshar ginati (64M) thi — UTF-8 me
    // ek akshar 3 byte tak aur JSON escape 2-6 byte
    // tak ja sakta hai, isliye apna hi backup
    // 128MB restore seema paar karke wapas import
    // hi nahi hota tha, aur wohi achhi cloud copy
    // ko kuchal deta tha. Andaaz upar ki ore rakha
    // hai (har message/session ka JSON dhancha
    // alag se juda hai), isliye asal entry isse
    // chhoti hi rahegi.
    private const val MAX_EXPORT_JSON_BYTES =
        MAX_CHAT_RESTORE_BYTES - 4L * 1024L * 1024L
    // Restore anumati dabbe me chalne-wala hissa
    // (samay-kaam ke poore prompt, MCP pate, plugin/
    // skill naam, khaas settings) POORA dikhega —
    // kataav matlab andhi haan. Par dabbe ka text
    // hadd se bada ho toh phone atak sakta hai:
    // isse zyada par describe khaali dega aur
    // restore anumati se pehle hi rukega.
    private const val MAX_DESCRIBE_DETAIL_CHARS =
        1_000_000
    // Ek-pal tasveer RAM me rehti hai — isse badi ho
    // toh tasveer chhod kar har hissa apne taale me
    // seedha zip me jata hai (hissa-sangat, par hisso
    // ke beech pal-mix mumkin). Chat export bhi RAM
    // me hota hai, isliye seema jaan-bujh kar seemit.
    private const val MAX_SNAPSHOT_BYTES =
        96L * 1024L * 1024L
    // Seedha-zip raaste ki kul seema: pehle sirf
    // per-file (16MB) + ginati (3000) seema thi —
    // kul zip GBon me ja sakti thi, phone bhar
    // sakta tha aur restore ki 512MB kul seema
    // se badi zip achhe cloud backup ko kuchal
    // kar khud kabhi restore hi nahi hoti thi.
    // Chat JSON (128MB tak) + settings milakar
    // bhi kul restore seema ke andar rahe.
    private const val MAX_TREE_TOTAL_BYTES =
        320L * 1024L * 1024L

    private val SNAPSHOT_ITEMS = listOf(
        "memory", "skills", "workspace", "goals.json",
        "kanban.json", "learnings.json", "cron",
        "plugins", "jenna-todo.json", "usage.json",
        "mcp", "checkpoints"
    )

    private val SAFE_PREF_KEYS = setOf(
        "avatar_look", "aux_model", "background_review",
        "battery_saver", "bridge_repo",
        "feed_likes", "feed_topics", "image_model",
        "jenna_mood", "jenna_theme", "library_spaces",
        "moa_models", "model", "persona_instruction",
        "proactive_messages_enabled", "provider_kind",
        "provider_url", "skin_id", "transcription_model",
        "video_model", "voice_reply", "voice_speed",
        "voice_style", "wake_phrase", "wake_word_enabled",
        "approval_once_per_session"
    )

    private val sSnapshotRunning = AtomicBoolean(false)

    // buildDriveBackupZip ek hi tmp/target file likhta
    // hai — auto-snapshot aur haath wala Backup Now ek
    // saath chalein toh zip kat-kat kar bigad jati thi
    // aur wahi bigdi zip Drive ke achhe backup ko
    // kuchal sakti thi. Dusra bulawa intezaar karega.
    private val sBuildLock = Any()

    // Aakhri Drive zip kyun nahi bani / adhuri kyun
    // hai — bulane wala status me sach dikhaye.
    // Pehle har nakami par wahi "zip nahi ban payi"
    // aata tha aur adhura backup poora lagta tha.
    @Volatile
    var lastDriveBuildProblem: String? = null
        private set

    @Volatile
    var lastDriveBuildWarning: String? = null
        private set

    /** Ek build me chhuti fileon ki ginati.
     *  skipped = asal adhura (badi/padhai-fail/
     *  seema), secretSkipped = jaan-bujh kar
     *  chhodi rahasya file (adhura nahi). Pehle
     *  har chhut chup thi — 50 file chhuti hon
     *  toh bhi status "Synced" poora lagta tha. */
    private class BuildStats {
        var skipped = 0
        var secretSkipped = 0
        var limitHit = false
        // Seedha-zip raaste par ab tak zip me gaya
        // kul aakar + kul-seema ek hi baar ginati me.
        var treeBytes = 0L
        var totalLimitHit = false
        var dirs = 0
    }

    /** Enrich ka asal natija — pehle Unit tha aur
     *  bulane wala hamesha "chat/settings judi,
     *  Download copy rakhi" daawa karta tha, andar
     *  fail ho tab bhi. */
    class EnrichResult(
        val ok: Boolean,
        val added: Int,
        val secretRemoved: Int,
        val skippedMemory: Int,
        val chatInZip: Boolean,
        val settingsInZip: Boolean,
        val chatTruncated: Boolean,
        val mirrorOk: Boolean,
        // Drive ka asal haal shabdon me (§376):
        // chadha / is baar roka gaya (wajah) / nahi
        // chadha. Connect hi na ho toh null — khabar
        // me Drive ka zikr hi nahi hoga, jhootha
        // "chadh gaya" bhi nahi.
        val driveNote: String?,
        val problem: String?
    )

    /** Restore ka asal natija: sandesh ke saath
     *  rahasya-aakar ki wajah se chhodi gayi
     *  fileon ki ginati. Ginati > 0 ho toh restore
     *  adhura hai — bulane wala (Drive) use poora
     *  maan kar restore-check band nahi karega,
     *  warna baad wala auto-sync usi cloud copy
     *  ko kuchal deta jisme woh filein ab bhi
     *  hain. */
    class RestoreResult(
        val message: String,
        val secretSkipped: Int,
        // Alag-badhi chat session jo backup se jud
        // nahi payi (naye message samet chhooti) —
        // >0 ho toh restore adhura hai, bulane wala
        // restore-check band nahi karega warna
        // auto-sync cloud wali baat kuchal dega.
        val chatSkipped: Int = 0
    )

    // SettingsStore in key ko Boolean padhta hai —
    // restore se galat type ghus jaye toh getBoolean
    // ClassCastException deta hai (power_on_ wala
    // reader catch karta hai, baaki nahi).
    private val BOOLEAN_PREF_KEYS = setOf(
        "background_review", "battery_saver",
        "proactive_messages_enabled", "voice_reply",
        "wake_word_enabled",
        "approval_once_per_session"
    )

    private class ChatExport(
        val json: String,
        val timeline: String,
        val messageCount: Int,
        val truncated: Boolean = false,
        val failed: Boolean = false
    )

    // Chat ki kachchi katarein, ek-pal snapshot se.
    // Scrub abhi nahi hua hai — yeh RAM ke bahar
    // kabhi nahi jati, buildChatExport scrub karke
    // hi JSON/timeline banata hai.
    private class RawChatMessage(
        val role: String,
        val content: String,
        val createdAt: Long
    )

    private class RawChatSession(
        val id: Long,
        val title: String,
        val createdAt: Long,
        val updatedAt: Long,
        val messages: MutableList<RawChatMessage> =
            ArrayList()
    )

    private class RawChat(
        val sessions: List<RawChatSession>,
        val truncated: Boolean,
        // DB file hai par padhai beech me giri —
        // kataav (seema) se alag hai: adhura
        // capture achhe cloud backup ko kabhi
        // nahi kuchlega, backup banna hi rukega.
        val failed: Boolean = false
    )

    // --------------------------------------------------
    // Auto-snapshot (har ~30 minute, turn ke baad)
    // --------------------------------------------------

    fun maybeAutoSnapshotAsync() {
        try {
            val app = getCurrentApplication() ?: return
            val marker = File(
                File(app.filesDir, "memory"),
                ".last_auto_backup_ms"
            )
            val last = try {
                BoundedRead.fileText(marker, 64).trim()
                    .toLongOrNull() ?: 0L
            } catch (ignored: Throwable) {
                0L
            }
            val now = System.currentTimeMillis()
            // Nishan bhavishya me ho (ghadi aage wale
            // phone ka restore / banaya zip) toh
            // now-last negative hokar auto-backup us
            // tareekh tak band reh jata tha. Aage wala
            // nishan = nishan hi nahi.
            val lastSane = if (last > now) 0L else last
            if (now - lastSane < AUTO_SNAPSHOT_INTERVAL_MS) {
                return
            }
            if (!sSnapshotRunning.compareAndSet(false, true)) {
                return
            }
            try {
                Thread({
                    try {
                        // Shell chal raha ho toh snapshot
                        // is baar rukega — aadhi file zip
                        // me jaakar achha cloud backup
                        // kuchal sakti thi. Marker aage
                        // nahi badhega, agle turn par
                        // phir koshish hogi. Darwaza build
                        // se upload tak band rehta hai
                        // (sync wahi thread gehraai se
                        // lega).
                        if (ShellBackupGate
                                .tryBeginBackupOrRestore()
                            == null
                        ) {
                            try {
                                // §387: aadha BackupTools
                                // restore atka ho toh pehle
                                // purana wapas; na ho paye
                                // toh mix haalat ka snapshot
                                // Drive nahi jayega.
                                if (!rollbackRestoreJournal(app) ||
                                    !recoverInterruptedRestore(app)
                                ) {
                                    return@Thread
                                }
                                // Mirror pehle nahi
                                // (§373): Drive ruk jaye
                                // (restore-check/shrinkage)
                                // toh Downloads ki achhi
                                // copy khaali haalat se
                                // kuchal jati thi.
                                val msgCount =
                                    countMessagesInDb(app)
                                val zip =
                                    buildDriveBackupZip(
                                        app, mirror = false
                                    )
                                if (zip != null) {
                                    val willUpload =
                                        DriveSyncManager
                                            .autoSyncWillUpload(
                                                app, msgCount
                                            )
                                    val outcome =
                                        DriveSyncManager
                                            .syncBackupIfReady(
                                                app, zip,
                                                msgCount
                                            )
                                    if (outcome ==
                                        DriveSyncManager
                                            .SyncOutcome
                                            .UPLOADED &&
                                        willUpload
                                    ) {
                                        mirrorLatestBackup(
                                            app, zip
                                        )
                                    }
                                    // Nishan sirf asal
                                    // upload ya "sync ka
                                    // kaam hi nahi tha"
                                    // par aage (§376):
                                    // roka-gaya/nakami par
                                    // agli baar phir
                                    // koshish hogi, retry
                                    // 30 minute nahi talega.
                                    if (outcome ==
                                        DriveSyncManager
                                            .SyncOutcome
                                            .UPLOADED ||
                                        outcome ==
                                        DriveSyncManager
                                            .SyncOutcome
                                            .SKIPPED_IDLE
                                    ) {
                                        try {
                                            marker.parentFile
                                                ?.mkdirs()
                                            marker.writeText(
                                                now.toString()
                                            )
                                        } catch (
                                            ignored: Throwable
                                        ) {
                                        }
                                    }
                                }
                            } finally {
                                ShellBackupGate
                                    .endBackupOrRestore()
                            }
                        }
                    } catch (ignored: Throwable) {
                    } finally {
                        sSnapshotRunning.set(false)
                    }
                }, "jenna-auto-snap").apply {
                    isDaemon = true
                    start()
                }
            } catch (ignored: Throwable) {
                // Thread hi na utha ho toh nishan wapas
                // kholo — pehle flag hamesha ke liye
                // atka rehta tha aur auto-snapshot is
                // process me kabhi dobara chalta hi
                // nahi tha (skill-seed wala hi jaal).
                sSnapshotRunning.set(false)
            }
        } catch (ignored: Throwable) {
        }
    }

    fun getCurrentApplication(): Application? = try {
        val clazz = Class.forName("android.app.ActivityThread")
        val method = clazz.getMethod("currentApplication")
        method.invoke(null) as? Application
    } catch (ignored: Throwable) {
        null
    }

    fun countMessagesInDb(context: Context): Int = try {
        val dbFile = context.getDatabasePath(
            "assistant_sessions.db"
        )
        if (!dbFile.isFile) {
            0
        } else {
            val db = SQLiteDatabase.openDatabase(
                dbFile.path, null,
                SQLiteDatabase.OPEN_READONLY
            )
            try {
                db.rawQuery(
                    "SELECT COUNT(*) FROM messages", null
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getInt(0)
                    } else {
                        0
                    }
                }
            } finally {
                db.close()
            }
        }
    } catch (ignored: Throwable) {
        0
    }

    // --------------------------------------------------
    // Drive backup zip banana
    // --------------------------------------------------

    fun buildDriveBackupZip(
        context: Context,
        // Mirror default band: bulane wala upload
        // safal + poora backup pakka karke hi mirror
        // karega, warna adhuri/na-chadhi zip achhi
        // Downloads copy kuchal deti thi.
        mirror: Boolean = false
    ): File? =
        synchronized(sBuildLock) {
            buildDriveBackupZipLocked(context, mirror)
        }

    private fun buildDriveBackupZipLocked(
        context: Context,
        mirror: Boolean = false
    ): File? {
        lastDriveBuildProblem = null
        lastDriveBuildWarning = null
        // Aadha Drive-restore atka ho toh pehle purana
        // wapas; na ho paye toh mix haalat ka backup
        // bankar achhi cloud copy nahi kuchlega.
        if (!recoverInterruptedRestore(context)) {
            lastDriveBuildProblem =
                "pichla restore beech me ruka tha aur " +
                    "purana data poora wapas nahi ho " +
                    "paya — backup nahi bana"
            return null
        }
        var tmpFile: File? = null
        return try {
        val filesDir = context.filesDir
        val filesDirCanonical = filesDir.canonicalFile
        // §461: Drive backup symlink darwaze se
        // bahar likh sakta tha — workspace/backups
        // ya tmp naam link ho toh zip link ke paar
        // wali file kaat deta tha. BackupTools
        // wala checked-dir niyam yaha bhi: link
        // mile toh imaandar mana, purana achhuta.
        val workspaceDir = File(filesDir, "workspace")
        val backupsDir = File(workspaceDir, "backups")
        if (StoreGuard.isSymlink(workspaceDir) ||
            StoreGuard.isSymlink(backupsDir)
        ) {
            lastDriveBuildProblem =
                "backup ki jagah link hai, isliye " +
                    "backup nahi bana — purana cloud " +
                    "backup achhuta hai"
            return null
        }
        backupsDir.mkdirs()
        val expectedBackups = File(
            filesDirCanonical, "workspace/backups"
        ).path
        if (StoreGuard.isSymlink(workspaceDir) ||
            StoreGuard.isSymlink(backupsDir) ||
            !backupsDir.isDirectory ||
            backupsDir.canonicalPath != expectedBackups
        ) {
            lastDriveBuildProblem =
                "backup ki jagah sahi nahi hai, " +
                    "isliye backup nahi bana — purana " +
                    "cloud backup achhuta hai"
            return null
        }
        // §484: process-maut par bache purane tmp
        // orphan saaf karo (build taale ke andar
        // hai, dusra build chal nahi raha hoga).
        try {
            // §486: listFiles poora folder RAM me
            // laata tha — backups folder lakhon
            // fileon se bhara ho toh har snapshot par
            // wahi chaudi-directory jaal (§462 wala).
            // Streaming + scan seema; seema paar ka
            // orphan agli run me jaancha jayega.
            var scanned = 0
            java.nio.file.Files.newDirectoryStream(
                backupsDir.toPath()
            ).use { entries ->
                for (entry in entries) {
                    if (++scanned > 20_000) break
                    val f = entry.toFile()
                    // Sirf uniqueTmp wale naam (.tmp /
                    // -N.tmp) — .enrich.tmp dusre taale
                    // ke neeche chal raha ho sakta hai.
                    if (Regex(
                            "jenna-drive-backup\\.zip" +
                                "(-\\d+)?\\.tmp"
                        ).matches(f.name) &&
                        !StoreGuard.isSymlink(f)
                    ) {
                        f.delete()
                    }
                }
            }
        } catch (ignored: Throwable) {}
        val target = File(backupsDir, "jenna-drive-backup.zip")
        // Saare store-hisse ek hi pal ki tasveer me:
        // pehle saare taale (BackupTools wala pakka
        // kram) pakad kar har file ke bytes RAM me,
        // phir taale khol kar zip. Pehle har hissa
        // bina taale ke alag pal par padha jata tha —
        // beech ka badlav aadha-purana/aadha-naya
        // backup bana sakta tha, aur likhti file kati
        // bhi aa sakti thi. Tasveer seema se badi ho
        // toh snapshot null: phir har hissa apne
        // taale me seedha zip me jayega (hissa apne
        // andar sangat, hisso ke beech pal-mix reh
        // sakta hai — bade backup ki imaandar seema).
        // Chat bhi usi pal ki tasveer me hai, par
        // taalo ke andar sirf kachchi katarein RAM
        // me aati hain (ek hi SELECT — captureChat-
        // Snapshot dekho); scrub/JSON/timeline wala
        // lamba kaam taale khulne ke baad hota hai,
        // isliye chat ki likhai lambi der nahi
        // atkegi. Store-hisse taalo me band hain
        // aur chat ka pal usi khidki ke andar ka
        // hai, isliye dono ka pal ek hi hai. Safe
        // settings sasti hai, woh tasveer ke saath
        // hi band hai. Tasveer seema se badi nikle
        // toh chat kachchi katarein taalo ke bahar
        // aayengi (chat apne andar ek-pal ki phir
        // bhi hai, hisso ke beech pal-mix wali
        // bade backup ki imaandar seema waisi hi).
        var snapshot: DriveSnapshot? = null
        var rawChat: RawChat? = null
        var stats = BuildStats()
        try {
            withAllStoreLocks(context) {
                snapshot = captureSnapshotLocked(
                    context, filesDir, filesDirCanonical,
                    stats
                )
                rawChat = captureChatSnapshot(context)
            }
        } catch (ignored: SnapshotTooBig) {
            snapshot = null
            // Tasveer aadhi ginati seedhe raaste par
            // dohra na jude — taazi ginati.
            stats = BuildStats()
        }
        val chat = buildChatExport(
            rawChat ?: captureChatSnapshot(context)
        )
        if (chat.failed) {
            // Chat DB padhai beech me giri — adhura
            // capture achhe cloud backup ko kabhi
            // nahi kuchlega (kharab store wala hi
            // niyam). Seema-kataav alag hai: woh
            // chetaavni ke saath jata hai, kyunki
            // taaza baatcheet pehle aati hai.
            lastDriveBuildProblem =
                "chat padhi nahi gayi, isliye backup " +
                    "nahi bana — purana cloud backup " +
                    "achhuta hai"
            return null
        }
        if (utf8Bytes(chat.json) >
            MAX_CHAT_RESTORE_BYTES
        ) {
            // Apna backup khud restore na ho sake
            // toh woh achhi cloud copy ko kabhi
            // nahi kuchlega (byte-budget ke baad
            // yeh haal aana nahi chahiye; phir bhi
            // aakhri jaal).
            lastDriveBuildProblem =
                "chat backup restore seema se bada " +
                    "bana, isliye backup nahi bana — " +
                    "purana cloud backup achhuta hai"
            return null
        }
        val snap = snapshot
        // Kharab local store achhe cloud backup ko
        // kabhi nahi kuchlega: tasveer me aayi har
        // critical file jaancho; tasveer na bani ho
        // (bahut badi) toh live file uske taale me
        // padh kar jaancho. Kharab mile toh zip hi
        // nahi banti, wajah status me jayegi.
        val corruptRel = if (snap != null) {
            snap.entries.firstOrNull { (rel, bytes) ->
                rel in CRITICAL_STORE_RELS &&
                    !storeBytesUsable(rel, bytes)
            }?.first
        } else {
            CRITICAL_STORE_RELS.firstOrNull { rel ->
                val file = File(filesDir, rel)
                file.isFile && withStoreLock(context, rel) {
                    // §463: length jaanch ke baad
                    // readBytes() badhti file ko bina
                    // seema padhta tha; bandha reader hi.
                    val bytes = try {
                        if (file.length() > 4_000_000L) {
                            null
                        } else {
                            readFileBounded(
                                file, 4_000_000L
                            )
                        }
                    } catch (ignored: Throwable) {
                        null
                    }
                    bytes == null ||
                        !storeBytesUsable(rel, bytes)
                }
            }
        }
        if (corruptRel != null) {
            lastDriveBuildProblem =
                corruptRel + " file kharab hai, isliye " +
                    "backup nahi bana — purana cloud " +
                    "backup achhuta hai"
            return null
        }
        val seen = snap?.seen ?: HashSet()
        val visitedDirs = HashSet<String>()
        // Likhne se thik pehle dobara jaanch:
        // snapshot ke dauran jagah link ban gayi
        // ho toh zip link ke paar nahi jayega.
        if (StoreGuard.isSymlink(workspaceDir) ||
            StoreGuard.isSymlink(backupsDir)
        ) {
            lastDriveBuildProblem =
                "backup ki jagah link hai, isliye " +
                    "backup nahi bana — purana cloud " +
                    "backup achhuta hai"
            return null
        }
        // Tmp naam pakka khaali (uniqueTmp): pakke
        // naam par padi link/file kat-ti nahi.
        val tmp = WorkspaceFileLock.uniqueTmp(
            backupsDir, "jenna-drive-backup.zip"
        )?.also { tmpFile = it } ?: run {
            lastDriveBuildProblem =
                "backup ki asthayi jagah nahi mili, " +
                    "isliye backup nahi bana"
            return null
        }
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            val buffer = ByteArray(16 * 1024)
            if (snap != null) {
                for ((rel, bytes) in snap.entries) {
                    zip.putNextEntry(ZipEntry(rel))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            } else {
                for (item in SNAPSHOT_ITEMS) {
                    val root = File(filesDir, item)
                    if (!root.exists()) continue
                    withStoreLock(context, item) {
                        addTree(
                            zip, seen, root, item, buffer,
                            0, filesDirCanonical,
                            visitedDirs, stats
                        )
                    }
                }
            }
            val settingsBytes = snap?.settingsBytes
                ?: exportSafeSettingsJson(context)
            if (settingsBytes != null) {
                addBytesIfMissing(
                    zip, seen, "settings_safe.json",
                    settingsBytes
                )
            } else {
                // Khaali "{}" settings entry pehle
                // chup-chaap ban jati thi.
                stats.skipped++
            }
            val timelineBytes =
                chat.timeline.toByteArray(Charsets.UTF_8)
            if (timelineBytes.size >
                MAX_CHAT_RESTORE_BYTES
            ) {
                // Restore seema se badi timeline
                // entry chup-chaap nahi jayegi —
                // chhut ginati/chetaavni me dikhegi.
                stats.skipped++
            } else {
                addBytesIfMissing(
                    zip, seen,
                    "CHAT_TIMELINE_READABLE.txt",
                    timelineBytes
                )
            }
            addBytesIfMissing(
                zip, seen,
                "workspace/exports/sessions_full_backup.json",
                chat.json.toByteArray(Charsets.UTF_8)
            )
        }
        if (tmp.length() <= 30L) {
            tmp.delete()
            lastDriveBuildProblem =
                "backup zip khaali bani"
            return null
        }
        // §425: seema khuli (inflated) kul par hai,
        // band zip ke aakar par nahi. Text-heavy
        // backup 512MB se zyada khul kar bhi chhoti
        // zip ban sakta tha — woh chadh jata, achhi
        // cloud copy kuchal jati, aur restore use
        // mana kar deta. Ab khula kul gin kar roko.
        val inflatedTotal = try {
            var sum = 0L
            ZipFile(tmp).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val size = entries.nextElement().size
                    if (size < 0L) {
                        sum = MAX_RESTORE_TOTAL_BYTES + 1
                        break
                    }
                    sum += size
                    if (sum > MAX_RESTORE_TOTAL_BYTES) {
                        break
                    }
                }
            }
            sum
        } catch (ignored: Throwable) {
            MAX_RESTORE_TOTAL_BYTES + 1
        }
        if (tmp.length() > MAX_RESTORE_TOTAL_BYTES ||
            inflatedTotal > MAX_RESTORE_TOTAL_BYTES
        ) {
            // Restore ki kul seema se badi zip
            // kabhi restore hi nahi hogi — use
            // achhe cloud backup par chadhana
            // matlab backup kho dena. Purani zip
            // achhuti, wajah status me.
            tmp.delete()
            lastDriveBuildProblem =
                "backup bahut bada hai, isliye nahi " +
                    "bana — purana cloud backup " +
                    "achhuta hai"
            return null
        }
        // Pehle target mita kar rename karne se beech
        // me crash par purani achhi zip bhi jati thi —
        // rename seedha upar likhta hai, wahi pehle.
        // Target link ho toh sirf link hatao —
        // copyTo(overwrite) link ke paar likh
        // deta tha; delete link ko hi mitata hai.
        if (StoreGuard.isSymlink(target)) target.delete()
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        // Zip target ban gayi — aage throw ho toh
        // catch tmp naam par kuch na mitaye.
        tmpFile = null
        // Adhura sach status me: chat kataav +
        // chhuti file ginati. Rahasya chhut adhura
        // nahi hai, woh ginati me nahi aati.
        val warnings = ArrayList<String>()
        if (chat.truncated) {
            warnings.add(
                "chat ka kuch hissa seema ki wajah se " +
                    "backup me nahi aaya"
            )
        }
        if (stats.skipped > 0) {
            warnings.add(
                stats.skipped.toString() +
                    " file seema/padhai ki wajah se " +
                    "backup me nahi aayi"
            )
        }
        lastDriveBuildWarning = if (warnings.isEmpty()) {
            null
        } else {
            warnings.joinToString("; ")
        }
        if (mirror) mirrorLatestBackup(context, target)
        target
        } catch (ignored: Throwable) {
            // §484: zip likhte samay throw ho toh
            // aadhi tmp zip orphan reh jati thi;
            // 100 orphan par uniqueTmp hamesha null
            // dekar Drive backup hamesha ke liye band
            // kar deta tha. Fail par tmp mitao.
            try { tmpFile?.delete() } catch (e: Throwable) {}
            if (lastDriveBuildProblem == null) {
                lastDriveBuildProblem =
                    "local backup zip nahi ban payi"
            }
            null
        }
    }

    /** Downloads wali taaza copy — sirf pakki
     *  haalat par (§373). */
    internal fun mirrorLatestBackup(
        context: Context,
        zipFile: File
    ) {
        mirrorToDownloads(
            context, "Jenna-Latest-Backup.zip",
            "application/zip"
        ) { out ->
            zipFile.inputStream().buffered().use { input ->
                input.copyTo(out)
            }
        }
    }

    /** Tasveer seema paar — bulane wala dusra raasta
     *  lega, yeh galti nahi hai. */
    private class SnapshotTooBig : Exception()

    private class DriveSnapshot(
        val entries: List<Pair<String, ByteArray>>,
        val seen: HashSet<String>,
        val settingsBytes: ByteArray?
    )

    /**
     * Saare store-hisso ki ek-pal tasveer.
     * Bulane wala saare taale (withAllStoreLocks,
     * BackupTools wala pakka kram — workspace
     * checkpoint se pehle, patch/rollback ka bhi
     * yahi kram hai; baaki store ek dusre ke taale
     * ke andar kabhi nahi ghuste, isliye is kram se
     * deadlock ka raasta nahi banta) pakde hue hai
     * aur usi khidki me chat ki kachchi katarein
     * bhi leta hai, taaki chat ka pal bhi wahi ho.
     * Taale sirf bytes/katarein padhne tak band
     * hain; zip banana, chat scrub/JSON aur mirror
     * taalo ke bahar hai, isliye chat ki likhai
     * lambi der nahi atkegi. Kul bytes
     * [MAX_SNAPSHOT_BYTES] se zyada hon toh
     * [SnapshotTooBig] — bulane wala har hisse ko
     * uske apne taale me seedha zip me dalega.
     */
    private fun captureSnapshotLocked(
        context: Context,
        filesDir: File,
        filesDirCanonical: File,
        stats: BuildStats
    ): DriveSnapshot {
        val entries = ArrayList<Pair<String, ByteArray>>()
        val seen = HashSet<String>()
        val visitedDirs = HashSet<String>()
        var totalBytes = 0L
        for (item in SNAPSHOT_ITEMS) {
            val root = File(filesDir, item)
            if (!root.exists()) continue
            walkSnapshotTree(
                root, item, 0, filesDirCanonical,
                visitedDirs, seen, stats
            ) { rel, file ->
                // Seema pehle ghoshit aakar se,
                // phir asal padhai par bhi —
                // taale ke bahar wala likhne
                // wala (shell) file beech me
                // badha de toh bhi RAM seema
                // nahi tootegi.
                if (totalBytes + file.length() >
                    MAX_SNAPSHOT_BYTES
                ) {
                    throw SnapshotTooBig()
                }
                val bytes = readFileBounded(
                    file,
                    MAX_SNAPSHOT_BYTES - totalBytes
                )
                // Padhai fail = woh file chhuti,
                // tasveer baaki hisso ki phir
                // bhi ek-pal ki hai.
                if (bytes != null) {
                    totalBytes += bytes.size
                    entries.add(rel to bytes)
                } else {
                    stats.skipped++
                }
            }
        }
        return DriveSnapshot(
            entries, seen,
            exportSafeSettingsJson(context)
        )
    }

    /** File ke bytes. [maxBytes] se zyada hon toh
     *  [SnapshotTooBig] (aadhi file tasveer me
     *  nahi jayegi, bulane wala dusra raasta lega).
     *  Padhai fail ho toh null — woh file backup
     *  se chhutegi, pura backup nahi girega
     *  (addTree wala hi bartav, bas kati file
     *  zip me nahi ghusti). */
    private fun readFileBounded(
        file: File,
        maxBytes: Long
    ): ByteArray? = try {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        file.inputStream().buffered().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw SnapshotTooBig()
                }
                out.write(buffer, 0, read)
            }
        }
        out.toByteArray()
    } catch (tooBig: SnapshotTooBig) {
        throw tooBig
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Saare store-taale ek saath, BackupTools wala
     * pakka kram. Naya kram kabhi mat banao —
     * ulta kram hi deadlock banata hai.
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
                                                    WorkspaceFileLock
                                                        .lock
                                                ) {
                                                    Checkpoints
                                                        .locked {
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

    /**
     * Haath se bane backup zip ko pura karo: chat
     * export, timeline, safe settings aur yaad ki
     * asal filein na hon toh jodo, phir Download/
     * JennaBackups me mirror karo. BackupCreateTool
     * backup banne ke baad bulata hai (v174 andaaz).
     */
    fun enrichAndMirrorFromFile(
        file: File,
        // Adhura (seema-kata/khaali) backup local zip
        // me pura ho sakta hai, par Downloads/Drive
        // ki achhi copy use kuchalegi nahi.
        allowMirrorAndDrive: Boolean = true
    ): EnrichResult? =
        try {
            val app = getCurrentApplication()
            if (app == null) {
                null
            } else {
                enrichAndMirrorBackup(
                    app, file, allowMirrorAndDrive
                )
            }
        } catch (ignored: Throwable) {
            null
        }

    // Enrich ka apna taala (§376): tmp/.bak naam
    // pakke hain, isliye do enrich ek saath chal
    // padein toh ek dusre ki zip kuchal dete. Aaj
    // ekmatra bulane wala ShellBackupGate pakadta
    // hai, par taala yahi ka hai — bhavishya ka
    // bulane wala gate bhool bhi jaye toh surakshit.
    private val enrichLock = Any()

    fun enrichAndMirrorBackup(
        context: Context, zipFile: File,
        allowMirrorAndDrive: Boolean = true
    ): EnrichResult = synchronized(enrichLock) {
        enrichAndMirrorLocked(
            context, zipFile, allowMirrorAndDrive
        )
    }

    private fun enrichAndMirrorLocked(
        context: Context, zipFile: File,
        allowMirrorAndDrive: Boolean = true
    ): EnrichResult {
        if (!recoverInterruptedRestore(context)) {
            return EnrichResult(
                false, 0, 0, 0, false, false,
                false, false, null,
                "pichla restore beech me ruka tha, " +
                    "backup aage nahi bheja gaya"
            )
        }
        var secretRemoved = 0
        var skippedMemory = 0
        var settingsSkipped = false
        val tmpFile = File(
            zipFile.parentFile,
            zipFile.name + ".enrich.tmp"
        )
        try {
            // .bak recovery (§376): .bak sirf swap ke
            // beech banta hai aur safal swap par mit
            // jata hai — shuru me .bak pada ho matlab
            // pichli enrich swap ke beech mari thi.
            // Zip gayab ho toh .bak hi asal backup
            // hai, wapas rakho. Dono hon toh zip ki
            // poori jaanch (CRC samet): sahi ho toh
            // woh nayi zip hai, .bak purana — mitao;
            // kharab/aadhi ho toh .bak wapas. Pehle
            // agli enrich achhi .bak bina jaanche
            // mita deti thi aur backup gayab ho jata.
            val bakFile = File(
                zipFile.parentFile, zipFile.name + ".bak"
            )
            if (bakFile.isFile) {
                if (!zipFile.isFile) {
                    bakFile.renameTo(zipFile)
                } else if (zipReadable(zipFile)) {
                    bakFile.delete()
                } else {
                    zipFile.delete()
                    bakFile.renameTo(zipFile)
                }
            }
            if (!zipFile.isFile) {
                return EnrichResult(
                    false, 0, 0, 0, false, false,
                    false, false, null,
                    "backup file nahi mili"
                )
            }
            // Pehle zip me kya hai, bina kisi taale ke:
            // jo entry pehle se hai woh padhi hi nahi
            // jayegi (sirf ghayab entry jodna hai), isliye
            // taala sirf asal ghayab hisse par lagega aur
            // zip dobara banana (compression) hamesha
            // taalo ke bahar rahega.
            // §375: naam normalize karke ginno (./memory/
            // MEMORY.md wali purani entry taazi canonical
            // ko rok deti thi aur restore pehli purani
            // lagata tha), dohri entry pehchano, aur har
            // maujooda entry ka ANDAR bhi scan karo —
            // pehle sirf naam-jaanch thi, isliye staging
            // se hati rahasya-wali MEMORY.md enrich
            // wapas jod kar mirror/Drive bhej deta tha.
            val existing = HashSet<String>()
            val badContent = HashSet<String>()
            var capturedSettings: ByteArray? = null
            var hasSecretEntry = false
            var hasDuplicateEntry = false
            // §386: chhodi entry ka inflate bhi ginati me.
            val scanBudget = longArrayOf(0L)
            ZipInputStream(zipFile.inputStream().buffered())
                .use { zip ->
                    val scanBuf = ByteArray(256 * 1024)
                    var scanEntries = 0
                    var entry = zip.nextEntry
                    while (entry != null) {
                        // §479: enrich scan me ginati
                        // seema hi nahi thi — restore
                        // 5,000 se zyada leta hi nahi,
                        // isliye asal backup nahi tootega.
                        scanEntries++
                        if (scanEntries >
                            MAX_RESTORE_ENTRIES
                        ) {
                            throw IllegalStateException(
                                "backup bahut bada hai"
                            )
                        }
                        val norm = normalizeRelPath(entry.name)
                        if (norm == null || entry.isDirectory ||
                            !isRestorableBackupEntry(norm)
                        ) {
                            // Allowlist se bahar wali entry
                            // (shared_prefs/, databases/,
                            // ajnabi file) Downloads/Drive
                            // nahi jayegi — restore use
                            // lagata hi nahi. Folder-entry
                            // ginati me rahasya nahi hai,
                            // par zip dobara ban kar woh
                            // bhi hat jayegi.
                            hasSecretEntry = true
                            if (!entry.isDirectory) {
                                secretRemoved++
                            }
                            if (!drainZipEntry(
                                    zip, scanBudget
                                )
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                        } else if (!existing.add(norm)) {
                            hasDuplicateEntry = true
                            if (!drainZipEntry(
                                    zip, scanBudget
                                )
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                        } else {
                            var tail = ""
                            var total = 0L
                            var bad = false
                            // Band dabba entry andar se
                            // bhi jaanchegi — kachcha
                            // compressed scrub andar ki
                            // key nahi pakadta tha.
                            // Sirf dabba entry bytes me
                            // jamti hai, seema ke saath.
                            // Naam badla dabba (data.bin
                            // me zip/tar.gz) naam-jaanch
                            // se bach kar kachche scrub
                            // par nikal jata tha, isliye
                            // pehle 512 byte ke magic se
                            // bhi pehchano — walkSnapshot-
                            // Tree wala hi jaal (tar ka
                            // ustar 257 par hai aur pehla
                            // tukda chhota aa sakta hai,
                            // isliye 512 tak jamakar
                            // dekho). Pakka na ho tab tak
                            // sirf pehla hissa jamta hai;
                            // magic na mile toh buffer
                            // chhod do, badi entry RAM
                            // me nahi jamti.
                            var archiveDecided =
                                isArchiveName(norm)
                            var archiveBytes:
                                ByteArrayOutputStream? =
                                ByteArrayOutputStream()
                            // settings_safe sakht dobara
                            // chhanne ke liye bytes rakho
                            // (restore wali 256k seema).
                            val settingsCapture = if (
                                norm == "settings_safe.json"
                            ) {
                                ByteArrayOutputStream()
                            } else {
                                null
                            }
                            // Chat entry ki seema restore
                            // wali (128MB): pehle 64MB
                            // se badi asal chat "kharab"
                            // gin kar zip se hat jati
                            // thi, phir chat-bina zip
                            // Drive par poori copy
                            // kuchal deti thi. Scan
                            // tukdo me hai, RAM nahi
                            // badhti.
                            val scanCap = when {
                                norm == "workspace/exports/" +
                                    "sessions_full_backup" +
                                    ".json" ||
                                    norm ==
                                    "CHAT_TIMELINE_READABLE.txt" ->
                                    MAX_CHAT_RESTORE_BYTES
                                norm == "settings_safe.json" ->
                                    256L * 1024L
                                else -> 64L * 1024 * 1024
                            }
                            while (true) {
                                val read = zip.read(scanBuf)
                                if (read <= 0) break
                                total += read
                                scanBudget[0] = scanBudget[0] + read
                                if (scanBudget[0] >
                                    MAX_RESTORE_TOTAL_BYTES
                                ) {
                                    throw IllegalStateException(
                                        "backup bahut bada hai"
                                    )
                                }
                                if (total > scanCap) {
                                    bad = true
                                    break
                                }
                                settingsCapture?.write(
                                    scanBuf, 0, read
                                )
                                if (archiveBytes != null) {
                                    if (archiveDecided &&
                                        total >
                                        MAX_ARCHIVE_ENTRY_BYTES
                                    ) {
                                        // Jaanch-seema se
                                        // bada dabba:
                                        // surakshit maan
                                        // kar nahi jayega.
                                        bad = true
                                        break
                                    }
                                    archiveBytes.write(
                                        scanBuf, 0, read
                                    )
                                    if (!archiveDecided &&
                                        total >= 512
                                    ) {
                                        // Magic mila toh
                                        // naam jo bhi ho,
                                        // dabba hi hai —
                                        // aage seema ke
                                        // saath jamta
                                        // rahega aur andar
                                        // jaanch hogi.
                                        // Na mila toh aam
                                        // entry hai, buffer
                                        // chhod do. Yaha
                                        // total 512+256k
                                        // se upar ho hi
                                        // nahi sakta, isliye
                                        // seema-jaanch agle
                                        // tukde se kaafi hai.
                                        if (archiveMagic(
                                                archiveBytes
                                                    .toByteArray()
                                            ) != null
                                        ) {
                                            archiveDecided =
                                                true
                                        } else {
                                            archiveBytes = null
                                        }
                                    }
                                }
                                val chunk = tail + String(
                                    scanBuf, 0, read,
                                    Charsets.ISO_8859_1
                                )
                                val noNul =
                                    chunk.replace("\u0000", "")
                                if (scrubWithLabels(chunk) !=
                                        chunk ||
                                    (noNul.length !=
                                        chunk.length &&
                                        scrubWithLabels(noNul) !=
                                            noNul)
                                ) {
                                    bad = true
                                    break
                                }
                                tail = chunk.takeLast(8192)
                            }
                            // 512 se chhoti entry par
                            // faisla yahi hoga: poori
                            // entry buffer me hai, magic
                            // ho toh dabba jaanch chalegi,
                            // na ho toh aam entry hai.
                            if (!bad && !archiveDecided &&
                                archiveBytes != null &&
                                archiveMagic(
                                    archiveBytes.toByteArray()
                                ) == null
                            ) {
                                archiveBytes = null
                            }
                            if (!bad &&
                                archiveBytes != null &&
                                archiveScanResult(
                                    norm,
                                    archiveBytes
                                        .toByteArray()
                                ) != ARCHIVE_CLEAN
                            ) {
                                bad = true
                            }
                            if (!bad &&
                                settingsCapture != null
                            ) {
                                capturedSettings =
                                    settingsCapture
                                        .toByteArray()
                            }
                            if (bad) {
                                badContent.add(norm)
                                existing.remove(norm)
                                hasSecretEntry = true
                                secretRemoved++
                                // Bacha hissa ginati se
                                // khaali karo (§386).
                                if (!drainZipEntry(
                                        zip, scanBudget
                                    )
                                ) {
                                    throw IllegalStateException(
                                        "backup bahut bada hai"
                                    )
                                }
                            }
                        }
                        entry = zip.nextEntry
                    }
                }
            // Maujooda settings_safe sakht dobara
            // chhano: kuch gira toh saaf roop uski
            // jagah jayega; kharab ho toh entry gir
            // kar taazi safe settings banegi. Jaisi
            // hai waisi Downloads/Drive kabhi nahi.
            var settingsReplacement: ByteArray? = null
            if ("settings_safe.json" in existing) {
                val refiltered = capturedSettings
                    ?.let { refilterSafeSettingsJson(it) }
                if (refiltered == null ||
                    capturedSettings == null ||
                    !refiltered.contentEquals(
                        capturedSettings
                    )
                ) {
                    existing.remove("settings_safe.json")
                    badContent.add("settings_safe.json")
                    hasSecretEntry = true
                    if (refiltered != null) {
                        settingsReplacement = refiltered
                    } else {
                        secretRemoved++
                    }
                }
            }
            val wanted = linkedMapOf<String, ByteArray>()
            if (settingsReplacement != null) {
                wanted["settings_safe.json"] =
                    settingsReplacement
            }
            val needMemory =
                "memory/MEMORY.md" !in existing
            val needUser = "memory/USER.md" !in existing
            val needSettings =
                "settings_safe.json" !in existing &&
                    settingsReplacement == null
            var rawChat: RawChat? = null
            if (needMemory || needUser || needSettings) {
                // Yaad + safe settings ek hi pal ki
                // tasveer me, MemoryFiles wale taale me
                // — wahi taala jo appendNote/removeNote/
                // restore lete hain, isliye likhti yaad
                // kati ya aadhi-purani/aadhi-nayi nahi
                // aayegi. Sirf yahi ek store-taala hai
                // (withAllStoreLocks me bhi memory sabse
                // bahar hai aur captureSnapshotLocked settings
                // usi ke andar padhta hai); andar dusra
                // store-taala nahi liya jata, isliye
                // ulta-kram/deadlock ka raasta nahi
                // banta. Settings ka apna koi store-
                // taala hai hi nahi — prefs.all andar se
                // ek saath ki copy deta hai, aur yaha
                // woh yaad wale pal ke saath band hai.
                // Taale me sirf bytes snapshot aur chat
                // ki kachchi katarein hain; zip likhna/
                // scrub/mirror/Drive sab bahar hai.
                MemoryFiles(context).locked {
                    if (needMemory) {
                        val bytes = readMemoryFileBytes(
                            context, "MEMORY.md"
                        )
                        if (bytes != null) {
                            wanted["memory/MEMORY.md"] =
                                bytes
                        } else if (File(
                                context.filesDir,
                                "memory/MEMORY.md"
                            ).exists()
                        ) {
                            // File hai par padhi nahi
                            // gayi — chhut ginati me.
                            skippedMemory++
                        }
                    }
                    if (needUser) {
                        val bytes = readMemoryFileBytes(
                            context, "USER.md"
                        )
                        if (bytes != null) {
                            wanted["memory/USER.md"] =
                                bytes
                        } else if (File(
                                context.filesDir,
                                "memory/USER.md"
                            ).exists()
                        ) {
                            skippedMemory++
                        }
                    }
                    if (needSettings) {
                        val settings =
                            exportSafeSettingsJson(context)
                        if (settings != null) {
                            wanted["settings_safe.json"] =
                                settings
                        } else {
                            settingsSkipped = true
                        }
                    }
                    // Chat ki kachchi katarein bhi isi
                    // taale ke andar (buildDriveBackupZip
                    // wala hi bartav): ek hi SELECT ka
                    // ek-pal snapshot, pal yaad/settings
                    // wala hi. SessionStore ka WRITE_LOCK
                    // coroutine Mutex hai, sync raaste se
                    // lena atak ka khatra hai — uski
                    // zaroorat bhi nahi, SQLite ka ek
                    // statement khud ek-pal ki committed
                    // haalat deta hai. Taale me sirf
                    // katarein RAM me aati hain, scrub/
                    // JSON bahar hai, isliye yaad-likhai
                    // lambi der nahi atkegi.
                    rawChat = captureChatSnapshot(context)
                }
            }
            // Kuch ghayab hi na ho toh koi taala nahi
            // laga tha — chat katarein bina taale ke
            // (apne andar ek-pal ki phir bhi); zip ke
            // purane hisso ka pal usse mix reh sakta
            // hai, woh zip pehle ke pal ki hai hi.
            val chat = buildChatExport(
                rawChat ?: captureChatSnapshot(context)
            )
            if (chat.failed &&
                "workspace/exports/" +
                    "sessions_full_backup.json" !in existing
            ) {
                // Chat padhai giri aur zip me chat
                // pehle se hai bhi nahi — adhuri
                // chat jodkar mirror/Drive par
                // bhejna achhe cloud backup ko
                // kuchal deta. Zip jaisi hai waisi
                // local rahegi, aage nahi jayegi.
                return EnrichResult(
                    false, 0, secretRemoved,
                    skippedMemory,
                    false,
                    "settings_safe.json" in existing,
                    true, false, null,
                    "chat padhi nahi gayi, backup " +
                        "aage nahi bheja gaya"
                )
            }
            // lastDriveBuildWarning yaha NAHI lagta:
            // woh Drive build ki khabar hai, enrich
            // use badal kar manual/auto sync ke
            // status me galat "adhura" ghusa deta
            // tha. Kataav EnrichResult me jata hai
            // aur Drive upload rokne ke liye
            // syncBackupIfReady ko alag wajah se
            // milta hai (neeche).
            // Chat padhai giri ho (par zip me purani
            // chat pehle se hai) toh giri hui chat ke
            // hisse kahin nahi judenge aur chats
            // mirror bhi nahi hoga — pehle adhura
            // chat.json achhe Jenna-Chats-Latest.json
            // mirror ko kuchal deta tha.
            if (!chat.failed) {
                wanted["CHAT_TIMELINE_READABLE.txt"] =
                    chat.timeline.toByteArray(Charsets.UTF_8)
                wanted["workspace/exports/" +
                    "sessions_full_backup.json"] =
                    chat.json.toByteArray(Charsets.UTF_8)
            }
            // §375: judne wale bytes bhi scan — staging
            // se hati rahasya-wali yaad yahi se wapas
            // ghus jati thi. Mile toh entry chhodo,
            // ginati me dikhao, baaki backup jaye.
            // Chat ki seema restore wali (128MB):
            // pehle 64MB se badi chat yaha chup-chaap
            // gir jati thi aur chat-bina zip Drive
            // par poori copy kuchal deti thi. Chat
            // phir bhi gire toh chatDropped sach
            // bolega aur Drive upload rukega.
            var chatDropped = false
            val wantedClean = wanted.filter { (name, bytes) ->
                // §484: poori chat (128MB tak) ek String
                // + noNul copy + scrub copyein — peak
                // OOM cliff. Ab tukdo me scan (overlap
                // ke saath, hasLabeledSecretContent wala
                // hi pattern), natija wahi fail-closed.
                val sizeCap = if (
                    name == "workspace/exports/" +
                        "sessions_full_backup.json" ||
                    name == "CHAT_TIMELINE_READABLE.txt"
                ) {
                    MAX_CHAT_RESTORE_BYTES
                } else {
                    64L * 1024 * 1024
                }
                val bad = bytes.size > sizeCap ||
                    archiveScanResult(name, bytes) !=
                    ARCHIVE_CLEAN ||
                    hasSecretBytesChunked(bytes)
                if (bad) {
                    hasSecretEntry = true
                    secretRemoved++
                    if (name.startsWith("memory/")) {
                        skippedMemory++
                    }
                    if (name == "settings_safe.json") {
                        // Scan se kati settings bhi
                        // ginati me (§376) — pehle
                        // khabar se chup-chaap gayab.
                        settingsSkipped = true
                    }
                    if (name == "workspace/exports/" +
                        "sessions_full_backup.json"
                    ) {
                        chatDropped = true
                    }
                }
                !bad
            }
            val missing =
                wantedClean.filterKeys { it !in existing }
            // Rahasya entry ho toh kuch missing na ho
            // tab bhi zip dobara bane — pehle aisi zip
            // bina saaf hue mirror/Drive par chali
            // jati thi, .env samet.
            if (missing.isNotEmpty() || hasSecretEntry ||
                hasDuplicateEntry
            ) {
                val tmp = tmpFile
                var copiedTotal = 0L
                var overLimit = false
                ZipOutputStream(tmp.outputStream().buffered())
                    .use { out ->
                        val buffer = ByteArray(16 * 1024)
                        ZipInputStream(
                            zipFile.inputStream().buffered()
                        ).use { zip ->
                            val written = HashSet<String>()
                            var entry = zip.nextEntry
                            while (entry != null && !overLimit) {
                                // Rahasya-jaisi, andar-rahasya
                                // wali aur dohri entry hat
                                // jayegi; naam normalize
                                // hokar likha jayega (§375).
                                val norm =
                                    normalizeRelPath(entry.name)
                                if (norm == null ||
                                    entry.isDirectory ||
                                    !isRestorableBackupEntry(
                                        norm
                                    ) ||
                                    norm in badContent ||
                                    !written.add(norm)
                                ) {
                                    // §386: chhodi entry
                                    // ka inflate ginati me.
                                    val drainBudget =
                                        longArrayOf(copiedTotal)
                                    if (!drainZipEntry(
                                            zip, drainBudget
                                        )
                                    ) {
                                        overLimit = true
                                        break
                                    }
                                    copiedTotal = drainBudget[0]
                                    entry = zip.nextEntry
                                    continue
                                }
                                out.putNextEntry(ZipEntry(norm))
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    copiedTotal += read
                                    if (copiedTotal >
                                        MAX_RESTORE_TOTAL_BYTES
                                    ) {
                                        // Seema paar — aadhi
                                        // copy asal zip ko
                                        // nahi badlegi.
                                        overLimit = true
                                        break
                                    }
                                    out.write(buffer, 0, read)
                                }
                                out.closeEntry()
                                entry = zip.nextEntry
                            }
                        }
                        if (!overLimit) {
                            for ((name, bytes) in missing) {
                                // §425: judne wale hisse
                                // bhi kul seema me gine
                                // jayenge — pehle copy
                                // 512MB tak ja sakti thi
                                // aur chat/timeline uske
                                // upar bina ginati jud
                                // jata tha; zip restore
                                // hi nahi hoti thi.
                                copiedTotal += bytes.size
                                if (copiedTotal >
                                    MAX_RESTORE_TOTAL_BYTES
                                ) {
                                    overLimit = true
                                    break
                                }
                                out.putNextEntry(ZipEntry(name))
                                out.write(bytes)
                                out.closeEntry()
                            }
                        }
                    }
                if (overLimit) {
                    tmp.delete()
                    return EnrichResult(
                        false, 0, secretRemoved,
                        skippedMemory,
                        "workspace/exports/" +
                            "sessions_full_backup.json" in
                            existing,
                        "settings_safe.json" in existing,
                        chat.truncated, false, null,
                        "backup bahut bada hai, chat/" +
                            "settings nahi jud paye"
                    )
                }
                val bak = File(
                    zipFile.parentFile, zipFile.name + ".bak"
                )
                if (bak.exists()) bak.delete()
                var movedToBak = false
                if (zipFile.renameTo(bak).also {
                        movedToBak = it
                    } &&
                    (tmp.renameTo(zipFile) ||
                        // §375: rename fail ho toh copy
                        // fallback — pehle asal zip gayab
                        // aur sirf orphan .bak bachta tha.
                        try {
                            tmp.inputStream().buffered()
                                .use { input ->
                                    zipFile.outputStream()
                                        .buffered().use { out ->
                                            input.copyTo(out)
                                        }
                                }
                            zipFile.length() == tmp.length()
                        } catch (ignored: Throwable) {
                            false
                        })
                ) {
                    bak.delete()
                    tmp.delete()
                } else {
                    // Kuch atke toh asal zip waisa hi
                    // rakho — aur mirror/Drive par
                    // NAHI bhejo: rahasya entry usi
                    // purani zip me ho sakti hai.
                    // Sirf tab asal zip hatao jab woh
                    // isiliye .bak bani thi (§376):
                    // purani stale .bak padi ho aur
                    // rename fail hua ho toh pehle
                    // achhi zip mit kar purani wapas
                    // aa jati thi.
                    if (movedToBak && bak.exists()) {
                        zipFile.delete()
                        bak.renameTo(zipFile)
                    }
                    tmp.delete()
                    return EnrichResult(
                        false, 0, secretRemoved,
                        skippedMemory,
                        "workspace/exports/" +
                            "sessions_full_backup.json" in
                            existing,
                        "settings_safe.json" in existing,
                        chat.truncated, false, null,
                        "backup file badli nahi ja saki"
                    )
                }
            }
            // Adhura-pan pehle pakka karo, mirror
            // baad me: pehle Downloads mirror upload/
            // adhura-jaanch se pehle ho jata tha —
            // adhuri ya Drive par na chadhi zip achhi
            // mirror copy kuchal deti thi. Ab kram:
            // adhura-jaanch, Drive upload, phir mirror
            // sirf poori zip par aur upload safal ho
            // (ya Drive juda hi na ho — local backup
            // ka mirror wahi hai) tabhi. Adhuri zip
            // par dono mirror (zip + chats) rukenge.
            val chatRel = "workspace/exports/" +
                "sessions_full_backup.json"
            val chatInZip = chatRel in existing ||
                chatRel in missing
            val incompleteReasons = mutableListOf<String>()
            if (!allowMirrorAndDrive) {
                incompleteReasons.add(
                    "backup seema se kata/khaali hai"
                )
            }
            if (chat.truncated) {
                incompleteReasons.add(
                    "chat ka kuch hissa seema ki " +
                        "wajah se backup me nahi aaya"
                )
            }
            if (chat.failed) {
                incompleteReasons.add(
                    "chat padhi nahi gayi"
                )
            }
            if (chatDropped || !chatInZip) {
                incompleteReasons.add(
                    "chat backup me nahi judi"
                )
            }
            if (skippedMemory > 0) {
                incompleteReasons.add(
                    "yaad ka kuch hissa nahi juda"
                )
            }
            if (settingsSkipped) {
                incompleteReasons.add(
                    "settings nahi judi"
                )
            }
            if (badContent.any {
                    it != "CHAT_TIMELINE_READABLE.txt" &&
                        isAllowedTopItem(it) &&
                        it !in missing
                }
            ) {
                incompleteReasons.add(
                    "kuch filein kharab/rahasya ki " +
                        "wajah se hati"
                )
            }
            val driveOutcome = if (!allowMirrorAndDrive) {
                null
            } else {
                DriveSyncManager.syncBackupIfReady(
                    context, zipFile, chat.messageCount,
                    incompleteReasons
                        .joinToString("; ")
                        .ifBlank { null },
                    // §425: purani manual build ki
                    // warning enrich zip ko nahi
                    // rokegi — is zip ki haalat
                    // incompleteReasons hi hai.
                    useBuildWarning = false
                )
            }
            val driveNote = if (!allowMirrorAndDrive) {
                "adhura backup Download/Drive par " +
                    "nahi bheja gaya — purani achhi " +
                    "copy waisi hi hai"
            } else when (driveOutcome) {
                DriveSyncManager.SyncOutcome.UPLOADED ->
                    "Drive par bhi chadh gaya hai"
                DriveSyncManager.SyncOutcome
                    .SKIPPED_BLOCKED ->
                    "Drive juda hai par is baar wahan " +
                        "nahi chadha (restore-check/" +
                        "adhura backup/dusra sync) — " +
                        "Settings me Drive haal dekho"
                DriveSyncManager.SyncOutcome.FAILED ->
                    "Drive par is baar nahi chadha"
                DriveSyncManager.SyncOutcome
                    .SKIPPED_IDLE -> null
                null -> null
            }
            val canMirror = allowMirrorAndDrive &&
                incompleteReasons.isEmpty() &&
                (driveOutcome ==
                    DriveSyncManager.SyncOutcome.UPLOADED ||
                    driveOutcome ==
                    DriveSyncManager.SyncOutcome.SKIPPED_IDLE)
            val mirrorOk = canMirror &&
                mirrorToDownloads(
                    context, "Jenna-Latest-Backup.zip",
                    "application/zip"
                ) { out ->
                    zipFile.inputStream().buffered()
                        .use { input ->
                            input.copyTo(out)
                        }
                }
            if (canMirror && !chat.failed &&
                utf8Bytes(chat.json) <=
                MAX_CHAT_RESTORE_BYTES
            ) {
                // Restore seema se badi chat copy
                // achhi mirror copy ko nahi kuchlegi.
                mirrorToDownloads(
                    context, "Jenna-Chats-Latest.json",
                    "application/json"
                ) { out ->
                    out.write(
                        chat.json.toByteArray(Charsets.UTF_8)
                    )
                }
            }
            return EnrichResult(
                true,
                missing.size,
                if (hasSecretEntry) secretRemoved else 0,
                skippedMemory +
                    if (settingsSkipped) 1 else 0,
                // chatInZip asal haal (§376): pehle
                // hamesha true tha — scan se kati ya
                // giri chat par bhi "chat judi hai"
                // jhooth bolta tha.
                chatInZip,
                "settings_safe.json" in existing ||
                    "settings_safe.json" in missing,
                // Kataav tabhi khabar jab kata hua
                // chat asal me zip me gaya ho.
                chat.truncated &&
                    "workspace/exports/" +
                        "sessions_full_backup.json" in
                        missing,
                mirrorOk,
                driveNote,
                null
            )
        } catch (ignored: Throwable) {
            // Giri enrich orphan .enrich.tmp na
            // chhode (§376).
            try {
                tmpFile.delete()
            } catch (ignored2: Throwable) {
            }
            return EnrichResult(
                false, 0, secretRemoved,
                skippedMemory, false,
                false, false, false, null,
                "chat/settings jodne wala kadam fail hua"
            )
        }
    }

    /** Zip poori padh kar jaancho (CRC samet) —
     *  .bak recovery ke liye: aadhi copy wali zip
     *  yaha fail hogi, poori nayi zip pass. */
    private fun zipReadable(file: File): Boolean =
        try {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (entries.hasMoreElements()) {
                    zip.getInputStream(
                        entries.nextElement()
                    ).use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total >
                                MAX_RESTORE_TOTAL_BYTES
                            ) {
                                return false
                            }
                        }
                    }
                }
            }
            true
        } catch (ignored: Throwable) {
            false
        }

    /**
     * Enrich ke liye ek yaad-file ke bytes. Bulane
     * wala MemoryFiles taala pakde hai. Raasta pakka
     * wahi file hona chahiye: memory/MEMORY.md naam
     * ka symlink shared_prefs ki taraf ho toh pehle
     * readBytes use seedha zip me daal deta tha
     * (key samet) — naam-jaanch use pakadti hi nahi
     * thi (BackupTools shapeOk wala hi jaal).
     * Seema restore wali per-entry seema hai: usse
     * badi entry restore par poori zip gira deti,
     * isliye woh file yaha chhutegi, aadhi nahi
     * jayegi. Padhai fail ho toh bhi null — woh
     * entry chhutegi, pura enrich/mirror nahi
     * girega (tasveer wala hi bartav).
     */
    private fun readMemoryFileBytes(
        context: Context,
        name: String
    ): ByteArray? = try {
        val filesDir = context.filesDir.canonicalFile
        val expected = File(filesDir, "memory/$name")
        val canonical = expected.canonicalFile
        if (canonical.path != expected.path ||
            !canonical.isFile
        ) {
            null
        } else {
            readFileBounded(
                canonical, MAX_RESTORE_ENTRY_BYTES
            )
        }
    } catch (ignored: SnapshotTooBig) {
        null
    } catch (ignored: Throwable) {
        null
    }

    /** Tasveer-seema paar wala raasta: hissa apne
     *  taale me seedha zip me. Chalna wahi hai jo
     *  tasveer wala hai (walkSnapshotTree) — do
     *  alag chal kabhi alag niyam nahi banayengi. */
    private fun addTree(
        zip: ZipOutputStream,
        seen: MutableSet<String>,
        file: File,
        rel: String,
        buffer: ByteArray,
        depth: Int,
        filesDirCanonical: File,
        visitedDirs: MutableSet<String>,
        stats: BuildStats
    ) {
        walkSnapshotTree(
            file, rel, depth, filesDirCanonical,
            visitedDirs, seen, stats
        ) { entryRel, entryFile ->
            // Pehle bytes, phir entry: padhai beech
            // me fail ho toh kati entry zip me reh
            // jati thi aur backup "Synced" poora
            // lagta tha. Fail = file chhuti, ginati
            // me sach.
            // Kul seema: seedha-zip raasta pehle
            // bina kul seema ke tha (3000 x 16MB).
            // Seema paar wali file chhutegi,
            // ginati me ek hi baar sach aayega.
            if (stats.treeBytes + entryFile.length() >
                MAX_TREE_TOTAL_BYTES
            ) {
                if (!stats.totalLimitHit) {
                    stats.totalLimitHit = true
                    stats.skipped++
                }
                return@walkSnapshotTree
            }
            val bytes = try {
                readFileBounded(
                    entryFile, MAX_TREE_FILE_BYTES
                )
            } catch (ignored: SnapshotTooBig) {
                null
            }
            if (bytes == null) {
                stats.skipped++
            } else if (stats.treeBytes + bytes.size >
                MAX_TREE_TOTAL_BYTES
            ) {
                // Padhai ke beech file badh gayi —
                // asal aakar par bhi wahi seema.
                if (!stats.totalLimitHit) {
                    stats.totalLimitHit = true
                    stats.skipped++
                }
            } else {
                stats.treeBytes += bytes.size
                zip.putNextEntry(ZipEntry(entryRel))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /**
     * Backup me jane wali fileon ki ek hi chal:
     * symlink-jaal, backups/exports skip, rahasya
     * skip, aakar/gehrai/ginati seema — tasveer
     * (captureSnapshotLocked) aur seedha-zip (addTree)
     * dono isi se chalte hain. [onFile] har chuni
     * file par ek baar; uski galti usi file tak
     * rukti hai, siwaye [SnapshotTooBig] ke —
     * woh upar jayegi, warna tasveer chup-chaap
     * aadhi ban jati.
     */
    private fun walkSnapshotTree(
        file: File,
        rel: String,
        depth: Int,
        filesDirCanonical: File,
        visitedDirs: MutableSet<String>,
        seen: MutableSet<String>,
        stats: BuildStats,
        onFile: (String, File) -> Unit
    ) {
        try {
            if (depth > 8 || seen.size > MAX_TREE_FILES) {
                // Seema ek hi baar ginati me — har
                // bacha raasta alag chhut nahi hai.
                if (!stats.limitHit) {
                    stats.limitHit = true
                    stats.skipped++
                }
                return
            }
            // Link (symlink) ke paar ki file zip me nahi
            // jayegi — workspace ke andar masoom naam ka
            // link shared_prefs/databases ki taraf ho
            // sakta hai, naam-jaanch use nahi pakadti.
            // Asal (canonical) raasta filesDir ke andar
            // hona chahiye.
            val canonical = file.canonicalFile
            if (canonical.path != filesDirCanonical.path &&
                !canonical.path.startsWith(
                    filesDirCanonical.path + File.separator
                )
            ) {
                stats.secretSkipped++
                return
            }
            // Alias ke paar padhai nahi (§373):
            // workspace/x.txt -> ../cron/jobs.json
            // jaisa link filesDir ke ANDAR hi rehta
            // tha, isliye masoom rel se cron/settings
            // jaisi file zip me chali jati thi. Asal
            // raasta wahi hona chahiye jo rel bolta
            // hai — folder-alias bhi yahi rukta hai.
            val walkCanonicalRel = canonical.path
                .removePrefix(
                    filesDirCanonical.path +
                        File.separator
                ).replace(File.separatorChar, '/')
            if (walkCanonicalRel != rel) {
                stats.secretSkipped++
                return
            }
            if (file.isDirectory) {
                // backups/exports naam ka folder kahin
                // bhi mile, poora skip (v174 niyam) —
                // purani backup zip apne andar nahi
                // ghusegi.
                val dirName = rel.substringAfterLast('/')
                if (dirName == "backups" ||
                    dirName == "exports"
                ) {
                    return
                }
                // Ek asal folder ek hi baar: workspace
                // me apne hi parent ki taraf symlink
                // ho toh bina is jaanch ke har raasta
                // alag rel bankar depth 8 tak phailta
                // tha — khaali folderon wala loop seen
                // seema ko chhuta hi nahi tha aur
                // snapshot thread phans sakta tha.
                // Content pehli jagah se zip me aa hi
                // jata hai, dohra raasta bekaar hai.
                if (!visitedDirs.add(canonical.path)) {
                    return
                }
                if (++stats.dirs > MAX_TREE_DIRS) {
                    if (!stats.limitHit) {
                        stats.limitHit = true
                        stats.skipped++
                    }
                    return
                }
                // Chaudi directory jaal: listFiles()
                // poora array + sort, cap
                // (MAX_DIR_CHILDREN) sabse baad —
                // lakhon baccho wala folder cap se
                // pehle hi memory phula deta tha.
                // Ab stream ek-ek, sirf sabse chhote
                // MAX_DIR_CHILDREN naam heap me
                // (purana sorted-kram waisa hi),
                // scan bhi seema-band. Seema paar
                // baccha/scan ho toh adhura sach
                // ginati me aayega, chup kataav
                // nahi. Stream fail ho toh bahari
                // catch skipped gin lega — purane
                // listFiles-null wala hi bartav.
                val heap = java.util.PriorityQueue<File>(
                    compareByDescending<File> {
                        it.name
                    }
                )
                var scanned = 0
                var overflow = false
                java.nio.file.Files
                    .newDirectoryStream(file.toPath())
                    .use { entries ->
                        for (entryPath in entries) {
                            if (++scanned > 20_000) {
                                overflow = true
                                break
                            }
                            val child = entryPath.toFile()
                            if (heap.size <
                                MAX_DIR_CHILDREN
                            ) {
                                heap.add(child)
                            } else {
                                val worst = heap.peek()
                                if (worst != null &&
                                    child.name < worst.name
                                ) {
                                    heap.poll()
                                    heap.add(child)
                                }
                            }
                        }
                    }
                if ((overflow ||
                        scanned > MAX_DIR_CHILDREN) &&
                    !stats.limitHit
                ) {
                    stats.limitHit = true
                    stats.skipped++
                }
                val children = heap.sortedBy { it.name }
                for (child in children) {
                    // File-seema paar ho chuki ho toh
                    // baaki baccho par canonical/scan
                    // ka kharcha bekaar hai.
                    if (seen.size > MAX_TREE_FILES) break
                    walkSnapshotTree(
                        child, rel + "/" + child.name,
                        depth + 1, filesDirCanonical,
                        visitedDirs, seen, stats, onFile
                    )
                }
                return
            }
            if (!file.isFile) return
            if (isSecretRelPath(rel)) {
                stats.secretSkipped++
                return
            }
            // Masoom naam ka symlink asal me chaabi
            // wali file ki taraf ho toh asal raaste ka
            // naam bhi jaancho — sirf dikhai dene wala
            // naam dekhne se woh zip me ghus jati thi.
            val canonicalRel = canonical.path
                .removePrefix(
                    filesDirCanonical.path + File.separator
                ).replace(File.separatorChar, '/')
            if (isSecretRelPath(canonicalRel)) {
                stats.secretSkipped++
                return
            }
            // Andar rahasya-aakar (§371): masoom naam
            // wali file ke andar likhi key auto-snapshot
            // se Download/Drive nahi jayegi.
            // Aakar pehle (§386): 16MB se badi file
            // skipped (adhura) hai. Pehle secret-scan
            // pehle tha aur 64MB+ file ko woh hamesha
            // "secret" keh deta tha — file chup-chaap
            // gayab, status phir bhi poora lagta tha.
            if (file.length() > MAX_TREE_FILE_BYTES) {
                stats.skipped++
                return
            }
            // Band dabba (zip/tar.gz/apk aadi, naam
            // badla ho tab bhi magic se): andar ke
            // naam/content jaancho. Rahasya mile toh
            // rahasya-chhut; dabba khul hi na sake
            // (7z/rar/seema) toh aam chhut — woh
            // adhura-backup chetaavni me dikhegi aur
            // auto-upload rukega, chup-chaap
            // surakshit maan kar nahi jayega.
            val head = try {
                canonical.inputStream().use { input ->
                    val buf = ByteArray(512)
                    var done = 0
                    while (done < buf.size) {
                        val read = input.read(
                            buf, done, buf.size - done
                        )
                        if (read <= 0) break
                        done += read
                    }
                    buf.copyOf(done)
                }
            } catch (ignored: Throwable) {
                ByteArray(0)
            }
            if (isArchiveName(rel) ||
                archiveMagic(head) != null
            ) {
                // §463: likhi ja rahi archive length
                // jaanch ke baad readBytes() se bina
                // seema badh sakti thi (OOM/hang);
                // bandha reader, seema paar = unscannable.
                val archiveResult = try {
                    val bytes = readFileBounded(
                        canonical, MAX_TREE_FILE_BYTES
                    )
                    if (bytes == null) {
                        ARCHIVE_UNSCANNABLE
                    } else {
                        archiveScanResult(rel, bytes)
                    }
                } catch (ignored: Throwable) {
                    ARCHIVE_UNSCANNABLE
                }
                if (archiveResult == ARCHIVE_SECRET) {
                    stats.secretSkipped++
                    return
                }
                if (archiveResult != ARCHIVE_CLEAN) {
                    stats.skipped++
                    return
                }
            }
            if (hasSecretContent(canonical) ||
                hasLabeledSecretContent(canonical)
            ) {
                stats.secretSkipped++
                return
            }
            if (!seen.add(rel)) return
            onFile(rel, file)
        } catch (tooBig: SnapshotTooBig) {
            throw tooBig
        } catch (ignored: Throwable) {
            stats.skipped++
        }
    }

    private fun addBytesIfMissing(
        zip: ZipOutputStream,
        seen: MutableSet<String>,
        name: String,
        bytes: ByteArray
    ) {
        // Likhai fail chup-chaap nigalna kati/gayab
        // entry ko "poora backup" bana deta tha —
        // galti upar jayegi, build fail hoga, purana
        // cloud backup achhuta rahega.
        if (!seen.add(name)) return
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun isSecretRelPath(rel: String): Boolean {
        val lower = rel.lowercase()
        val name = lower.substringAfterLast('/')
        // "prod.env"/"config.env" bhi .env hi hai —
        // pehle sirf naam ".env" pakda jata tha.
        if (name.endsWith(".env") ||
            lower.contains("/.env")
        ) {
            return true
        }
        // §483: backup pratyay wali chaabi copy
        // (release.jks.bak) endsWith se nikal
        // jati thi — BackupTools wala hi jaal.
        if (Regex(
                "\\.(key|pem|p12|keystore|ppk|kdbx|" +
                    "jks|p8|pfx|cer|asc|gpg|age)" +
                    "(\\.(bak|old|orig|tmp|copy|save|swp)|~)?$"
            ).containsMatchIn(name)
        ) {
            return true
        }
        if (name in setOf(
                "auth.json", "key.json", "cookies.txt",
                "cookie.txt", "session.json", "pass.txt",
                "auth.txt", "login.json", "accounts.json"
            )
        ) {
            return true
        }
        // Auto-backup nishan backup me jayega hi nahi:
        // restore par woh dusre phone ki ghadi ka
        // samay laakar auto-backup band kar deta tha.
        if (name == ".last_auto_backup_ms") return true
        return listOf(
            "secret", "token", "password", "passwd",
            "credential", "api_key", "apikey", "api-key",
            "private_key", "private-key", "id_rsa",
            "id_ed25519", "id_ecdsa", "id_dsa",
            "keystore", "service-account",
            "service_account", "serviceaccount", "oauth",
            "auth.", "cookie", "session.", ".netrc",
            "passphrase", "passcode", "bearer", "authorization",
            "seed-phrase", "seed_phrase", "seedphrase",
            "seed phrase", "recovery-phrase",
            "recovery_phrase", "recoveryphrase",
            "mnemonic", ".gnupg", "wallet", "signing",
            "refresh_token", "refresh-token"
        ).any { it in lower } ||
            // Chhote naam shabd-seema par: "jwt.txt"/
            // "otp.txt"/"private.txt" rukein, par
            // "private-notes" jaisi aam file na ruke —
            // isliye pura naam (extension hata kar).
            name.substringBeforeLast('.') in setOf(
                "jwt", "otp", "private", "auth", "session",
                "pass", "pwd", "pin", "cvv"
            )
    }

    private fun isSecretKeyName(key: String): Boolean {
        val lower = key.lowercase()
        return listOf(
            "api_key", "token", "secret", "password",
            "passwd", "cipher", "_iv", "verify", "email"
        ).any { it in lower }
    }

    /** Drive/Downloads jaane wali zip ki entry wahi
     *  hogi jo restore lagata hai: allowlist +
     *  rahasya-naam nahi + blocked raasta nahi.
     *  Pehle enrich/restore-mirror sirf rahasya-naam
     *  dekhte the — shared_prefs/, databases/ ya koi
     *  bhi ajnabi entry masoom naam/content ke saath
     *  Downloads/Drive chali jati thi, restore use
     *  lagata bhi nahi tha. */
    private fun isRestorableBackupEntry(rel: String): Boolean =
        isAllowedTopItem(rel) && !isSecretRelPath(rel) &&
            !isBlockedRestoreRel(rel)

    // Naam-wala rahasya jo SecretGuard.scrub ke jaal
    // me nahi tha: pwd/pass/key/session_id/cookie
    // label ke saath aam mulya (pwd: hunter2) scrub
    // se bach kar backup/chat-export me chala jata
    // tha. Backup-bound har scan/export yahi chalega.
    private val LABELED_SECRET = Regex(
        "(?i)\\b(pwd|pass|key|session[ _-]?id|cookie)" +
            "[\"']?\\s*[:=]\\s*" +
            "(?:\"[^\"]*\"|'[^']*'|[^\\s\"',}]+)"
    )

    private fun scrubWithLabels(text: String): String =
        LABELED_SECRET.replace(SecretGuard.scrub(text)) {
            it.groupValues[1] + "=***"
        }

    private val TITLE_WHITESPACE = Regex("\\s+")

    /** Chat naam ka ek hi roop dedup ke liye:
     *  khaali jagah sikodo, kinare kaato, rahasya
     *  saaf karo, 200 seema. Export naam jaisa hai
     *  waisa (sirf scrub) bhejta hai, isliye import
     *  par DB ke maujood naam aur aaye naam dono
     *  isi se guzrenge — pehle import sikda-kata
     *  naam DB ke kachche naam se milata tha aur
     *  ajeeb naam (zyada jagah/lamba/rahasya wala)
     *  har restore par dohra session banata tha. */
    private fun normalizeChatTitle(title: String): String =
        BoundedRead.takeSafe(
            scrubWithLabels(
                title.replace(TITLE_WHITESPACE, " ").trim()
            ), 200
        )

    /** File me naam-wala rahasya (pwd/pass/key/
     *  session_id/cookie label) — hasSecretContent
     *  sirf scrub chalata hai, woh in label ko nahi
     *  pakadta tha, isliye workspace file Drive zip
     *  me chali jati thi. Tukdo me, overlap ke saath. */
    private fun hasLabeledSecretContent(file: File): Boolean =
        try {
            var found = false
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(256 * 1024)
                var tail = ""
                while (!found) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val chunk = tail + String(
                        buffer, 0, read,
                        Charsets.ISO_8859_1
                    )
                    val noNul = chunk.replace("\u0000", "")
                    if (LABELED_SECRET.containsMatchIn(chunk) ||
                        (noNul.length != chunk.length &&
                            LABELED_SECRET
                                .containsMatchIn(noNul))
                    ) {
                        found = true
                    }
                    tail = chunk.takeLast(8192)
                }
            }
            found
        } catch (ignored: Throwable) {
            true
        }

    /** §484: bytes me rahasya hai ya nahi — tukdo
     *  me (256KB + 8192 overlap), poori String copy
     *  kabhi nahi. scrub badle toh rahasya maano;
     *  NUL-hataya roop bhi jaancho (UTF-16 chhupa
     *  rahasya). Galti par true (fail-closed). */
    private fun hasSecretBytesChunked(
        bytes: ByteArray
    ): Boolean = try {
        var found = false
        var tail = ""
        var offset = 0
        while (!found && offset < bytes.size) {
            val len = minOf(256 * 1024, bytes.size - offset)
            val chunk = tail + String(
                bytes, offset, len, Charsets.ISO_8859_1
            )
            val noNul = chunk.replace("\u0000", "")
            if (scrubWithLabels(chunk) != chunk ||
                (noNul.length != chunk.length &&
                    scrubWithLabels(noNul) != noNul)
            ) {
                found = true
            }
            tail = chunk.takeLast(8192)
            offset += len
        }
        found
    } catch (ignored: Throwable) {
        true
    }

    /** settings_safe.json sakht dobara chhano: sirf
     *  allowlist key, rahasya-naam kabhi nahi, type/
     *  mulya wahi jaanch jo export/restore lagate
     *  hain. Kharab JSON/prefs na ho toh null —
     *  bulane wala entry gira kar taazi banayega ya
     *  mirror se hatayega. Pehle maujooda entry jaisi
     *  thi waisi Downloads/Drive chali jati thi,
     *  usme api_key wali key ho tab bhi (scrub aam
     *  mulya par rukta nahi tha). */
    private fun refilterSafeSettingsJson(
        bytes: ByteArray
    ): ByteArray? = try {
        val root = JSONObject(
            String(bytes, Charsets.UTF_8)
        )
        val prefJson = root.optJSONObject("prefs")
            ?: throw IllegalStateException("prefs nahi")
        val out = JSONObject()
        out.put("schema", "jenna-safe-settings-v1")
        val exportedAt = root.optLong("exportedAt", 0L)
        out.put(
            "exportedAt",
            if (exportedAt > 0L) {
                exportedAt
            } else {
                System.currentTimeMillis()
            }
        )
        val cleanPrefs = JSONObject()
        var dropped = 0
        val keys = prefJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val allowed = key in SAFE_PREF_KEYS ||
                key.startsWith("power_on_")
            if (!allowed || isSecretKeyName(key)) {
                dropped++
                continue
            }
            val value = prefJson.opt(key)
            if (!isSafePrefValue(key, value)) {
                dropped++
                continue
            }
            when (value) {
                is String, is Boolean, is Number ->
                    cleanPrefs.put(key, value)
                else -> dropped++
            }
        }
        // Kuch gira hi nahi toh asal bytes waisi hi —
        // har baar bekaar zip dobara nahi banegi.
        if (dropped == 0) {
            bytes
        } else {
            out.put("prefs", cleanPrefs)
            out.toString(2).toByteArray(Charsets.UTF_8)
        }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Safe key ki value ka type wahi ho jo
     * SettingsStore padhta hai: power_on_/Boolean key
     * sirf Boolean, voice_speed sirf number, baaki
     * sirf String. URL wali key me userinfo
     * (user:pass@host) ya query me key/token ho toh
     * woh value backup/restore dono se rukegi.
     */
    private fun isSafePrefValue(
        key: String,
        value: Any?
    ): Boolean {
        val typeOk = when {
            key.startsWith("power_on_") ||
                key in BOOLEAN_PREF_KEYS -> value is Boolean
            key == "voice_speed" -> value is Number
            else -> value is String
        }
        if (!typeOk) return false
        // Power switch sirf jaane-pehchane naam ka:
        // ajnabi power_on_ key restore se prefs me
        // bekaar entry aur anumati dabbe me nayi
        // line (naam me line-break) bana sakti thi,
        // jabki asal switch aath hi hain.
        if (key.startsWith("power_on_") &&
            key.removePrefix("power_on_") !in setOf(
                "file", "web", "memory", "cron",
                "photo", "voice", "terminal", "skills"
            )
        ) {
            return false
        }
        // Raftaar setter 0.5..1.5 me bandhta hai —
        // restore 100/Infinity lagakar purana chunav
        // mita deta tha (reader use 1.5/1.0 padhta).
        if (key == "voice_speed" && value is Number) {
            val speed = value.toDouble()
            if (speed.isNaN() || speed.isInfinite() ||
                speed < 0.5 || speed > 1.5
            ) {
                return false
            }
        }
        if (value is String) {
            // Restore SettingsStore setters ko bypass
            // karta hai — unke niyam yahi lagao: khaali
            // provider/model purana kabhi nahi mitayega
            // ("khaali save" wala pakka niyam), aur
            // lambai seema wahi jo setter rakhta hai.
            // (aux/image jaisi khaali = band wali key
            // khaali reh sakti hain.)
            if (key in setOf(
                    "provider_url", "provider_kind", "model"
                ) && value.isBlank()
            ) {
                return false
            }
            // Har key ki seema uske setter wali hi —
            // pehle theme/mood/skin/model aadi restore
            // se 32768 tak aakar purana chunav mita
            // dete the, jabki setter seema paar par
            // purana rakhta hai (§439-442 niyam).
            val cap = when (key) {
                "provider_url" -> 2048
                "bridge_repo", "model", "aux_model",
                "image_model", "transcription_model",
                "video_model" -> 256
                "persona_instruction" -> 2000
                "moa_models" -> 1024
                "feed_topics" -> 160
                "skin_id", "wake_phrase" -> 64
                "provider_kind", "jenna_theme",
                "jenna_mood", "avatar_look",
                "voice_style" -> 32
                // Feed dil: likhai 200 kunji x 600
                // akshar tak ja sakti hai (JSON escape
                // samet aur bhi) — 32768 wali aam seema
                // asal badi suchi ko backup se chup-
                // chaap gira deti thi. Library Space
                // 50 x (40 naam + rang) seema me hai.
                "feed_likes" -> 730_000
                "library_spaces" -> 16_384
                else -> 32768
            }
            if (value.length > cap) return false
            // Setter har value trim karke rakhta hai;
            // restore bina-trim value lagakar model/
            // pata kharab kar deta tha. Model par
            // chipke quote wala saaf roop bhi wahi
            // jo setter rakhta hai.
            if (value != value.trim()) return false
            if (key == "model" &&
                value != com.radhe.assistant.providers
                    .cleanModelName(value)
            ) {
                return false
            }
            // Ginati/aakar wale setter-niyam restore
            // par bhi: MoA 4 se zyada par reader 5va+
            // chup-chaap girata tha, feed vishay 2 se
            // zyada ya 2..60 se bahar engine girata
            // tha — restore wahi kataav wapas lata tha
            // jo §441 me setter par band hua tha.
            if (key == "moa_models" &&
                value.split(',').map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct().size > 4
            ) {
                return false
            }
            if (key == "feed_topics") {
                val topics = value.split(',')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                if (topics.distinctBy { it.lowercase() }
                        .size > 2 ||
                    topics.any { it.length !in 2..60 }
                ) {
                    return false
                }
            }
            // Ajnabi andaaz/look restore purana chunav
            // mitakar default par gira deta tha —
            // setter ajnabi naam leta hi nahi.
            if (key == "avatar_look" && value !in setOf(
                    "classic", "pink", "cool", "warm"
                )
            ) {
                return false
            }
            if (key == "voice_style" && value !in setOf(
                    "warm", "bright", "calm"
                )
            ) {
                return false
            }
            // JSON suchi ka aakar likhai wala hi:
            // kharab/ajnabi aakar restore achhi suchi
            // kuchal deta tha aur reader use khaali
            // padhta tha (dil/Space chup-chaap gayab).
            if (key == "feed_likes" ||
                key == "library_spaces"
            ) {
                val arr = try {
                    JSONArray(value)
                } catch (ignored: Throwable) {
                    return false
                }
                if (key == "feed_likes") {
                    if (arr.length() > 200) return false
                    val seen = HashSet<String>()
                    for (i in 0 until arr.length()) {
                        val item = arr.opt(i) as? String
                            ?: return false
                        if (item.isBlank() ||
                            item != item.trim() ||
                            item.length > 600 ||
                            !seen.add(item)
                        ) {
                            return false
                        }
                    }
                } else {
                    if (arr.length() > 50) return false
                    val seen = HashSet<String>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i)
                            ?: return false
                        val name = obj.optString("name")
                        val colour = obj.optString("colour")
                        if (name.isBlank() ||
                            name != name.trim() ||
                            name.length > 40 ||
                            colour !in setOf(
                                "", "pvblue", "pvgreen",
                                "pvwarm", "pvpurple"
                            ) ||
                            !seen.add(name.lowercase())
                        ) {
                            return false
                        }
                    }
                }
            }
            // Sirf URL wali key nahi: persona/feed
            // jaisi khuli likhai me chipki key bhi
            // backup (Drive + Downloads) me seedhi
            // chali jati thi. Scrub kuch badle toh
            // value me rahasya hai — poori value
            // rukegi, aadhi saaf karke nahi jayegi.
            // URL jaal har string par (bridge_repo
            // jaisi jagah token wala pata ho sakta hai).
            if (scrubWithLabels(value) != value ||
                urlHasSecret(value)
            ) {
                return false
            }
        }
        return true
    }

    private fun urlHasSecret(value: String): Boolean {
        val schemeEnd = value.indexOf("://")
        if (schemeEnd >= 0) {
            val authority = value.substring(schemeEnd + 3)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
            if ('@' in authority) return true
        }
        // Query/fragment ke param NAAM jaancho, kachcha
        // substring nahi: pehle "?key=" (Gemini roop),
        // sig/signature/code/session/pwd/pass chhoot
        // jate the, aur "monkey=" jaisa naam galti se
        // ruk sakta tha. Naam percent-decode karke
        // chhota roop me milao.
        val secretParams = setOf(
            "api_key", "apikey", "api-key", "key",
            "access_token", "token", "secret",
            "password", "passwd", "pwd", "pass",
            "auth", "sig", "signature", "code",
            "session", "sid", "jwt", "csrf",
            "credential", "credentials", "otp", "pin",
            "x-amz-signature", "x-goog-signature",
            "awsaccesskeyid", "hmac", "private_key"
        )
        val tail = value.substringAfter('?', "")
            .ifEmpty { value.substringAfter('#', "") }
        if (tail.isEmpty()) return false
        val params = tail.substringBefore('#')
            .split('&', ';')
        for (param in params) {
            val rawName = param.substringBefore('=')
                .trim().lowercase()
            if (rawName.isEmpty()) continue
            val name = try {
                java.net.URLDecoder.decode(
                    rawName, "UTF-8"
                )
            } catch (ignored: Throwable) {
                rawName
            }
            if (name in secretParams) return true
        }
        // Fragment me seedha "#access_token=..." roop
        // query ke baad bhi aa sakta hai.
        val fragment = value.substringAfter('#', "")
        if (fragment.isNotEmpty() && fragment != tail) {
            for (param in fragment.split('&', ';')) {
                val name = param.substringBefore('=')
                    .trim().lowercase()
                if (name in secretParams) return true
            }
        }
        return false
    }

    // --------------------------------------------------
    // Safe settings (allowlist, key/token kabhi nahi)
    // --------------------------------------------------

    private fun exportSafeSettingsJson(
        context: Context
    ): ByteArray? = try {
        val prefs = context.applicationContext
            .getSharedPreferences(
                "assistant_settings", Context.MODE_PRIVATE
            )
        val out = JSONObject()
        out.put("schema", "jenna-safe-settings-v1")
        out.put("exportedAt", System.currentTimeMillis())
        val prefJson = JSONObject()
        for ((key, value) in prefs.all) {
            val allowed = key in SAFE_PREF_KEYS ||
                key.startsWith("power_on_")
            if (!allowed || isSecretKeyName(key)) continue
            // Galat type ki value (purana restore) aage
            // nahi badhegi, URL me chhupi key bhi nahi.
            if (!isSafePrefValue(key, value)) continue
            when (value) {
                is String, is Boolean, is Float ->
                    prefJson.put(key, value)
                else -> Unit
            }
        }
        out.put("prefs", prefJson)
        out.toString(2).toByteArray(Charsets.UTF_8)
    } catch (ignored: Throwable) {
        // Khaali "{}" entry settings-backup ka
        // jhooth tha — null, bulane wala ginati/
        // khabar me sach bolega.
        null
    }

    private fun applySafeSettingsJson(
        context: Context,
        text: String
    ): Boolean {
        return try {
        val root = JSONObject(text)
        val prefJson = root.optJSONObject("prefs")
            ?: return false
        val prefs = context.applicationContext
            .getSharedPreferences(
                "assistant_settings", Context.MODE_PRIVATE
            )
        val editor = prefs.edit()
        val keys = prefJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val allowed = key in SAFE_PREF_KEYS ||
                key.startsWith("power_on_")
            if (!allowed || isSecretKeyName(key)) continue
            // Type wahi lagega jo SettingsStore padhta
            // hai — {"model":123} jaisi value lag jaye
            // toh getString ClassCastException dega.
            val value = prefJson.opt(key)
            if (!isSafePrefValue(key, value)) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Number -> editor.putFloat(
                    key, value.toFloat()
                )
                else -> Unit
            }
        }
        editor.commit()
        } catch (ignored: Throwable) {
            false
        }
    }

    // --------------------------------------------------
    // Chat export / import (session DB)
    // --------------------------------------------------

    /**
     * Chat ki kachchi katarein ek hi SELECT se —
     * ek-pal snapshot. Pehle sessions ki query aur
     * har session ki alag messages query thi: har
     * query apne pal ki committed haalat deti thi,
     * isliye beech me aaya/mita message aadha-
     * purana/aadha-naya export bana sakta tha, aur
     * poora scrub/JSON bhi khule cursor ke saath
     * chalta tha. Ek statement SQLite me khud
     * ek-pal ki haalat deta hai (WAL me likhne
     * wala rukta hi nahi; rollback journal me
     * SHARED taala sirf katarein RAM me aane tak
     * rehta hai — pehle woh poore scrub/JSON tak
     * rehta tha). Android ka beginTransaction
     * EXCLUSIVE/IMMEDIATE leta hai, woh likhne
     * wale ko jaan-bujh kar rokta — isliye woh
     * raasta nahi liya; ek statement hi kaafi hai.
     * Bulane wala store-taale pakde ho toh chat ka
     * pal unhi hisso wala hota hai; taale yaha
     * nahi liye jate, isliye taala-kram ulta
     * hone ka raasta nahi banta (kram hamesha
     * store-taala pehle, DB padhai baad me).
     *
     * Seema: kachche akshar kul
     * [MAX_EXPORT_TOTAL_CHARS] tak RAM me aate
     * hain, paar par yahi ruk kar truncated sach
     * bolta hai. Content kata karke nahi rakha
     * jata — scrub se pehle kaatne se lamba
     * rahasya-mulya (quote wala password aadi)
     * aadha scrub hokar leak ho sakta tha; poora
     * content aata hai, scrub/truncate bahar
     * hota hai. Hadd-bade message (32k se upar)
     * bahut saare hon toh export pehle se kuch
     * pehle ruk sakta hai — truncated nishan
     * imaandar rehta hai, aam chat par farak nahi.
     * Padhai beech me gire toh chalti session
     * chhut-ti hai (purana bartav), pehle ki
     * sessionein rehti hain, truncated sach.
     */
    private fun captureChatSnapshot(
        context: Context
    ): RawChat {
        val sessions = ArrayList<RawChatSession>()
        var truncated = false
        var failed = false
        var totalChars = 0L
        var current: RawChatSession? = null
        try {
            val dbFile = context.getDatabasePath(
                "assistant_sessions.db"
            )
            if (dbFile.isFile) {
                val db = SQLiteDatabase.openDatabase(
                    dbFile.path, null,
                    SQLiteDatabase.OPEN_READONLY
                )
                try {
                    db.rawQuery(
                        "SELECT s.id, s.title, " +
                            "s.createdAt, s.updatedAt, " +
                            "m.id, m.role, m.content, " +
                            "m.createdAt FROM sessions s " +
                            "LEFT JOIN messages m " +
                            "ON m.sessionId = s.id " +
                            // Taaza baatcheet pehle:
                            // seema par kataav ho toh
                            // purani chhute, chalti/
                            // nayi nahi. Pehle id ASC
                            // tha — kataav hamesha
                            // sabse nayi chat kha
                            // jata tha. Session ke
                            // andar message kram
                            // purana-se-naya hi hai
                            // (restore ka prefix
                            // milan usi par hai).
                            "ORDER BY s.updatedAt DESC, " +
                            "s.id DESC, m.id ASC",
                        null
                    ).use { cursor ->
                        var stop = false
                        while (!stop && cursor.moveToNext()) {
                            val id = cursor.getLong(0)
                            if (current?.id != id) {
                                current?.let {
                                    sessions.add(it)
                                }
                                val title =
                                    cursor.getString(1) ?: ""
                                totalChars += title.length
                                if (totalChars >
                                    MAX_EXPORT_TOTAL_CHARS
                                ) {
                                    // Seema paar: yeh
                                    // session nahi
                                    // aayegi, pehle ki
                                    // rehengi.
                                    truncated = true
                                    current = null
                                    break
                                }
                                current = RawChatSession(
                                    id, title,
                                    cursor.getLong(2),
                                    cursor.getLong(3)
                                )
                            }
                            val session = current ?: break
                            // LEFT JOIN ki khaali kataar:
                            // session hai, message nahi.
                            if (cursor.isNull(4)) continue
                            val role =
                                cursor.getString(5) ?: "user"
                            val content =
                                cursor.getString(6) ?: ""
                            if (totalChars + role.length +
                                content.length >
                                MAX_EXPORT_TOTAL_CHARS
                            ) {
                                // Chalti session jitni
                                // aayi utni rahegi
                                // (purana stopExport
                                // wala hi bartav).
                                truncated = true
                                stop = true
                                break
                            }
                            totalChars +=
                                role.length + content.length
                            session.messages.add(
                                RawChatMessage(
                                    role, content,
                                    cursor.getLong(7)
                                )
                            )
                        }
                        current?.let { sessions.add(it) }
                    }
                } finally {
                    db.close()
                }
            }
        } catch (ignored: Throwable) {
            // Beech me DB fail ho toh aadha export
            // poora bankar nahi jayega — flag sach
            // bolega, aur chalti (aadhi) session
            // nahi jayegi (purana bartav). Yeh
            // seema-kataav nahi, asal nakami hai:
            // failed alag se, taaki bulane wala
            // adhure capture se achha cloud
            // backup na kuchle.
            truncated = true
            failed = true
        }
        // Chunav taaza-pehle hua, par export ka
        // kram purana-se-naya hi rakho: timeline
        // padhne me sahi lage aur restore ka
        // "aakhri jodi session chalu bane" wala
        // niyam taaza par hi lage.
        sessions.reverse()
        return RawChat(sessions, truncated, failed)
    }

    /** Text JSON string bankar kitne byte lega —
     *  upar ka andaaz: UTF-8 lambai + escape
     *  (quote/backslash 2, control 6). Surrogate
     *  jodi 4 byte. */
    private fun estimatedJsonBytes(text: String): Long {
        var bytes = 2L
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == '"' || ch == '\\' -> bytes += 2
                ch.code < 0x20 -> bytes += 6
                ch.code < 0x80 -> bytes += 1
                ch.code < 0x800 -> bytes += 2
                ch.isHighSurrogate() &&
                    index + 1 < text.length &&
                    text[index + 1].isLowSurrogate() -> {
                    bytes += 4
                    index++
                }
                else -> bytes += 3
            }
            index++
        }
        return bytes
    }

    /** Text UTF-8 me asal kitne byte hai (bina
     *  nayi copy banaye). */
    private fun utf8Bytes(text: String): Long {
        var bytes = 0L
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch.code < 0x80 -> bytes += 1
                ch.code < 0x800 -> bytes += 2
                ch.isHighSurrogate() &&
                    index + 1 < text.length &&
                    text[index + 1].isLowSurrogate() -> {
                    bytes += 4
                    index++
                }
                else -> bytes += 3
            }
            index++
        }
        return bytes
    }

    /**
     * Kachchi katarein se export banao — scrub,
     * truncate, JSON, timeline. Yeh lamba kaam
     * hamesha taalo/cursor ke bahar chalta hai.
     * Naam/content me chipki key backup zip
     * (Drive + Download mirror) me nahi jayegi —
     * SessionStore export wala hi jaal.
     */
    private fun buildChatExport(
        raw: RawChat
    ): ChatExport {
        // §489: pehle JSONObject/JSONArray ka poora
        // ped banta tha, phir root.toString(2) usi
        // ke saath dusri poori copy — 64M akshar
        // chat par raw + ped + JSON string +
        // timeline ek saath RAM peak banate the.
        // Ab JSON seedha StringBuilder me likhta
        // hai (escape JSONObject.quote se waisa
        // hi), ped wali copy gayab. Ginati wale
        // field sessions ke baad aate hain — JSON
        // me kram ka matlab nahi, import JSONObject
        // se padhta hai; "exportTruncated": true
        // wala roop waisa hi rakha hai.
        val json = StringBuilder(1 shl 20)
        val timeline = StringBuilder(1 shl 20)
        var messageCount = 0
        var sessionCount = 0
        var truncated = raw.truncated
        var totalChars = 0
        var totalJsonBytes = 0L
        var stopExport = false
        val stamp = SimpleDateFormat(
            "yyyy-MM-dd HH:mm", Locale.US
        )
        json.append("{\n  \"format\": ")
            .append(
                JSONObject.quote(
                    "original-assistant-chat-v1"
                )
            )
            .append(",\n  \"exportedAt\": ")
            .append(System.currentTimeMillis())
            .append(",\n  \"sessions\": [")
        for (session in raw.sessions) {
            if (stopExport) break
            val title = scrubWithLabels(session.title)
            val sessionBytes =
                estimatedJsonBytes(title) + 256L
            if (totalJsonBytes + sessionBytes >
                MAX_EXPORT_JSON_BYTES
            ) {
                truncated = true
                break
            }
            totalJsonBytes += sessionBytes
            if (sessionCount > 0) json.append(',')
            sessionCount++
            json.append("\n    {\n      \"id\": ")
                .append(session.id)
                .append(",\n      \"title\": ")
                .append(JSONObject.quote(title))
                .append(",\n      \"createdAt\": ")
                .append(session.createdAt)
                .append(",\n      \"updatedAt\": ")
                .append(session.updatedAt)
                .append(",\n      \"messages\": [")
            timeline.append("=== Session #")
                .append(session.id).append(" ")
                .append(title).append(" ===\n")
            var sessionMessages = 0
            for (message in session.messages) {
                val role = scrubWithLabels(message.role)
                var content =
                    scrubWithLabels(message.content)
                if (content.length >
                    MAX_JSON_CONTENT_CHARS
                ) {
                    content = BoundedRead.takeSafe(
                        content, MAX_JSON_CONTENT_CHARS
                    )
                    truncated = true
                }
                // Poora export RAM me banta hai — kul
                // seema paar ho toh yahi ruk jao, flag
                // sach bolega (scrub text lamba bhi
                // kar sakta hai, isliye jaanch yaha
                // bhi hai, sirf capture par nahi).
                // Akshar ke saath asal JSON byte bhi:
                // UTF-8/escape se entry restore seema
                // paar na kare (upar MAX_EXPORT_JSON_
                // BYTES dekho). Dhancha (kunji, ank,
                // indent) ke 128 byte alag jude hain.
                val messageBytes =
                    estimatedJsonBytes(content) +
                        estimatedJsonBytes(role) + 128L
                if (totalChars + content.length >
                    MAX_EXPORT_TOTAL_CHARS ||
                    totalJsonBytes + messageBytes >
                    MAX_EXPORT_JSON_BYTES
                ) {
                    truncated = true
                    stopExport = true
                    break
                }
                totalChars += content.length
                totalJsonBytes += messageBytes
                if (sessionMessages > 0) json.append(',')
                sessionMessages++
                json.append(
                    "\n        {\n          \"role\": "
                )
                    .append(JSONObject.quote(role))
                    .append(
                        ",\n          \"content\": "
                    )
                    .append(JSONObject.quote(content))
                    .append(
                        ",\n          \"createdAt\": "
                    )
                    .append(message.createdAt)
                    .append("\n        }")
                messageCount++
                timeline.append("[")
                    .append(
                        stamp.format(Date(message.createdAt))
                    )
                    .append("] ")
                    .append(role)
                    .append(": ")
                    .append(content)
                    .append("\n\n")
            }
            // Kachchi katarein is session ki ab
            // nahi chahiye — RAM peak kam rakho.
            session.messages.clear()
            json.append(
                if (sessionMessages > 0) {
                    "\n      ]\n    }"
                } else {
                    "]\n    }"
                }
            )
        }
        json.append(
            if (sessionCount > 0) "\n  ]," else "],"
        )
            .append("\n  \"sessionCount\": ")
            .append(sessionCount)
            .append(",\n  \"messageCount\": ")
            .append(messageCount)
            .append(",\n  \"exportTruncated\": ")
            .append(truncated)
            .append("\n}")
        return ChatExport(
            json.toString(), timeline.toString(),
            messageCount, truncated, raw.failed
        )
    }

    /** Natija: [sessions jode, messages jode].
     *  Poora import SessionStore ke WRITE_LOCK
     *  me: pehle kachchi SQLite likhai bina
     *  taale ke chalti thi aur beech me chalti
     *  chat ka save/delete usse takra sakta
     *  tha. Restore peeche ke thread par hai,
     *  isliye blocking taala surakshit hai;
     *  save kataar me rukega, girega nahi. */
    private fun importChatsToDb(
        context: Context,
        text: String
    ): IntArray =
        SessionStore.withWriteLockBlocking {
            importChatsToDbLocked(context, text)
        }

    private fun importChatsToDbLocked(
        context: Context,
        text: String
    ): IntArray {
        var sessionsAdded = 0
        var messagesAdded = 0
        // Maujood session backup se alag badhi hui
        // hai aur backup me usse zyada baat hai —
        // woh session (naye message samet) chhoot
        // gayi. Ginati natije me jayegi, chup-chaap
        // "Restore poora" nahi bolega.
        var divergentSkipped = 0
        // Transaction asal me commit hua ya nahi —
        // beech me fail par rollback hota hai, phir
        // ginati "jod diya" ka jhooth nahi bolegi.
        var committed = false
        try {
            val root = JSONObject(text)
            val sessions = root.optJSONArray("sessions")
                ?: return intArrayOf(0, 0, 0)
            // Kul ginati seema (§384): per-message
            // cap tha, kul nahi — lakhon chhote
            // message wala export/restore poora
            // WRITE_LOCK pakde parse+insert karta
            // tha, kam-RAM phone par OOM/process
            // girne ka raasta. Seema paar = imaandar
            // fail, aadha import nahi (transaction
            // shuru hi nahi hua).
            var totalMessages = 0L
            for (i in 0 until sessions.length()) {
                totalMessages += sessions
                    .optJSONObject(i)
                    ?.optJSONArray("messages")
                    ?.length() ?: 0
                if (totalMessages > 200_000L) break
            }
            if (sessions.length() > 2_000 ||
                totalMessages > 200_000L
            ) {
                throw IllegalStateException(
                    "backup me chat hadd se zyada hai " +
                        "(2000 baatcheet / 200000 " +
                        "message seema) — restore roka " +
                        "gaya, phone ka data achhuta hai"
                )
            }
            val dbFile = context.getDatabasePath(
                "assistant_sessions.db"
            )
            dbFile.parentFile?.mkdirs()
            val db = SQLiteDatabase.openDatabase(
                dbFile.path, null,
                SQLiteDatabase.CREATE_IF_NECESSARY
            )
            try {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS sessions (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT " +
                        "NOT NULL, title TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS messages (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT " +
                        "NOT NULL, sessionId INTEGER NOT NULL, " +
                        "role TEXT NOT NULL, " +
                        "content TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                var lastSessionId = -1L
                db.beginTransaction()
                try {
                    for (i in 0 until sessions.length()) {
                        val session =
                            sessions.optJSONObject(i) ?: continue
                        // Bahar ki file ka naam seema-
                        // band: hadd-bada naam suchi/
                        // export phulayega, aur naam me
                        // chipki key DB me pakki nahi
                        // bachegi (SessionStore import
                        // wala hi jaal). Naam wahi
                        // normalizeChatTitle se jayega
                        // jo neeche DB ummeedwar par
                        // lagega, warna ajeeb naam
                        // kabhi milta hi nahi tha.
                        // createdAt kachcha hi rahega:
                        // upar ki seema (now) lagane se
                        // bhavishya wala createdAt har
                        // restore par badla hua milta
                        // tha aur dohra session banta
                        // tha. updatedAt par seema
                        // rahegi, warna bhavishya ka
                        // updatedAt session ko hamesha
                        // sabse upar chipka dega.
                        val now = System.currentTimeMillis()
                        val title = normalizeChatTitle(
                            session.optString("title", "")
                        )
                        val createdAt =
                            session.optLong("createdAt", 0L)
                        val updatedAt =
                            session.optLong(
                                "updatedAt", createdAt
                            ).coerceIn(0L, now)
                        var sessionId = -1L
                        // Ummeedwar sirf kachche
                        // createdAt se, naam-milan
                        // Kotlin me dono taraf ek hi
                        // normalize se — SQL me kachcha
                        // naam milana hi dohre ki jad
                        // tha. Ek createdAt par kai
                        // session ho sakte hain, sab
                        // dekho; pehla mila wahi purana
                        // (id kram pakka rakho).
                        db.rawQuery(
                            "SELECT id, title FROM sessions " +
                                "WHERE createdAt=? " +
                                "ORDER BY id ASC",
                            arrayOf(createdAt.toString())
                        ).use { cursor ->
                            while (sessionId < 0L &&
                                cursor.moveToNext()
                            ) {
                                if (normalizeChatTitle(
                                        cursor.getString(1)
                                            ?: ""
                                    ) == title
                                ) {
                                    sessionId =
                                        cursor.getLong(0)
                                }
                            }
                        }
                        val messages =
                            session.optJSONArray("messages")
                        // Pehle yaha ginati wala tez raasta
                        // tha: maujood message backup se
                        // kam na hon toh bina content
                        // milaye chup-chaap skip — alag
                        // badhi hui (divergent) chat bhi
                        // waisi hi chhut jati thi, ginati
                        // me bhi nahi aati thi, aur baad
                        // wala auto-sync cloud wali baat
                        // kuchal sakta tha. Ab har maujood
                        // session content se milti hai
                        // (neeche): backup maujood ka
                        // hissa/poora barabar ho tabhi
                        // chup skip, warna divergent
                        // ginati me.
                        // Pehle saaf suchi banao (role/
                        // content/samay) — neeche aadhi
                        // session ki pehchan isi se hogi.
                        val clean = ArrayList<
                            Triple<String, String, Long>>()
                        if (messages != null) {
                            for (j in 0 until
                                messages.length()) {
                                val msg =
                                    messages.optJSONObject(j)
                                        ?: continue
                                // Sirf asal role; content
                                // seema-band aur rahasya-
                                // saaf — ek hadd-badi row
                                // (crafted zip me ~100MB)
                                // CursorWindow phod kar
                                // history har baar gira
                                // sakti thi. Apna export
                                // 32k par kaat-ta hai,
                                // isliye 50k seema apni
                                // copy ko nahi rokegi.
                                val role =
                                    msg.optString("role", "user")
                                if (role != "user" &&
                                    role != "assistant" &&
                                    role != "note"
                                ) {
                                    continue
                                }
                                // Note user-role bankar
                                // history me wapas aata
                                // hai — bahar ka 50k kai-
                                // line note hidayat ban
                                // jata tha. Naya note
                                // wala hi roop: ek line,
                                // bandhi bina, scrub,
                                // 160 seema.
                                val rawContent =
                                    msg.optString(
                                        "content", ""
                                    )
                                val content =
                                    if (role == "note") {
                                        BoundedRead.takeSafe(
                                            SecretGuard.scrub(
                                                PromptFence.strip(
                                                    rawContent
                                                        .replace(
                                                            Regex(
                                                                "\\s+"
                                                            ), " "
                                                        ).trim()
                                                )
                                            ), 160
                                        )
                                    } else {
                                        BoundedRead.takeSafe(
                                            SecretGuard.scrub(
                                                rawContent
                                            ), 50_000
                                        )
                                    }
                                if (content.isBlank()) continue
                                clean.add(
                                    Triple(
                                        role, content,
                                        msg.optLong(
                                            "createdAt", 0L
                                        ).coerceIn(0L, now)
                                    )
                                )
                            }
                        }
                        var skipFirst = 0
                        if (sessionId < 0L) {
                            val values = ContentValues()
                            values.put("title", title)
                            values.put("createdAt", createdAt)
                            values.put("updatedAt", updatedAt)
                            sessionId = db.insert(
                                "sessions", null, values
                            )
                            if (sessionId < 0L) continue
                            sessionsAdded++
                        } else {
                            var existing = 0
                            db.rawQuery(
                                "SELECT COUNT(*) FROM messages " +
                                    "WHERE sessionId=?",
                                arrayOf(sessionId.toString())
                            ).use { cursor ->
                                if (cursor.moveToFirst()) {
                                    existing = cursor.getInt(0)
                                }
                            }
                            if (existing > 0) {
                                // Wahi session pehle se hai.
                                // Aam haal me dohra mat jodo
                                // aur active session bhi mat
                                // badlo. Ek apvaad: maujood
                                // baat backup ki baat ka
                                // shuru wala hissa (prefix)
                                // hi ho — aadha/truncated
                                // backup pehle restore hua
                                // tha — toh bacha hissa kram
                                // me jud jayega. Pehle aisi
                                // aadhi session pure backup
                                // ko hamesha rok deti thi:
                                // bachi baat kabhi aati hi
                                // nahi thi. Maujood baat
                                // alag/aage badhi ho (chalti
                                // chat) toh purana niyam:
                                // kuch mat chhuo.
                                if (clean.size <= existing) {
                                    // Backup maujood baat
                                    // ka shuru wala hissa
                                    // (ya poori barabar)
                                    // ho tabhi chup skip —
                                    // wahi backup dobara
                                    // restore. Content
                                    // alag ho toh divergent:
                                    // ginati me aayegi taaki
                                    // restore adhura mana
                                    // jaye aur cloud copy
                                    // na kuchle.
                                    if (isMessagePrefix(
                                            db, sessionId,
                                            clean, clean.size
                                        )
                                    ) {
                                        continue
                                    }
                                    divergentSkipped++
                                    continue
                                }
                                if (!isMessagePrefix(
                                        db, sessionId,
                                        clean, existing
                                    )
                                ) {
                                    divergentSkipped++
                                    continue
                                }
                                skipFirst = existing
                            }
                        }
                        val messagesBefore = messagesAdded
                        for (index in skipFirst until
                            clean.size) {
                            val (role, content, at) =
                                clean[index]
                            val values = ContentValues()
                            values.put(
                                "sessionId", sessionId
                            )
                            values.put("role", role)
                            values.put("content", content)
                            values.put("createdAt", at)
                            if (db.insert(
                                    "messages", null, values
                                ) >= 0L
                            ) {
                                messagesAdded++
                            }
                        }
                        // Active sirf wahi session bane
                        // jisme asal me baat jodi gayi —
                        // khaali session par chalti chat
                        // nahi badlegi.
                        if (messagesAdded > messagesBefore) {
                            lastSessionId = sessionId
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                committed = true
                try {
                    var hasFts = false
                    db.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE " +
                            "type='table' AND " +
                            "name='messages_fts'",
                        null
                    ).use { cursor ->
                        hasFts = cursor.moveToFirst()
                    }
                    if (hasFts) {
                        db.execSQL(
                            "INSERT INTO messages_fts" +
                                "(messages_fts) " +
                                "VALUES('rebuild')"
                        )
                    }
                } catch (ignored: Throwable) {
                }
                if (lastSessionId > 0L) {
                    try {
                        context.applicationContext
                            .getSharedPreferences(
                                "assistant_sessions",
                                Context.MODE_PRIVATE
                            )
                            .edit()
                            .putLong(
                                "active_session_id",
                                lastSessionId
                            )
                            .commit()
                    } catch (ignored: Throwable) {
                    }
                }
            } finally {
                db.close()
            }
        } catch (ignored: Throwable) {
            // Commit se pehle fail = rollback, kuch
            // joda hi nahi — ginati shunya. Commit ke
            // baad ki galti (db band hona) ginati
            // nahi badlegi.
            // -1 = chat import asal me fail hua.
            // Pehle 0,0 jata tha aur restore "poora"
            // bol deta tha — phir auto-sync bina chat
            // wali haalat se cloud backup bhi badal
            // sakta tha.
            if (!committed) return intArrayOf(-1, -1, 0)
        }
        return intArrayOf(
            sessionsAdded, messagesAdded, divergentSkipped
        )
    }

    /**
     * Export wala saaf roop: scrub + 32768 par kata.
     * DB ki asal baat aur backup ki baat dono isi
     * roop me milengi.
     */
    private fun exportNormalized(content: String): String {
        val scrubbed = SecretGuard.scrub(content)
        return if (scrubbed.length >
            MAX_JSON_CONTENT_CHARS
        ) {
            BoundedRead.takeSafe(
                scrubbed, MAX_JSON_CONTENT_CHARS
            )
        } else {
            scrubbed
        }
    }

    /**
     * Maujood session ki baat (id kram me) backup ki
     * saaf suchi ke pehle [existing] message se
     * milti hai ya nahi. Tulna export-normalized
     * roop me hai: pehle hu-ba-hu tulna thi, isliye
     * lamba/rahasya-aakar wala purana message DB me
     * asal aur backup me scrub/kata hone par prefix
     * fail ho jata tha aur poori session naye
     * message samet chhoot jati thi. Role bhi scrub
     * roop me, samay hu-ba-hu. Padhai fail ho
     * (hadd-badi row) toh jhooth: woh session
     * achhuta rahega, pura import nahi girega.
     */
    private fun isMessagePrefix(
        db: SQLiteDatabase,
        sessionId: Long,
        clean: List<Triple<String, String, Long>>,
        existing: Int
    ): Boolean = try {
        var index = 0
        var prefix = true
        db.rawQuery(
            "SELECT role, content, createdAt FROM " +
                "messages WHERE sessionId=? " +
                "ORDER BY id ASC",
            arrayOf(sessionId.toString())
        ).use { cursor ->
            // Sirf pehle [existing] message milao:
            // maujood baat backup se lambi ho (backup
            // uska prefix hai) toh baaki katarein
            // milan nahi bigadengi.
            while (prefix && index < existing &&
                cursor.moveToNext()
            ) {
                if (index >= clean.size ||
                    SecretGuard.scrub(
                        cursor.getString(0) ?: ""
                    ) != clean[index].first ||
                    exportNormalized(
                        cursor.getString(1) ?: ""
                    ) != exportNormalized(
                        clean[index].second
                    ) ||
                    cursor.getLong(2) !=
                    clean[index].third
                ) {
                    prefix = false
                } else {
                    index++
                }
            }
        }
        prefix && index == existing
    } catch (ignored: Throwable) {
        false
    }


    // --------------------------------------------------
    // Kharab store jaanch (Drive raasta)
    // --------------------------------------------------

    /**
     * Jaani-pehchani JSON store file asal me store ke
     * layak hai ya nahi — BackupTools restore wali
     * hi jaanch (wahi parser, wahi size-seema, suchi
     * khaali na ho toh kam se kam ek kaam ka element).
     * Drive restore pehle in fileon ko bina jaanche
     * badal deta tha: kharab goals/cron/mcp file par
     * "Restore poora" aata, store use khaali dikhata,
     * agla badlav asal data kuchal deta aur auto-sync
     * khaali haalat cloud par chadha deta tha. Ulti
     * disha me bhi: kharab local store achhe cloud
     * backup ko kuchal deta tha. Dono raaston par yahi
     * jaanch ab pehle chalti hai. Khaali suchi asal
     * haalat hai — chalegi. Baaki fileon (memory/
     * skills/workspace) ki banawat-jaanch nahi hai,
     * woh imaandar seema hai.
     */
    private fun storeBytesUsable(
        rel: String,
        bytes: ByteArray
    ): Boolean = try {
        fun strictArray(): JsonArray? =
            if (bytes.size > 4_000_000) {
                null
            } else {
                Json.parseToJsonElement(
                    String(bytes, Charsets.UTF_8)
                ) as? JsonArray
            }
        fun orgArray(): JSONArray? =
            if (bytes.size > 4_000_000) {
                null
            } else {
                JSONArray(String(bytes, Charsets.UTF_8))
            }
        fun field(
            element: kotlinx.serialization.json.JsonElement,
            name: String
        ): String {
            val obj = element as? JsonObject ?: return ""
            val prim = obj[name] as? JsonPrimitive
                ?: return ""
            return prim.contentOrNull ?: ""
        }
        when (rel) {
            // Seema se badi suchi loader chup-chaap
            // kaat deta tha aur agla badlav kataav
            // pakka kar deta tha (goals me naye, aakhir
            // wale, pehle girte the) — cron wala hi
            // niyam: hadd se badi file restore me
            // lagegi hi nahi, purana data achhuta.
            "goals.json", "kanban.json" -> {
                val array = strictArray()
                val cap = if (rel == "goals.json") {
                    30
                } else {
                    500
                }
                array != null && array.size <= cap &&
                    (array.isEmpty() || array.all {
                        field(it, "title").isNotBlank()
                    })
            }
            "learnings.json" -> {
                val array = strictArray()
                array != null && array.size <= 200 &&
                    (array.isEmpty() || array.all {
                        field(it, "topic").isNotBlank() &&
                            field(it, "lesson").isNotBlank()
                    })
            }
            "jenna-todo.json" -> {
                // §455: BackupTools wala hi niyam —
                // ginati/text/id seema + dohri id nahi.
                val array = orgArray()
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
                if (bytes.size > 1_000_000) {
                    false
                } else {
                    val root = JSONObject(
                        String(bytes, Charsets.UTF_8)
                    )
                    root.length() == 0 ||
                        root.optJSONObject("days") != null
                }
            }
            "cron/jobs.json" -> {
                // Har element loader wali seema par
                // (§373): pehle ek sahi id ke saath
                // hadd-bada prompt bhi paar ho jata
                // tha, loader poori suchi quarantine
                // kar deta tha. Dohri id bhi rukegi.
                val array = orgArray()
                if (array == null ||
                    array.length() > 200
                ) {
                    false
                } else {
                    val ids = HashSet<String>()
                    (0 until array.length()).all { i ->
                        val o = array.optJSONObject(i)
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
            "mcp/servers.json" -> {
                val array = strictArray()
                array != null && array.size <= 8 &&
                    (array.isEmpty() ||
                    array.all { element ->
                        val url = field(element, "url").trim()
                        field(element, "name")
                            .isNotBlank() &&
                            url.length <= 500 &&
                            UrlGuard.parseHttp(url) != null
                    })
            }
            else -> true
        }
    } catch (ignored: Throwable) {
        false
    }

    private val CRITICAL_STORE_RELS = setOf(
        "goals.json", "kanban.json", "learnings.json",
        "jenna-todo.json", "usage.json",
        "cron/jobs.json", "mcp/servers.json"
    )

    // --------------------------------------------------
    // Restore
    // --------------------------------------------------

    /**
     * Restore se pehle dabbe ke liye andar ka asal
     * haal — bina kuch badle. Drive restore pehle
     * sirf "chat, yaad aur safe settings" bolta tha,
     * jabki wahi zip samay-kaam (khud chalenge),
     * MCP/plugin (bahar ke auzaar), skills (vyavhaar)
     * aur provider_url/persona jaisi settings bhi
     * laga deti hai — andhi anumati thi. Yaha wahi
     * jaal lagta hai jo restore lagata hai (allowlist,
     * rahasya-naam, blocked raasta, pehli entry jeetti
     * hai, safe-setting jaanch), taaki dabbe me wahi
     * dikhe jo asal me lagega. Padhai fail ho toh
     * khaali string — bulane wala restore rokega.
     */
    fun describeRestoreZip(zipFile: File): String {
        return try {
            val tops = sortedSetOf<String>()
            val plugins = sortedSetOf<String>()
            val skills = sortedSetOf<String>()
            var cronText: String? = null
            var mcpText: String? = null
            var settingsText: String? = null
            var chatPresent = false
            var restorable = 0
            val seen = HashSet<String>()
            var entries = 0
            val describeBudget = longArrayOf(0L)
            ZipInputStream(
                zipFile.inputStream().buffered()
            ).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    entries++
                    if (entries > MAX_RESTORE_ENTRIES) {
                        return ""
                    }
                    val rel = normalizeRelPath(entry.name)
                    if (rel != null && !entry.isDirectory &&
                        isAllowedTopItem(rel) &&
                        !isSecretRelPath(rel) &&
                        !isBlockedRestoreRel(rel) &&
                        rel != "CHAT_TIMELINE_READABLE.txt" &&
                        seen.add(rel)
                    ) {
                        restorable++
                        tops.add(rel.substringBefore('/'))
                        val parts = rel.split('/')
                        when {
                            rel == "settings_safe.json" -> {
                                val bytes = readZipEntryBytes(
                                    zip, 256L * 1024L
                                ) ?: return ""
                                settingsText = String(
                                    bytes, Charsets.UTF_8
                                )
                            }
                            rel == "cron/jobs.json" -> {
                                // Seema restore-legal sabse
                                // badi suchi (200 kaam x
                                // 4000 akshar prompt) se
                                // upar: pehle 256KB par
                                // asal badi suchi describe
                                // me gir kar restore ruk
                                // jata tha. Isse badi file
                                // dabbe me poori dikh hi
                                // nahi sakti — khaali,
                                // restore rukega.
                                val bytes = readZipEntryBytes(
                                    zip, 1_048_576L
                                ) ?: return ""
                                cronText = if (false) {
                                    ""
                                } else {
                                    describeCronJobs(
                                        String(
                                            bytes,
                                            Charsets.UTF_8
                                        )
                                    )
                                }
                            }
                            rel == "mcp/servers.json" -> {
                                // MCP naam par restore
                                // seema nahi hai, isliye
                                // dabbe wali padhai bhi
                                // badi rakhi; isse badi
                                // file poori dikh nahi
                                // sakti — khaali, restore
                                // rukega.
                                val bytes = readZipEntryBytes(
                                    zip, 1_048_576L
                                ) ?: return ""
                                mcpText = if (false) {
                                    ""
                                } else {
                                    describeMcpServers(
                                        String(
                                            bytes,
                                            Charsets.UTF_8
                                        )
                                    )
                                }
                            }
                            rel == "workspace/exports/" +
                                "sessions_full_backup.json" ->
                                chatPresent = true
                            parts.size >= 3 &&
                                parts[0] == "plugins" &&
                                parts[2] == "plugin.json" ->
                                // Naam poora: kata naam
                                // asal plugin chhupa
                                // sakta tha.
                                plugins.add(parts[1])
                            parts.size >= 3 &&
                                parts[0] == "skills" &&
                                parts[2] == "SKILL.md" ->
                                skills.add(parts[1])
                            else -> {
                                // Na padhi entry ginati
                                // se khaali (§386).
                                if (!drainZipEntry(
                                        zip, describeBudget
                                    )
                                ) {
                                    return ""
                                }
                            }
                        }
                        // Jo entry upar padhi nahi gayi
                        // (chat/plugin/skill) uska hissa
                        // bhi ginati se khaali (§386);
                        // padhi hui par drain khaali hai.
                        if (!drainZipEntry(
                                zip, describeBudget
                            )
                        ) {
                            return ""
                        }
                    } else if (!drainZipEntry(
                            zip, describeBudget
                        )
                    ) {
                        return ""
                    }
                    entry = zip.nextEntry
                }
            }
            if (restorable == 0) return ""
            val lines = mutableListOf<String>()
            val hisse = mutableListOf<String>()
            if (chatPresent) hisse.add("chat")
            if ("memory" in tops) hisse.add("yaad")
            if ("workspace" in tops) hisse.add("workspace filein")
            if ("goals.json" in tops) hisse.add("goals")
            if ("kanban.json" in tops) hisse.add("board")
            if ("learnings.json" in tops) hisse.add("seekh")
            if ("jenna-todo.json" in tops) hisse.add("todo")
            if ("checkpoints" in tops) hisse.add("checkpoints")
            if (hisse.isNotEmpty()) {
                lines.add(
                    "Data: " + hisse.joinToString(", ") +
                        " wapas aayega (maujooda wahi " +
                        "hissa badal jayega)."
                )
            }
            cronText?.let { if (it.isNotBlank()) lines.add(it) }
            if ("cron" in tops && cronText == null) {
                lines.add(
                    "Savdhaan: backup me samay-kaam ka " +
                        "folder hai par asal suchi nahi — " +
                        "abhi wale kaam mit sakte hain."
                )
            }
            mcpText?.let { if (it.isNotBlank()) lines.add(it) }
            if ("mcp" in tops && mcpText == null) {
                lines.add(
                    "Savdhaan: backup me MCP ka folder " +
                        "hai par asal suchi nahi — abhi " +
                        "wale MCP server mit sakte hain."
                )
            }
            if (plugins.isNotEmpty()) {
                // Saare naam poore: pehle sirf 5
                // dikhte the, baaki plugin bina
                // dekhe lag jate the.
                lines.add(
                    "Plugin: ${plugins.size} (" +
                        plugins.joinToString(", ") +
                        ") — inke auzaar bahar data bhej " +
                        "sakte hain. Backup me na hone " +
                        "wale purane plugin mit jayenge."
                )
            } else if ("plugins" in tops) {
                lines.add(
                    "Savdhaan: backup me plugin folder " +
                        "hai par asal plugin nahi — abhi " +
                        "wale plugin mit sakte hain."
                )
            }
            if (skills.isNotEmpty()) {
                lines.add(
                    "Skills: ${skills.size} (" +
                        skills.joinToString(", ") +
                        ") — yeh agent ka vyavhaar " +
                        "badalti hain. Backup me na " +
                        "hone wali purani skills mit " +
                        "jayengi."
                )
            } else if ("skills" in tops) {
                lines.add(
                    "Savdhaan: backup me skills folder " +
                        "hai par asal skill nahi — abhi " +
                        "wali skills mit sakti hain."
                )
            }
            settingsText?.let { text ->
                val described = describeSafeSettings(text)
                if (described.isNotBlank()) {
                    lines.add(described)
                }
            }
            val detail = lines.joinToString("\n\n")
            // Dabbe me poora na samaaye toh kata
            // dikha kar haan lene se achha restore
            // yahi rok do — khaali matlab bulane
            // wala anumati se pehle rukega, phone
            // ka data achhuta rahega.
            if (detail.length >
                MAX_DESCRIBE_DETAIL_CHARS
            ) {
                ""
            } else {
                detail
            }
        } catch (ignored: Throwable) {
            ""
        }
    }

    private fun describeCronJobs(text: String): String =
        try {
            val array = JSONArray(text)
            // Saare kaam, poora prompt: pehle 50
            // kaam aur har prompt ke 400 akshar hi
            // dikhte the, jabki restore 200 kaam x
            // 4000 akshar tak laga deta hai — kata
            // hissa bina dekhe chal padta tha.
            // Kul text hadd se bada ho toh upar
            // wala describe khaali dekar restore
            // rokega.
            val jobs = (0 until array.length())
                .map { i ->
                    val job = array.optJSONObject(i)
                        ?: return@map "- (kharab entry — " +
                            "restore rukega)"
                    val title = job.optString("title").trim()
                    val prompt = job.optString("prompt").trim()
                    val state = if (
                        job.optBoolean("enabled", true)
                    ) {
                        "chalu"
                    } else {
                        "band"
                    }
                    val interval =
                        job.optLong("intervalMinutes", 0L)
                    "- " + title.ifBlank { "(bina naam)" } +
                        " [$state]" +
                        if (interval > 0L) {
                            " (har $interval minute)"
                        } else {
                            ""
                        } +
                        if (prompt.isNotBlank()) {
                            "\n  kaam: " + prompt
                        } else {
                            ""
                        }
                }
            if (jobs.isEmpty()) {
                "Samay wale kaam: 0 — backup me koi " +
                    "kaam nahi hai, restore par abhi " +
                    "wale saare samay-kaam mit jayenge."
            } else {
                "Samay wale kaam: ${array.length()} — " +
                    "chalu wale khud samay par chalenge:\n" +
                    jobs.joinToString("\n")
            }
        } catch (ignored: Throwable) {
            "(samay wale kaam padh nahi paye)"
        }

    private fun describeMcpServers(text: String): String =
        try {
            val array = JSONArray(text)
            // Saare server, poora naam+pata: pehle
            // sirf 5 dikhte the aur har kataar 160
            // akshar par kat jati thi, jabki
            // restore 8 server (pata 500 akshar
            // tak) laga deta hai — chhupa server
            // bina dekhe token pa sakta tha.
            val servers = (0 until array.length())
                .map { i ->
                    val server = array.optJSONObject(i)
                        ?: return@map "- (kharab entry — " +
                            "restore rukega)"
                    val name = server.optString("name").trim()
                    val url = server.optString("url").trim()
                    "- " + name.ifBlank { "(bina naam)" } +
                        if (url.isNotBlank()) {
                            " — $url"
                        } else {
                            ""
                        }
                }
            if (servers.isEmpty()) {
                "MCP server: 0 — backup me koi server " +
                    "nahi hai, restore par abhi wale " +
                    "saare MCP server mit jayenge."
            } else {
                "MCP server: ${array.length()} — inke " +
                    "auzaar agent ko milenge, aur usi " +
                    "naam ka rakha token ab upar wale " +
                    "pate par jayega:\n" +
                    servers.joinToString("\n")
            }
        } catch (ignored: Throwable) {
            "(MCP suchi padh nahi payi)"
        }

    /**
     * Safe settings me woh key jo asal bartav badalti
     * hain — dabbe me unki asal value (wahi jaanch
     * paar karke jo lagane wala hissa karta hai;
     * rahasya wali value lagti hi nahi, dikhegi bhi
     * nahi). Baaki sajawat wali key ginati me.
     */
    private fun describeSafeSettings(text: String): String =
        try {
            val prefJson = JSONObject(text)
                .optJSONObject("prefs") ?: JSONObject()
            val labels = linkedMapOf(
                "provider_url" to "Provider pata",
                "provider_kind" to "Provider prakar",
                "model" to "Model",
                "aux_model" to "Chhota model",
                "image_model" to "Tasveer model",
                "video_model" to "Video model",
                "transcription_model" to "Awaaz-likhai model",
                "moa_models" to "MoA model",
                "bridge_repo" to "Bridge repo",
                "persona_instruction" to "Persona hidayat",
                "wake_phrase" to "Wake shabd"
            )
            val lines = mutableListOf<String>()
            var other = 0
            val keys = prefJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val allowed = key in SAFE_PREF_KEYS ||
                    key.startsWith("power_on_")
                if (!allowed || isSecretKeyName(key)) continue
                val value = prefJson.opt(key)
                if (!isSafePrefValue(key, value)) continue
                when {
                    key in labels -> {
                        // Value poori: persona 2000
                        // aur provider pata 2048
                        // akshar tak lagta hai, pehle
                        // 400 hi dikhta tha — kata
                        // hissa bina dekhe lag jata
                        // tha.
                        lines.add(
                            "- " + labels[key] + ": " +
                                value.toString()
                        )
                    }
                    key == "wake_word_enabled" ->
                        lines.add(
                            "- Wake word: " +
                                if (value == true) {
                                    "chalu ho jayega " +
                                        "(mic sunta rahega)"
                                } else {
                                    "band"
                                }
                        )
                    key == "approval_once_per_session" ->
                        lines.add(
                            "- Anumati yaad rakhna: " +
                                if (value == true) {
                                    "chalu"
                                } else {
                                    "band"
                                }
                        )
                    key == "proactive_messages_enabled" ->
                        lines.add(
                            "- Khud message bhejna: " +
                                if (value == true) {
                                    "chalu"
                                } else {
                                    "band"
                                }
                        )
                    key.startsWith("power_on_") ->
                        lines.add(
                            "- Power switch " +
                                key.removePrefix(
                                    "power_on_"
                                ) + ": " +
                                if (value == true) {
                                    "chalu"
                                } else {
                                    "band"
                                }
                        )
                    else -> other++
                }
            }
            if (lines.isEmpty() && other == 0) {
                ""
            } else {
                // Pata badle toh phone me pehle se rakhi
                // key/token ab usi naye pate par jayegi
                // — dabbe me yeh parinaam saaf likho,
                // sirf value dikhana kaafi nahi tha.
                val endpointWarning = if (lines.any {
                        it.startsWith("- Provider pata:") ||
                            it.startsWith("- Cloud worker") ||
                            it.startsWith("- Bridge repo:")
                    }
                ) {
                    "\nSavdhaan: pata badalne par tumhari " +
                        "maujooda key/token ab upar wale " +
                        "naye pate par jayegi. Pata apna " +
                        "na ho toh Restore mat karo."
                } else {
                    ""
                }
                "Settings jo badal jayengi:\n" +
                    lines.joinToString("\n") +
                    (if (other > 0) {
                        (if (lines.isEmpty()) "" else "\n") +
                            "- …aur $other aam setting " +
                            "(theme/awaaz jaisi)"
                    } else {
                        ""
                    }) + endpointWarning
            }
        } catch (ignored: Throwable) {
            "(settings padh nahi payi)"
        }

    /**
     * Restore do hisso me hota hai:
     * 1) Jaanch — poori zip padh kar entry/size/
     *    settings/chat JSON sab pakka karo. Kuch
     *    galat ho toh kuch bhi nahi badlega.
     * 2) Lagana — har file badalne se pehle purani
     *    copy rollback dabbe me; beech me kuch fail
     *    ho toh purani filein aur safe settings
     *    wapas, chat sabse aakhir me (uski DB
     *    transaction khud rollback karti hai).
     * Fail par yeh throw karta hai — bulane wala
     * use success maan kar sync-check band nahi
     * karega. Mirror sirf poori safalta par.
     */
    fun restoreFromZip(
        context: Context,
        zipFile: File,
        // Apply ke beech bulane wala mana kar sake
        // (§376): account badal jaye ya deadline
        // paar ho toh false — restore throw karke
        // maujooda rollback se purani haalat wapas
        // rakhega. Chat-import ke baad jaanch nahi
        // (transaction lag chuka hota hai).
        shouldContinue: () -> Boolean = { true }
    ): RestoreResult {
        fun requireContinue() {
            if (!shouldContinue()) {
                throw IllegalStateException(
                    "restore beech me roka gaya " +
                        "(account/deadline) — phone " +
                        "ka data wapas purana rakha " +
                        "gaya hai"
                )
            }
        }
        // §387: pichla BackupTools restore beech me
        // ruka ho toh pehle purana wapas (bulane wala
        // ShellBackupGate pakde hai); na ho paye toh
        // mix haalat par naya restore nahi lagega.
        if (!rollbackRestoreJournal(context) ||
            !recoverInterruptedRestore(context)
        ) {
            throw IllegalStateException(
                "pichla restore beech me ruka tha aur " +
                    "purana data poora wapas nahi ho paya"
            )
        }
        val filesDir = context.filesDir.canonicalFile
        // ---- 1) Jaanch, bina kuch badle ----
        var settingsText: String? = null
        var chatText: String? = null
        var restorable = 0
        val seenCritical = HashSet<String>()
        try {
            var entries = 0
            var totalBytes = 0L
            ZipInputStream(zipFile.inputStream().buffered())
                .use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        entries++
                        // Har entry par bulane wale ki
                        // haan jaancho (§376).
                        requireContinue()
                        if (entries > MAX_RESTORE_ENTRIES) {
                            throw IllegalStateException(
                                "backup me bahut zyada " +
                                    "filein hain"
                            )
                        }
                        val rel =
                            normalizeRelPath(entry.name)
                        if (rel != null &&
                            !entry.isDirectory &&
                            isAllowedTopItem(rel) &&
                            !isSecretRelPath(rel) &&
                            !isBlockedRestoreRel(rel) &&
                            rel !=
                            "CHAT_TIMELINE_READABLE.txt"
                        ) {
                            val cap = when (rel) {
                                "settings_safe.json" ->
                                    256L * 1024L
                                "workspace/exports/" +
                                    "sessions_full_backup" +
                                    ".json" ->
                                    MAX_CHAT_RESTORE_BYTES
                                else ->
                                    MAX_RESTORE_ENTRY_BYTES
                            }
                            val bytes = readZipEntryBytes(
                                zip, cap
                            ) ?: throw IllegalStateException(
                                "backup ki ek file kharab " +
                                    "ya bahut badi hai"
                            )
                            totalBytes += bytes.size
                            // Kharab store file restore
                            // se pehle hi roko — kuch
                            // badla nahi hoga, asal data
                            // achhuta rahega aur bulane
                            // wala sync-check band nahi
                            // karega. Dohri entry me
                            // pehli hi lagti hai, isliye
                            // jaanch bhi pehli par hi.
                            if (rel in CRITICAL_STORE_RELS &&
                                seenCritical.add(rel) &&
                                !storeBytesUsable(rel, bytes)
                            ) {
                                throw IllegalStateException(
                                    "backup ki " + rel +
                                        " file kharab hai — " +
                                        "restore roka gaya, " +
                                        "phone ka data " +
                                        "achhuta hai"
                                )
                            }
                            if (totalBytes >
                                MAX_RESTORE_TOTAL_BYTES
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                            when (rel) {
                                "settings_safe.json" -> {
                                    val text = String(
                                        bytes,
                                        Charsets.UTF_8
                                    )
                                    if (JSONObject(text)
                                            .optJSONObject(
                                                "prefs"
                                            ) == null
                                    ) {
                                        throw IllegalStateException(
                                            "backup ki settings " +
                                                "kharab hain"
                                        )
                                    }
                                    // Dohri entry me pehli
                                    // hi lagegi (lagane wala
                                    // hissa bhi pehli rakhta
                                    // hai) — doosri entry
                                    // beech me hue badlav ko
                                    // kuchal nahi sakegi.
                                    if (settingsText == null) {
                                        settingsText = text
                                    }
                                }
                                "workspace/exports/" +
                                    "sessions_full_backup" +
                                    ".json" -> {
                                    val text = String(
                                        bytes,
                                        Charsets.UTF_8
                                    )
                                    if (JSONObject(text)
                                            .optJSONArray(
                                                "sessions"
                                            ) == null
                                    ) {
                                        throw IllegalStateException(
                                            "backup ki chat " +
                                                "kharab hai"
                                        )
                                    }
                                    if (chatText == null) {
                                        chatText = text
                                    }
                                }
                            }
                            restorable++
                        } else {
                            // §386: chhodi entry ka
                            // inflate kul ginati me.
                            val drainBudget =
                                longArrayOf(totalBytes)
                            if (!drainZipEntry(
                                    zip, drainBudget
                                )
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                            totalBytes = drainBudget[0]
                        }
                        entry = zip.nextEntry
                    }
                }
        } catch (error: IllegalStateException) {
            throw error
        } catch (error: Throwable) {
            throw IllegalStateException(
                "backup file padhi nahi gayi"
            )
        }
        if (restorable == 0) {
            // Nakli/khaali zip achhe mirror ko bhi
            // nahi kuchlegi aur "Restore poora" ka
            // jhooth bhi nahi bolegi.
            throw IllegalStateException(
                "backup me restore karne layak " +
                    "kuch nahi mila"
            )
        }
        // ---- 2) Lagana, rollback ke saath ----
        // Rollback dabba filesDir me, cacheDir me nahi:
        // jagah ki tangi par Android cache beech-restore
        // saaf kar sakta tha, phir rollback chup-chaap
        // aadha rehta aur sandesh jhooth bolta tha.
        // Naam dot se shuru — backup snapshot/suchi me
        // kabhi nahi aata. Purane dabbe umar dekh kar
        // kabhi nahi mit-te: beech me mara restore
        // unhi se wapas hota hai (upar recovery).
        val rollbackDir = File(
            filesDir,
            ".restore-rollback-" +
                System.currentTimeMillis() + "-" +
                System.nanoTime()
        )
        // Journal pehli likhai se pehle, fsync ke
        // saath (§387 wala hi niyam): har file/settings
        // badlav se thik pehle uski purani haalat
        // journal me judti hai. Process beech me mare
        // toh agli recovery journal padh kar purana
        // wapas karegi — mix haalat auto-sync se
        // cloud copy nahi kuchlegi. Journal na bane
        // toh restore shuru hi nahi hoga.
        if (!rollbackDir.mkdirs() ||
            !smartJournalAppend(rollbackDir, "v1")
        ) {
            try {
                deleteTreeNoFollow(rollbackDir)
            } catch (ignored: Throwable) {
            }
            throw IllegalStateException(
                "restore ki suraksha-journal nahi bani, " +
                    "phone ka data achhuta hai"
            )
        }
        var journalResolved = false
        // rel -> pehle file thi ya nahi
        val backedUp = LinkedHashMap<String, Boolean>()
        var settingsSnapshot:
            Pair<Map<String, Any?>, Set<String>>? = null
        var filesRestored = 0
        // Rahasya-aakar ki wajah se chhodi filein:
        // pehle yeh chup-chaap girti thi aur natija
        // "Restore poora" bolta tha.
        var secretSkipped = 0
        var settingsApplied = false
        var chatResult = intArrayOf(0, 0, 0)
        // Cron alarm reconcile ki taiyaari: zip me
        // jobs.json aaye toh alarm milenge — file
        // hu-ba-hu wahi ho tab bhi, warna pehle se
        // bigda alarm-drift (chalu kaam ka alarm
        // gayab/galat samay, band kaam ka bacha
        // alarm) kabhi theek hi nahi hota tha.
        // Yeh surakshit hai kyunki reconcile har id
        // ki taaza haalat file se phir padhta hai:
        // chalu kaam par taaza samay (chal raha
        // worker ho toh APPEND_OR_REPLACE, kata
        // nahi), band/hata kaam par sirf kataar wala
        // alarm kat-ta hai, band kaam zinda nahi
        // hota. Zip me jobs.json hi na ho toh
        // reconcile nahi (merge-restore me ghayab
        // file matlab kaam hata nahi). Id har mod
        // par jama hote hain (badlav se pehle,
        // badlav ke baad, rollback se pehle) taaki
        // hata/band hue kaam ka purana alarm bhi
        // kata ja sake — beech ka toggle/delete
        // purani suchi se nahi kuchlega.
        val cronAlarmIds = LinkedHashSet<String>()
        var cronJobsPresent = false
        // Exact-replace hisse (plugins/skills/cron/
        // mcp): backup me hissa aaya toh phone par
        // us hisse ki woh filein jo backup me nahi
        // hain mitengi — pehle sirf upar likhai hoti
        // thi, mita plugin/skill/cron zinda reh kar
        // agle backup me wapas chadh jata tha, aur
        // dabba "mit sakte hain" bolta tha. Keep
        // suchi lagne wali + rahasya-aakar par
        // chhodi fileon ki hai (chhodi file ka phone
        // wala roop nahi mitega — woh adhura wala
        // sach ginati me pehle se hai).
        val exactSections = LinkedHashSet<String>()
        val exactKeepRels = HashSet<String>()
        var exactDeleted = 0
        var cronAlarmsOk: Boolean? = null
        smartRestoreActive.set(true)
        try {
            val written = HashSet<String>()
            // Jaanch ke baad zip file badal gayi ho
            // toh bhi entry/kul seema yahi phir lagegi
            // — pehle lagane wale hisse me ginati thi
            // hi nahi.
            var applyEntries = 0
            var applyBytes = 0L
            ZipInputStream(zipFile.inputStream().buffered())
                .use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        applyEntries++
                        requireContinue()
                        if (applyEntries >
                            MAX_RESTORE_ENTRIES
                        ) {
                            throw IllegalStateException(
                                "backup me bahut zyada " +
                                    "filein hain"
                            )
                        }
                        val rel =
                            normalizeRelPath(entry.name)
                        if (rel != null &&
                            !entry.isDirectory &&
                            isAllowedTopItem(rel) &&
                            !isSecretRelPath(rel) &&
                            !isBlockedRestoreRel(rel) &&
                            rel != "settings_safe.json" &&
                            rel !=
                            "CHAT_TIMELINE_READABLE.txt"
                        ) {
                            val cap = if (rel ==
                                "workspace/exports/" +
                                "sessions_full_backup.json"
                            ) {
                                MAX_CHAT_RESTORE_BYTES
                            } else {
                                MAX_RESTORE_ENTRY_BYTES
                            }
                            val bytes = readZipEntryBytes(
                                zip, cap
                            ) ?: throw IllegalStateException(
                                "backup ki ek file kharab " +
                                    "ya bahut badi hai"
                            )
                            applyBytes += bytes.size
                            if (applyBytes >
                                MAX_RESTORE_TOTAL_BYTES
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                            val exactTop =
                                rel.substringBefore('/')
                            if (exactTop in EXACT_REPLACE_DIRS) {
                                exactSections.add(exactTop)
                            }
                            // §386: andar rahasya-aakar
                            // wali file nahi lagegi (chat
                            // chhod kar — woh scrub hokar
                            // aati hai aur DB merge hai).
                            if (rel !=
                                "workspace/exports/" +
                                "sessions_full_backup.json" &&
                                hasSecretBytes(bytes)
                            ) {
                                // §388: skip bhi pehli-
                                // entry-jeet hai. Warna
                                // dohri entry (jo describe/
                                // jaanch me kabhi aayi hi
                                // nahi) dusri copy se lag
                                // jati thi — user ne jis
                                // cron job ko haan bola,
                                // uski jagah ajnabi job
                                // chal padta tha. Ginati
                                // sirf pehli entry par —
                                // dohri wahi file do baar
                                // adhuri nahi ginni jayegi.
                                if (written.add(rel)) {
                                    secretSkipped++
                                    exactKeepRels.add(rel)
                                }
                                entry = zip.nextEntry
                                continue
                            }
                            // Dohri entry doosri baar nahi
                            // lagegi: pehli ke baad taala
                            // khulta hai, beech me hua
                            // asal badlav doosri entry
                            // kuchal deti thi.
                            if (rel !in written) {
                                // §388 raksha-dusri-parat:
                                // jo entry asal me lagegi,
                                // critical store ki jaanch
                                // apply par bhi — describe
                                // aur apply ke beech zip
                                // badal jaye toh bhi kharab/
                                // hadd-badi file nahi lagegi.
                                if (rel in
                                    CRITICAL_STORE_RELS &&
                                    !storeBytesUsable(rel, bytes)
                                ) {
                                    throw IllegalStateException(
                                        "backup ki " + rel +
                                            " file kharab hai — " +
                                            "restore roka gaya"
                                    )
                                }
                                // Snapshot + likhai ek hi
                                // store-taale me, warna
                                // beech wala badlav ya toh
                                // kho jata ya rollback use
                                // ulta kar deta tha.
                                val ok = withStoreLock(
                                    context, rel
                                ) {
                                    if (rel ==
                                        "cron/jobs.json"
                                    ) {
                                        // Likhai se pehle
                                        // ke id, usi taale
                                        // me. Hu-ba-hu wahi
                                        // file ho tab bhi
                                        // id jama honge:
                                        // reconcile pehle
                                        // se bigda alarm-
                                        // drift theek
                                        // karega.
                                        cronAlarmIds.addAll(
                                            cronJobIds(context)
                                        )
                                    }
                                    val writtenOk =
                                        snapshotForRollback(
                                            filesDir,
                                            rollbackDir,
                                            rel, backedUp
                                        ) && writeRestoredFile(
                                            filesDir, rel,
                                            bytes
                                        )
                                    if (writtenOk &&
                                        rel ==
                                        "cron/jobs.json"
                                    ) {
                                        // Badlav ho ya
                                        // hu-ba-hu wahi
                                        // file, likhai ke
                                        // baad ke id bhi
                                        // jama — reconcile
                                        // taaza suchi se
                                        // hi faisla karega.
                                        cronAlarmIds.addAll(
                                            cronJobIds(context)
                                        )
                                    }
                                    writtenOk
                                }
                                if (!ok) {
                                    throw IllegalStateException(
                                        "file likhi nahi gayi"
                                    )
                                }
                                if (rel ==
                                    "cron/jobs.json"
                                ) {
                                    // Likhai pakki ho
                                    // gayi — file wahi
                                    // ho tab bhi aakhir
                                    // me alarm-drift
                                    // reconcile hoga.
                                    cronJobsPresent = true
                                }
                                written.add(rel)
                                exactKeepRels.add(rel)
                                filesRestored++
                            }
                        } else {
                            val drainBudget =
                                longArrayOf(applyBytes)
                            if (!drainZipEntry(
                                    zip, drainBudget
                                )
                            ) {
                                throw IllegalStateException(
                                    "backup bahut bada hai"
                                )
                            }
                            applyBytes = drainBudget[0]
                        }
                        entry = zip.nextEntry
                    }
                }
            // Exact-replace: backup wale hisso ki
            // phone par bachi purani filein mitao.
            // Har mitne wali file pehle journal
            // snapshot me jati hai — fail/maut par
            // rollback/recovery use wapas rakhega.
            // Cron hissa aaya ho toh jobs.json backup
            // me na ho tab bhi purani suchi mitegi
            // aur alarm reconcile hoga.
            requireContinue()
            if (exactSections.isNotEmpty()) {
                val exact = exactReplaceSections(
                    context, filesDir, rollbackDir,
                    backedUp, exactSections,
                    exactKeepRels, cronAlarmIds
                )
                exactDeleted = exact.first
                if (exact.second) {
                    cronJobsPresent = true
                }
            }
            requireContinue()
            val settings = settingsText
            if (settings != null) {
                settingsSnapshot =
                    snapshotSafeSettings(context, settings)
                if (!journalSettingsSnapshot(
                        rollbackDir, settingsSnapshot
                    )
                ) {
                    throw IllegalStateException(
                        "settings ki suraksha-journal " +
                            "nahi likhi gayi"
                    )
                }
                if (!applySafeSettingsJson(
                        context, settings
                    )
                ) {
                    throw IllegalStateException(
                        "safe settings lagi nahi"
                    )
                }
                settingsApplied = true
            }
            // Chat sabse aakhir me — file/settings
            // fail hon toh chat achhuti rahegi.
            requireContinue()
            val chat = chatText
            if (chat != null) {
                chatResult = importChatsToDb(context, chat)
                if (chatResult[0] < 0) {
                    throw IllegalStateException(
                        "chat import nahi hua"
                    )
                }
            }
            // Sab lag gaya: complete nishan, phir dabba
            // mitega. Nishan na lage tab bhi dabba
            // mitna hi commit hai — beech me maut par
            // recovery purana wapas karegi, mix nahi
            // chhodegi (chat merge dobara chal sakta
            // hai, woh dedup wala hai).
            smartJournalAppend(rollbackDir, "complete")
            journalResolved = true
        } catch (error: Throwable) {
            if (cronJobsPresent) {
                // Rollback se pehle ke id bhi jama
                // karo: restore ke beech bana kaam
                // rollback me file se jayega, uska
                // alarm bhi katna chahiye.
                cronAlarmIds.addAll(cronJobIds(context))
            }
            val rollbackOk = rollbackRestore(
                context, filesDir, rollbackDir,
                backedUp, settingsSnapshot
            )
            if (cronJobsPresent) {
                // Alarm ab asal (rollback ke baad
                // wali) file se milao. Restore fail
                // hi rahega — reconcile ki galti use
                // safal nahi banayegi aur asal wajah
                // bhi nahi dabayegi (reconcileCronAlarms
                // apni galti jaal me rakhta hai).
                reconcileCronAlarms(context, cronAlarmIds)
            }
            // Rollback pura ho tabhi journal resolved;
            // aadha rahe toh dabba+journal bachega aur
            // agli recovery wahi se koshish karegi.
            journalResolved = rollbackOk
            // Rollback aadha raha ho toh wahi sach:
            // pehle copy gayab/likhai fail par bhi
            // "wapas rakh di" ka jhootha bharosa milta tha.
            throw IllegalStateException(
                (if (rollbackOk) {
                    "purani haalat wapas rakh di ("
                } else {
                    "restore fail hua aur purani " +
                        "haalat poori wapas nahi aayi ("
                }) +
                    (error.message ?: "wajah nahi mili") +
                    ")"
            )
        } finally {
            smartRestoreActive.set(false)
            if (journalResolved) {
                try {
                    deleteTreeNoFollow(rollbackDir)
                } catch (ignored: Throwable) {
                }
            }
        }
        if (cronJobsPresent) {
            // Restore pakka ho gaya, ab alarm asal
            // suchi se milao (BackupTools restore wala
            // hi reconcile) — jobs.json hu-ba-hu wahi
            // raha ho tab bhi, taaki pehle se bigda
            // alarm-drift theek ho jaye: chalu kaam
            // par taaza samay, hata/band par cancel,
            // chalta worker kata nahi jayega (uski
            // aakhri likhai phir schedule karegi) aur
            // band kaam zinda nahi hoga (reconcile
            // taaza haalat padh kar hi faisla karta
            // hai). Galti restore ko fail nahi karegi
            // — natija neeche imaandari se bola jayega.
            cronAlarmsOk = reconcileCronAlarms(
                context, cronAlarmIds
            )
        }
        // Restore ke baad Downloads copy: purane zip
        // me rahasya entry (.env/key) ho sakti hai —
        // restore use lagata nahi, par kachcha zip
        // mirror karne se woh shared Downloads me
        // pad jati thi. Saaf karke hi mirror hoga.
        val mirrorOk = mirrorRestoreZip(context, zipFile)
        val chatSkipped = chatResult.getOrElse(2) { 0 }
        return RestoreResult(
            (if (secretSkipped > 0 || chatSkipped > 0) {
                "Restore adhura raha! "
            } else {
                "Restore poora! "
            }) +
            "${chatResult[0]} nayi chat " +
            "(${chatResult[1]} messages), $filesRestored " +
            "memory/workspace files" +
            if (settingsApplied) {
                ", safe settings bhi lag gayi."
            } else {
                "."
            } +
            if (!mirrorOk) {
                " Downloads me copy nahi bani, asal " +
                    "restore ho gaya hai."
            } else {
                ""
            } +
            when (cronAlarmsOk) {
                true -> " Samay wale kaam ke alarm phir " +
                    "lag gaye."
                false -> " Samay wale kaam ke kuch alarm " +
                    "nahi lag paye — Jobs me dekho."
                null -> ""
            } +
            if (secretSkipped > 0) {
                " $secretSkipped file rahasya-jaisi " +
                    "lagne par nahi lagi — woh cloud " +
                    "copy me hi rahengi, isliye Drive " +
                    "restore-check chalu rakha gaya hai " +
                    "taaki auto-sync unhe kuchle nahi."
            } else {
                ""
            } +
            if (chatSkipped > 0) {
                " $chatSkipped chat phone wali baat se " +
                    "alag badhi hui thi, isliye backup " +
                    "ke naye message usme nahi jude — " +
                    "woh cloud copy me hi hain, Drive " +
                    "restore-check chalu rakha gaya hai."
            } else {
                ""
            } +
            if (exactDeleted > 0) {
                " Backup me na hone par $exactDeleted " +
                    "purani plugin/skill/cron/MCP file " +
                    "mit gayi."
            } else {
                ""
            } +
            " App dobara kholne par saari purani chat " +
            "dikhengi.",
            secretSkipped,
            chatSkipped
        )
    }

    /**
     * Backup me aaye hisso (plugins/skills/cron/mcp)
     * ki phone par bachi woh filein mitao jo backup
     * me nahi hain. Har file mitne se pehle journal
     * snapshot me jati hai (snapshotForRollback),
     * isliye fail/process-maut par rollback/recovery
     * purana wapas rakhta hai. Rahasya-raaste wali
     * phone file (.env/token naam aadi — backup me
     * kabhi jati hi nahi) nahi mit-ti; plugin/
     * skill/cron/MCP ki asal suchi wali file phir
     * bhi mit-ti hai, isliye mita hissa zinda nahi
     * rehta. Symlink ke peeche kabhi nahi jata:
     * link khud ek entry hai, snapshot uska asal
     * raasta na mile toh restore rukega, bahar ki
     * file kabhi nahi mitegi.
     * Natija: [miti filein, cron hissa chhua].
     */
    private fun exactReplaceSections(
        context: Context,
        filesDir: File,
        rollbackDir: File,
        backedUp: MutableMap<String, Boolean>,
        sections: Set<String>,
        keepRels: Set<String>,
        cronAlarmIds: MutableSet<String>
    ): Pair<Int, Boolean> {
        var deleted = 0
        var cronTouched = false
        for (section in sections) {
            val sectionDeleted = withStoreLock(
                context, section
            ) {
                if (section == "cron") {
                    cronAlarmIds.addAll(
                        cronJobIds(context)
                    )
                }
                val root = File(filesDir, section)
                if (!root.exists() &&
                    !java.nio.file.Files.isSymbolicLink(
                        root.toPath()
                    )
                ) {
                    0
                } else {
                    // Hissa khud symlink ho ya asal
                    // raasta alag ho toh ruk jao —
                    // bahar ki filein nahi mitengi.
                    if (java.nio.file.Files
                            .isSymbolicLink(root.toPath()) ||
                        restoredTarget(filesDir, section) ==
                        null && root.isDirectory
                    ) {
                        throw IllegalStateException(
                            "restore roka gaya — " +
                                section +
                                " folder ka raasta " +
                                "surakshit nahi hai"
                        )
                    }
                    if (!root.isDirectory) {
                        // Hissa file ke roop me pada hai:
                        // backup ki filein lag hi nahi
                        // payi hongi (likhai fail), yaha
                        // kuch mitana nahi hai.
                        0
                    } else {
                        val doomed = mutableListOf<String>()
                        val dirs = mutableListOf<File>()
                        // §466: recursion + listFiles()
                        // bina seema ke tha — chauda
                        // folder poora array memory me,
                        // gehra folder stack overflow,
                        // aur listFiles-null (apadhya
                        // folder) chup-chaap adhura
                        // exact-replace safal bol deta
                        // tha. Ab heap stack + stream
                        // ek-ek; seema/apadhya par
                        // kataav NAHI, fail-closed rukna
                        // (aadhi filein mitakar "poora"
                        // bolna galat hoga) — collect-
                        // pehle kram hai, isliye rukne
                        // par is hisse me kuch mitne se
                        // pehle rollback hoga.
                        var scanned = 0
                        val stack = ArrayDeque<
                            Triple<File, String, Int>>()
                        stack.addLast(
                            Triple(root, section, 0)
                        )
                        while (stack.isNotEmpty()) {
                            val (dir, prefix, depth) =
                                stack.removeLast()
                            if (depth > 64) {
                                throw IllegalStateException(
                                    "restore roka gaya — " +
                                        section +
                                        " folder hadd se " +
                                        "gehra hai"
                                )
                            }
                            try {
                                java.nio.file.Files
                                    .newDirectoryStream(
                                        dir.toPath()
                                    ).use { entries ->
                                        for (entryPath in
                                            entries) {
                                            if (++scanned >
                                                20_000) {
                                                throw IllegalStateException(
                                                    "restore " +
                                                        "roka " +
                                                        "gaya — " +
                                                        section +
                                                        " me " +
                                                        "hadd se " +
                                                        "zyada " +
                                                        "filein " +
                                                        "hain"
                                                )
                                            }
                                            val child =
                                                entryPath
                                                    .toFile()
                                            val rel =
                                                prefix + "/" +
                                                    child.name
                                            if (java.nio.file
                                                    .Files
                                                    .isSymbolicLink(
                                                        child
                                                            .toPath()
                                                    ) ||
                                                child.isFile
                                            ) {
                                                if (rel !in
                                                    keepRels &&
                                                    !isSecretRelPath(
                                                        rel
                                                    ) &&
                                                    !isBlockedRestoreRel(
                                                        rel
                                                    )
                                                ) {
                                                    doomed.add(
                                                        rel
                                                    )
                                                }
                                            } else if (child
                                                    .isDirectory
                                            ) {
                                                dirs.add(child)
                                                stack.addLast(
                                                    Triple(
                                                        child,
                                                        rel,
                                                        depth + 1
                                                    )
                                                )
                                            }
                                        }
                                    }
                            } catch (error:
                                IllegalStateException) {
                                throw error
                            } catch (error: Throwable) {
                                throw IllegalStateException(
                                    "restore roka gaya — " +
                                        section +
                                        " ka folder padha " +
                                        "nahi gaya",
                                    error
                                )
                            }
                        }
                        var count = 0
                        for (rel in doomed) {
                            val target =
                                restoredTarget(filesDir, rel)
                            if (target == null ||
                                !snapshotForRollback(
                                    filesDir, rollbackDir,
                                    rel, backedUp
                                )
                            ) {
                                throw IllegalStateException(
                                    "restore roka gaya — " +
                                        "purani file ki " +
                                        "suraksha copy " +
                                        "nahi bani"
                                )
                            }
                            if (target.exists() &&
                                !target.delete() &&
                                target.exists()
                            ) {
                                throw IllegalStateException(
                                    "restore roka gaya — " +
                                        "purani file miti nahi"
                                )
                            }
                            count++
                        }
                        // Khaali bache folder saaf karo
                        // (gehra pehle); rollback inhe
                        // wapas nahi banata, khaali
                        // folder ka koi asar nahi hota.
                        for (dir in dirs.sortedByDescending {
                            it.path.length
                        }) {
                            try {
                                // §466: khaali-jaanch ke
                                // liye poora listFiles
                                // array nahi — pehla
                                // baccha hi kaafi hai.
                                val empty = java.nio.file
                                    .Files
                                    .newDirectoryStream(
                                        dir.toPath()
                                    ).use { entries ->
                                        !entries.iterator()
                                            .hasNext()
                                    }
                                if (empty) {
                                    dir.delete()
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                        count
                    }
                }
            }
            deleted += sectionDeleted
            if (section == "cron") {
                cronTouched = true
                cronAlarmIds.addAll(cronJobIds(context))
            }
        }
        return deleted to cronTouched
    }

    /** Abhi ki cron suchi ke id; suchi kharab ho
     *  toh khaali (purane id pata nahi chal sakte —
     *  unke bache alarm fire hokar daawa-gate par
     *  ruk jayenge, BackupTools restoreSwap wala
     *  hi bartav). CronStore ke taale ke andar se
     *  bhi bulaya ja sakta hai (taala reentrant). */
    private fun cronJobIds(context: Context): List<String> =
        try {
            CronStore(context).allOrNull()?.map { it.id }
                ?: emptyList()
        } catch (ignored: Throwable) {
            emptyList()
        }

    /**
     * Alarm asal cron file se milao. [knownIds] me
     * har woh id hai jiska alarm bacha ho sakta hai
     * (restore se pehle, restored, beech me bana);
     * aakhri suchi yahi taaza padhi jati hai, isliye
     * safal restore aur rollback dono par yahi
     * sahi hai. Kharab suchi par saare jaane hue
     * alarm band honge aur scheduleAll ki bell
     * khabar degi. True = saare chalu alarm lag
     * gaye. Galti bahar nahi jayegi.
     */
    private fun reconcileCronAlarms(
        context: Context,
        knownIds: Set<String>
    ): Boolean = try {
        val current = try {
            CronStore(context).allOrNull()
        } catch (ignored: Throwable) {
            null
        }
        val currentIds = current?.map { it.id }
            ?: emptyList()
        CronScheduler.reconcileAfterRestore(
            context.applicationContext,
            (knownIds + currentIds).distinct(),
            currentIds,
            current == null
        )
    } catch (error: Throwable) {
        try {
            CrashRecorder.record(
                context,
                "SmartMemoryBackup.reconcileCronAlarms",
                error
            )
        } catch (ignored: Throwable) {
        }
        false
    }


    // --------------------------------------------------
    // Drive-restore journal (process-maut recovery)
    // --------------------------------------------------

    // Is process me restore lag raha hai: recovery
    // use beech me ulta nahi karegi, aur backup/
    // snapshot mix haalat nahi lega (false milega).
    private val smartRestoreActive = AtomicBoolean(false)
    private val smartRecoverLock = Any()

    private fun smartJournalEncode(value: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun smartJournalDecode(value: String): String? =
        try {
            String(
                java.util.Base64.getUrlDecoder().decode(value),
                Charsets.UTF_8
            )
        } catch (ignored: Throwable) {
            null
        }

    /** Journal kataar fsync ke saath jodo. */
    private fun smartJournalAppend(
        rollbackDir: File, line: String
    ): Boolean = try {
        java.io.FileOutputStream(
            File(rollbackDir, "journal.txt"), true
        ).use { out ->
            out.write(
                (line + "\n").toByteArray(Charsets.UTF_8)
            )
            out.fd.sync()
        }
        true
    } catch (ignored: Throwable) {
        false
    }

    /** Settings ki purani haalat journal me — lagane
     *  se pehle. Sirf safe-allowlist key hi yaha aati
     *  hain (snapshotSafeSettings wahi chunta hai),
     *  rahasya kabhi journal me nahi. */
    private fun journalSettingsSnapshot(
        rollbackDir: File,
        snapshot: Pair<Map<String, Any?>, Set<String>>?
    ): Boolean {
        if (snapshot == null) return true
        for ((key, value) in snapshot.first) {
            val present = key in snapshot.second
            val type = when (value) {
                is String -> "S"
                is Boolean -> "B"
                is Float -> "F"
                is Int -> "I"
                is Long -> "L"
                else -> "X"
            }
            val encoded = if (present && type != "X") {
                smartJournalEncode(value.toString())
            } else {
                "-"
            }
            if (!smartJournalAppend(
                    rollbackDir,
                    "setting\t" + smartJournalEncode(key) +
                        "\t" + if (present) "1" else "0" +
                        "\t" + type + "\t" + encoded
                )
            ) {
                return false
            }
        }
        return true
    }

    /**
     * Beech me mara Drive-restore purana wapas karo.
     * Bulane wala ShellBackupGate pakde hoga (restore/
     * backup/auto-snapshot sab wahi darwaza lete hain).
     * Journal wala dabba: manifest se rollback, pura
     * ho tabhi dabba mitega. Bina-journal purana dabba
     * (journal se pehle ke version ka): andar ki har
     * copy wapas — jo file restore ne nayi banayi thi
     * uska nishan nahi hai, woh reh sakti hai (purani
     * seema, imaandar). Kuch na ho paye toh false aur
     * dabba bacha rahega — umar dekh kar kabhi nahi
     * mitega, aur mix haalat par backup/sync nahi
     * chalega.
     */
    internal fun recoverInterruptedRestore(
        context: Context
    ): Boolean = synchronized(smartRecoverLock) {
        if (smartRestoreActive.get()) return false
        try {
            val filesDir = context.filesDir.canonicalFile
            val dirs = filesDir.listFiles()
                ?.filter {
                    it.isDirectory && it.name.startsWith(
                        ".restore-rollback-"
                    )
                }
                ?.sortedBy { it.name }
                ?: return true
            for (dir in dirs) {
                if (java.nio.file.Files.isSymbolicLink(
                        dir.toPath()
                    )
                ) {
                    return false
                }
                val journal = File(dir, "journal.txt")
                val backedUp =
                    LinkedHashMap<String, Boolean>()
                val settingValues =
                    HashMap<String, Any?>()
                val settingPresent = HashSet<String>()
                var hasSettings = false
                if (journal.isFile &&
                    !java.nio.file.Files.isSymbolicLink(
                        journal.toPath()
                    )
                ) {
                    // §465: BackupTools wala hi niyam —
                    // poora journal memory me nahi, do
                    // streaming pass.
                    var complete = false
                    journal.bufferedReader(Charsets.UTF_8)
                        .useLines { seq ->
                            for (line in seq) {
                                if (line == "complete") {
                                    complete = true
                                    break
                                }
                            }
                        }
                    if (complete) {
                        deleteTreeNoFollow(dir)
                        continue
                    }
                    journal.bufferedReader(Charsets.UTF_8)
                        .useLines { seq ->
                    for (line in seq) {
                        val parts = line.split('\t')
                        when (parts.getOrNull(0)) {
                            "file" -> if (parts.size == 3) {
                                val rel = smartJournalDecode(
                                    parts[1]
                                )
                                if (rel != null &&
                                    normalizeRelPath(rel) ==
                                        rel &&
                                    isAllowedTopItem(rel) &&
                                    !isBlockedRestoreRel(rel) &&
                                    rel !=
                                        "settings_safe.json" &&
                                    rel !in backedUp
                                ) {
                                    backedUp[rel] =
                                        parts[2] == "1"
                                }
                            }
                            "setting" -> if (parts.size == 5) {
                                val key = smartJournalDecode(
                                    parts[1]
                                )
                                if (key != null &&
                                    (key in SAFE_PREF_KEYS ||
                                        key.startsWith(
                                            "power_on_"
                                        )) &&
                                    !isSecretKeyName(key)
                                ) {
                                    hasSettings = true
                                    val raw =
                                        smartJournalDecode(
                                            parts[4]
                                        )
                                    val value: Any? =
                                        when (parts[3]) {
                                            "S" -> raw
                                            "B" -> raw
                                                ?.toBooleanStrictOrNull()
                                            "F" -> raw
                                                ?.toFloatOrNull()
                                            "I" -> raw
                                                ?.toIntOrNull()
                                            "L" -> raw
                                                ?.toLongOrNull()
                                            else -> null
                                        }
                                    if (parts[2] == "1" &&
                                        value != null
                                    ) {
                                        settingPresent.add(key)
                                        settingValues[key] =
                                            value
                                    } else {
                                        settingValues[key] = null
                                    }
                                }
                            }
                        }
                    }
                        }
                } else {
                    // Bina journal: andar ki copyein hi
                    // manifest hain (purana version).
                    dir.walkTopDown()
                        .filter { it.isFile }
                        .forEach { file ->
                            val rel = file.relativeTo(dir)
                                .path.replace(
                                    File.separatorChar, '/'
                                )
                            if (normalizeRelPath(rel) ==
                                    rel &&
                                isAllowedTopItem(rel) &&
                                !isBlockedRestoreRel(rel) &&
                                rel != "settings_safe.json"
                            ) {
                                backedUp[rel] = true
                            }
                        }
                }
                val cronIds = if (
                    "cron/jobs.json" in backedUp
                ) {
                    cronJobIds(context).toMutableSet()
                } else {
                    mutableSetOf()
                }
                val ok = rollbackRestore(
                    context, filesDir, dir, backedUp,
                    if (hasSettings) {
                        Pair(settingValues, settingPresent)
                    } else {
                        null
                    }
                )
                if (!ok) return false
                if (cronIds.isNotEmpty() ||
                    "cron/jobs.json" in backedUp
                ) {
                    cronIds.addAll(cronJobIds(context))
                    reconcileCronAlarms(context, cronIds)
                }
                deleteTreeNoFollow(dir)
            }
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * [rel] badalne se pehle purani copy rollback
     * dabbe me rakho (sirf pehli baar — zip me wahi
     * file do baar ho toh asal purani hi bache).
     */
    private fun snapshotForRollback(
        filesDir: File,
        rollbackDir: File,
        rel: String,
        backedUp: MutableMap<String, Boolean>
    ): Boolean = try {
        if (backedUp.containsKey(rel)) {
            true
        } else {
            val canonical =
                restoredTarget(filesDir, rel)
            if (canonical == null) {
                false
            } else if (canonical.exists() &&
                !canonical.isFile
            ) {
                // Nishana folder (ya file-na-hone wali
                // cheez) hai, backup me waha file hai:
                // journal se PEHLE ruko. Pehle yeh
                // "file thi hi nahi" (0) journal ho
                // jata tha, likhai folder par fail,
                // rollback ka delete bhare folder par
                // fail — journal kabhi resolved nahi,
                // recovery har baar wahi atak kar
                // backup/restore hamesha rok deti thi.
                false
            } else if (canonical.isFile) {
                val copy = File(rollbackDir, rel)
                // Atomic+fsync: aadhi copy rollback ke
                // samay asal file ko kuchal deti thi.
                if (!AtomicWrite.copyFrom(
                        canonical, copy
                    )
                ) {
                    false
                } else {
                    backedUp[rel] = true
                    // Likhai se pehle journal (fsync):
                    // journal na lage toh file nahi
                    // badlegi.
                    smartJournalAppend(
                        rollbackDir,
                        "file\t" + smartJournalEncode(rel) +
                            "\t1"
                    )
                }
            } else {
                backedUp[rel] = false
                smartJournalAppend(
                    rollbackDir,
                    "file\t" + smartJournalEncode(rel) +
                        "\t0"
                )
            }
        }
    } catch (ignored: Throwable) {
        false
    }

    /**
     * Fail hue restore ki purani haalat wapas lao.
     * Natija: sab file+settings wapas aaye ya nahi —
     * bulane wala sandesh isi par imaandar rakhta hai.
     */
    private fun rollbackRestore(
        context: Context,
        filesDir: File,
        rollbackDir: File,
        backedUp: Map<String, Boolean>,
        settingsSnapshot:
            Pair<Map<String, Any?>, Set<String>>?
    ): Boolean {
        var allOk = true
        for ((rel, existed) in
            backedUp.entries.reversed()) {
            try {
                // Rollback bhi wahi store-taala lega:
                // taale ke bahar purani file wapas
                // likhne se beech me chalta badlav
                // restored suchi padh kar rollback ke
                // baad use phir kuchal deta tha.
                val oneOk = withStoreLock(context, rel) {
                    val canonical =
                        restoredTarget(filesDir, rel)
                    if (canonical == null) {
                        false
                    } else if (existed) {
                        // Atomic+fsync copy: seedha upar
                        // likhne se rollback ke beech
                        // mare toh asal bhi gaya, restored
                        // bhi kata. Copy gayab = nakami,
                        // chup-chaap chhodna nahi.
                        AtomicWrite.copyFrom(
                            File(rollbackDir, rel),
                            canonical
                        )
                    } else if (!canonical.exists()) {
                        true
                    } else if (canonical.isDirectory) {
                        // Pehle se pada bhara folder
                        // restore ne badla hi nahi tha
                        // (purana journal use "thi hi
                        // nahi" bolta tha): khaali ho toh
                        // hatao, bhara ho toh waisa hi
                        // chhodo — rollback safal mana
                        // jayega, warna recovery usi
                        // journal par hamesha atki
                        // rehti thi. Andar ki filein
                        // kabhi zor se nahi mitengi.
                        canonical.delete()
                        true
                    } else {
                        canonical.delete()
                    }
                }
                if (!oneOk) allOk = false
            } catch (ignored: Throwable) {
                allOk = false
            }
        }
        val snapshot = settingsSnapshot ?: return allOk
        try {
            val prefs = context.applicationContext
                .getSharedPreferences(
                    "assistant_settings",
                    Context.MODE_PRIVATE
                )
            val editor = prefs.edit()
            for ((key, value) in snapshot.first) {
                if (key !in snapshot.second) {
                    editor.remove(key)
                } else {
                    when (value) {
                        is String ->
                            editor.putString(key, value)
                        is Boolean ->
                            editor.putBoolean(key, value)
                        is Float ->
                            editor.putFloat(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        else -> editor.remove(key)
                    }
                }
            }
            if (!editor.commit()) allOk = false
        } catch (ignored: Throwable) {
            allOk = false
        }
        return allOk
    }

    /**
     * Settings lagane se pehle unhi key ki purani
     * value (aur kaun si thi hi nahi) yaad rakho.
     * Natija: [key -> purani value, maujood key].
     */
    private fun snapshotSafeSettings(
        context: Context,
        text: String
    ): Pair<Map<String, Any?>, Set<String>> {
        val values = HashMap<String, Any?>()
        val present = HashSet<String>()
        try {
            val prefJson = JSONObject(text)
                .optJSONObject("prefs") ?: return Pair(
                values, present
            )
            val prefs = context.applicationContext
                .getSharedPreferences(
                    "assistant_settings",
                    Context.MODE_PRIVATE
                )
            val keys = prefJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val allowed = key in SAFE_PREF_KEYS ||
                    key.startsWith("power_on_")
                if (!allowed || isSecretKeyName(key)) {
                    continue
                }
                if (!isSafePrefValue(
                        key, prefJson.opt(key)
                    )
                ) {
                    continue
                }
                if (prefs.contains(key)) {
                    present.add(key)
                    values[key] = prefs.all[key]
                } else {
                    values[key] = null
                }
            }
        } catch (ignored: Throwable) {
        }
        return Pair(values, present)
    }

    /** Restore ka asal nishana (§373): canonical
     *  raasta rel se bilkul milna chahiye. Phone
     *  par pada symlink (workspace/x.txt ->
     *  ../cron/jobs.json) masoom entry ko asal
     *  cron/settings file par likh deta tha —
     *  anumati dabba, critical jaanch, sab rel
     *  naam par the, alias teeno paar kar jata
     *  tha. Na mile toh null, kuch nahi badlega. */
    private fun restoredTarget(
        filesDir: File,
        rel: String
    ): File? = try {
        val base = filesDir.canonicalFile
        val canonical = File(base, rel).canonicalFile
        val canonicalRel = canonical.path
            .removePrefix(base.path + File.separator)
            .replace(File.separatorChar, '/')
        if (canonicalRel == rel) canonical else null
    } catch (ignored: Throwable) {
        null
    }

    private fun writeRestoredFile(
        filesDir: File,
        rel: String,
        bytes: ByteArray
    ): Boolean = try {
        val canonical = restoredTarget(filesDir, rel)
        if (canonical == null) {
            false
        } else {
            // AtomicWrite: tmp+fsync+rename. Pehle tmp
            // bina fsync tha (bijli jaye toh renamed
            // khaali file) aur rename fail par asal
            // delete karke dobara koshish — us beech
            // mare toh asal gaya, sirf rollback copy
            // bachi. Ab rename fail = asal waisi hi.
            AtomicWrite.bytes(canonical, bytes)
        }
    } catch (ignored: Throwable) {
        false
    }

    private fun normalizeRelPath(name: String): String? {
        // §479: lamba naam yahi rukega — har zip loop
        // (enrich/describe/restore/mirror) isse guzarta
        // hai, naam kisi set me jama nahi hoga.
        if (name.length > MAX_ENTRY_NAME_CHARS) {
            return null
        }
        val parts = name.replace('\\', '/').split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) {
            return null
        }
        return parts.joinToString("/")
    }

    // Snapshot ke folder-hisse aur file-hisse alag:
    // restore me "memory" naam ki FILE aa jaye toh
    // yaad wala folder hi khatam ho jata tha (append
    // hamesha fail, screen kharab), aur
    // "goals.json/evil" goals.json ko folder bana
    // deta tha. Folder-hissa sirf uske andar ki file
    // bankar aayega, file-hissa sirf pakka wahi naam.
    private val SNAPSHOT_DIRS = setOf(
        "memory", "skills", "workspace", "cron",
        "plugins", "mcp", "checkpoints"
    )

    // Restore par exact-replace wale hisse: backup
    // me hissa ho toh phone ki us hisse ki baaki
    // filein mitengi (dabba yahi bolta hai).
    private val EXACT_REPLACE_DIRS = setOf(
        "plugins", "skills", "cron", "mcp"
    )
    private val SNAPSHOT_FILES = setOf(
        "goals.json", "kanban.json", "learnings.json",
        "jenna-todo.json", "usage.json"
    )

    private fun isAllowedTopItem(rel: String): Boolean {
        val top = rel.substringBefore('/')
        return (top in SNAPSHOT_DIRS && '/' in rel) ||
            rel in SNAPSHOT_FILES ||
            rel == "settings_safe.json" ||
            rel == "CHAT_TIMELINE_READABLE.txt"
    }

    /**
     * Ek hisse/file ka kaam usi store ke taale me
     * jo uske aam badlav lete hain (BackupTools
     * wala hi niyam) — restore ki likhai/rollback
     * aur tasveer-seema paar backup ki padhai
     * dono. [rel] restore wali file ("cron/jobs.json")
     * bhi ho sakti hai aur backup wala poora hissa
     * ("cron") bhi. Taale ke bahar swap ho toh
     * beech me chalta badlav purani suchi padh kar
     * swap ke baad wahi purani suchi restored file
     * par likh deta tha — restore chup-chaap ulta,
     * aur woh badlav bhi kho jata tha.
     * Har file/hisse par ek hi taala lagta hai, do
     * taale ek saath kabhi nahi (saare taale ek
     * saath sirf withAllStoreLocks leta hai, pakke
     * kram me) — isliye taala-kram ka deadlock
     * nahi banta (workspace ke andar se checkpoint
     * taala lene wala patch/rollback raasta isse
     * alag hai, waha kram hamesha workspace pehle
     * hai).
     * Restore me workspace file-dar-file band hai,
     * poora folder ek taale me nahi: badi copy ke
     * beech saari likhai atak jati; file ke star
     * par badlav ya toh restore se pehle (restore
     * use badlega, yahi anumati thi) ya baad me
     * (restored text par lagega) — BackupTools
     * wala hi niyam.
     */
    private fun <T> withStoreLock(
        context: Context,
        rel: String,
        block: () -> T
    ): T = when {
        rel == "goals.json" -> GoalStore.locked(block)
        rel == "kanban.json" -> KanbanStore.locked(block)
        rel == "learnings.json" ->
            LearningStore.locked(block)
        rel == "usage.json" -> UsageStore.locked(block)
        rel == "jenna-todo.json" ->
            todoLocked(context, block)
        rel == "memory" || rel.startsWith("memory/") ->
            MemoryFiles(context).locked(block)
        rel == "skills" || rel.startsWith("skills/") ->
            SkillStore(context).locked(block)
        rel == "cron" || rel.startsWith("cron/") ->
            CronStore(context).locked(block)
        rel == "plugins" || rel.startsWith("plugins/") ->
            synchronized(PluginStore.LOCK) { block() }
        rel == "mcp" || rel.startsWith("mcp/") ->
            McpStore.locked(block)
        rel == "checkpoints" ||
            rel.startsWith("checkpoints/") ->
            Checkpoints.locked(block)
        rel == "workspace" ||
            rel.startsWith("workspace/") ->
            synchronized(WorkspaceFileLock.lock) {
                block()
            }
        else -> block()
    }

    /**
     * Snapshot backups/exports folder kabhi nahi leta,
     * toh restore bhi unke andar nahi likhega — warna
     * zip workspace/backups me nakli backup rakh sakta
     * tha jo asal backup jaisa dikhta. Sirf chat JSON
     * ka pakka raasta chhuta hai.
     */
    private fun isBlockedRestoreRel(rel: String): Boolean {
        if (rel ==
            "workspace/exports/sessions_full_backup.json"
        ) {
            return false
        }
        // Aakhri hissa bhi (§386): "workspace/backups"
        // naam ki FILE ban jaye toh aage ke saare
        // backup band ho jate the (mkdirs fail) aur
        // FileTools se woh mit bhi nahi sakti thi.
        val parts = rel.split('/')
        return parts.any {
            it == "backups" || it == "exports"
        }
    }

    /**
     * Chhodi entry ka bacha hissa ginati ke saath
     * khaali padho (§386). Bina padhe nextEntry par
     * jane se ZipInputStream use bina seema inflate
     * karta tha — ek chhodi entry (10GB zeros) CPU
     * ghanto kha sakti thi. Kul seema paar ho toh
     * false, bulane wala turant rukega.
     */
    private fun drainZipEntry(
        zip: ZipInputStream,
        budget: LongArray
    ): Boolean {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) return true
            budget[0] = budget[0] + read
            if (budget[0] > MAX_RESTORE_TOTAL_BYTES) {
                return false
            }
        }
    }

    // --------------------------------------------------
    // Band dabbe (archive) ke andar rahasya jaanch
    // --------------------------------------------------
    // Pehle sirf bahari naam + kachcha (compressed)
    // scrub tha: zip/tar.gz ke andar .env/key
    // compressed hone se jaal se bach kar Drive/
    // Downloads chali jati thi. Ab zip-jaisi
    // (zip/jar/apk/aar/epub/office), gzip aur tar
    // andar khul kar jaanche jate hain — andar ke
    // naam bhi, content bhi, ghonsla-archive bhi
    // (depth seema ke saath). Jo dabba khul hi
    // nahi sakta (7z/rar/bz2/xz/zstd) woh chup-
    // chaap surakshit nahi mana jayega: bulane
    // wala use chhod kar adhura-backup chetaavni
    // dega. Seemayein sakht hain taaki zip-bomb
    // phone na phansaye: kul khula aakar, entry
    // ginati aur ghonsla-depth sab bandhe hain;
    // seema paar = unscannable, surakshit nahi.
    private const val ARCHIVE_CLEAN = 0
    private const val ARCHIVE_SECRET = 1
    private const val ARCHIVE_UNSCANNABLE = 2
    private const val MAX_ARCHIVE_SCAN_BYTES =
        64L * 1024L * 1024L
    private const val MAX_ARCHIVE_ENTRY_BYTES =
        32L * 1024L * 1024L
    private const val MAX_ARCHIVE_ENTRIES = 2_000
    private const val MAX_ARCHIVE_DEPTH = 3

    private fun isArchiveName(name: String): Boolean {
        val lower = name.lowercase()
        return listOf(
            ".zip", ".jar", ".apk", ".aar", ".epub",
            ".docx", ".xlsx", ".pptx", ".odt", ".ods",
            ".odp", ".tar", ".tar.gz", ".tgz", ".gz",
            ".7z", ".rar", ".bz2", ".xz", ".zst",
            ".lz4", ".cab", ".iso", ".dmg"
        ).any { lower.endsWith(it) }
    }

    /** Shuru ke byte se dabbe ki pehchan. */
    private fun archiveMagic(bytes: ByteArray): String? {
        fun starts(vararg values: Int): Boolean {
            if (bytes.size < values.size) return false
            for (index in values.indices) {
                if ((bytes[index].toInt() and 0xFF) !=
                    values[index]
                ) {
                    return false
                }
            }
            return true
        }
        return when {
            starts(0x50, 0x4B, 0x03, 0x04) ||
                starts(0x50, 0x4B, 0x05, 0x06) ||
                starts(0x50, 0x4B, 0x07, 0x08) -> "zip"
            starts(0x1F, 0x8B) -> "gzip"
            starts(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ->
                "7z"
            starts(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) ->
                "rar"
            starts(0x42, 0x5A, 0x68) -> "bz2"
            starts(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ->
                "xz"
            starts(0x28, 0xB5, 0x2F, 0xFD) -> "zstd"
            bytes.size > 262 &&
                String(
                    bytes, 257, 5, Charsets.ISO_8859_1
                ) == "ustar" -> "tar"
            else -> null
        }
    }

    /**
     * Dabba jaancho: ARCHIVE_CLEAN / SECRET /
     * UNSCANNABLE. Dabba hi na ho toh CLEAN (kachcha
     * scrub bulane wala alag se karta hai).
     * [budget] kul khule aakar ki bachi seema hai,
     * ghonsle me bhi wahi ghategi.
     */
    private fun archiveScanResult(
        name: String,
        bytes: ByteArray,
        depth: Int = 0,
        budget: LongArray =
            longArrayOf(MAX_ARCHIVE_SCAN_BYTES)
    ): Int {
        val lower = name.lowercase()
        val magic = archiveMagic(bytes)
        // §482: aage stub/junk wala renamed zip
        // (data.bin) shuru-magic se nikal jata tha —
        // andar dabaa .env/key backup+Drive par chala
        // jata tha. File me kahin bhi ZIP nishan
        // (PK\x03\x04 / PK\x05\x06) mile toh dabba
        // maano; scan na ho sake toh UNSCANNABLE
        // (skip), kabhi CLEAN nahi.
        fun hasZipMark(): Boolean {
            var i = 0
            while (i + 3 < bytes.size) {
                if (bytes[i] == 0x50.toByte() &&
                    bytes[i + 1] == 0x4B.toByte() &&
                    ((bytes[i + 2] == 0x03.toByte() &&
                        bytes[i + 3] == 0x04.toByte()) ||
                        (bytes[i + 2] == 0x05.toByte() &&
                            bytes[i + 3] == 0x06.toByte()))
                ) return true
                i++
            }
            return false
        }
        val zipLike = magic == "zip" || hasZipMark() ||
            listOf(
            ".zip", ".jar", ".apk", ".aar", ".epub",
            ".docx", ".xlsx", ".pptx", ".odt", ".ods",
            ".odp"
        ).any { lower.endsWith(it) }
        val gzipLike = magic == "gzip" ||
            lower.endsWith(".gz") ||
            lower.endsWith(".tgz")
        val tarLike = magic == "tar" ||
            lower.endsWith(".tar")
        val unscannable = magic in setOf(
            "7z", "rar", "bz2", "xz", "zstd"
        ) || listOf(
            ".7z", ".rar", ".bz2", ".xz", ".zst",
            ".lz4", ".cab", ".iso", ".dmg"
        ).any { lower.endsWith(it) }
        if (!zipLike && !gzipLike && !tarLike &&
            !unscannable
        ) {
            return ARCHIVE_CLEAN
        }
        if (unscannable || depth > MAX_ARCHIVE_DEPTH) {
            return ARCHIVE_UNSCANNABLE
        }
        return try {
            when {
                zipLike -> scanZipArchive(
                    bytes, depth, budget
                )
                gzipLike -> {
                    val opened = gunzipBounded(
                        bytes, budget
                    ) ?: return ARCHIVE_UNSCANNABLE
                    when {
                        archiveMagic(opened) == "tar" ||
                            lower.endsWith(".tar.gz") ||
                            lower.endsWith(".tgz") ->
                            scanTarArchive(
                                opened, depth, budget
                            )
                        archiveMagic(opened) != null ->
                            archiveScanResult(
                                "", opened,
                                depth + 1, budget
                            )
                        hasSecretPlainBytes(opened) ->
                            ARCHIVE_SECRET
                        else -> ARCHIVE_CLEAN
                    }
                }
                else -> scanTarArchive(bytes, depth, budget)
            }
        } catch (ignored: Throwable) {
            // Khulna fail = jaanch nahi hui, surakshit
            // kabhi nahi mana jayega.
            ARCHIVE_UNSCANNABLE
        }
    }

    private fun gunzipBounded(
        bytes: ByteArray,
        budget: LongArray
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        GZIPInputStream(
            ByteArrayInputStream(bytes)
        ).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                budget[0] = budget[0] - read
                if (budget[0] < 0L ||
                    out.size() + read >
                    MAX_ARCHIVE_SCAN_BYTES
                ) {
                    return null
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun scanZipArchive(
        bytes: ByteArray,
        depth: Int,
        budget: LongArray
    ): Int {
        var entries = 0
        ZipInputStream(
            ByteArrayInputStream(bytes)
        ).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries++
                if (entries > MAX_ARCHIVE_ENTRIES) {
                    return ARCHIVE_UNSCANNABLE
                }
                val entryName = entry.name
                    .replace('\\', '/')
                if (!entry.isDirectory) {
                    if (isSecretRelPath(entryName)) {
                        return ARCHIVE_SECRET
                    }
                    val result = scanArchiveEntryStream(
                        entryName, zip, depth, budget
                    )
                    if (result != ARCHIVE_CLEAN) {
                        return result
                    }
                }
                entry = zip.nextEntry
            }
        }
        // Ek bhi entry na khule aur dabba khaali
        // zip bhi na ho toh jaanch adhuri hai.
        if (entries == 0 && bytes.size > 22) {
            return ARCHIVE_UNSCANNABLE
        }
        return ARCHIVE_CLEAN
    }

    /**
     * Zip ke andar ki ek entry: ghonsla-dabba ho
     * (naam ya magic se) toh seema-band bytes me
     * lekar phir jaancho, warna tukdo me scrub.
     */
    private fun scanArchiveEntryStream(
        name: String,
        input: java.io.InputStream,
        depth: Int,
        budget: LongArray
    ): Int {
        val first = ByteArray(8192)
        var firstSize = 0
        while (firstSize < first.size) {
            val read = input.read(
                first, firstSize, first.size - firstSize
            )
            if (read <= 0) break
            firstSize += read
        }
        val head = first.copyOf(firstSize)
        if (isArchiveName(name) ||
            archiveMagic(head) != null
        ) {
            val out = ByteArrayOutputStream()
            out.write(head)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                if (out.size() + read >
                    MAX_ARCHIVE_ENTRY_BYTES
                ) {
                    return ARCHIVE_UNSCANNABLE
                }
                out.write(buffer, 0, read)
            }
            budget[0] = budget[0] - out.size()
            if (budget[0] < 0L) {
                return ARCHIVE_UNSCANNABLE
            }
            val nested = archiveScanResult(
                name, out.toByteArray(), depth + 1, budget
            )
            if (nested != ARCHIVE_CLEAN) return nested
            return if (hasSecretPlainBytes(
                    out.toByteArray()
                )
            ) {
                ARCHIVE_SECRET
            } else {
                ARCHIVE_CLEAN
            }
        }
        var tail = ""
        var chunkBytes = head
        while (true) {
            budget[0] = budget[0] - chunkBytes.size
            if (budget[0] < 0L) {
                return ARCHIVE_UNSCANNABLE
            }
            val chunk = tail + String(
                chunkBytes, Charsets.ISO_8859_1
            )
            val noNul = chunk.replace("\u0000", "")
            if (scrubWithLabels(chunk) != chunk ||
                (noNul.length != chunk.length &&
                    scrubWithLabels(noNul) != noNul)
            ) {
                return ARCHIVE_SECRET
            }
            tail = chunk.takeLast(8192)
            val buffer = ByteArray(64 * 1024)
            val read = input.read(buffer)
            if (read <= 0) break
            chunkBytes = buffer.copyOf(read)
        }
        return ARCHIVE_CLEAN
    }

    /** Tar (ustar) andar ki filein: naam + content,
     *  ghonsla-dabba phir jaanch me. */
    private fun scanTarArchive(
        bytes: ByteArray,
        depth: Int,
        budget: LongArray
    ): Int {
        var offset = 0
        var entries = 0
        while (offset + 512 <= bytes.size) {
            val header = bytes.copyOfRange(
                offset, offset + 512
            )
            if (header.all { it == 0.toByte() }) break
            fun field(from: Int, length: Int): String =
                String(
                    header, from, length,
                    Charsets.ISO_8859_1
                ).trim('\u0000', ' ')
            val namePart = field(0, 100)
            val prefix = field(345, 155)
            val entryName = if (prefix.isEmpty()) {
                namePart
            } else {
                "$prefix/$namePart"
            }.replace('\\', '/')
            // Base-256 size ya kharab ank: andaaz
            // se aage badhna andar ki file chhupa
            // sakta tha — unscannable hi sahi hai.
            if ((header[124].toInt() and 0x80) != 0) {
                return ARCHIVE_UNSCANNABLE
            }
            val sizeText = field(124, 12).trim()
            val size = if (sizeText.isEmpty()) {
                0L
            } else {
                sizeText.toLongOrNull(8)
                    ?: return ARCHIVE_UNSCANNABLE
            }
            if (size < 0L ||
                size > MAX_ARCHIVE_SCAN_BYTES
            ) {
                return ARCHIVE_UNSCANNABLE
            }
            val type = header[156].toInt().toChar()
            val contentStart = offset + 512
            val contentEnd = contentStart + size
            if (contentEnd > bytes.size) {
                return ARCHIVE_UNSCANNABLE
            }
            entries++
            if (entries > MAX_ARCHIVE_ENTRIES) {
                return ARCHIVE_UNSCANNABLE
            }
            budget[0] -= size
            if (budget[0] < 0L) {
                return ARCHIVE_UNSCANNABLE
            }
            if (type == '0' || type == '\u0000' ||
                type == 'L' || type == 'x' ||
                type == 'g'
            ) {
                // L/x/g ka content asal lamba naam/
                // pax header hai — woh bhi naam-jaanch
                // se guzrega, chhupa nahi rahega.
                if (isSecretRelPath(entryName)) {
                    return ARCHIVE_SECRET
                }
                val content = bytes.copyOfRange(
                    contentStart, contentEnd.toInt()
                )
                if ((type == 'L' || type == 'x') &&
                    isSecretRelPath(
                        String(
                            content, Charsets.ISO_8859_1
                        ).trim('\u0000', ' ', '\n')
                    )
                ) {
                    return ARCHIVE_SECRET
                }
                val nested = archiveScanResult(
                    entryName, content, depth + 1, budget
                )
                if (nested != ARCHIVE_CLEAN) return nested
                if (hasSecretPlainBytes(content)) {
                    return ARCHIVE_SECRET
                }
            }
            val padded = (size + 511L) / 512L * 512L
            offset = contentStart + padded.toInt()
        }
        if (entries == 0 && bytes.isNotEmpty()) {
            return ARCHIVE_UNSCANNABLE
        }
        return ARCHIVE_CLEAN
    }

    /**
     * Entry ke andar rahasya-aakar (§386) — enrich
     * wala hi scan, bytes par. Naam masoom ho par
     * andar key ho toh restore use nahi lagayega
     * aur mirror use Downloads nahi bhejega.
     */
    private fun hasSecretBytes(bytes: ByteArray): Boolean {
        // Band dabba ho toh andar bhi jaancho;
        // khul na sake toh bhi surakshit nahi.
        if (archiveScanResult("", bytes) !=
            ARCHIVE_CLEAN
        ) {
            return true
        }
        return hasSecretPlainBytes(bytes)
    }

    private fun hasSecretPlainBytes(
        bytes: ByteArray
    ): Boolean {
        var tail = ""
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(
                bytes.size, offset + 256 * 1024
            )
            val chunk = tail + String(
                bytes, offset, end - offset,
                Charsets.ISO_8859_1
            )
            val noNul = chunk.replace("\u0000", "")
            if (scrubWithLabels(chunk) != chunk ||
                (noNul.length != chunk.length &&
                    scrubWithLabels(noNul) != noNul)
            ) {
                return true
            }
            tail = chunk.takeLast(8192)
            offset = end
        }
        return false
    }

    private fun readZipEntryBytes(
        zip: ZipInputStream,
        maxBytes: Long
    ): ByteArray? {
        return try {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray()
        } catch (ignored: Throwable) {
            null
        }
    }

    // --------------------------------------------------
    // Download/JennaBackups mirror
    // --------------------------------------------------

    /**
     * Restore wale zip ki Downloads copy, rahasya
     * entry saaf karke. Rahasya na ho toh kachchi
     * copy waisi hi; ho toh cache me saaf zip bana
     * kar wahi mirror — asal zip ko haath nahi.
     * Dohri entry/seema par mirror chhod diya jata
     * hai (restore pehle hi ho chuka hota hai).
     */
    private fun mirrorRestoreZip(
        context: Context,
        zipFile: File
    ): Boolean {
        return try {
            // Naam ke saath andar ka aakar bhi, aur
            // entry wahi jo restore lagata hai
            // (allowlist): shared_prefs/, databases/
            // ya ajnabi entry masoom content ke saath
            // bhi Downloads nahi jayegi. Dohri entry
            // me pehli hi bachegi (restore wala hi
            // niyam), settings_safe sakht dobara
            // chhan kar hi jayegi. Har entry ginati
            // se padhi jati hai (zip-bomb).
            var needsCleanCopy = false
            val badNorms = HashSet<String>()
            val seenNorms = HashSet<String>()
            var settingsReplacement: ByteArray? = null
            val scanBudget = longArrayOf(0L)
            var scanEntries = 0
            ZipInputStream(
                zipFile.inputStream().buffered()
            ).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    scanEntries++
                    if (scanEntries > MAX_RESTORE_ENTRIES) {
                        return false
                    }
                    val norm = normalizeRelPath(entry.name)
                    if (norm == null || entry.isDirectory ||
                        !isRestorableBackupEntry(norm) ||
                        !seenNorms.add(norm)
                    ) {
                        needsCleanCopy = true
                        if (!drainZipEntry(zip, scanBudget)) {
                            return false
                        }
                    } else {
                        val bytes = readZipEntryBytes(
                            zip,
                            when (norm) {
                                "workspace/exports/" +
                                    "sessions_full_backup.json" ->
                                    MAX_CHAT_RESTORE_BYTES
                                "settings_safe.json" ->
                                    256L * 1024L
                                else ->
                                    MAX_RESTORE_ENTRY_BYTES
                            }
                        )
                        if (bytes == null) {
                            // Seema se badi entry: saaf
                            // copy me bhi nahi jayegi.
                            needsCleanCopy = true
                            badNorms.add(norm)
                            if (!drainZipEntry(
                                    zip, scanBudget
                                )
                            ) {
                                return false
                            }
                        } else {
                            scanBudget[0] =
                                scanBudget[0] + bytes.size
                            if (scanBudget[0] >
                                MAX_RESTORE_TOTAL_BYTES
                            ) {
                                return false
                            }
                            if (norm == "settings_safe.json") {
                                val refiltered =
                                    refilterSafeSettingsJson(
                                        bytes
                                    )
                                if (refiltered == null) {
                                    needsCleanCopy = true
                                    badNorms.add(norm)
                                } else if (!refiltered
                                        .contentEquals(bytes)
                                ) {
                                    needsCleanCopy = true
                                    settingsReplacement =
                                        refiltered
                                }
                            } else if (hasSecretBytes(bytes)) {
                                needsCleanCopy = true
                                badNorms.add(norm)
                            }
                        }
                    }
                    entry = zip.nextEntry
                }
            }
            if (!needsCleanCopy) {
                return mirrorToDownloads(
                    context, "Jenna-Latest-Backup.zip",
                    "application/zip"
                ) { out ->
                    zipFile.inputStream().buffered()
                        .use { input -> input.copyTo(out) }
                }
            }
            val tmp = File(
                context.cacheDir,
                "jenna-restore-mirror.zip"
            )
            try {
                var entries = 0
                var total = 0L
                val written = HashSet<String>()
                ZipOutputStream(
                    tmp.outputStream().buffered()
                ).use { out ->
                    val buffer = ByteArray(16 * 1024)
                    ZipInputStream(
                        zipFile.inputStream().buffered()
                    ).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            entries++
                            if (entries >
                                MAX_RESTORE_ENTRIES
                            ) {
                                throw IllegalStateException(
                                    "bahut zyada filein"
                                )
                            }
                            val norm =
                                normalizeRelPath(entry.name)
                            if (norm == null ||
                                entry.isDirectory ||
                                !isRestorableBackupEntry(
                                    norm
                                ) ||
                                norm in badNorms ||
                                !written.add(norm)
                            ) {
                                val drainBudget =
                                    longArrayOf(total)
                                if (!drainZipEntry(
                                        zip, drainBudget
                                    )
                                ) {
                                    throw IllegalStateException(
                                        "backup bahut bada"
                                    )
                                }
                                total = drainBudget[0]
                            } else if (norm ==
                                "settings_safe.json" &&
                                settingsReplacement != null
                            ) {
                                val drainBudget =
                                    longArrayOf(total)
                                if (!drainZipEntry(
                                        zip, drainBudget
                                    )
                                ) {
                                    throw IllegalStateException(
                                        "backup bahut bada"
                                    )
                                }
                                total = drainBudget[0] +
                                    (settingsReplacement?.size ?: 0)
                                if (total >
                                    MAX_RESTORE_TOTAL_BYTES
                                ) {
                                    throw IllegalStateException(
                                        "backup bahut bada"
                                    )
                                }
                                out.putNextEntry(
                                    ZipEntry(norm)
                                )
                                settingsReplacement?.let { out.write(it) }
                                out.closeEntry()
                            } else {
                                out.putNextEntry(
                                    ZipEntry(norm)
                                )
                                while (true) {
                                    val read =
                                        zip.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    if (total >
                                        MAX_RESTORE_TOTAL_BYTES
                                    ) {
                                        throw IllegalStateException(
                                            "backup bahut bada"
                                        )
                                    }
                                    out.write(
                                        buffer, 0, read
                                    )
                                }
                                out.closeEntry()
                            }
                            entry = zip.nextEntry
                        }
                    }
                }
                mirrorToDownloads(
                    context, "Jenna-Latest-Backup.zip",
                    "application/zip"
                ) { out ->
                    tmp.inputStream().buffered()
                        .use { input -> input.copyTo(out) }
                }
            } finally {
                try {
                    tmp.delete()
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Downloads mirror bina achhi copy kaate: pehle
     * IS_PENDING asthayi entry me likho, lambai
     * jaancho, phir publish karke purani copy hatao
     * aur asal naam do. Pehle maujooda entry par
     * "wt" khulta tha — likhai beech me gire toh
     * achhi copy aadhi/khaali reh jati thi.
     * Bachi seema: publish ke baad purani hata kar
     * naam badalne ke beech crash ho toh data
     * asthayi naam wali file me Downloads me hi
     * milega (agli mirror use saaf kar degi),
     * asal naam wali copy us pal nahi hogi.
     */
    private fun mirrorToDownloads(
        context: Context,
        name: String,
        mimeType: String,
        write: (OutputStream) -> Unit
    ): Boolean {
        var tempUri: Uri? = null
        var published = false
        return try {
            if (Build.VERSION.SDK_INT < 29) return false
            val resolver = context.contentResolver
            val relativePath =
                Environment.DIRECTORY_DOWNLOADS +
                    "/JennaBackups"
            val existing = findExistingDownload(
                context, name, relativePath
            )
            // Pichhli crash ki asthayi copy saaf karo.
            deleteStaleMirrorTemps(context, name, relativePath)
            val tempName = name + ".tmp-" +
                System.nanoTime().toString()
            val values = ContentValues()
            values.put(
                MediaStore.Downloads.DISPLAY_NAME, tempName
            )
            values.put(
                MediaStore.Downloads.MIME_TYPE, mimeType
            )
            values.put(
                MediaStore.Downloads.RELATIVE_PATH,
                relativePath
            )
            values.put(MediaStore.Downloads.IS_PENDING, 1)
            val uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: return false
            tempUri = uri
            var written = 0L
            val stream = resolver
                .openOutputStream(uri, "wt") ?: return false
            stream.use { raw ->
                val counting = object : OutputStream() {
                    override fun write(b: Int) {
                        raw.write(b)
                        written++
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int
                    ) {
                        raw.write(b, off, len)
                        written += len
                    }

                    override fun flush() = raw.flush()
                    override fun close() = raw.close()
                }
                write(counting)
                counting.flush()
            }
            // Lambai jaanch: jitna likha, entry me utna
            // hi hona chahiye, warna publish nahi.
            val stored = try {
                resolver.openFileDescriptor(uri, "r")
                    ?.use { it.statSize } ?: -1L
            } catch (ignored: Throwable) {
                -1L
            }
            if (stored != written) return false
            // Publish (abhi asthayi naam se), phir
            // purani copy hata kar asal naam do —
            // achhi copy likhai ke dauraan kabhi
            // nahi katti.
            val publish = ContentValues()
            publish.put(MediaStore.Downloads.IS_PENDING, 0)
            if (resolver.update(uri, publish, null, null) <= 0) {
                return false
            }
            published = true
            if (existing != null &&
                resolver.delete(existing, null, null) <= 0
            ) {
                return false
            }
            val rename = ContentValues()
            rename.put(
                MediaStore.Downloads.DISPLAY_NAME, name
            )
            if (resolver.update(uri, rename, null, null) <= 0) {
                return false
            }
            // Naam takraav par MediaStore chup-chaap
            // "name (1)" bana sakta hai — asal naam
            // mila tabhi safal bolo.
            downloadDisplayName(context, uri) == name
        } catch (ignored: Throwable) {
            false
        } finally {
            // Nakami par asthayi entry peeche nahi
            // chhootegi; publish ho chuki ho aur
            // naam wala kadam gira ho toh data wahi
            // file me hai, use mat mitao.
            val uri = tempUri
            if (uri != null && !published) {
                try {
                    context.contentResolver
                        .delete(uri, null, null)
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    private fun downloadDisplayName(
        context: Context,
        uri: Uri
    ): String? = try {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(0)
            } else {
                null
            }
        }
    } catch (ignored: Throwable) {
        null
    }

    /** Isi mirror ki purani asthayi copy saaf karo. */
    /** §489: ped mitao par symlink ke paar kabhi
     *  nahi (BackupTools wala hi jaal). Kotlin ka
     *  deleteRecursively symlink folder ke andar
     *  ghus kar bahar ka data mita deta tha —
     *  rollback dabbe me symlink ghus jaye toh
     *  safai asal folder uda deti. Heap stack +
     *  256 batch, memory seema-band. */
    private fun deleteTreeNoFollow(file: File) {
        val stack =
            ArrayDeque<Triple<File, Boolean, String>>()
        stack.addLast(Triple(file, false, ""))
        while (stack.isNotEmpty()) {
            val (f, expanded, prevMark) =
                stack.removeLast()
            try {
                if (java.nio.file.Files
                        .isSymbolicLink(f.toPath()) ||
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
                java.nio.file.Files
                    .newDirectoryStream(f.toPath())
                    .use { entries ->
                        for (entry in entries) {
                            if (batch.size >= 256) {
                                more = true
                                break
                            }
                            batch.add(entry.toFile())
                        }
                    }
                val mark = if (batch.isEmpty()) {
                    ""
                } else {
                    batch.first().name + "\u0000" +
                        batch.last().name + "\u0000" +
                        batch.size
                }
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

    private fun deleteStaleMirrorTemps(
        context: Context,
        name: String,
        relativePath: String
    ) {
        try {
            val ids = ArrayList<Long>()
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "_display_name LIKE ? AND " +
                    "relative_path LIKE ?",
                arrayOf(name + ".tmp-%", "$relativePath%"),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(0))
                }
            }
            for (id in ids) {
                try {
                    context.contentResolver.delete(
                        Uri.withAppendedPath(
                            MediaStore.Downloads
                                .EXTERNAL_CONTENT_URI,
                            id.toString()
                        ),
                        null, null
                    )
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun findExistingDownload(
        context: Context,
        name: String,
        relativePath: String
    ): Uri? = try {
        if (Build.VERSION.SDK_INT < 29) {
            null
        } else {
            var found: Uri? = null
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "_display_name=? AND relative_path LIKE ?",
                arrayOf(name, "$relativePath%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    found = Uri.withAppendedPath(
                        MediaStore.Downloads
                            .EXTERNAL_CONTENT_URI,
                        id.toString()
                    )
                }
            }
            found
        }
    } catch (ignored: Throwable) {
        null
    }
}
