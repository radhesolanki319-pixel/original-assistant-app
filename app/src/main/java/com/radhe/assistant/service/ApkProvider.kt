package com.radhe.assistant.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.radhe.assistant.core.StoreGuard
import java.io.File
import java.io.FileNotFoundException

/**
 * §470: system installer ko APK dene ka band darwaza.
 * Sirf cache/install ki .apk file, read-only,
 * exported=false — sirf jis app ko hum URI grant
 * dein (installer) wahi padh sakta hai. Naam me
 * raasta ghusana mana (CaptureProvider wala niyam).
 */
class ApkProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File {
        val ctx = context
            ?: throw FileNotFoundException("no context")
        if (uri.pathSegments.size != 1) {
            throw FileNotFoundException("bad path")
        }
        val name = uri.lastPathSegment.orEmpty()
        if (!name.matches(
                Regex("[A-Za-z0-9._-]{1,160}\\.apk")
            ) || name.contains("..")
        ) {
            throw FileNotFoundException("bad name")
        }
        val dir = File(ctx.cacheDir, "install")
        if (StoreGuard.isSymlink(dir)) {
            throw FileNotFoundException("bad dir")
        }
        val file = File(dir, name)
        if (file.canonicalPath !=
            File(dir.canonicalPath, name).canonicalPath ||
            StoreGuard.isSymlink(file)
        ) {
            throw FileNotFoundException("bad path")
        }
        return file
    }

    override fun openFile(
        uri: Uri,
        mode: String
    ): ParcelFileDescriptor {
        if (mode != "r") {
            throw FileNotFoundException("read only")
        }
        val file = fileFor(uri)
        if (!file.isFile) {
            throw FileNotFoundException("no file")
        }
        return ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_READ_ONLY
        )
    }

    override fun getType(uri: Uri): String =
        "application/vnd.android.package-archive"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
