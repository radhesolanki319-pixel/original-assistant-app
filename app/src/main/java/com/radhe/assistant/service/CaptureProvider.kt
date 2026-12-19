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

    private companion object {
        // Camera ko sirf likhna hai: padhna/rw wala
        // mode grant mile app ko purani photo padhne/
        // badalne deta tha.
        val ALLOWED_MODES = setOf("w", "wt")
        // Photo JPEG ke liye bahut zyada seema; isse
        // badi file photo nahi, disk bharna hai.
        const val MAX_CAPTURE_BYTES = 32L * 1024L * 1024L
    }

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        // Raasta ek hi tukda ho: URI grant sub-raaste
        // par bhi lagta hai, isliye camera
        // .../camera-123.jpg/dusri.jpg khol kar attach
        // ki koi aur .jpg kuchal sakta tha — pehle
        // sirf aakhri tukda dekha jata tha.
        if (uri.pathSegments.size != 1) {
            throw FileNotFoundException("bad path")
        }
        val name = uri.lastPathSegment.orEmpty()
        if (!name.matches(Regex("[A-Za-z0-9._-]{1,120}\\.jpg")) ||
            name.contains("..")
        ) {
            throw FileNotFoundException("bad name")
        }
        val dir = File(ctx.cacheDir, "attach")
        // Folder symlink ho toh canonical jaanch use
        // resolved raaste se mila kar pass kar deti thi
        // aur camera ki likhai cache ke bahar ja sakti
        // thi — folder symlink par saaf mana.
        if (StoreGuard.isSymlink(dir)) {
            throw FileNotFoundException("bad dir")
        }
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
        // mkdirs ke baad dobara jaanch: beech me folder
        // ya file symlink ban gaya ho toh kholo mat.
        val dir = file.parentFile
        if (dir == null || !dir.isDirectory ||
            StoreGuard.isSymlink(dir) ||
            StoreGuard.isSymlink(file)
        ) {
            throw FileNotFoundException("bad path")
        }
        // Sirf wahi mode jo camera ko chahiye. Pehle har
        // mode seedha parseMode ko jata tha: galat mode
        // par IllegalArgumentException provider (hamare
        // hi process) se bahar nikalta tha, aur "wa"
        // (append) purani photo ke peeche jod kar use
        // kharab kar sakta tha. Ab ajnabi mode par saaf
        // mana — FileNotFoundException hi bahar jayega.
        if (mode !in ALLOWED_MODES) {
            throw FileNotFoundException("bad mode")
        }
        // Pehle se seema paar file par likhai shuru
        // hi nahi hogi.
        if (file.isFile && file.length() > MAX_CAPTURE_BYTES) {
            throw FileNotFoundException("too big")
        }
        val parcelMode = try {
            ParcelFileDescriptor.parseMode(mode)
        } catch (ignored: Throwable) {
            throw FileNotFoundException("bad mode")
        }
        val descriptor =
            ParcelFileDescriptor.open(file, parcelMode)
        watchSizeCap(file)
        return descriptor
    }

    /**
     * Likhai ki seema: fd dusri app ke paas jata hai,
     * isliye likhte samay hard cap is process se
     * mumkin nahi — seema paar hote hi file kaat kar
     * disk bachaya jata hai, jab tak file hai (photo
     * encode hokar mit-te hi pahra band). Kata hua
     * photo encode par imaandari se fail hoga.
     */
    private fun watchSizeCap(file: File) {
        try {
            val thread = Thread {
                try {
                    val deadline = System.currentTimeMillis() +
                        15 * 60_000L
                    while (System.currentTimeMillis() <
                        deadline && file.exists()
                    ) {
                        if (file.length() >
                            MAX_CAPTURE_BYTES
                        ) {
                            try {
                                java.io.RandomAccessFile(
                                    file, "rw"
                                ).use {
                                    it.setLength(
                                        MAX_CAPTURE_BYTES
                                    )
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                        Thread.sleep(250L)
                    }
                } catch (ignored: Throwable) {
                }
            }
            thread.isDaemon = true
            thread.start()
        } catch (ignored: Throwable) {
        }
    }

    override fun getType(uri: Uri): String {
        // Galat raaste par bhi "image/jpeg" bolna
        // jhoothi haalat thi — wahi jaanch jo kholne par.
        fileFor(uri)
        return "image/jpeg"
    }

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
