package com.radhe.assistant.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Library ki asal suchi — sirf Jenna ki banayi/save ki
 * hui file, matlab app ke workspace folder ke andar ki
 * file. Phone ki saari file kabhi nahi dikhti (suraksha
 * aur saaf suchi, user ka faisla 2026-12-14).
 *
 * Niyam:
 * - Har raasta workspace ke andar band; "../" bahar
 *   nikalne ki koshish kare toh mana.
 * - backups folder suchi me nahi — usme poora backup
 *   (yaad/key samet) hota hai, Library me khulna nahi
 *   chahiye.
 * - Chhupi/tmp/aadhi file suchi me nahi.
 * - Suchi seema-band: sabse nayi [MAX_ENTRIES] file.
 * - Document ka preview aur poora text bhi seema-band,
 *   aur rahasya jaisi line preview/text me nahi aati.
 * - Photo chhoti karke (thumbnail) bheji jati hai taaki
 *   WebView/memory na phule.
 * Har raasta Throwable jaal me — galti par khaali suchi,
 * app band nahi.
 */
object LibraryFiles {

    data class Entry(
        val path: String,
        val name: String,
        val kind: String, // image | video | audio | document
        val size: Long,
        val modified: Long,
        val preview: String
    )

    private const val MAX_ENTRIES = 200
    private const val MAX_SCAN = 2_000
    private const val MAX_DEPTH = 6
    private const val MAX_PREVIEW_CHARS = 300
    private const val MAX_TEXT_CHARS = 60_000
    private const val MAX_TEXT_BYTES = 512_000L

    private val IMAGE_EXT = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif"
    )
    private val VIDEO_EXT = setOf("mp4", "webm", "mkv", "mov", "3gp")
    private val AUDIO_EXT = setOf("mp3", "wav", "ogg", "m4a", "aac", "flac")
    private val TEXT_EXT = setOf(
        "txt", "md", "markdown", "json", "csv", "log", "html", "htm",
        "xml", "yaml", "yml", "kt", "kts", "js", "ts", "py", "sh"
    )

    private fun root(context: Context): File? = try {
        File(context.filesDir, "workspace").canonicalFile
    } catch (ignored: Throwable) {
        null
    }

    /** Raasta workspace ke andar band karke do; bahar jaye toh null. */
    fun resolve(context: Context, path: String?): File? {
        val clean = path?.trim()?.trimStart('/').orEmpty()
        if (clean.isEmpty()) return null
        return try {
            val base = root(context) ?: return null
            val target = File(base, clean).canonicalFile
            if (target.path.startsWith(base.path + File.separator) &&
                target.isFile
            ) {
                target
            } else {
                null
            }
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun kindOf(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            in IMAGE_EXT -> "image"
            in VIDEO_EXT -> "video"
            in AUDIO_EXT -> "audio"
            else -> "document"
        }

    private fun skipName(name: String): Boolean {
        val lower = name.lowercase()
        return name.startsWith(".") ||
            lower.endsWith(".tmp") ||
            lower.contains(".old-") ||
            lower.endsWith(".part") ||
            lower.endsWith(".crdownload")
    }

    /** Rahasya jaisi line hata kar saaf text. */
    private fun cleanLines(text: String): String =
        text.lineSequence()
            .filterNot { SecretGuard.looksSecret(it) }
            .joinToString("\n")

    private fun previewOf(file: File): String {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext !in TEXT_EXT || file.length() > MAX_TEXT_BYTES) return ""
        return try {
            val raw = file.inputStream().use { input ->
                val buf = ByteArray(4_096)
                val read = input.read(buf)
                if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
            }
            cleanLines(raw)
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_PREVIEW_CHARS)
        } catch (ignored: Throwable) {
            ""
        }
    }

    /** Workspace ki asal file suchi, sabse nayi pehle. */
    fun list(context: Context): List<Entry> {
        return try {
            val base = root(context) ?: return emptyList()
            if (!base.isDirectory) return emptyList()
            val found = ArrayList<File>()
            var scanned = 0
            fun walk(dir: File, depth: Int) {
                if (depth > MAX_DEPTH || scanned >= MAX_SCAN) return
                val children = try {
                    dir.listFiles()
                } catch (ignored: Throwable) {
                    null
                } ?: return
                for (child in children) {
                    if (scanned >= MAX_SCAN) return
                    scanned++
                    if (skipName(child.name)) continue
                    if (child.isDirectory) {
                        // Backup Library me kabhi nahi.
                        if (depth == 0 && child.name == "backups") continue
                        walk(child, depth + 1)
                    } else if (child.isFile) {
                        found.add(child)
                    }
                }
            }
            walk(base, 0)
            found
                .sortedByDescending { it.lastModified() }
                .take(MAX_ENTRIES)
                .map { file ->
                    val rel = try {
                        file.canonicalFile.relativeTo(base).path
                    } catch (ignored: Throwable) {
                        file.name
                    }
                    Entry(
                        path = rel,
                        name = file.name,
                        kind = kindOf(file.name),
                        size = file.length(),
                        modified = file.lastModified(),
                        preview = if (kindOf(file.name) == "document") {
                            previewOf(file)
                        } else {
                            ""
                        }
                    )
                }
        } catch (ignored: Throwable) {
            emptyList()
        }
    }

    fun listJson(context: Context): String = try {
        val array = JSONArray()
        for (entry in list(context)) {
            array.put(
                JSONObject()
                    .put("path", entry.path)
                    .put("name", entry.name)
                    .put("kind", entry.kind)
                    .put("size", entry.size)
                    .put("modified", entry.modified)
                    .put("preview", entry.preview)
            )
        }
        array.toString()
    } catch (ignored: Throwable) {
        "[]"
    }

    /**
     * Document ka asal text (seema-band). Text na ho
     * (PDF/binary) toh khaali — page imaandari se
     * bata dega, nakli text nahi banega.
     */
    fun text(context: Context, path: String?): String {
        val file = resolve(context, path) ?: return ""
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext !in TEXT_EXT) return ""
        return try {
            val raw = file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8_192)
                var total = 0L
                while (total < MAX_TEXT_BYTES) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            cleanLines(raw).take(MAX_TEXT_CHARS)
        } catch (ignored: Throwable) {
            ""
        }
    }

    /**
     * Awaaz file data URI me taaki page ke andar hi
     * baj sake. Badi file (seema se upar) nahi uthti —
     * page imaandari se bata dega.
     */
    fun audioDataUri(context: Context, path: String?): String {
        val file = resolve(context, path) ?: return ""
        if (kindOf(file.name) != "audio") return ""
        if (file.length() > 12_000_000L) return ""
        val mime = when (
            file.name.substringAfterLast('.', "").lowercase()
        ) {
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a", "aac" -> "audio/mp4"
            "flac" -> "audio/flac"
            else -> return ""
        }
        return try {
            "data:$mime;base64," + Base64.encodeToString(
                file.readBytes(), Base64.NO_WRAP
            )
        } catch (ignored: Throwable) {
            ""
        }
    }

    /**
     * Photo chhoti karke data URI me — tile thumbnail
     * aur bada viewer dono ke liye. Asal file waisi ki
     * waisi rehti hai, sirf dikhawa chhota hota hai.
     */
    fun imageDataUri(context: Context, path: String?, maxDim: Int): String {
        val file = resolve(context, path) ?: return ""
        if (kindOf(file.name) != "image") return ""
        val dim = maxDim.coerceIn(64, 1_600)
        var bitmap: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return ""
            var sample = 1
            while (bounds.outWidth / sample > dim * 2 ||
                bounds.outHeight / sample > dim * 2
            ) {
                sample *= 2
            }
            bitmap = BitmapFactory.decodeFile(
                file.path,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return ""
            val width = bitmap.width
            val height = bitmap.height
            scaled = if (width > dim || height > dim) {
                val ratio = dim.toFloat() / maxOf(width, height)
                Bitmap.createScaledBitmap(
                    bitmap,
                    maxOf(1, (width * ratio).toInt()),
                    maxOf(1, (height * ratio).toInt()),
                    true
                )
            } else {
                bitmap
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            "data:image/jpeg;base64," +
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (ignored: Throwable) {
            ""
        } finally {
            try {
                if (scaled !== bitmap) scaled?.recycle()
                bitmap?.recycle()
            } catch (ignored: Throwable) {
            }
        }
    }

    // ---------- System files (asal, seemit allowlist) ----------
    // Pehle System files tab me 4 namuna row (Soul/Memory/
    // Identity/Preferences, nakli tareekh+body) the — un
    // naam ki file app me hai hi nahi. Ab asal file hi
    // dikhti hain, sirf yahi chuni hui: yaad, goals, board,
    // seekh aur skills. Settings/key/token wali file kabhi
    // nahi (allowlist ke bahar kuch bhi nahi khulta).

    private data class SystemEntry(
        val path: String,
        val title: String,
        val sub: String,
        val icon: String
    )

    private val SYSTEM_FIXED = listOf(
        SystemEntry(
            "memory/MEMORY.md", "Memory",
            "What Jenna remembers", "\uD83E\uDDE0"
        ),
        SystemEntry(
            "memory/USER.md", "About you",
            "Things Jenna knows about you", "\uD83D\uDC64"
        ),
        SystemEntry(
            "goals.json", "Goals",
            "Things you are working towards", "\uD83C\uDFAF"
        ),
        SystemEntry(
            "kanban.json", "Board",
            "Your task board", "\uD83D\uDCCB"
        ),
        SystemEntry(
            "learnings.json", "Learnings",
            "What Jenna has learned", "\uD83C\uDF31"
        )
    )

    private fun systemFile(
        context: Context,
        rel: String
    ): File? = try {
        val base = context.filesDir.canonicalFile
        val target = File(base, rel).canonicalFile
        if (target.path.startsWith(base.path + File.separator) &&
            target.isFile
        ) {
            target
        } else {
            null
        }
    } catch (ignored: Throwable) {
        null
    }

    /** System files ki asal suchi JSON me (sirf maujood file). */
    fun systemListJson(context: Context): String = try {
        val array = JSONArray()
        for (entry in SYSTEM_FIXED) {
            val file = systemFile(context, entry.path)
                ?: continue
            array.put(
                JSONObject()
                    .put("path", entry.path)
                    .put("title", entry.title)
                    .put("sub", entry.sub)
                    .put("icon", entry.icon)
                    .put("size", file.length())
                    .put("modified", file.lastModified())
            )
        }
        // Skills: skills/<naam>/SKILL.md, taaza pehle,
        // kul suchi seema ke andar.
        val skillsDir = try {
            File(context.filesDir, "skills").canonicalFile
        } catch (ignored: Throwable) {
            null
        }
        if (skillsDir != null && skillsDir.isDirectory) {
            val skillFiles = (skillsDir.listFiles()
                ?: emptyArray())
                .filter { it.isDirectory && !skipName(it.name) }
                .mapNotNull { dir ->
                    val f = File(dir, "SKILL.md")
                    if (f.isFile) dir.name to f else null
                }
                .sortedByDescending { it.second.lastModified() }
            for ((name, file) in skillFiles) {
                if (array.length() >= MAX_ENTRIES) break
                array.put(
                    JSONObject()
                        .put("path", "skills/$name/SKILL.md")
                        .put("title", name)
                        .put("sub", "Skill")
                        .put("icon", "\uD83D\uDEE0")
                        .put("size", file.length())
                        .put("modified", file.lastModified())
                )
            }
        }
        array.toString()
    } catch (ignored: Throwable) {
        "[]"
    }

    /**
     * System file ka asal text — sirf allowlist wali file,
     * rahasya line saaf, seema-band. Allowlist ke bahar ka
     * raasta (settings/key/token) hamesha khaali.
     */
    fun systemText(context: Context, path: String?): String {
        val clean = path?.trim()?.trimStart('/').orEmpty()
        val allowed = SYSTEM_FIXED.any { it.path == clean } ||
            Regex("skills/[^/]+/SKILL\\.md").matches(clean)
        if (!allowed) return ""
        val file = systemFile(context, clean) ?: return ""
        if (file.length() > MAX_TEXT_BYTES) return ""
        return try {
            val raw = file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8_192)
                var total = 0L
                while (total < MAX_TEXT_BYTES) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            SecretGuard.scrub(cleanLines(raw))
                .take(MAX_TEXT_CHARS)
        } catch (ignored: Throwable) {
            ""
        }
    }
}
