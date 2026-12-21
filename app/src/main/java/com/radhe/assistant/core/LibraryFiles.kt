package com.radhe.assistant.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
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
        val workspace = File(context.filesDir, "workspace")
        // Workspace khud symlink ho toh canonical root
        // bahar ka folder ban jata tha aur suchi/resolve
        // ki saari bandish usi bahar wale root se gin-ti
        // thi — filesDir ki taraf ishara ho toh settings/
        // key wali file bhi Library me khul sakti thi.
        // Asal workspace hamesha asal folder hai; link
        // ho toh imaandar mana (backup/cleanup wala hi
        // niyam).
        if (StoreGuard.isSymlink(workspace)) {
            null
        } else {
            workspace.canonicalFile
        }
    } catch (ignored: Throwable) {
        null
    }

    /**
     * Raasta workspace ke andar band karke do; bahar jaye
     * toh null. Suchi wala niyam yaha bhi: backups/ aur
     * chhupi/tmp/aadhi file seedha raasta dekar bhi nahi
     * khulegi — pehle suchi me chhupa backup seedhe path
     * se khul jata tha.
     */
    fun resolve(context: Context, path: String?): File? {
        // Raasta jaisa suchi me hai waisa hi: trim
        // karne se aage-peeche jagah wali file dusri
        // file khol deti thi (ya khulti hi nahi thi).
        val clean = path?.trimStart('/').orEmpty()
        if (clean.isEmpty()) return null
        val segments = clean.split('/').filter {
            it.isNotEmpty() && it != "."
        }
        if (segments.isEmpty() || segments.any {
                it == ".." || it.lowercase() == "backups" ||
                    skipName(it)
            }
        ) {
            return null
        }
        return try {
            val base = root(context) ?: return null
            val target = File(base, clean).canonicalFile
            if (!target.path.startsWith(
                    base.path + File.separator
                ) || !target.isFile
            ) {
                return null
            }
            // Symlink andar se backups/chhupi jagah ki taraf
            // ishara kare toh asal (canonical) hisse bhi
            // wahi jaanch se guzrein.
            val relSegments = target.relativeTo(base).path
                .split(File.separator)
            if (relSegments.any {
                    it.lowercase() == "backups" || skipName(it)
                }
            ) {
                null
            } else {
                target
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
        if (ext !in TEXT_EXT) return ""
        // Badi file par khaali preview nahi (systemText
        // wala hi jaal): padhai pehle se 4KB seema-band
        // hai, isliye 512KB se badi document ka preview
        // bhi asal shuruaat dikhayega — pehle suchi me
        // woh file bina preview ke "khaali" jaisi lagti
        // thi jabki text tha.
        return try {
            val raw = file.inputStream().use { input ->
                val buf = ByteArray(4_096)
                // Ek read() chhota tukda de sakta hai
                // (file beech me badli/stream) — buffer
                // bhare ya EOF tak padho, warna preview
                // bina wajah aadha reh jata tha.
                var total = 0
                while (total < buf.size) {
                    val read = input.read(
                        buf, total, buf.size - total
                    )
                    if (read <= 0) break
                    total += read
                }
                if (total <= 0) {
                    ""
                } else {
                    String(buf, 0, total, Charsets.UTF_8)
                }
            }
            BoundedRead.takeSafe(
                SecretGuard.scrub(cleanLines(raw))
                    .replace(Regex("\\s+"), " ")
                    .trim(),
                MAX_PREVIEW_CHARS
            )
        } catch (ignored: Throwable) {
            ""
        }
    }

    data class Listing(
        val entries: List<Entry>,
        val total: Int,
        val truncated: Boolean,
        val scanCapped: Boolean
    )

    /** Workspace ki asal file suchi, sabse nayi pehle.
     *  Seema (200) lage toh truncated sach bolta hai —
     *  pehle suchi chup-chaap kat ti thi aur page "No
     *  images yet" jaisa jhooth bol sakta tha jabki purani
     *  photo saved thi. Scan seema lage toh total sirf
     *  kam-se-kam ginati hai. */
    fun listing(context: Context): Listing {
        return try {
            val base = root(context)
                ?: return Listing(emptyList(), 0, false, false)
            if (!base.isDirectory) {
                return Listing(emptyList(), 0, false, false)
            }
            val found = ArrayList<File>()
            val seenPaths = HashSet<String>()
            var scanned = 0
            var scanCapped = false
            fun walk(dir: File, depth: Int) {
                if (depth > MAX_DEPTH) return
                // Canonical bandish: symlink wala folder
                // workspace ke bahar le jaye toh andar
                // kabhi nahi ghusenge.
                val dirCanonical = try {
                    dir.canonicalFile
                } catch (ignored: Throwable) {
                    return
                }
                if (dirCanonical.path != base.path &&
                    !dirCanonical.path.startsWith(
                        base.path + File.separator
                    )
                ) {
                    return
                }
                if (scanned >= MAX_SCAN) {
                    scanCapped = true
                    return
                }
                // listFiles() ek hi folder ki saari file
                // ek saath memory me lata tha — lakhon
                // file wala folder scan-seema (MAX_SCAN)
                // se pehle hi memory phula deta tha.
                // DirectoryStream ek-ek karke deta hai,
                // seema par wahi ruk jate hain.
                val stream = try {
                    java.nio.file.Files.newDirectoryStream(
                        dir.toPath()
                    )
                } catch (ignored: Throwable) {
                    null
                } ?: return
                stream.use { entries ->
                for (entryPath in entries) {
                    val child = entryPath.toFile()
                    if (scanned >= MAX_SCAN) {
                        scanCapped = true
                        return
                    }
                    scanned++
                    if (skipName(child.name)) continue
                    // Symlink bahar ki taraf ho toh file ho
                    // ya folder, suchi me kabhi nahi.
                    val childCanonical = try {
                        child.canonicalFile
                    } catch (ignored: Throwable) {
                        continue
                    }
                    if (!childCanonical.path.startsWith(
                            base.path + File.separator
                        )
                    ) {
                        continue
                    }
                    // Symlink andar ke backups/chhupe folder
                    // ki taraf ho toh asal (canonical) hisse
                    // bhi wahi jaanch se guzrein — pehle
                    // aisa symlink folder suchi me ghus kar
                    // backup file preview samet dikha deta
                    // tha, jabki seedha raasta resolve()
                    // me band tha.
                    val relSegments = childCanonical
                        .relativeTo(base).path
                        .split(File.separator)
                    if (relSegments.any {
                            it.lowercase() == "backups" ||
                                skipName(it)
                        }
                    ) {
                        continue
                    }
                    if (child.isDirectory) {
                        // Backup Library me kabhi nahi,
                        // kisi bhi gehraai par.
                        if (child.name.lowercase() ==
                            "backups"
                        ) {
                            continue
                        }
                        walk(child, depth + 1)
                    } else if (child.isFile) {
                        // Ek hi file do symlink raasto se
                        // do baar suchi me na aaye.
                        if (seenPaths.add(childCanonical.path)) {
                            found.add(childCanonical)
                        }
                    }
                }
                }
            }
            walk(base, 0)
            // §401: mtime ek baar gin kar sort — comparator
            // har tulna par stat syscall bulata tha.
            val sorted = found
                .map { it to it.lastModified() }
                .sortedByDescending { it.second }
                .map { it.first }
            val entries = sorted.take(MAX_ENTRIES).map { file ->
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
            Listing(
                entries = entries,
                total = found.size,
                truncated = found.size > MAX_ENTRIES || scanCapped,
                scanCapped = scanCapped
            )
        } catch (ignored: Throwable) {
            Listing(emptyList(), 0, false, false)
        }
    }

    fun list(context: Context): List<Entry> =
        listing(context).entries

    fun listJson(context: Context): String = try {
        val listing = listing(context)
        val array = JSONArray()
        for (entry in listing.entries) {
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
        JSONObject()
            .put("items", array)
            .put("total", listing.total)
            .put("truncated", listing.truncated)
            .put("scanCapped", listing.scanCapped)
            .toString()
    } catch (ignored: Throwable) {
        "{\"items\":[],\"total\":0," +
            "\"truncated\":false,\"scanCapped\":false}"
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
            boundedText(file)
        } catch (ignored: Throwable) {
            ""
        }
    }

    /**
     * Seema-band text, imaandar nishan ke saath: file
     * padhai/akshar seema se badi ho ya rahasya jaisi
     * line hati ho toh ant me saaf line judti hai —
     * pehle kata/hata hua text poora asal lagta tha.
     * Scrub wala bartav waisa hi hai.
     */
    private fun boundedText(file: File): String {
        var moreBytes = false
        val raw = file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8_192)
            var total = 0L
            while (total < MAX_TEXT_BYTES) {
                val read = input.read(
                    buf, 0,
                    minOf(
                        buf.size.toLong(),
                        MAX_TEXT_BYTES - total
                    ).toInt()
                )
                if (read <= 0) break
                out.write(buf, 0, read)
                total += read
            }
            // Seema par ruke aur aage bhi hai kya —
            // ek byte jhaank kar pakka karo.
            if (total >= MAX_TEXT_BYTES) {
                moreBytes = input.read() >= 0
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
        val cleaned = cleanLines(raw)
        val removedLines =
            raw.lineSequence().count() -
                cleaned.lineSequence().count()
        val scrubbed = SecretGuard.scrub(cleaned)
        val notes = ArrayList<String>()
        if (moreBytes || scrubbed.length > MAX_TEXT_CHARS) {
            notes.add(
                "file lambi hai, sirf pehla hissa dikhaya gaya hai"
            )
        }
        if (removedLines > 0 || scrubbed != cleaned) {
            notes.add("rahasya jaisi kuch line hata di gayi hain")
        }
        if (notes.isEmpty()) {
            return BoundedRead.takeSafe(scrubbed, MAX_TEXT_CHARS)
        }
        val marker = "\n\n[Note: " +
            notes.joinToString("; ") + ".]"
        return BoundedRead.takeSafe(
            scrubbed,
            (MAX_TEXT_CHARS - marker.length).coerceAtLeast(0)
        ) + marker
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
            // Seema-band padhai: length jaanch ke baad file
            // badh jaye (ya symlink badal jaye) toh bhi
            // seema+1 se zyada memory me nahi uthega.
            val cap = 12_000_000
            val bytes = file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8_192)
                var total = 0
                while (total <= cap) {
                    val read = input.read(
                        buf, 0,
                        minOf(buf.size, cap + 1 - total)
                    )
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
                if (total > cap) null else out.toByteArray()
            } ?: return ""
            "data:$mime;base64," + Base64.encodeToString(
                bytes, Base64.NO_WRAP
            )
        } catch (ignored: Throwable) {
            ""
        }
    }

    // Chhoti tile thumbnail yaad me hi cache (video wale
    // jaisa, disk par kabhi nahi), seema-band: Library
    // dobara khulne par wahi photo phir decode nahi hoti.
    // Bada viewer (dim > 480) pehle cache ke bahar tha —
    // tile ke baad viewer, aur viewer band-khol kar har
    // baar wahi photo phir decode hoti thi. Ab sirf
    // aakhri ek viewer photo yaad me (seema-band aakar),
    // taaki yaad bhi seema me rahe aur do-baar decode
    // bhi ruke.
    private val imageThumbCache =
        LinkedHashMap<String, String>()
    private var imageViewerCache: Pair<String, String>? = null

    // Decode taala: cache-jaanch aur decode ke beech
    // dusri maang aa jaye toh dono cache miss karke
    // wahi photo do-baar (saath-saath) decode kar
    // sakti thi — bitmap memory bhi do-guni. Ek
    // samay par ek hi photo decode hogi; dusri
    // maang cache se hi jawab payegi.
    private val imageDecodeLock = Any()

    /**
     * Photo chhoti karke data URI me — tile thumbnail
     * aur bada viewer dono ke liye. Asal file waisi ki
     * waisi rehti hai, sirf dikhawa chhota hota hai.
     */
    fun imageDataUri(
        context: Context, path: String?, maxDim: Int
    ): String = synchronized(imageDecodeLock) {
        imageDataUriLocked(context, path, maxDim)
    }

    private fun imageDataUriLocked(
        context: Context, path: String?, maxDim: Int
    ): String {
        val file = resolve(context, path) ?: return ""
        if (kindOf(file.name) != "image") return ""
        val dim = maxDim.coerceIn(64, 1_600)
        val cacheKey = file.path + "|" +
            file.lastModified() + "|" +
            file.length() + "|" + dim
        synchronized(imageThumbCache) {
            if (dim <= 480) {
                imageThumbCache[cacheKey]?.let { return it }
            } else {
                imageViewerCache?.let { (key, uri) ->
                    if (key == cacheKey) return uri
                }
            }
        }
        var bitmap: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            // Bounds wala pehla decodeFile sirf header
            // padhta hai (inJustDecodeBounds — pixel
            // memory me nahi aate); asal decode neeche
            // sampled wala ek hi hai.
            // §485: bounds aur asal decode do alag
            // open the — beech me file badle toh sample
            // purani chhoti tasveer ka, decode nayi
            // hadd-badi ka, bina sampling OOM. Ek hi
            // fd, rewind karke dono (attach wala jaal).
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            val input = FileInputStream(file)
            try {
                BitmapFactory.decodeStream(input, null, bounds)
            } catch (ignored: Throwable) {
                input.close(); return ""
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                input.close(); return ""
            }
            var sample = 1
            // §401: lakshya dim hi hai, dim*2 nahi —
            // 4800px photo pehle 2400px (~23MB) decode
            // hokar kam-RAM phone par OOM kar sakti thi.
            while (bounds.outWidth / sample > dim ||
                bounds.outHeight / sample > dim
            ) {
                sample *= 2
            }
            bitmap = try {
                input.channel.position(0)
                BitmapFactory.decodeStream(
                    input, null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                    }
                )
            } catch (ignored: Throwable) {
                null
            } finally {
                try { input.close() } catch (ignored: Throwable) {}
            } ?: return ""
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
            val uri = "data:image/jpeg;base64," +
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            if (dim <= 480 && uri.length <= 240_000) {
                synchronized(imageThumbCache) {
                    while (imageThumbCache.size >= 48) {
                        val oldest =
                            imageThumbCache.keys.firstOrNull()
                                ?: break
                        imageThumbCache.remove(oldest)
                    }
                    imageThumbCache[cacheKey] = uri
                }
            } else if (dim > 480 &&
                uri.length <= 2_000_000
            ) {
                // Sirf aakhri viewer photo — nayi aate
                // hi purani yaad se bahar.
                synchronized(imageThumbCache) {
                    imageViewerCache = cacheKey to uri
                }
            }
            uri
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

    // Video thumbnail yaad me hi cache (disk par kabhi
    // nahi — tala ke peeche ki tasveer bahar nahi bachegi).
    private val videoThumbCache =
        LinkedHashMap<String, Pair<String, Long>>()

    // Photo wala hi decode taala video ke liye:
    // cache-jaanch ke baad dusri maang wahi frame
    // do-baar na nikale.
    private val videoDecodeLock = Any()

    /**
     * Video ki asal jhalak (frame) + lambai, JSON me:
     * {"thumb": dataUri, "durationMs": n}. Pehle har video
     * par ek jaisa neela dabba + 🎬 tha, video pehchanna
     * mushkil tha. Frame na mile (codec) toh thumb khaali,
     * page purana dabba dikhayega — nakli tasveer nahi.
     */
    fun videoThumbJson(
        context: Context, path: String?, maxDim: Int
    ): String = synchronized(videoDecodeLock) {
        videoThumbJsonLocked(context, path, maxDim)
    }

    private fun videoThumbJsonLocked(
        context: Context, path: String?, maxDim: Int
    ): String {
        val file = resolve(context, path) ?: return ""
        if (kindOf(file.name) != "video") return ""
        val dim = maxDim.coerceIn(64, 720)
        // Aakar bhi kunji me (photo cache jaisa): ek hi
        // samay par badli file purani jhalak na dikhaye.
        val cacheKey = file.path + "|" + file.lastModified() +
            "|" + file.length() + "|" + dim
        synchronized(videoThumbCache) {
            videoThumbCache[cacheKey]?.let { (thumb, dur) ->
                return JSONObject()
                    .put("thumb", thumb)
                    .put("durationMs", dur)
                    .toString()
            }
        }
        var retriever: MediaMetadataRetriever? = null
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(file.path)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            // durationMs kharab file se hadd-bada aa
            // sakta hai: *500 lapet kar negative ho jata
            // tha aur frame hamesha fail hota tha.
            // Pehle seema, phir guna.
            val frameUs = if (durationMs > 0L) {
                minOf(durationMs, 2_000L) * 500L
            } else {
                0L
            }
            // Poora 4K/8K frame pehle memory me aata
            // tha, phir chhota hota tha — kam-RAM phone
            // par jhalak hi process gira sakti thi.
            // API 27+ seedha chhota frame; API 26 par
            // hadd-bada video jhalak bina rahega.
            frame = if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(
                    frameUs,
                    MediaMetadataRetriever
                        .OPTION_CLOSEST_SYNC,
                    dim, dim
                )
            } else {
                val vw = retriever.extractMetadata(
                    MediaMetadataRetriever
                        .METADATA_KEY_VIDEO_WIDTH
                )?.toLongOrNull() ?: 0L
                val vh = retriever.extractMetadata(
                    MediaMetadataRetriever
                        .METADATA_KEY_VIDEO_HEIGHT
                )?.toLongOrNull() ?: 0L
                if (vw * vh > 3840L * 2160L) {
                    null
                } else {
                    retriever.getFrameAtTime(
                        frameUs,
                        MediaMetadataRetriever
                            .OPTION_CLOSEST_SYNC
                    )
                }
            }
            // §485: metadata chhota, asal frame hadd-
            // bada ho sakta hai (banayi MP4) — rotation
            // copy se pehle asal aakar jaancho.
            if (frame != null &&
                frame.width.toLong() * frame.height >
                3840L * 2160L
            ) {
                frame.recycle(); frame = null
            }
            var thumb = ""
            if (frame != null) {
                val rotation = retriever.extractMetadata(
                    MediaMetadataRetriever
                        .METADATA_KEY_VIDEO_ROTATION
                )?.toIntOrNull() ?: 0
                var work = frame
                if (rotation == 90 || rotation == 180 ||
                    rotation == 270
                ) {
                    val matrix = Matrix().apply {
                        postRotate(rotation.toFloat())
                    }
                    val rotated = Bitmap.createBitmap(
                        frame, 0, 0, frame.width,
                        frame.height, matrix, true
                    )
                    if (rotated !== frame) {
                        frame.recycle()
                        frame = rotated
                        work = rotated
                    }
                }
                val width = work.width
                val height = work.height
                scaled = if (width > dim || height > dim) {
                    val ratio = dim.toFloat() /
                        maxOf(width, height)
                    Bitmap.createScaledBitmap(
                        work,
                        maxOf(1, (width * ratio).toInt()),
                        maxOf(1, (height * ratio).toInt()),
                        true
                    )
                } else {
                    work
                }
                val out = ByteArrayOutputStream()
                scaled.compress(
                    Bitmap.CompressFormat.JPEG, 80, out
                )
                thumb = "data:image/jpeg;base64," +
                    Base64.encodeToString(
                        out.toByteArray(), Base64.NO_WRAP
                    )
            }
            // Badi jhalak cache me nahi (photo cache wali
            // hi seema) — 60 badi jhalak yaad phula deti thi.
            if (thumb.length <= 240_000) {
                synchronized(videoThumbCache) {
                    while (videoThumbCache.size >= 60) {
                        val oldest = videoThumbCache.keys
                            .firstOrNull() ?: break
                        videoThumbCache.remove(oldest)
                    }
                    videoThumbCache[cacheKey] =
                        thumb to durationMs
                }
            }
            JSONObject()
                .put("thumb", thumb)
                .put("durationMs", durationMs)
                .toString()
        } catch (ignored: Throwable) {
            ""
        } finally {
            try {
                if (scaled !== frame) scaled?.recycle()
                frame?.recycle()
            } catch (ignored: Throwable) {
            }
            try {
                retriever?.release()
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
        // Allowlist naam par hai, isliye raaste ka har
        // hissa (folder + file) symlink nahi hona chahiye:
        // memory/MEMORY.md ya skills/<naam>/SKILL.md
        // symlink hokar filesDir ke andar ki settings/key
        // file ki taraf ishara kare toh canonical jaanch
        // (sirf filesDir ke andar) use rok nahi pati thi
        // aur allowlist ke bahar ki file khul jati thi.
        // Symlink par imaandar mana — asal file achhuti.
        var cursor = context.filesDir
        var linked = false
        for (segment in rel.split('/')) {
            if (segment.isEmpty()) continue
            // "." / ".." hisse allowlist se bahar le jate
            // the: skills/../SKILL.md regex se guzar kar
            // filesDir/SKILL.md khol deta tha, jo
            // allowlist me hai hi nahi. Aisa raasta mana.
            if (segment == "." || segment == "..") {
                linked = true
                break
            }
            cursor = File(cursor, segment)
            if (StoreGuard.isSymlink(cursor)) {
                linked = true
                break
            }
        }
        if (linked) {
            null
        } else {
            val base = context.filesDir.canonicalFile
            val target = File(base, rel).canonicalFile
            if (target.path.startsWith(
                    base.path + File.separator
                ) && target.isFile
            ) {
                target
            } else {
                null
            }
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
        // kul suchi seema ke andar. Root/folder/SKILL.md
        // symlink ho toh suchi me nahi — pehle canonical
        // skills folder ke paar bahar ke skill ke naam,
        // size aur tareekh Library me dikh jate the, aur
        // SKILL.md symlink andar ki settings file ka size
        // dikha deta tha. Canonical se pehle asal raaste
        // par symlink jaanch (canonical link chhupa deta
        // hai); canonical seema bhi saath rakhi hai.
        val skillsDir = File(context.filesDir, "skills")
        if (!StoreGuard.isSymlink(skillsDir) &&
            skillsDir.isDirectory
        ) {
            val skillsCanonical = try {
                skillsDir.canonicalFile
            } catch (ignored: Throwable) {
                null
            }
            // Skills folder bhi ek-ek karke, seema-band:
            // listFiles() lakhon folder ek saath memory
            // me lata tha (workspace wali hi baat).
            val skillDirs = ArrayList<File>()
            if (skillsCanonical != null) {
                try {
                    java.nio.file.Files.newDirectoryStream(
                        skillsDir.toPath()
                    ).use { entries ->
                        for (entryPath in entries) {
                            if (skillDirs.size >= MAX_SCAN) break
                            skillDirs.add(entryPath.toFile())
                        }
                    }
                } catch (ignored: Throwable) {
                }
            }
            val skillFiles = (if (skillsCanonical == null) {
                emptyList()
            } else {
                skillDirs
                    .filter {
                        it.isDirectory && !skipName(it.name) &&
                            !StoreGuard.isSymlink(it)
                    }
                    .mapNotNull { dir ->
                        val f = File(dir, "SKILL.md")
                        val inside = try {
                            f.canonicalFile.path.startsWith(
                                skillsCanonical.path +
                                    File.separator
                            )
                        } catch (ignored: Throwable) {
                            false
                        }
                        if (f.isFile &&
                            !StoreGuard.isSymlink(f) && inside
                        ) {
                            dir.name to f
                        } else {
                            null
                        }
                    }
            }).sortedByDescending { it.second.lastModified() }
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
        val clean = path?.trimStart('/').orEmpty()
        val allowed = SYSTEM_FIXED.any { it.path == clean } ||
            Regex("skills/[^/]+/SKILL\\.md").matches(clean)
        if (!allowed) return ""
        systemFile(context, clean) ?: return ""
        // Badi file par khaali nahi: neeche wala padhai
        // chakkar khud seema-band hai (~512KB padhai,
        // 60k akshar natija) — pehle 512KB se badi
        // system file par page "khaali hai" bolta tha,
        // jabki asal text tha. Allowlist/symlink jaanch
        // waisi hi hai.
        return try {
            // Padhne se thik pehle dobara jaanch — beech me
            // raasta symlink ban gaya ho toh bahar/allowlist
            // ke bahar ki file nahi padhenge.
            val checked = systemFile(context, clean)
                ?: return ""
            boundedText(checked)
        } catch (ignored: Throwable) {
            ""
        }
    }
}
