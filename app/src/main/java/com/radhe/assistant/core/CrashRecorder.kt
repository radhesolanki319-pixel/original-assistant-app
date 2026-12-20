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

    // record / takeCrashNote / readAndClear ek saath:
    // do thread ek hi file par likhein toh report
    // aadhi-adhuri milti thi, aur do screen ek hi
    // crash-note do baar utha sakti thi.
    private val LOCK = Any()

    private const val FILE_NAME = "last-crash.txt"

    // Sambhali hui galti (quota/key/network aadi) ka
    // andar wala record — yeh crash NAHI hai, isse
    // "pichli baar band ho gayi thi" wala note kabhi
    // nahi banta. Pehle har sambhali galti bhi crash
    // file me jati thi: quota error ke baad app
    // dobara kholo toh jhootha crash bubble aata tha,
    // aur asal crash record bhi usi se mit jata tha.
    private const val ERROR_FILE_NAME = "last-error.txt"

    // Dikhayi ja chuki report ka andar wala bhandaar —
    // poori detail yahi rehti hai, chat me kabhi nahi.
    private const val SHOWN_FILE_NAME = "last-crash-shown.txt"

    fun install(context: Context) {
        try {
            val appContext = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                // Sirf asal uncaught crash hi crash file
                // me jata hai — wahi note banata hai.
                synchronized(LOCK) {
                    recordLocked(
                        appContext, thread.name, error,
                        FILE_NAME, external = true
                    )
                }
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
        var s = BoundedRead.takeSafe(raw ?: "", 2000)
        // PEM / Cookie / quote-wala mulya — SecretGuard
        // scrub wala hi jaal, yaha bhi (chat + bahari
        // crash file dono isi se guzarte hain).
        s = s.replace(
            Regex(
                "(?is)-----BEGIN [A-Z ]*PRIVATE KEY-----" +
                    ".*?(?:-----END [A-Z ]*PRIVATE KEY-----|\\z)"
            ), "***"
        )
        s = s.replace(
            Regex("(?i)(cookie\\s*[:=]\\s*)[^\\r\\n]*=[^\\r\\n]*"),
            "$1***"
        )
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|" +
                    "access[ _-]?token|token|secret|password|" +
                    "passwd|passcode|otp|pin|authorization|" +
                    "x-api-key|x-goog-api-key)" +
                    "[\"']?\\s*[:=]\\s*\")[^\"]*(\")"
            ), "$1***$2"
        )
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|" +
                    "access[ _-]?token|token|secret|password|" +
                    "passwd|passcode|otp|pin|authorization|" +
                    "x-api-key|x-goog-api-key)" +
                    "[\"']?\\s*[:=]\\s*')[^']*(')"
            ), "$1***$2"
        )
        s = s.replace(
            Regex("(?i)(bearer\\s+)[^\\s\"']+"), "$1***"
        )
        // "Authorization: Basic <base64>" me neeche wala
        // aam jaal sirf "Basic" mitata tha, credential
        // peeche bach jata tha (SecretGuard wala hi jaal).
        s = s.replace(
            Regex(
                "(?i)(authorization[\"']?\\s*[:=]\\s*[\"']?" +
                    "(?:bearer|basic|token)\\s+)[^\\s\"',}]+"
            ), "$1***"
        )
        // JSON roop ("api_key": "…") me mulya se pehle quote
        // hota hai — pehle woh quote jaal tod deta tha aur
        // rahasya jaisa tha waisa reh jata tha.
        s = s.replace(
            Regex(
                "(?i)((?:api[ _-]?key|private[ _-]?key|secret[ _-]?key|aws[ _-]?secret[ _-]?access[ _-]?key|credentials?|auth|access[ _-]?token|" +
                    "token|secret|password|passwd|passcode|otp|pin|" +
                    "authorization|x-api-key|x-goog-api-key)" +
                    "[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',}]+"
            ), "$1***"
        )
        // Password me @ ho toh userinfo authority ke
        // aakhri @ par khatam hota hai — pehle @ par
        // rukne se baaki password bach jata tha.
        // Authority pehle / ? # par khatam hoti hai.
        s = s.replace(
            Regex("(?i)(https?://)[^/\\s?#]+@"), "$1***@"
        )
        s = s.replace(
            Regex(
                "(?i)([#?&;](?:key|api[ _-]?key|access[ _-]?token|" +
                    "refresh[ _-]?token|id[_-]?token|auth[_-]?token|" +
                    "token|client[ _-]?secret|secret|password|passwd|" +
                    "private[ _-]?key|signature|sig|auth|" +
                    "session[ _-]?id|session|cookie|code|otp|pin|pwd|pass|" +
                    "sid|csrf(?:[_-]?token)?|jwt|credentials?|" +
                    "x-amz-signature|x-goog-signature|" +
                    "awsaccesskeyid|hmac)=)[^&\\s\"']+"
            ),
            "$1***"
        )
        // Telegram bot token aakar: ank, colon, lambe akshar.
        // Pate me "bot" chipka aata hai, woh roop pehle.
        s = s.replace(
            Regex("(?i)bot\\d{6,}:[A-Za-z0-9_-]{20,}"), "bot***"
        )
        s = s.replace(Regex("\\b\\d{6,}:[A-Za-z0-9_-]{20,}\\b"), "***")
        s = s.replace(
            Regex("\\b(?:sk|gh[pousr]|github_pat|xox[baprs])[-_][A-Za-z0-9_-]{10,}\\b|\\bAKIA[0-9A-Z]{16}\\b"),
            "***"
        )
        // Groq key (gsk_...) upar wale jaal me nahi aati
        // ("g" ke baad shabd-seema nahi banti) — provider
        // galti-sandesh me yeh jaal alag se tha, par crash
        // file (bahari copy samet) aur chat bubble wale
        // raaste par bacha tha.
        s = s.replace(
            Regex("\\bgsk_[A-Za-z0-9]{20,}\\b"), "***"
        )
        // Gemini (AIza…) aur WhatsApp (EAA…) key ka aakar —
        // asal provider yahi hai, pehle yahi chhuta tha.
        s = s.replace(
            Regex(
                "\\b(?:AIza[A-Za-z0-9_-]{20,}|" +
                    "AQ\\.[A-Za-z0-9_-]{20,}|" +
                    "EAA[A-Za-z0-9]{20,})\\b"
            ),
            "***"
        )
        // Google login (ya29./1//) aur JWT aakar —
        // SecretGuard.scrub me the, yaha chhute the:
        // login galti ke sandesh me token aa jaye toh
        // woh chat aur bahari crash file dono me jata tha.
        s = s.replace(
            Regex(
                "\\b(?:ya29\\.[A-Za-z0-9_-]{10,}|" +
                    "1//[A-Za-z0-9_-]{20,})\\b"
            ),
            "***"
        )
        s = s.replace(
            Regex(
                "\\beyJ[A-Za-z0-9_-]{10,}\\." +
                    "[A-Za-z0-9_-]{10,}\\." +
                    "[A-Za-z0-9_-]{10,}\\b"
            ),
            "***"
        )
        // Pate ke raaste wala token (/reset/<token>):
        // naam-wala jaal use pakadta hi nahi tha, aur
        // galti-sandesh me pura magic/reset pata aa
        // sakta hai. Sandesh me ghuse har pate par
        // UrlShown wala segment niyam chalao — query/
        // fragment ke mulya aur raaste ke token tukde
        // miteinge, aam pata waisa hi rahega.
        s = s.replace(
            Regex("(?i)https?://[^\\s\"'<>]+")
        ) { match -> UrlShown.shown(match.value) }
        // Ant me SecretGuard.scrub bhi: upar ke jaal
        // aur scrub ke jaal alag-alag hain (32+ akshar
        // ank+akshar wala bina-naam token, AWS-aakar
        // aadi sirf scrub me hain) — report/chat tak
        // jaane se pehle dono se guzre.
        s = SecretGuard.scrub(s)
        return BoundedRead.takeSafe(s, 500)
    }

    /** Sambhali hui galti ka record — crash note kabhi nahi. */
    fun record(context: Context, where: String, error: Throwable) {
        synchronized(LOCK) {
            recordLocked(
                context, where, error,
                ERROR_FILE_NAME, external = false
            )
        }
    }

    private fun recordLocked(
        context: Context, where: String, error: Throwable,
        fileName: String, external: Boolean
    ) {
        try {
            val text = buildString {
                append(BoundedRead.takeSafe(clean(where), 120)).append(": ")
                append(BoundedRead.takeSafe(error.javaClass.name, 200)).append(": ")
                append(clean(error.message)).append('\n')
                var cause = error.cause
                var depth = 0
                while (cause != null && depth < 5) {
                    append("Caused by: ")
                    .append(BoundedRead.takeSafe(cause.javaClass.name, 200))
                    append(": ").append(clean(cause.message)).append('\n')
                    cause = cause.cause
                    depth++
                }
                for (frame in error.stackTrace.take(20)) {
                    append("  at ")
                    .append(BoundedRead.takeSafe(frame.toString(), 300)).append('\n')
                }
            }.let { BoundedRead.takeSafe(it, 8000) }
            try {
                // AtomicWrite: symlink ke paar likhai
                // nahi hogi (rename link ko hi badalta
                // hai, bahar ki file achhuti rahegi).
                AtomicWrite.text(
                    File(context.filesDir, fileName), text
                )
            } catch (ignored: Throwable) {
            }
            if (external) {
                try {
                    context.getExternalFilesDir(null)?.let { dir ->
                        AtomicWrite.text(
                            File(dir, fileName), text
                        )
                    }
                } catch (ignored: Throwable) {
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Chat ke liye sirf itna: pichli baar crash hua tha ya
     * nahi. Raw report (exception, class, stack trace) chat
     * me kabhi nahi jayegi — 2026-12-16 ko wahi Jenna ke
     * message bankar leak hui thi. Poori detail andar ki
     * file me bachi rehti hai (shown wale bhandaar me),
     * bahari copy saaf ho jati hai. Ek hi baar sach
     * lautaata hai, taaki note har baar na aaye.
     */
    fun takeCrashNote(context: Context): Boolean =
        synchronized(LOCK) { takeCrashNoteLocked(context) }

    private fun takeCrashNoteLocked(context: Context): Boolean {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            val external = try {
                context.getExternalFilesDir(null)
                    ?.let { File(it, FILE_NAME) }
            } catch (ignored: Throwable) {
                null
            }
            val had = (file.exists() && file.length() > 0L) ||
                (external?.exists() == true &&
                    external.length() > 0L)
            if (!had) return false
            // Detail andar hi sambhal kar rakho: andar wali
            // copy shown-bhandaar me, na ho toh bahari wali
            // andar le aao. Asal copy sirf tab mite jab
            // shown-copy safal ho — pehle likhai fail
            // (disk full/rename fail) par bhi dono asal
            // copy mit jati thi aur detail hamesha ke
            // liye gayi, shown me purani report nayi
            // crash ki lag sakti thi.
            var copied = false
            try {
                val shown = File(context.filesDir, SHOWN_FILE_NAME)
                when {
                    // Andar wali khaali file (likhai beech me
                    // mari) bahari asal detail ko chhupa kar
                    // mita deti thi — detail wali hi bachegi.
                    file.exists() && file.length() > 0L -> {
                        // Seema-band copy: banayi hui
                        // hadd-badi file rename/copy se
                        // shown-bhandaar me waisi ki waisi
                        // aa jati thi (asal report 8k ki
                        // hi hoti hai).
                        copied = AtomicWrite.text(
                            shown,
                            BoundedRead.fileText(file, 262_144)
                        )
                        if (copied) file.delete()
                    }
                    external?.exists() == true -> {
                        copied = AtomicWrite.text(
                            shown,
                            BoundedRead.fileText(
                                external, 262_144
                            )
                        )
                    }
                }
            } catch (ignored: Throwable) {
                // Copy beech me giri — asal file wahi
                // rahegi, agli baar phir koshish hogi.
            }
            if (copied) {
                try {
                    external?.delete()
                } catch (ignored: Throwable) {
                }
            }
            true
        } catch (ignored: Throwable) {
            false
        }
    }

    /** Pichli crash report padho aur saaf kar do, taaki purani
     *  report har baar na dikhe. Bahari copy bhi saath saaf —
     *  pehle woh hamesha padi rehti thi. Chat ke liye iska
     *  istemaal band hai — waha takeCrashNote chalega. */
    fun readAndClear(context: Context): String? =
        synchronized(LOCK) { readAndClearLocked(context) }

    private fun readAndClearLocked(context: Context): String? {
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
                file.exists() && file.length() > 0L ->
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
