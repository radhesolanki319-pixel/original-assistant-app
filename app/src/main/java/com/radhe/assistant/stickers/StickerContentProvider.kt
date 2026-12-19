package com.radhe.assistant.stickers

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.content.res.AssetFileDescriptor
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * WhatsApp sticker pack darwaza.
 *
 * WhatsApp isi provider se pack ki jaankari aur sticker
 * filein leta hai (contents.json + assets/1 wali webp filein).
 * Authority WhatsApp ke niyam se ".stickercontentprovider"
 * par khatam hoti hai aur manifest me readPermission
 * com.whatsapp.sticker.READ hai — dusri app ye data
 * nahi padh sakti.
 */
class StickerContentProvider : ContentProvider() {

    private data class Sticker(val file: String, val emojis: List<String>)
    private data class Pack(
        val id: String, val name: String, val publisher: String,
        val tray: String, val stickers: List<Sticker>,
        // §425: contents.json wala version hi WhatsApp
        // ko milega aur cache usi se bandhega — pehle
        // cursor me "1" pakka tha aur cache sirf aakar
        // dekhta tha, nayi tasveer purani hi reh jati.
        val version: String
    )

    private var packs: List<Pack> = emptyList()
    private val matcher = UriMatcher(UriMatcher.NO_MATCH)

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        packs = try {
            val raw = ctx.assets.open("contents.json")
                .bufferedReader().use { it.readText() }
            val arr = JSONObject(raw).getJSONArray("sticker_packs")
            (0 until arr.length()).map { i ->
                val p = arr.getJSONObject(i)
                val st = p.getJSONArray("stickers")
                Pack(
                    id = p.getString("identifier"),
                    name = p.getString("name"),
                    publisher = p.optString("publisher"),
                    tray = p.getString("tray_image_file"),
                    version = p.optString(
                        "image_data_version", "1"
                    ).ifBlank { "1" },
                    stickers = (0 until st.length()).map { j ->
                        val s = st.getJSONObject(j)
                        val em = s.optJSONArray("emojis")
                        Sticker(
                            file = s.getString("image_file"),
                            emojis = if (em == null) emptyList()
                            else (0 until em.length()).map { em.getString(it) }
                        )
                    }
                )
            }
        } catch (e: Throwable) {
            emptyList()
        }
        matcher.addURI(AUTHORITY, "metadata", CODE_METADATA)
        matcher.addURI(AUTHORITY, "metadata/*", CODE_METADATA_ONE)
        matcher.addURI(AUTHORITY, "stickers/*", CODE_STICKERS)
        for (pack in packs) {
            matcher.addURI(
                AUTHORITY, "stickers_asset/${pack.id}/${pack.tray}",
                CODE_TRAY
            )
            for (s in pack.stickers) {
                matcher.addURI(
                    AUTHORITY, "stickers_asset/${pack.id}/${s.file}",
                    CODE_ASSET
                )
            }
        }
        return true
    }

    override fun query(
        uri: Uri, projection: Array<out String>?,
        selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        return when (matcher.match(uri)) {
            CODE_METADATA -> packCursor(packs)
            CODE_METADATA_ONE -> packCursor(
                packs.filter { it.id == uri.lastPathSegment }
            )
            CODE_STICKERS -> {
                val pack = packs.firstOrNull {
                    it.id == uri.lastPathSegment
                } ?: return null
                val cursor = MatrixCursor(
                    arrayOf("sticker_file_name", "sticker_emoji")
                )
                for (s in pack.stickers) {
                    cursor.addRow(
                        arrayOf(s.file, s.emojis.joinToString(","))
                    )
                }
                cursor.setNotificationUri(
                    context?.contentResolver, uri
                )
                cursor
            }
            else -> null
        }
    }

    private fun packCursor(list: List<Pack>): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                "sticker_pack_identifier", "sticker_pack_name",
                "sticker_pack_publisher", "sticker_pack_icon",
                "android_play_store_link", "ios_app_store_link",
                "sticker_pack_publisher_email",
                "sticker_pack_publisher_website",
                "sticker_pack_privacy_policy_website",
                "sticker_pack_license_agreement_website",
                "image_data_version",
                "whatsapp_will_not_cache_stickers",
                "animated_sticker_pack"
            )
        )
        for (p in list) {
            cursor.addRow(
                arrayOf<Any>(
                    p.id, p.name, p.publisher, p.tray,
                    "", "", "", "", "", "", p.version, 0, 0
                )
            )
        }
        return cursor
    }

    override fun getType(uri: Uri): String? = when (matcher.match(uri)) {
        CODE_METADATA, CODE_METADATA_ONE ->
            "vnd.android.cursor.dir/vnd.$AUTHORITY.metadata"
        CODE_STICKERS ->
            "vnd.android.cursor.dir/vnd.$AUTHORITY.stickers"
        CODE_ASSET -> "image/webp"
        CODE_TRAY -> "image/png"
        else -> null
    }

    override fun openAssetFile(
        uri: Uri, mode: String
    ): AssetFileDescriptor? {
        // Sirf padhna: likhne wala mode cache file
        // kuchal sakta tha.
        if (mode != "r") return null
        val code = matcher.match(uri)
        if (code != CODE_ASSET && code != CODE_TRAY) return null
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size != 3) return null
        val packId = segments[1]
        val fileName = segments[2]
        // Sirf pack me likhi file hi milegi — pata ghuma
        // kar dusri file nahi niklegi.
        val pack = packs.firstOrNull { it.id == packId } ?: return null
        val allowed = pack.tray == fileName ||
            pack.stickers.any { it.file == fileName }
        if (!allowed) return null
        return try {
            // §425: cache version-bandha — version
            // badle toh purani cache file nahi milegi.
            val safeVersion = pack.version
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dir = File(
                ctx.cacheDir,
                "stickers/$packId-$safeVersion"
            )
            dir.mkdirs()
            val out = File(dir, fileName)
            // Cache-hit: sahi aakar ki file pehle se
            // hai toh dobara likhai nahi (har maang
            // par poori file likhna bekaar tha aur
            // kataav ka mauka bhi). Aakar asset se
            // pakka mile tabhi hit; na mile toh aam
            // raasta.
            val assetSize = try {
                ctx.assets.openFd("$packId/$fileName")
                    .use { it.length }
            } catch (ignored: Throwable) {
                -1L
            }
            if (assetSize > 0L && out.isFile &&
                out.length() == assetSize
            ) {
                return AssetFileDescriptor(
                    ParcelFileDescriptor.open(
                        out, ParcelFileDescriptor.MODE_READ_ONLY
                    ),
                    0, AssetFileDescriptor.UNKNOWN_LENGTH
                )
            }
            val bytes = ctx.assets.open("$packId/$fileName")
                .use { it.readBytes() }
            // Do maang ek saath aaye toh seedha out par
            // likhne se dusri maang pehli ke padhte hue
            // file kaat deti thi (aadha sticker). Pehle
            // apni alag temp file, phir rename — rename
            // ke baad khula descriptor purani file par
            // hi rehta hai, kataav nahi hota.
            val tmp = File(
                dir, fileName + ".tmp-" +
                    Thread.currentThread().id + "-" +
                    System.nanoTime()
            )
            try {
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(out)) {
                    // Rename na ho toh bhi kataav wala
                    // raasta nahi: temp hi khol do.
                    return AssetFileDescriptor(
                        ParcelFileDescriptor.open(
                            tmp,
                            ParcelFileDescriptor.MODE_READ_ONLY
                        ),
                        0, AssetFileDescriptor.UNKNOWN_LENGTH
                    )
                }
            } finally {
                try { if (tmp.exists() && tmp != out) tmp.delete() }
                catch (ignored: Throwable) {}
            }
            AssetFileDescriptor(
                ParcelFileDescriptor.open(
                    out, ParcelFileDescriptor.MODE_READ_ONLY
                ),
                0, AssetFileDescriptor.UNKNOWN_LENGTH
            )
        } catch (e: Throwable) {
            null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(
        uri: Uri, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY =
            "com.radhe.assistant.stickercontentprovider"
        const val PACK_ID = "1"
        const val PACK_NAME = "Jenna Meme"
        private const val CODE_METADATA = 1
        private const val CODE_METADATA_ONE = 2
        private const val CODE_STICKERS = 3
        private const val CODE_ASSET = 4
        private const val CODE_TRAY = 5
    }
}
