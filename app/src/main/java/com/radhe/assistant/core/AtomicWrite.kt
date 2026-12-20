package com.radhe.assistant.core

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Atomic file likhai — saare store ke liye ek hi tareeka.
 *
 * Pehle kai store me rename fail hone par seedha
 * target.writeText() fallback tha: woh purani file pehle
 * khaali karta hai, beech me app mare ya jagah khatam ho
 * toh purana data bhi gaya aur naya bhi aadha bacha.
 * Upar se tmp ka naam pakka tha — pehle se padi file ya
 * symlink par likh sakta tha.
 *
 * Ab: usi folder me createNewFile se khaali tmp naam pakka,
 * likhkar fsync, phir rename. Rename fail ho toh tmp saaf
 * aur imaandar false — purani file waisi ki waisi.
 * Bulane wala apne store ke taale ke andar hi bulaye, taaki
 * do likhai ek dusre ka purana roop na likh dein.
 */
object AtomicWrite {

    fun text(target: File, content: String): Boolean =
        write(target) { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
        }

    /** Kachche byte bhi wahi tmp+fsync+rename raasta. */
    fun bytes(target: File, content: ByteArray): Boolean =
        write(target) { stream -> stream.write(content) }

    /**
     * [source] ki copy [target] par atomic: beech me
     * mare/jagah khatam ho toh purana target waisa hi,
     * aadha kata kabhi nahi. Restore/rollback ke liye.
     */
    fun copyFrom(source: File, target: File): Boolean =
        try {
            if (!source.isFile ||
                source.canonicalFile == target.canonicalFile
            ) {
                false
            } else {
                write(target) { stream ->
                    source.inputStream().buffered()
                        .use { input -> input.copyTo(stream) }
                }
            }
        } catch (ignored: Throwable) {
            false
        }

    private fun write(
        target: File,
        block: (FileOutputStream) -> Unit
    ): Boolean {
        val parent = target.parentFile ?: return false
        var tmp: File? = null
        return try {
            // Parent folder khud symlink ho toh tmp+
            // rename uske paar bahar ki file kuchal
            // deta tha. Kuch caller jaanch karte hain,
            // kuch sirf target dekhte hain — jaal yahi
            // pakka (StoreGuard.quarantine wala hi
            // niyam). Imaandar false, asal file achhuti.
            if (StoreGuard.isSymlink(parent)) return false
            if (!parent.exists()) parent.mkdirs()
            if (!parent.isDirectory ||
                StoreGuard.isSymlink(parent)
            ) {
                return false
            }
            // §436: tmp naam aarakshit + andaza-na-lage
            // wala. Pehle "<target>.tmp" naam tha aur ek
            // ghante se purani waisi file bina jaanche
            // mit jati thi — user ki apni notes.json.tmp
            // export par chup-chaap ud sakti thi. Ab
            // safai sirf apne aarakshit naam wali purani
            // file ki, aur naya tmp bhi wahi naam leta
            // hai (createNewFile: pehle se padi file/
            // symlink par kabhi nahi likhta).
            val staleBefore = System.currentTimeMillis() - 3_600_000L
            try {
                // §465: listFiles poora folder memory me
                // laata tha (parent workspace root bhi ho
                // sakta hai). Streaming, scan seema-band;
                // seema paar ki purani tmp agli likhai par
                // phir jaanchi jayegi.
                var scanned = 0
                java.nio.file.Files.newDirectoryStream(
                    parent.toPath()
                ).use { entries ->
                  for (entry in entries) {
                    if (++scanned > 20_000) break
                    val stale = entry.toFile()
                    try {
                        if (stale.isFile &&
                            stale.name.startsWith(".jenna-tmp-") &&
                            stale.name.endsWith(".tmp") &&
                            stale.lastModified() in 1 until staleBefore
                        ) {
                            stale.delete()
                        }
                    } catch (ignored: Throwable) {
                    }
                  }
                }
            } catch (ignored: Throwable) {
            }
            for (n in 0 until 100) {
                val candidate = File(
                    parent,
                    ".jenna-tmp-" +
                        java.util.UUID.randomUUID() + ".tmp"
                )
                if (candidate.createNewFile()) {
                    tmp = candidate
                    break
                }
            }
            val ready = tmp ?: return false
            FileOutputStream(ready).use { stream ->
                block(stream)
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (ignored: Throwable) {
                }
            }
            if (ready.renameTo(target)) {
                // Folder bhi fsync: sirf file fsync se
                // bijli jane par rename (naam badlav)
                // wapas purana ho sakta tha — nayi file
                // gayab, purani wapas. Fail ho toh bhi
                // likhai ho chuki hai, true hi sach hai.
                try {
                    RandomAccessFile(parent, "r").use {
                        it.channel.force(true)
                    }
                } catch (ignored: Throwable) {
                }
                true
            } else {
                try {
                    ready.delete()
                } catch (ignored: Throwable) {
                }
                false
            }
        } catch (ignored: Throwable) {
            try {
                tmp?.delete()
            } catch (ignoredAgain: Throwable) {
            }
            false
        }
    }
}
