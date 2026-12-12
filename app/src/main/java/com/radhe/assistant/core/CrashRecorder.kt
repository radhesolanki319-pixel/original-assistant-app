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

    fun record(context: Context, where: String, error: Throwable) {
        try {
            val text = buildString {
                append(where).append(": ")
                append(error.javaClass.name).append(": ")
                append(error.message ?: "").append('\n')
                var cause = error.cause
                var depth = 0
                while (cause != null && depth < 5) {
                    append("Caused by: ").append(cause.javaClass.name)
                    append(": ").append(cause.message ?: "").append('\n')
                    cause = cause.cause
                    depth++
                }
                for (frame in error.stackTrace.take(20)) {
                    append("  at ").append(frame.toString()).append('\n')
                }
            }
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
     *  report har baar na dikhe. */
    fun readAndClear(context: Context): String? {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) {
                null
            } else {
                val text = BoundedRead.fileText(file, 262_144)
                try {
                    file.delete()
                } catch (ignored: Throwable) {
                }
                text.takeIf { it.isNotBlank() }
            }
        } catch (ignored: Throwable) {
            null
        }
    }
}
