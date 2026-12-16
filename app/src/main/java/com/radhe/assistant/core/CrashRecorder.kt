package com.radhe.assistant.core

import android.content.Context
import java.io.File

/**
 * Crash ki wajah likhne wala rakshak.
 *
 * Sabak (Hermes app se): badi galti (Error) par stackTraceToString
 * khud gir sakta hai, aur sirf Exception pakadne se Error nikal jata
 * hai — isiliye yaha pehle ek chhoti header line likhi jati hai, phir
 * wajah ki chain, phir frames. Har kadam Throwable jaal me hai.
 */
object CrashRecorder {

    private const val FILE_NAME = "last-crash.txt"

    fun install(context: Context) {
        try {
            val appContext = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                record(appContext, thread.name, error)
                previous?.uncaughtException(thread, error)
            }
        } catch (ignored: Throwable) {
            // Recorder khud kabhi app nahi girayega.
        }
    }

    /**
     * Galti ka sandesh seema-band aur rahasya-saaf: kuch galtiyon
     * ke sandesh me pura pata/key/token aa sakta hai (jaise galat
     * URL wali galti), aur report bahari folder me bhi jati hai
     * jaha file-manager se dikhti hai. Pehle sandesh jaisa tha
     * waisa hi, bina seema, likha jata tha.
     */
    /** Chat bubble me dikhane ke liye bhi wahi rahasya-saaf
     *  sandesh — galti ka kachcha sandesh kabhi seedha nahi. */
    fun cleanMessage(raw: String?): String = clean(raw)

    private fun clean(raw: String?): String {
        var s = (raw ?: "").take(2000)
        s = s.replace(
            Regex("(?i)(bearer\\s+)[^\\s\"']+"), "$1***"
        )
        // JSON roop ("api_key": "…") me mulya se pehle quote
        // hota hai — pehle woh quote jaal tod deta tha aur
        // rahasya jaisa tha waisa reh jata tha.
        s = s.replace(
            Regex(
                "(?i)((?:api[_-]?key|access[_-]?token|token|secret|" +
                    "password|authorization|x-api-key|x-goog-api-key)" +
                    "\\s*[:=]\\s*[\"']?)[^\\s\"',}]+"
            ), "$1***"
        )
        s = s.replace(
            Regex("(?i)(https?://)[^/\\s@]+@"), "$1***@"
        )
        s = s.replace(
            Regex("(?i)([?&](?:key|token|secret|password|access_token|api_key)=)[^&\\s\"']+"),
            "$1***"
        )
        // Telegram bot token aakar: ank, colon, lambe akshar.
        // Pate me "bot" chipka aata hai, woh roop pehle.
        s = s.replace(
            Regex("(?i)bot\\d{6,}:[A-Za-z0-9_-]{20,}"), "bot***"
        )
        s = s.replace(Regex("\\b\\d{6,}:[A-Za-z0-9_-]{20,}\\b"), "***")
        s = s.replace(
            Regex("\\b(?:sk|ghp|github_pat|xox[baprs])[-_][A-Za-z0-9_-]{10,}\\b"),
            "***"
        )
        // Gemini (AIza…) aur WhatsApp (EAA…) key ka aakar —
        // asal provider yahi hai, pehle yahi chhuta tha.
        s = s.replace(
            Regex("\\b(?:AIza[A-Za-z0-9_-]{20,}|EAA[A-Za-z0-9]{20,})\\b"),
            "***"
        )
        return s.take(500)
    }

    fun record(context: Context, where: String, error: Throwable) {
        try {
            val text = buildString {
                append(where.take(120)).append(": ")
                append(error.javaClass.name.take(200)).append(": ")
                append(clean(error.message)).append('\n')
                var cause = error.cause
                var depth = 0
                while (cause != null && depth < 5) {
                    append("Caused by: ").append(cause.javaClass.name.take(200))
                    append(": ").append(clean(cause.message)).append('\n')
                    cause = cause.cause
                    depth++
                }
                for (frame in error.stackTrace.take(20)) {
                    append("  at ").append(frame.toString().take(300)).append('\n')
                }
            }.take(8000)
            try {
                File(context.filesDir, FILE_NAME).writeText(text)
            } catch (ignored: Throwable) {
            }
            try {
                context.getExternalFilesDir(null)?.let { dir ->
                    File(dir, FILE_NAME).writeText(text)
                }
            } catch (ignored: Throwable) {
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Pichli crash report padho aur saaf kar do, taaki purani
     *  report har baar na dikhe. Bahari copy bhi saath saaf —
     *  pehle woh hamesha padi rehti thi. */
    fun readAndClear(context: Context): String? {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            // Andar wali copy na bani ho (jagah khatam) par
            // bahari copy ho toh wahi padho — pehle woh bina
            // padhe mit jati thi aur wajah kho jati thi.
            val external = try {
                context.getExternalFilesDir(null)
                    ?.let { File(it, FILE_NAME) }
            } catch (ignored: Throwable) {
                null
            }
            val text = when {
                file.exists() ->
                    BoundedRead.fileText(file, 262_144)
                external?.exists() == true ->
                    BoundedRead.fileText(external, 262_144)
                else -> null
            }
            try {
                file.delete()
            } catch (ignored: Throwable) {
            }
            try {
                context.getExternalFilesDir(null)?.let { dir ->
                    File(dir, FILE_NAME).delete()
                }
            } catch (ignored: Throwable) {
            }
            text?.takeIf { it.isNotBlank() }
        } catch (ignored: Throwable) {
            null
        }
    }
}
