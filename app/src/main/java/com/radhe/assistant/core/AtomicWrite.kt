package com.radhe.assistant.core

import java.io.File
import java.io.FileOutputStream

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

    fun text(target: File, content: String): Boolean {
        val parent = target.parentFile ?: return false
        var tmp: File? = null
        return try {
            if (!parent.exists()) parent.mkdirs()
            // Crash/beech-me-mare likhai ke purane tmp saaf
            // karo: pehle woh hamesha pade rehte the, har
            // likhai agla naam leti thi, aur 100 purane tmp
            // ke baad store hamesha ke liye band ho jata tha.
            // Sirf ek ghante se purane, sirf is target ke
            // naam wale — chalti likhai ka tmp taaza hota
            // hai, woh kabhi nahi chhuta.
            val staleBefore = System.currentTimeMillis() - 3_600_000L
            for (n in 0 until 100) {
                val suffix = if (n == 0) ".tmp" else "-$n.tmp"
                val stale = File(parent, target.name + suffix)
                try {
                    if (stale.isFile &&
                        stale.lastModified() in 1 until staleBefore
                    ) {
                        stale.delete()
                    }
                } catch (ignored: Throwable) {
                }
            }
            for (n in 0 until 100) {
                val suffix = if (n == 0) ".tmp" else "-$n.tmp"
                val candidate = File(parent, target.name + suffix)
                if (candidate.createNewFile()) {
                    tmp = candidate
                    break
                }
            }
            val ready = tmp ?: return false
            FileOutputStream(ready).use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (ignored: Throwable) {
                }
            }
            if (ready.renameTo(target)) {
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
