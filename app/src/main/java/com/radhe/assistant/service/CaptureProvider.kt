package com.radhe.assistant.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.radhe.assistant.core.StoreGuard
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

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
        // Pahra dedup + kul seema: pehle har openFile
        // naya thread 15 minute latka deta tha —
        // baar-baar khulne par thread ka dher. Ab ek
        // hi scheduled executor, ek file ka ek hi
        // pahra, kul 8 se zyada nahi.
        private const val MAX_WATCHED_FILES = 8
        private val watchLock = Any()
        private val watchDeadlines =
            HashMap<String, Long>()
        private val watchTasks =
            HashMap<String, ScheduledFuture<*>>()
        private var watchExecutor:
            ScheduledExecutorService? = null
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
        // §458: mode jo bhi aaya ho ("w" par parseMode
        // truncate nahi deta), kholna hamesha kaat kar
        // hi hoga — dobara photo lene par purani photo
        // ka bacha hua hissa nayi JPEG ke peeche chipka
        // rehta tha aur photo kharab/galat padhti thi.
        // Symlink jaanch upar ho chuki hai, isliye
        // truncate sirf asal attach file par lagega.
        val parcelMode =
            ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE
        val descriptor =
            ParcelFileDescriptor.open(file, parcelMode)
        // Pahra na mile (8 file pehle se pahre me)
        // toh bina-pahre fd bahar nahi jayega:
        // band karke saaf mana. Pehle pahra chup-
        // chaap chhoot jata tha aur seema se badi
        // file bina rok likhi ja sakti thi.
        if (!watchSizeCap(file)) {
            try {
                descriptor.close()
            } catch (ignored: Throwable) {
            }
            throw FileNotFoundException("too many captures")
        }
        return descriptor
    }

    /**
     * Likhai ki seema: fd dusri app ke paas jata hai,
     * isliye likhte samay hard cap is process se
     * mumkin nahi — seema paar hote hi file mita
     * (unlink) di jati hai, jab tak file hai (photo
     * encode hokar mit-te hi pahra band). Encode ko
     * file gayab milegi aur woh imaandari se fail
     * hoga (§458: lambai kaatne se likhne wala fd
     * sparse file phir bada kar deta tha).
     * Pahra laga ya pehle se tha toh true; jagah
     * na mile toh false aur fd bahar nahi jayega.
     */
    private fun watchSizeCap(file: File): Boolean {
        var key: String? = null
        try {
            key = try {
                file.canonicalPath
            } catch (ignored: Throwable) {
                file.absolutePath
            }
            val watchKey: String = key ?: return false
            val deadline = System.currentTimeMillis() +
                15 * 60_000L
            synchronized(watchLock) {
                if (watchDeadlines.containsKey(watchKey)) {
                    // Wahi file phir khuli: pahra ek hi
                    // rahega, sirf samay aage badhega.
                    watchDeadlines[watchKey] = deadline
                    return true
                }
                if (watchDeadlines.size >=
                    MAX_WATCHED_FILES
                ) {
                    return false
                }
                watchDeadlines[watchKey] = deadline
                val executor = watchExecutor ?:
                    Executors
                        .newSingleThreadScheduledExecutor(
                            ThreadFactory { runnable ->
                                Thread(runnable).apply {
                                    isDaemon = true
                                }
                            }
                        ).also { watchExecutor = it }
                val task = executor
                    .scheduleWithFixedDelay(
                        {
                            try {
                                val until = synchronized(
                                    watchLock
                                ) {
                                    watchDeadlines[watchKey]
                                }
                                if (until == null ||
                                    System.currentTimeMillis() >=
                                        until ||
                                    !file.exists()
                                ) {
                                    // Samay khatam ya file
                                    // mit gayi (encode ho
                                    // gaya): pahra band,
                                    // jagah khaali. fd band
                                    // hona is process se
                                    // dikhta nahi (camera ke
                                    // paas dup hai), isliye
                                    // file-mitna hi nishan
                                    // hai. Band se thik pehle
                                    // phir jaancho: beech me
                                    // wahi file phir khuli ho
                                    // toh pahra nahi katega.
                                    synchronized(watchLock) {
                                        val cur =
                                            watchDeadlines[watchKey]
                                        if (cur == null ||
                                            System
                                                .currentTimeMillis() >=
                                                cur ||
                                            !file.exists()
                                        ) {
                                            watchDeadlines
                                                .remove(watchKey)
                                            watchTasks
                                                .remove(watchKey)
                                                ?.cancel(false)
                                        }
                                    }
                                } else if (file.length() >
                                    MAX_CAPTURE_BYTES
                                ) {
                                    // §458/§480: seema paar
                                    // file baar-baar khaali
                                    // kaato (setLength 0),
                                    // mitana (unlink) nahi:
                                    // unlink ke baad camera
                                    // ka fd gayab inode me
                                    // bina-seema disk bharta
                                    // rehta tha aur pahra
                                    // file-mitna dekh band
                                    // ho jata tha. Har tick
                                    // kaatne se block chhut
                                    // jate hain (beech sparse,
                                    // disk ~0), pahra samay
                                    // tak jaari, encode ko
                                    // khaali file par imaandar
                                    // fail milega.
                                    try {
                                        java.io.RandomAccessFile(
                                            file, "rw"
                                        ).use { it.setLength(0L) }
                                    } catch (ignored: Throwable) {
                                    }
                                }
                            } catch (ignored: Throwable) {
                            }
                        },
                        250L, 250L, TimeUnit.MILLISECONDS
                    )
                watchTasks[watchKey] = task
            }
            return true
        } catch (ignored: Throwable) {
            // Aadha laga pahra jagah na ghare.
            try {
                synchronized(watchLock) {
                    val k = key
                    if (k != null) {
                        watchDeadlines.remove(k)
                        watchTasks.remove(k)?.cancel(false)
                    }
                }
            } catch (ignored2: Throwable) {
            }
            return false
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
