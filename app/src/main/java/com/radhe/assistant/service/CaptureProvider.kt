package com.radhe.assistant.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Camera app ko photo likhne ke liye ek band darwaza.
 *
 * FileProvider (androidx) ki jagah apna chhota provider:
 * sirf cache/attach folder ki .jpg file, naam me raasta
 * ghusana mana, exported=false — sirf jis app ko hum
 * URI grant dein (camera) wahi likh sakta hai. Photo
 * gallery me nahi jati; encode ke baad file mit jati hai.
 */
class CaptureProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        val name = uri.lastPathSegment.orEmpty()
        if (!name.matches(Regex("[A-Za-z0-9._-]+\\.jpg")) ||
            name.contains("..")
        ) {
            throw FileNotFoundException("bad name")
        }
        val dir = File(ctx.cacheDir, "attach")
        val file = File(dir, name)
        if (file.canonicalPath !=
            File(dir.canonicalPath, name).canonicalPath
        ) {
            throw FileNotFoundException("bad path")
        }
        return file
    }

    override fun openFile(
        uri: Uri,
        mode: String
    ): ParcelFileDescriptor {
        val file = fileFor(uri)
        file.parentFile?.mkdirs()
        val parcelMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, parcelMode)
    }

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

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
