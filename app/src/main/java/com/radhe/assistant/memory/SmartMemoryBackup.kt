package com.radhe.assistant.memory

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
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
    private const val MAX_RESTORE_ENTRY_BYTES =
        50L * 1024L * 1024L
    private const val MAX_TREE_FILES = 3_000
    private const val MAX_TREE_FILE_BYTES =
        16L * 1024L * 1024L

    private val SNAPSHOT_ITEMS = listOf(
        "memory", "skills", "workspace", "goals.json",
        "kanban.json", "learnings.json", "cron",
        "plugins", "jenna-todo.json", "usage.json",
        "mcp", "checkpoints"
    )

    private val SAFE_PREF_KEYS = setOf(
        "avatar_look", "aux_model", "background_review",
        "battery_saver", "bridge_repo", "cloud_worker_url",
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

    private class ChatExport(
        val json: String,
        val timeline: String,
        val messageCount: Int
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
                marker.readText().trim().toLongOrNull() ?: 0L
            } catch (ignored: Throwable) {
                0L
            }
            val now = System.currentTimeMillis()
            if (now - last < AUTO_SNAPSHOT_INTERVAL_MS) {
                return
            }
            if (!sSnapshotRunning.compareAndSet(false, true)) {
                return
            }
            Thread({
                try {
                    val zip = buildDriveBackupZip(app)
                    if (zip != null) {
                        try {
                            marker.parentFile?.mkdirs()
                            marker.writeText(now.toString())
                        } catch (ignored: Throwable) {
                        }
                        DriveSyncManager.syncBackupIfReady(
                            app, zip, countMessagesInDb(app)
                        )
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

    fun buildDriveBackupZip(context: Context): File? {
        return try {
        val filesDir = context.filesDir
        val backupsDir = File(filesDir, "workspace/backups")
        backupsDir.mkdirs()
        val target = File(backupsDir, "jenna-drive-backup.zip")
        val tmp = File(backupsDir, "jenna-drive-backup.zip.tmp")
        val chat = exportChatsFromDb(context)
        val seen = HashSet<String>()
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            val buffer = ByteArray(16 * 1024)
            for (item in SNAPSHOT_ITEMS) {
                val root = File(filesDir, item)
                if (!root.exists()) continue
                addTree(zip, seen, root, item, buffer, 0)
            }
            addBytesIfMissing(
                zip, seen, "settings_safe.json",
                exportSafeSettingsJson(context)
            )
            addBytesIfMissing(
                zip, seen, "CHAT_TIMELINE_READABLE.txt",
                chat.timeline.toByteArray(Charsets.UTF_8)
            )
            addBytesIfMissing(
                zip, seen,
                "workspace/exports/sessions_full_backup.json",
                chat.json.toByteArray(Charsets.UTF_8)
            )
        }
        if (tmp.length() <= 30L) {
            tmp.delete()
            return null
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        mirrorToDownloads(
            context, "Jenna-Latest-Backup.zip",
            "application/zip", target.readBytes()
        )
        target
        } catch (ignored: Throwable) {
            null
        }
    }

    /**
     * Haath se bane backup zip ko pura karo: chat
     * export, timeline, safe settings aur yaad ki
     * asal filein na hon toh jodo, phir Download/
     * JennaBackups me mirror karo. BackupCreateTool
     * backup banne ke baad bulata hai (v174 andaaz).
     */
    fun enrichAndMirrorFromFile(file: File) {
        try {
            val app = getCurrentApplication() ?: return
            enrichAndMirrorBackup(app, file)
        } catch (ignored: Throwable) {
        }
    }

    fun enrichAndMirrorBackup(context: Context, zipFile: File) {
        try {
            if (!zipFile.isFile) return
            val chat = exportChatsFromDb(context)
            val existing = HashSet<String>()
            ZipInputStream(zipFile.inputStream().buffered())
                .use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        existing.add(entry.name)
                        entry = zip.nextEntry
                    }
                }
            val wanted = linkedMapOf<String, ByteArray>()
            val memoryMd = File(
                context.filesDir, "memory/MEMORY.md"
            )
            if (memoryMd.isFile) {
                wanted["memory/MEMORY.md"] =
                    memoryMd.readBytes()
            }
            val userMd = File(context.filesDir, "memory/USER.md")
            if (userMd.isFile) {
                wanted["memory/USER.md"] = userMd.readBytes()
            }
            wanted["settings_safe.json"] =
                exportSafeSettingsJson(context)
            wanted["CHAT_TIMELINE_READABLE.txt"] =
                chat.timeline.toByteArray(Charsets.UTF_8)
            wanted["workspace/exports/sessions_full_backup.json"] =
                chat.json.toByteArray(Charsets.UTF_8)
            val missing = wanted.filterKeys { it !in existing }
            if (missing.isNotEmpty()) {
                val tmp = File(
                    zipFile.parentFile,
                    zipFile.name + ".enrich.tmp"
                )
                ZipOutputStream(tmp.outputStream().buffered())
                    .use { out ->
                        val buffer = ByteArray(16 * 1024)
                        ZipInputStream(
                            zipFile.inputStream().buffered()
                        ).use { zip ->
                            var entry = zip.nextEntry
                            while (entry != null) {
                                // Rahasya-jaisi entry purane
                                // zip me ho toh woh bhi
                                // hat jayegi (v174 niyam).
                                if (isSecretRelPath(
                                        entry.name
                                    )
                                ) {
                                    entry = zip.nextEntry
                                    continue
                                }
                                out.putNextEntry(
                                    ZipEntry(entry.name)
                                )
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                }
                                out.closeEntry()
                                entry = zip.nextEntry
                            }
                        }
                        for ((name, bytes) in missing) {
                            out.putNextEntry(ZipEntry(name))
                            out.write(bytes)
                            out.closeEntry()
                        }
                    }
                val bak = File(
                    zipFile.parentFile, zipFile.name + ".bak"
                )
                if (bak.exists()) bak.delete()
                if (zipFile.renameTo(bak) &&
                    tmp.renameTo(zipFile)
                ) {
                    bak.delete()
                } else {
                    // Kuch atke toh asal zip waisa hi rakho.
                    if (!zipFile.exists() && bak.exists()) {
                        bak.renameTo(zipFile)
                    }
                    tmp.delete()
                }
            }
            mirrorToDownloads(
                context, "Jenna-Latest-Backup.zip",
                "application/zip", zipFile.readBytes()
            )
            mirrorToDownloads(
                context, "Jenna-Chats-Latest.json",
                "application/json",
                chat.json.toByteArray(Charsets.UTF_8)
            )
            // Drive juda ho toh wahi zip wahan bhi
            // chadhe (account/message/restore-check
            // wali shartein DriveSyncManager dekhta
            // hai).
            DriveSyncManager.syncBackupIfReady(
                context, zipFile, chat.messageCount
            )
        } catch (ignored: Throwable) {
        }
    }

    private fun addTree(
        zip: ZipOutputStream,
        seen: MutableSet<String>,
        file: File,
        rel: String,
        buffer: ByteArray,
        depth: Int
    ) {
        try {
            if (depth > 8 || seen.size > MAX_TREE_FILES) return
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
                file.listFiles()?.sortedBy { it.name }
                    ?.forEach { child ->
                        addTree(
                            zip, seen, child,
                            rel + "/" + child.name,
                            buffer, depth + 1
                        )
                    }
                return
            }
            if (!file.isFile) return
            if (isSecretRelPath(rel)) return
            if (file.length() > MAX_TREE_FILE_BYTES) return
            if (!seen.add(rel)) return
            zip.putNextEntry(ZipEntry(rel))
            file.inputStream().buffered().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    zip.write(buffer, 0, read)
                }
            }
            zip.closeEntry()
        } catch (ignored: Throwable) {
        }
    }

    private fun addBytesIfMissing(
        zip: ZipOutputStream,
        seen: MutableSet<String>,
        name: String,
        bytes: ByteArray
    ) {
        try {
            if (!seen.add(name)) return
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        } catch (ignored: Throwable) {
        }
    }

    private fun isSecretRelPath(rel: String): Boolean {
        val lower = rel.lowercase()
        val name = lower.substringAfterLast('/')
        if (name == ".env" || lower.contains("/.env")) {
            return true
        }
        if (name.endsWith(".key") || name.endsWith(".pem") ||
            name.endsWith(".p12") ||
            name.endsWith(".keystore")
        ) {
            return true
        }
        return listOf(
            "secret", "token", "password", "passwd",
            "credential", "api_key", "apikey",
            "private_key", "id_rsa", "id_ed25519"
        ).any { it in lower }
    }

    private fun isSecretKeyName(key: String): Boolean {
        val lower = key.lowercase()
        return listOf(
            "api_key", "token", "secret", "password",
            "passwd", "cipher", "_iv", "verify", "email"
        ).any { it in lower }
    }

    // --------------------------------------------------
    // Safe settings (allowlist, key/token kabhi nahi)
    // --------------------------------------------------

    private fun exportSafeSettingsJson(
        context: Context
    ): ByteArray = try {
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
            when (value) {
                is String, is Boolean, is Int, is Long,
                is Float -> prefJson.put(key, value)
                else -> Unit
            }
        }
        out.put("prefs", prefJson)
        out.toString(2).toByteArray(Charsets.UTF_8)
    } catch (ignored: Throwable) {
        "{}".toByteArray(Charsets.UTF_8)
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
            when (val value = prefJson.opt(key)) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Double -> editor.putFloat(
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

    private fun exportChatsFromDb(
        context: Context
    ): ChatExport {
        val sessionsJson = JSONArray()
        val timeline = StringBuilder()
        var messageCount = 0
        var truncated = false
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
                    val stamp = SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", Locale.US
                    )
                    db.rawQuery(
                        "SELECT id, title, createdAt, " +
                            "updatedAt FROM sessions " +
                            "ORDER BY id ASC",
                        null
                    ).use { sessions ->
                        while (sessions.moveToNext()) {
                            val id = sessions.getLong(0)
                            val title = sessions.getString(1)
                                ?: ""
                            val createdAt =
                                sessions.getLong(2)
                            val updatedAt =
                                sessions.getLong(3)
                            val sessionJson = JSONObject()
                            sessionJson.put("id", id)
                            sessionJson.put("title", title)
                            sessionJson.put(
                                "createdAt", createdAt
                            )
                            sessionJson.put(
                                "updatedAt", updatedAt
                            )
                            timeline.append("=== Session #")
                                .append(id).append(" ")
                                .append(title).append(" ===\n")
                            val messagesJson = JSONArray()
                            db.rawQuery(
                                "SELECT role, content, " +
                                    "createdAt FROM messages " +
                                    "WHERE sessionId=? " +
                                    "ORDER BY id ASC",
                                arrayOf(id.toString())
                            ).use { messages ->
                                while (messages.moveToNext()) {
                                    val role =
                                        messages.getString(0)
                                            ?: "user"
                                    var content =
                                        messages.getString(1)
                                            ?: ""
                                    val at =
                                        messages.getLong(2)
                                    if (content.length >
                                        MAX_JSON_CONTENT_CHARS
                                    ) {
                                        content = content.take(
                                            MAX_JSON_CONTENT_CHARS
                                        )
                                        truncated = true
                                    }
                                    val msg = JSONObject()
                                    msg.put("role", role)
                                    msg.put("content", content)
                                    msg.put("createdAt", at)
                                    messagesJson.put(msg)
                                    messageCount++
                                    timeline.append("[")
                                        .append(
                                            stamp.format(Date(at))
                                        )
                                        .append("] ")
                                        .append(role)
                                        .append(": ")
                                        .append(content)
                                        .append("\n\n")
                                }
                            }
                            sessionJson.put(
                                "messages", messagesJson
                            )
                            sessionsJson.put(sessionJson)
                        }
                    }
                } finally {
                    db.close()
                }
            }
        } catch (ignored: Throwable) {
        }
        val root = JSONObject()
        root.put("format", "original-assistant-chat-v1")
        root.put("exportedAt", System.currentTimeMillis())
        root.put("sessionCount", sessionsJson.length())
        root.put("messageCount", messageCount)
        root.put("exportTruncated", truncated)
        root.put("sessions", sessionsJson)
        return ChatExport(
            root.toString(2), timeline.toString(),
            messageCount
        )
    }

    /** Natija: [sessions jode, messages jode]. */
    private fun importChatsToDb(
        context: Context,
        text: String
    ): IntArray {
        var sessionsAdded = 0
        var messagesAdded = 0
        try {
            val root = JSONObject(text)
            val sessions = root.optJSONArray("sessions")
                ?: return intArrayOf(0, 0)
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
                        val title =
                            session.optString("title", "")
                        val createdAt =
                            session.optLong("createdAt", 0L)
                        val updatedAt =
                            session.optLong(
                                "updatedAt", createdAt
                            )
                        var sessionId = -1L
                        db.rawQuery(
                            "SELECT id FROM sessions WHERE " +
                                "title=? AND createdAt=? " +
                                "LIMIT 1",
                            arrayOf(
                                title, createdAt.toString()
                            )
                        ).use { cursor ->
                            if (cursor.moveToFirst()) {
                                sessionId = cursor.getLong(0)
                            }
                        }
                        val messages =
                            session.optJSONArray("messages")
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
                            // Wahi session pehle se hai aur
                            // usme baat hai — dohra mat jodo.
                            if (existing > 0) {
                                lastSessionId = sessionId
                                continue
                            }
                        }
                        if (messages != null) {
                            for (j in 0 until
                                messages.length()) {
                                val msg =
                                    messages.optJSONObject(j)
                                        ?: continue
                                val values = ContentValues()
                                values.put(
                                    "sessionId", sessionId
                                )
                                values.put(
                                    "role",
                                    msg.optString("role", "user")
                                )
                                values.put(
                                    "content",
                                    msg.optString("content", "")
                                )
                                values.put(
                                    "createdAt",
                                    msg.optLong("createdAt", 0L)
                                )
                                if (db.insert(
                                        "messages", null, values
                                    ) >= 0L
                                ) {
                                    messagesAdded++
                                }
                            }
                        }
                        lastSessionId = sessionId
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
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
        }
        return intArrayOf(sessionsAdded, messagesAdded)
    }

    // --------------------------------------------------
    // Restore
    // --------------------------------------------------

    fun restoreFromZip(
        context: Context,
        zipFile: File
    ): String {
        var filesRestored = 0
        var settingsApplied = false
        var chatResult = intArrayOf(0, 0)
        try {
            val filesDir = context.filesDir.canonicalFile
            var entries = 0
            ZipInputStream(zipFile.inputStream().buffered())
                .use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        entries++
                        if (entries > MAX_RESTORE_ENTRIES) {
                            break
                        }
                        val rel = normalizeRelPath(entry.name)
                        if (rel != null && !entry.isDirectory &&
                            isAllowedTopItem(rel) &&
                            !isSecretRelPath(rel)
                        ) {
                            val bytes = readZipEntryBytes(
                                zip, MAX_RESTORE_ENTRY_BYTES
                            )
                            if (bytes != null) {
                                when (rel) {
                                    "settings_safe.json" -> {
                                        settingsApplied =
                                            bytes.size <=
                                                256 * 1024 &&
                                            applySafeSettingsJson(
                                                context,
                                                String(
                                                    bytes,
                                                    Charsets.UTF_8
                                                )
                                            )
                                    }
                                    "workspace/exports/" +
                                        "sessions_full_backup.json" -> {
                                        chatResult =
                                            importChatsToDb(
                                                context,
                                                String(
                                                    bytes,
                                                    Charsets.UTF_8
                                                )
                                            )
                                        writeRestoredFile(
                                            filesDir, rel, bytes
                                        )
                                        filesRestored++
                                    }
                                    "CHAT_TIMELINE_READABLE.txt" -> {
                                        // Timeline sirf padhne
                                        // ke liye hai, chat
                                        // JSON se aati hai —
                                        // file roop me restore
                                        // nahi hoti (v174).
                                    }
                                    else -> {
                                        if (writeRestoredFile(
                                                filesDir, rel,
                                                bytes
                                            )
                                        ) {
                                            filesRestored++
                                        }
                                    }
                                }
                            }
                        }
                        entry = zip.nextEntry
                    }
                }
        } catch (error: Throwable) {
            return "Restore fail hua: " +
                (error.message ?: "wajah nahi mili")
        }
        mirrorToDownloads(
            context, "Jenna-Latest-Backup.zip",
            "application/zip",
            try {
                zipFile.readBytes()
            } catch (ignored: Throwable) {
                ByteArray(0)
            }
        )
        return "Restore poora! ${chatResult[0]} nayi chat " +
            "(${chatResult[1]} messages), $filesRestored " +
            "memory/workspace files" +
            if (settingsApplied) {
                ", safe settings bhi lag gayi."
            } else {
                "."
            } +
            " App dobara kholne par saari purani chat " +
            "dikhengi."
    }

    private fun writeRestoredFile(
        filesDir: File,
        rel: String,
        bytes: ByteArray
    ): Boolean = try {
        val target = File(filesDir, rel)
        val canonical = target.canonicalFile
        if (!canonical.path.startsWith(
                filesDir.path + File.separator
            )
        ) {
            false
        } else {
            canonical.parentFile?.mkdirs()
            canonical.writeBytes(bytes)
            true
        }
    } catch (ignored: Throwable) {
        false
    }

    private fun normalizeRelPath(name: String): String? {
        val parts = name.replace('\\', '/').split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) {
            return null
        }
        return parts.joinToString("/")
    }

    private fun isAllowedTopItem(rel: String): Boolean {
        val top = rel.substringBefore('/')
        return top in SNAPSHOT_ITEMS ||
            rel == "settings_safe.json" ||
            rel == "CHAT_TIMELINE_READABLE.txt"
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

    private fun mirrorToDownloads(
        context: Context,
        name: String,
        mimeType: String,
        bytes: ByteArray
    ) {
        try {
            if (Build.VERSION.SDK_INT < 29) return
            val resolver = context.contentResolver
            val relativePath =
                Environment.DIRECTORY_DOWNLOADS +
                    "/JennaBackups"
            val existing = findExistingDownload(
                context, name, relativePath
            )
            val uri: Uri = existing ?: run {
                val values = ContentValues()
                values.put(
                    MediaStore.Downloads.DISPLAY_NAME, name
                )
                values.put(
                    MediaStore.Downloads.MIME_TYPE, mimeType
                )
                values.put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    relativePath
                )
                resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return
            }
            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(bytes)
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
