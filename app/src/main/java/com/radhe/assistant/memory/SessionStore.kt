package com.radhe.assistant.memory

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.SecretGuard
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Session aur message ki yaad — database ke upar surakshit parat.
 *
 * Pakka niyam: database fail ho toh bhi jawab aayega. Har kaam
 * yaha jaal me hai; galti par khaali ya null natija, kabhi
 * exception bahar nahi. Sirf CancellationException aage jati hai.
 */
class SessionStore(context: Context) {

    private val db: SessionDb by lazy { SessionDb.create(context) }
    private val dao: SessionDao get() = db.sessionDao()
    private val prefs = context.applicationContext
        .getSharedPreferences("assistant_sessions", Context.MODE_PRIVATE)

    /**
     * Chalu session: user ne jo chuna wahi; woh mit gaya ho ya
     * kabhi chuna hi na ho toh aakhri session, na ho toh naya.
     * Galti par null — jawab phir bhi aayega.
     */
    // Chunav padhna/likhna aur mitana ek hi taale me:
    // pehle switchTo ki "session hai" jaanch aur chunav
    // likhai ke beech deleteSession chal jaye toh chunav
    // miti baatcheet par lag jata tha, aur do saath wale
    // currentSessionId khaali haalat me do session bana
    // kar ek anath chhod sakte the. Taala wahi WRITE_LOCK
    // hai jo save/delete lete hain; taala pakde hue
    // bulane wale (clearCurrentChat) andar wala roop
    // istemal karte hain, warna Mutex dobara pakadne par
    // atak jata.
    suspend fun currentSessionId(): Long? = quietly {
        WRITE_LOCK.withLock { currentSessionIdLocked() }
    }

    private suspend fun currentSessionIdLocked(): Long? {
        val chosen = prefs.getLong(KEY_ACTIVE_SESSION, 0L)
        val existing = if (chosen > 0L) dao.sessionById(chosen) else null
        return if (existing != null) {
            existing.id
        } else {
            // Chuna hua session mit gaya ho ya kabhi
            // chuna hi na ho: jo session asal me khula
            // hai wahi chunav me bhi likho — warna
            // activeSessionId purani/gayab pehchan deta
            // rehta tha aur agli baar "aakhri session"
            // beech me badal kar chat dusri baatcheet
            // me ja sakti thi.
            val id = dao.latestSession()?.id
                ?: dao.insertSession(SessionEntity())
            prefs.edit().putLong(KEY_ACTIVE_SESSION, id).commit()
            id
        }
    }

    /** Chalu session ki pehchan (bina database chhuye). */
    fun activeSessionId(): Long = try {
        prefs.getLong(KEY_ACTIVE_SESSION, 0L)
    } catch (ignored: Throwable) {
        0L
    }

    /**
     * Nayi baatcheet shuru karo aur use chalu banao. Chalu
     * session bilkul khaali ho toh wahi phir se use hota hai —
     * khaali session ka dher nahi lagta.
     */
    suspend fun newSession(): Long? = quietly {
        WRITE_LOCK.withLock {
        val current = currentSessionIdLocked()
        val reusable = current != null &&
            dao.messageCount(current) == 0 &&
            dao.sessionById(current)?.title.isNullOrBlank()
        val id = if (reusable && current != null) current
            else dao.insertSession(SessionEntity())
        // commit: apply wala chunav process marne par
        // kho sakta tha, chat purani baatcheet par
        // wapas chali jati thi.
        prefs.edit().putLong(KEY_ACTIVE_SESSION, id).commit()
        id
        }
    }

    /** Purani baatcheetein, taaza pehle (seema ke andar). */
    suspend fun listSessions(limit: Int = 50): List<SessionEntity> =
        // Negative limit SQLite me "bina seema" hai —
        // poori suchi memory me aa jati thi.
        quietly { dao.allSessions(limit.coerceIn(0, 1_000)) }
            ?: emptyList()

    /** Is baatcheet ko chalu banao. Na mile toh jhooth. */
    suspend fun switchTo(sessionId: Long): Boolean =
        quietly {
            WRITE_LOCK.withLock {
            if (dao.sessionById(sessionId) == null) {
                false
            } else {
                prefs.edit()
                    .putLong(KEY_ACTIVE_SESSION, sessionId).commit()
                true
            }
            }
        } ?: false

    /**
     * Baatcheet aur uske message mitao. Chalu wali miti toh
     * chunav saaf — agli baar aakhri bachi hui khulegi.
     */
    suspend fun deleteSession(sessionId: Long): Boolean =
        quietly {
            WRITE_LOCK.withLock {
            dao.deleteMessages(sessionId)
            // Asal ginati: chat pehle se gayab ho toh jhootha
            // "mit gayi" nahi.
            val removed = dao.deleteSession(sessionId) > 0
            if (prefs.getLong(KEY_ACTIVE_SESSION, 0L) == sessionId) {
                prefs.edit().remove(KEY_ACTIVE_SESSION).commit()
            }
            removed
            }
        } ?: false

    /**
     * Session ka naam pehle user message se banao (agar khaali ho).
     * Aage Jobs/history screen me yahi naam dikhega.
     */
    suspend fun ensureTitle(sessionId: Long?, firstUserText: String) {
        if (sessionId == null) return
        // Naam me rahasya-aakar kabhi nahi (bulane wala
        // saaf karke bhejta hai, yaha bhi pakka).
        val title = autoTitle(SecretGuard.scrub(firstUserText))
        if (title.isBlank()) return
        quietly { dao.setTitleIfEmpty(sessionId, title) }
    }

    /**
     * Chhote model ka banaya naam lagao — sirf tab jab naam abhi
     * wahi auto-naam ho jo pehle message se bana tha. User ka
     * rakha naam kabhi upar se nahi likha jayega.
     */
    suspend fun renameFromAuto(sessionId: Long?, firstUserText: String, newTitle: String) {
        if (sessionId == null) return
        val clean = BoundedRead.takeSafe(
            SecretGuard.scrub(
                newTitle.replace(Regex("\\s+"), " ").trim()
                    .trim('"', '\'', '.', ':', '-')
            ),
            60
        )
        if (clean.isBlank()) return
        // Auto-naam saaf text se bana tha — milan bhi
        // saaf text se hi hoga, warna rahasya wale
        // pehle message par naya naam kabhi lagta hi
        // nahi tha.
        quietly {
            dao.setTitleIfCurrent(
                sessionId,
                autoTitle(SecretGuard.scrub(firstUserText)),
                clean
            )
        }
    }

    companion object {
        // Message likhai aur chat mitana/saaf karna ek
        // hi taale me: pehle saveMessage ki "session hai"
        // jaanch aur insert ke beech deleteSession chal
        // jaye toh miti chat ka anath message DB/FTS me
        // hamesha ke liye reh jata tha (khoj JOIN se
        // chhupa rehta, par mitayi baat asal me miti
        // nahi thi). Instance kai ban sakte hain, isliye
        // taala saajha hai.
        private val WRITE_LOCK = Mutex()
        private const val KEY_ACTIVE_SESSION = "active_session_id"
        private const val EXPORT_FORMAT = "original-assistant-chat-v1"
        private const val MAX_EXPORT_SESSIONS = 100
        private const val MAX_EXPORT_MESSAGES_PER_SESSION = 2_000
        private const val MAX_IMPORT_MESSAGES = 10_000
        private const val MAX_IMPORT_CONTENT_CHARS = 50_000
        private const val MAX_STORED_CONTENT_CHARS = 200_000

        // Export apni hi import seemaon ke andar rahega, warna
        // apni banayi copy wapas import hi nahi hoti thi
        // (100 session x 2000 message, 5 MB se kahin badi file).
        // 4.5 MB ka andaza-budget: JSON sajawat/escape ke liye
        // bachi jagah 5 MB import seema se neeche rakhti hai.
        private const val MAX_EXPORT_BYTES = 4_500_000L

        /** Pehle message se banna wala auto-naam (ek hi jagah). */
        fun autoTitle(firstUserText: String): String =
            BoundedRead.takeSafe(
                firstUserText.replace(Regex("\\s+"), " ").trim(),
                60
            )
    }

    /** Ek message mitao. Ho gaya toh sach. Taala wahi
     *  jo copy/save lete hain — copy bante-bante mitaya
     *  message copy me wapas nahi aayega. */
    suspend fun deleteMessage(messageId: Long): Boolean =
        quietly {
            WRITE_LOCK.withLock { dao.deleteMessage(messageId) > 0 }
        } ?: false

    /** Chalu baatcheet ka naam user ke shabdon me rakho. */
    suspend fun renameCurrentSession(title: String): Boolean {
        // Naam me rahasya-aakar kabhi nahi (auto-naam
        // wala hi niyam; pehle user ke rakhe naam se
        // key naam bankar suchi/export me ja sakti thi).
        val clean = BoundedRead.takeSafe(
            SecretGuard.scrub(
                title.replace(Regex("\\s+"), " ").trim()
            ), 60
        )
        if (clean.isBlank()) return false
        val id = currentSessionId() ?: return false
        return quietly { dao.renameSession(id, clean) > 0 } ?: false
    }

    /** Chalu baatcheet (naam ke saath), na mile toh null. */
    suspend fun currentSession(): SessionEntity? = quietly {
        val id = currentSessionId() ?: return@quietly null
        dao.sessionById(id)
    }

    /** Chalu baatcheet + uske kul message ki ginati (Chat info). */
    suspend fun currentChatInfo(): Pair<SessionEntity, Int>? = quietly {
        val id = currentSessionId() ?: return@quietly null
        val session = dao.sessionById(id) ?: return@quietly null
        session to dao.messageCount(id)
    }

    /**
     * Chalu baatcheet ke saare message mitao, baatcheet aur uska
     * naam bana rahe. Chalta turn rokna screen ka kaam hai —
     * yaha sirf database saaf hota hai.
     */
    suspend fun clearCurrentChat(): Boolean = quietly {
        WRITE_LOCK.withLock {
            val id = currentSessionIdLocked()
                ?: return@withLock false
            dao.deleteMessages(id)
            dao.touchSession(id, System.currentTimeMillis())
            true
        }
    } ?: false

    /** In baatcheeton ke message ki ginati (purani chat suchi). */
    suspend fun messageCounts(
        sessionIds: List<Long>
    ): Map<Long, Int> = quietly {
        sessionIds.associateWith { dao.messageCount(it) }
    } ?: emptyMap()

    /**
     * Chalu baatcheet ki copy banao aur use chalu karo — asal
     * baatcheet bilkul nahi chhinti. Taaza 2000 message tak copy
     * hote hain, samay wahi rehta hai. Khaali chat par null.
     */
    suspend fun duplicateCurrentChat(): Long? = quietly {
        // Padhna+copy+chunav ek hi taale me: pehle copy
        // bante-bante asal chat mit jaye toh mitayi
        // baatcheet copy bankar wapas aa jati thi, aur
        // copy khud mit jaye toh uske anath message DB
        // me reh jate the (saveMessage wala hi jaal).
        WRITE_LOCK.withLock {
        val id = currentSessionIdLocked() ?: return@withLock null
        val session = dao.sessionById(id) ?: return@withLock null
        val messages = dao.recentMessages(id, 2_000).reversed()
        if (messages.isEmpty()) return@withLock null
        val base = SecretGuard.scrub(session.title)
            .ifBlank { "Chat" }
        val title = BoundedRead.takeSafe(
            BoundedRead.takeSafe(base, 53) + " (copy)", 60
        )
        val now = System.currentTimeMillis()
        val newId = dao.insertSession(
            SessionEntity(title = title, createdAt = now, updatedAt = now)
        )
        try {
            for (message in messages) {
                dao.insertMessage(
                    message.copy(id = 0, sessionId = newId)
                )
            }
        } catch (error: Throwable) {
            // Aadhi copy purani chat suchi me anath na bane.
            try {
                withContext(NonCancellable) {
                    dao.deleteMessages(newId)
                    dao.deleteSession(newId)
                }
            } catch (ignored: Throwable) {
            }
            throw error
        }
        prefs.edit()
            .putLong(KEY_ACTIVE_SESSION, newId).commit()
        newId
        }
    }

    /**
     * Message yaad me rakho. Galti chup-chaap niglo.
     * Hadd se bada jawab DB me kata rakha jata hai (note ke
     * saath): stream seema 8M akshar hai, utni badi ek row
     * padhne par CursorWindow phat sakta tha aur history
     * har baar girti. Chat me dikha poora jawab waisa hi
     * rehta hai; kata sirf yaad wala hissa hai.
     */
    suspend fun saveMessage(
        sessionId: Long?,
        role: String,
        content: String
    ): Boolean {
        if (sessionId == null || content.isBlank()) return false
        val stored = if (content.length > MAX_STORED_CONTENT_CHARS) {
            BoundedRead.takeSafe(content, MAX_STORED_CONTENT_CHARS) +
                "\n\n[Note: yeh jawab bahut lamba tha, yaad me " +
                "shuru ka hissa rakha hai.]"
        } else {
            content
        }
        // Sach batao: save hua ya nahi. Pehle fail chup
        // jata tha aur pehle-message "bhej diya" man liya
        // jata tha, bulbula kabhi banta hi nahi tha.
        return quietly {
            WRITE_LOCK.withLock {
            // Chat beech me mit gayi ho (peeche ka turn chal
            // raha tha) toh anath message nahi bachega —
            // jaanch+insert aur mitana ek hi taale me
            // hain, beech me koi nahi ghusega.
            if (dao.sessionById(sessionId) != null) {
                dao.insertMessage(
                    MessageEntity(
                        sessionId = sessionId, role = role, content = stored
                    )
                )
                dao.touchSession(sessionId, System.currentTimeMillis())
                true
            } else {
                false
            }
            }
        } ?: false
    }

    /** [afterId] ke baad ke naye message, purane-se-naye kram me. */
    suspend fun messagesAfter(
        sessionId: Long?,
        afterId: Long,
        limit: Int
    ): List<MessageEntity> {
        if (sessionId == null) return emptyList()
        return quietly {
            dao.messagesAfter(
                sessionId, afterId, limit.coerceIn(0, 2_000)
            )
        } ?: emptyList()
    }

    /** Session ke taaza message, purane-se-naye kram me. */
    suspend fun recentMessages(sessionId: Long?, limit: Int): List<MessageEntity> {
        if (sessionId == null) return emptyList()
        val rows = quietly {
            dao.recentMessages(sessionId, limit.coerceIn(0, 2_000))
        } ?: return emptyList()
        return rows.reversed()
    }

    /** [beforeId] se purane message, purane-se-naye kram me. */
    suspend fun olderMessages(
        sessionId: Long?,
        beforeId: Long,
        limit: Int
    ): List<MessageEntity> {
        if (sessionId == null) return emptyList()
        val rows = quietly {
            dao.messagesBefore(
                sessionId, beforeId, limit.coerceIn(0, 2_000)
            )
        } ?: return emptyList()
        return rows.reversed()
    }

    /**
     * Saare message me khoj. FTS5 ho toh usse, na ho toh LIKE se —
     * dono ka natija ek jaisa aakar rakhta hai.
     */
    suspend fun search(query: String, limit: Int = 20): List<MessageEntity> {
        val safeLimit = limit.coerceIn(0, 200)
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        // Khoj natija model tak jata hai: rakhe message
        // me rahasya-aakar ho (assistant ka jawab/import)
        // toh woh khoj se wapas nahi aayega (export wala
        // hi jaal; pehle kachcha content milta tha).
        fun scrubbed(rows: List<MessageEntity>): List<MessageEntity> =
            rows.map { row ->
                row.copy(content = SecretGuard.scrub(row.content))
            }
        if (SessionDb.ftsAvailable == true) {
            val ftsRows = quietly { searchFts(term, safeLimit) }
            if (ftsRows != null) return scrubbed(ftsRows)
        }
        val escaped = term
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return scrubbed(
            quietly { dao.searchLike(escaped, safeLimit) }
                ?: emptyList()
        )
    }

    /**
     * Baatcheet ka export — saaf JSON text. Sirf session naam +
     * message; koi key/setting kabhi nahi jati. Galti par null.
     * Seema import wali hi hai (100 session, har session taaza
     * 2000 message, kul 10,000 message, ~4.5 MB) taaki apni
     * banayi copy wapas import ho sake. Taaza session pehle,
     * session ke andar taaza message pehle bachte hain; kuch
     * chhoda gaya ho toh exportTruncated sach batata hai.
     * Import-seema se lamba content kata jata hai (warna import
     * poora message chhod deta) aur truncated nishan lagta hai.
     */
    suspend fun exportJson(): String? = quietly {
        // Ek zyada maango taaki seema ke aage ki
        // baatcheet chhodi gayi ho toh exportTruncated
        // sach bole — pehle 101vi chat chup-chaap
        // gayab hoti thi aur nishan jhooth bolta tha.
        val fetchedSessions =
            dao.allSessions(MAX_EXPORT_SESSIONS + 1)
        val sessions = fetchedSessions.take(MAX_EXPORT_SESSIONS)
        val sessionArray = JSONArray()
        var messageCount = 0
        var usedBytes = 0L
        var truncated = fetchedSessions.size > MAX_EXPORT_SESSIONS
        for (session in sessions) {
            if (messageCount >= MAX_IMPORT_MESSAGES ||
                usedBytes >= MAX_EXPORT_BYTES
            ) {
                truncated = true
                break
            }
            // Yahan bhi ek zyada: 2000 se aage ke purane
            // message chhode gaye hon toh nishan sach
            // bole, pehle woh bhi chup-chaap gayab the.
            val fetchedMessages = dao.messagesForSession(
                session.id, MAX_EXPORT_MESSAGES_PER_SESSION + 1
            )
            if (fetchedMessages.size >
                MAX_EXPORT_MESSAGES_PER_SESSION
            ) {
                truncated = true
            }
            val messages = fetchedMessages
                .takeLast(MAX_EXPORT_MESSAGES_PER_SESSION)
            // Budget kam pade toh is session ke TAAZA message
            // bachein, purane chhodein — peeche se gin kar chuno.
            val kept = ArrayDeque<MessageEntity>()
            var sessionBytes = 256L +
                SecretGuard.scrub(session.title).length * 3L
            for (message in messages.asReversed()) {
                if (messageCount + kept.size >= MAX_IMPORT_MESSAGES) {
                    truncated = true
                    break
                }
                val cost = exportMessageBytes(message)
                if (usedBytes + sessionBytes + cost > MAX_EXPORT_BYTES) {
                    truncated = true
                    break
                }
                sessionBytes += cost
                kept.addFirst(message)
            }
            if (kept.size < messages.size) truncated = true
            if (kept.isEmpty()) {
                // Khaali baatcheet (naam wali bhi) export
                // me rahegi — pehle woh chup-chaap gayab
                // ho jati thi aur wapas import par banti
                // hi nahi thi. Budget na ho toh nishan
                // sach bolega.
                if (messages.isNotEmpty()) continue
                if (usedBytes + sessionBytes >
                    MAX_EXPORT_BYTES
                ) {
                    truncated = true
                    continue
                }
            }
            usedBytes += sessionBytes
            messageCount += kept.size
            val messageArray = JSONArray()
            for (message in kept) {
                val item = JSONObject()
                    .put(
                        "role",
                        BoundedRead.takeSafe(
                            SecretGuard.scrub(message.role), 32
                        )
                    )
                    .put(
                        "content",
                        BoundedRead.takeSafe(
                            SecretGuard.scrub(message.content),
                            MAX_IMPORT_CONTENT_CHARS
                        )
                    )
                    .put("createdAt", message.createdAt)
                if (message.content.length > MAX_IMPORT_CONTENT_CHARS) {
                    item.put("truncated", true)
                }
                messageArray.put(item)
            }
            sessionArray.put(
                JSONObject()
                    .put("title", SecretGuard.scrub(session.title))
                    .put("createdAt", session.createdAt)
                    .put("updatedAt", session.updatedAt)
                    .put("messages", messageArray)
            )
        }
        JSONObject()
            .put("format", EXPORT_FORMAT)
            .put("exportedAt", System.currentTimeMillis())
            .put("sessionCount", sessionArray.length())
            .put("messageCount", messageCount)
            .put("exportTruncated", truncated)
            .put("sessions", sessionArray)
            .toString(2)
    }

    /**
     * Ek message ka JSON me lagbhag byte kharcha: UTF-8 byte +
     * escape hone wale akshar ka badha kharcha + sajawat.
     * Andaza upar ki taraf rakha hai taaki asal file budget
     * se neeche hi rahe.
     */
    private fun exportMessageBytes(message: MessageEntity): Long {
        // Ginati usi roop par jo asal me export hoga:
        // scrub "otp:1" ko "otp: ***" bana kar text
        // lamba kar deta hai — pehle kachche content ki
        // ginati se file budget se bahar nikal sakti
        // thi aur apni hi export import-seema (5 MB)
        // par atak jati thi.
        val content = BoundedRead.takeSafe(
            SecretGuard.scrub(message.content),
            MAX_IMPORT_CONTENT_CHARS
        )
        var bytes = 128L + BoundedRead.takeSafe(
            SecretGuard.scrub(message.role), 32
        ).length * 6L
        for (ch in content) {
            bytes += when {
                ch == '"' || ch == '\\' -> 2L
                ch < ' ' -> 6L
                ch.code < 0x80 -> 1L
                ch.code < 0x800 -> 2L
                else -> 3L
            }
        }
        return bytes
    }

    /**
     * Export ki gayi baatcheet wapas lao. Hamesha NAYE session
     * bante hain — maujooda baatcheet kabhi upar se nahi likhi
     * jati. Sirf user/assistant message aate hain; ajnabi role,
     * khaali ya hadd se lamba content chhod diya jata hai.
     * Import ki gayi baatcheet chalu chat ko nahi chhinti
     * (updatedAt abhi ke samay se peeche rakha jata hai).
     * Natija: (session ginati, message ginati) ya null.
     */
    suspend fun importJson(text: String): Pair<Int, Int>? = quietly {
        val root = JSONObject(text)
        if (root.optString("format") != EXPORT_FORMAT) {
            return@quietly null
        }
        val sessions = root.optJSONArray("sessions") ?: return@quietly null
        val now = System.currentTimeMillis()
        var sessionCount = 0
        var messageCount = 0
        val sessionLimit = minOf(sessions.length(), MAX_EXPORT_SESSIONS)
        // Aadha import = dohra import ka jaal: beech me galti
        // ya cancel ho toh is baar bane saare session saaf
        // honge, warna "import nahi hua" sunkar dobara chalane
        // par pehle wale session dohre ban jayenge.
        val importedIds = mutableListOf<Long>()
        try {
        for (index in 0 until sessionLimit) {
            if (messageCount >= MAX_IMPORT_MESSAGES) break
            val session = sessions.optJSONObject(index) ?: continue
            val messages = session.optJSONArray("messages") ?: continue
            val clean = mutableListOf<MessageEntity>()
            // Session seema se bada ho toh TAAZA message aayein,
            // purane nahi (export ka kram purane-se-naye hai).
            val messageStart = maxOf(
                0, messages.length() - MAX_EXPORT_MESSAGES_PER_SESSION
            )
            for (m in messageStart until messages.length()) {
                if (messageCount + clean.size >= MAX_IMPORT_MESSAGES) break
                val item = messages.optJSONObject(m) ?: continue
                val role = item.optString("role")
                if (role != "user" && role != "assistant" &&
                    role != "note") continue
                val rawContent = item.optString("content")
                if (rawContent.isBlank() ||
                    rawContent.length > MAX_IMPORT_CONTENT_CHARS
                ) {
                    continue
                }
                // Bahar ki file se aayi baatcheet me
                // rahasya-aakar ho toh woh DB me pakka
                // nahi bachega (export pehle se saaf
                // karke deta hai, import bhi waisa hi).
                val content = BoundedRead.takeSafe(
                    SecretGuard.scrub(rawContent),
                    MAX_IMPORT_CONTENT_CHARS
                )
                val createdAt = item.optLong("createdAt", now)
                    .takeIf { it in 1..now } ?: now
                clean.add(
                    MessageEntity(
                        sessionId = 0,
                        role = role,
                        content = content,
                        createdAt = createdAt
                    )
                )
            }
            // Khaali baatcheet wapas bhi banegi (export
            // use rakhta hai); message the par ek bhi
            // laane layak nahi, toh khaali khol nahi
            // banega.
            if (clean.isEmpty() && messages.length() > 0) continue
            val createdAt = session.optLong("createdAt", now)
                .takeIf { it in 1..now } ?: now
            val updatedAt = minOf(
                session.optLong("updatedAt", createdAt)
                    .takeIf { it in 1..now } ?: createdAt,
                now - 1_000L
            )
            val newId = dao.insertSession(
                SessionEntity(
                    title = BoundedRead.takeSafe(
                        SecretGuard.scrub(
                            session.optString("title")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                        ),
                        60
                    ),
                    createdAt = createdAt,
                    updatedAt = updatedAt
                )
            )
            importedIds.add(newId)
            for (message in clean) {
                dao.insertMessage(message.copy(sessionId = newId))
            }
            sessionCount++
            messageCount += clean.size
        }
        } catch (error: Throwable) {
            try {
                withContext(NonCancellable) {
                    for (id in importedIds) {
                        try {
                            dao.deleteMessages(id)
                            dao.deleteSession(id)
                        } catch (ignored: Throwable) {
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
            throw error
        }
        sessionCount to messageCount
    }

    private fun searchFts(term: String, limit: Int): List<MessageEntity> {
        val rows = mutableListOf<MessageEntity>()
        val readable = db.openHelper.readableDatabase
        readable.query(
            "SELECT m.id, m.sessionId, m.role, m.content, m.createdAt " +
                "FROM messages_fts f JOIN messages m ON m.id = f.rowid " +
                "JOIN sessions s ON s.id = m.sessionId " +
                "WHERE messages_fts MATCH ? ORDER BY m.id DESC LIMIT ?",
            arrayOf<Any>(ftsQuery(term), limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(
                    MessageEntity(
                        id = cursor.getLong(0),
                        sessionId = cursor.getLong(1),
                        role = cursor.getString(2) ?: "",
                        content = cursor.getString(3) ?: "",
                        createdAt = cursor.getLong(4)
                    )
                )
            }
        }
        return rows
    }

    /** User ke shabdon ko surakshit FTS query banao. */
    private fun ftsQuery(term: String): String {
        val words = term.split(Regex("\\s+"))
            .map { it.replace("\"", "") }
            .filter { it.isNotBlank() }
        if (words.isEmpty()) return "\"\""
        return words.joinToString(" ") { "\"$it\"" }
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? {
        return try {
            withContext(Dispatchers.IO) { block() }
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Throwable) {
            null
        }
    }
}
