package com.radhe.assistant.memory

import com.radhe.assistant.providers.jsonTooDeep

import android.content.Context
import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.core.SecretGuard
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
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
     * §447: chunav pakki likhai se, commit() ka natija
     * jaanch kar (SettingsStore §445 wala hi niyam).
     * Pehle false nigla jata tha: memory me naya chunav
     * dikhta, restart par purani baatcheet khul jati
     * aur bulane wala jhoothi safalta bolta tha. Fail
     * par memory purani haalat par wapas, natija false
     * — bulane wala imaandar rahega. [id] null = chunav
     * saaf karo.
     */
    private fun writeActiveSession(id: Long?): Boolean {
        val had = prefs.contains(KEY_ACTIVE_SESSION)
        val old = prefs.getLong(KEY_ACTIVE_SESSION, 0L)
        // Wahi chunav pehle se pakka hai toh likhai
        // ki zaroorat hi nahi (khaali session dobara
        // use wala raasta).
        if (id != null && had && old == id) return true
        if (id == null && !had) return true
        val ok = try {
            val editor = prefs.edit()
            if (id == null) {
                editor.remove(KEY_ACTIVE_SESSION)
            } else {
                editor.putLong(KEY_ACTIVE_SESSION, id)
            }
            editor.commit()
        } catch (ignored: Throwable) {
            false
        }
        if (!ok) {
            try {
                val editor = prefs.edit()
                if (had) {
                    editor.putLong(KEY_ACTIVE_SESSION, old)
                } else {
                    editor.remove(KEY_ACTIVE_SESSION)
                }
                editor.commit()
            } catch (ignored: Throwable) {
            }
        }
        return ok
    }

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
            // Likhai fail ho toh bhi yahi session
            // khulega (jawab rukega nahi); chunav
            // memory me purana hi raha, agli baar
            // wahi aakhri session phir milega.
            writeActiveSession(id)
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
        // wapas chali jati thi. §447: likhai fail ho
        // toh null — nayi baatcheet chalu hui hi nahi,
        // jhoothi pehchan nahi jayegi.
        if (writeActiveSession(id)) id else null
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
                // §447: likhai fail = badlav nahi hua.
                writeActiveSession(sessionId)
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
            // Asal ginati: chat pehle se gayab ho toh jhootha
            // "mit gayi" nahi.
            val removed =
                dao.deleteSessionWithMessages(sessionId) > 0
            if (prefs.getLong(KEY_ACTIVE_SESSION, 0L) == sessionId) {
                // Saaf likhai fail ho toh chunav miti
                // pehchan par rehta hai — currentSessionId
                // use pehchan kar aakhri session par
                // le jata hai, jhooth yaha nahi banta
                // (mitna DB ka sach hai, wahi lautega).
                writeActiveSession(null)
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

        /**
         * Sync raaste (backup restore ka chat
         * import) ke liye wahi WRITE_LOCK.
         * Pehle restore kachchi SQLite se bina
         * taale ke likhta tha: beech me chalti
         * chat ka save/delete takra sakta tha
         * (SQLITE_BUSY par save chup-chaap
         * girta, ya miti chat me import ke
         * message anath bante, ya active
         * chunav beech me badal jata).
         * Bulane wala peeche ke thread par ho
         * (restore waisa hi hai) aur taala
         * pakde hue kabhi na bulaye — Mutex
         * dobara nahi khulta, atak jayega.
         */
        fun <T> withWriteLockBlocking(block: () -> T): T =
            runBlocking { WRITE_LOCK.withLock { block() } }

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
            // Taala milne ke baad kataav nahi: message
            // mitne ke baad touch par cancellation
            // aaye toh caller ko fail milta tha jabki
            // chat saaf ho chuki hoti thi (saveMessage
            // wala hi jaal). Taale ka intezaar
            // cancellable hi rehta hai.
            withContext(NonCancellable) {
                val id = currentSessionIdLocked()
                if (id == null) {
                    false
                } else {
                    dao.deleteMessages(id)
                    // Message mit chuke hain — touch
                    // fail ho jaye toh bhi saaf hona
                    // sach hai, false bolna UI/DB ko
                    // alag kar deta tha.
                    try {
                        dao.touchSession(
                            id, System.currentTimeMillis()
                        )
                    } catch (ignored: Throwable) {
                    }
                    true
                }
            }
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
        val base = SecretGuard.scrub(session.title)
            .ifBlank { "Chat" }
        val title = BoundedRead.takeSafe(
            BoundedRead.takeSafe(base, 53) + " (copy)", 60
        )
        val now = System.currentTimeMillis()
        // Copy DAO transaction me tukdo me banti hai:
        // taaza 2000 message poore RAM me nahi aate aur
        // process maut par aadhi copy nahi bachti
        // (pehle catch-delete sirf exception par tha).
        val newId = dao.duplicateSession(
            id,
            SessionEntity(title = title, createdAt = now, updatedAt = now),
            2_000
        ) ?: return@withLock null
        // §447: chunav likhai fail ho toh copy suchi
        // me hai par chalu nahi hui — null imaandar
        // hai, purani baatcheet hi chalu rahegi.
        if (writeActiveSession(newId)) newId else null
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
        // Assistant jawab bhi scrub hokar save hoga:
        // model/tool se dohra secret DB/FTS me pakka
        // nahi rahega (§397). User wala pehle se tha.
        val cleanContent = SecretGuard.scrub(content)
        val stored = if (cleanContent.length > MAX_STORED_CONTENT_CHARS) {
            BoundedRead.takeSafe(cleanContent, MAX_STORED_CONTENT_CHARS) +
                "\n\n[Note: yeh jawab bahut lamba tha, yaad me " +
                "shuru ka hissa rakha hai.]"
        } else {
            cleanContent
        }
        // Sach batao: save hua ya nahi. Pehle fail chup
        // jata tha aur pehle-message "bhej diya" man liya
        // jata tha, bulbula kabhi banta hi nahi tha.
        return quietly {
            WRITE_LOCK.withLock {
            // Taala milne ke baad kataav nahi: insert
            // ke baad touch par cancellation aaye toh
            // exception upar jata tha aur bulane wala
            // aadha jawab dobara save karke dohra
            // bulbula bana deta tha. Taale ka intezaar
            // cancellable hi rehta hai.
            withContext(NonCancellable) {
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
                // Bulbula DB me jud chuka hai — touch
                // fail par false bolne se bulane wala
                // dobara save karke dohra bulbula bana
                // sakta tha. Insert safal = true.
                try {
                    dao.touchSession(
                        sessionId, System.currentTimeMillis()
                    )
                } catch (ignored: Throwable) {
                }
                true
            } else {
                false
            }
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

    /** Agent history: taaza message kata content
     *  ke saath (SessionDb dekho), purane-se-naye
     *  kram me. UI ke liye recentMessages hai. */
    suspend fun recentMessagesForAgent(
        sessionId: Long?,
        limit: Int
    ): List<MessageEntity> {
        if (sessionId == null) return emptyList()
        val rows = quietly {
            dao.recentMessagesForAgent(
                sessionId, limit.coerceIn(0, 2_000)
            )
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
    suspend fun search(
        query: String,
        limit: Int = 20,
        sinceMs: Long = 0L,
        role: String? = null
    ): List<MessageEntity> {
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
        // §435: FTS token match hai ("hell" se
        // "hello" nahi milta), LIKE substring hai —
        // pehle FTS safal hote hi (khaali bhi) wahi
        // laut jata tha, isliye FTS wale phone par
        // aadha shabd khojne se message "kho gaya"
        // lagta tha. Dono ka sangam, id se dohra
        // hata kar, naye-se-purana kram.
        val ftsRows = if (
            SessionDb.ftsAvailable == true
        ) {
            quietly {
                searchFts(term, safeLimit, sinceMs, role)
            } ?: emptyList()
        } else {
            emptyList()
        }
        val escaped = term
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        val likeRows = quietly {
            if (sinceMs > 0L || role != null) {
                dao.searchLikeSince(
                    escaped, sinceMs, safeLimit, role
                )
            } else {
                dao.searchLike(escaped, safeLimit)
            }
        } ?: emptyList()
        return scrubbed(
            (ftsRows + likeRows)
                .distinctBy { it.id }
                .sortedByDescending { it.id }
                .take(safeLimit)
        )
    }

    /**
     * Kai tukdon me se koi bhi mile — EK hi query me.
     * Pehle har tukde ke liye alag search() chalti thi
     * (proactive saboot me 15 baar), aur bina createdAt
     * index ke har LIKE poori messages table scan
     * karti thi — ghante-ghante 15 scan. Ab ek scan:
     * createdAt >= [sinceMs] + role + (tukda1 OR
     * tukda2 …), seema-band LIMIT. Schema/index nahi
     * badla (migration ka jokhim nahi lena).
     *
     * Kram purane-se-naye (id ASC) hai, search() ke
     * DESC se alag: saboot ko har tarah ka SABSE
     * PEHLA message chahiye, aur LIMIT lage toh
     * pehle wale hi bachein — taaza bheed pehle
     * saboot ko bahar nahi dhakelegi. JOIN sessions
     * search() wala hi: anath message nahi aayega.
     * Content search() ki tarah scrub hokar jata hai.
     */
    suspend fun searchAnyPhrase(
        phrases: List<String>,
        sinceMs: Long,
        role: String,
        limit: Int
    ): List<MessageEntity> {
        val terms = phrases.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(32)
        if (terms.isEmpty()) return emptyList()
        val safeLimit = limit.coerceIn(0, 3_000)
        if (safeLimit == 0) return emptyList()
        val patterns = terms.map { term ->
            "%" + term
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_") + "%"
        }
        val rows = quietly {
            // §401: pehchan wali linein chhoti hain —
            // poora content (200k/message tak) memory
            // me laana aur scrub karna bekaar tha.
            // LIKE bhi kata hisse par hi chalega.
            val likeClause = patterns.joinToString(" OR ") {
                "substr(m.content,1,2000) LIKE ? ESCAPE '\\'"
            }
            val sql = "SELECT m.id, m.sessionId, m.role, " +
                "substr(m.content,1,2000), m.createdAt " +
                "FROM messages m " +
                "JOIN sessions s ON s.id = m.sessionId " +
                "WHERE m.createdAt >= ? AND m.role = ? " +
                "AND ($likeClause) " +
                "ORDER BY m.id ASC LIMIT ?"
            val args = mutableListOf<Any?>(sinceMs, role)
            args.addAll(patterns)
            args.add(safeLimit)
            val out = mutableListOf<MessageEntity>()
            db.openHelper.readableDatabase.query(
                sql, Array<Any?>(args.size) { args[it] }
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        MessageEntity(
                            id = cursor.getLong(0),
                            sessionId = cursor.getLong(1),
                            role = cursor.getString(2) ?: "",
                            content = cursor.getString(3)
                                ?: "",
                            createdAt = cursor.getLong(4)
                        )
                    )
                }
            }
            out
        } ?: return emptyList()
        return rows.map { row ->
            row.copy(content = SecretGuard.scrub(row.content))
        }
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
     *
     * Ek hi SELECT se ek-pal snapshot (backup wala hi raasta):
     * pehle sessions ki query aur har session ki alag messages
     * query thi — har query apne pal ki haalat deti thi, isliye
     * beech me aaya message kuch session me aur mitaya message
     * dusre me dikh sakta tha, aadha-purana/aadha-naya export
     * banta tha. Ek statement SQLite me khud ek-pal ki
     * committed haalat deta hai. Katarein cursor se behti hain:
     * kachcha content RAM me jama nahi hota (100 session x
     * 2001 message ka kachcha dher budget se kahin bada ho
     * sakta tha), sirf chuna hua saaf hissa rehta hai jo
     * budget ke andar hai. Scrub sirf ummeedvaar message par
     * hota hai, budget/seema par rukne ke baad us session ke
     * purane message ka content padha bhi nahi jata; lamba
     * JSON cursor band hone ke baad banta hai. WAL me likhne
     * wala cursor ke dauraan rukta nahi.
     */
    suspend fun exportJson(): String? = quietly {
        val exported = mutableListOf<ExportSession>()
        var messageCount = 0
        var usedBytes = 0L
        var truncated = false

        // Chalti session ki haalat (katarein taaza session
        // pehle, session ke andar taaza message pehle aati
        // hain — chunav ka kram purana wala hi hai).
        var started = false
        var currentId: Long? = null
        var sessionIndex = 0
        var curTitle = ""
        var curCreatedAt = 0L
        var curUpdatedAt = 0L
        var curSessionBytes = 0L
        var curSeenMessages = 0
        var curHasMessages = false
        var curSelectionClosed = false
        val curKept = ArrayDeque<ExportMessage>()

        fun finishSession() {
            if (!started) return
            started = false
            if (curKept.isEmpty()) {
                // Message the par ek bhi budget/seema me
                // nahi aaya — session chhodegi, nishan
                // chunav rukte samay sach bol chuka hai.
                if (curHasMessages) return
                // Khaali baatcheet (naam wali bhi) export
                // me rahegi — pehle woh chup-chaap gayab
                // ho jati thi aur wapas import par banti
                // hi nahi thi. Budget na ho toh nishan
                // sach bolega.
                if (usedBytes + curSessionBytes >
                    MAX_EXPORT_BYTES
                ) {
                    truncated = true
                    return
                }
            }
            usedBytes += curSessionBytes
            messageCount += curKept.size
            exported.add(
                ExportSession(
                    title = curTitle,
                    createdAt = curCreatedAt,
                    updatedAt = curUpdatedAt,
                    // Chunav taaza-pehle hua tha, export
                    // ka kram purane-se-naye hai.
                    messages = curKept.toList().reversed()
                )
            )
        }

        // Ek zyada session maango taaki seema ke aage ki
        // baatcheet chhodi gayi ho toh exportTruncated
        // sach bole — pehle 101vi chat chup-chaap gayab
        // hoti thi aur nishan jhooth bolta tha. 101vi ke
        // message JOIN me aate hi nahi (sirf uska hona
        // jaanna hai). Har session ke taaza 2001 message:
        // 2001va sirf "aur purane chhode gaye" ka saboot
        // hai, chunav pehle 2000 ka hi hai. Barabar
        // updatedAt par badi pehchan pehle — kram pakka,
        // har baar wahi (pehle SQLite ke andaaz par tha).
        db.openHelper.readableDatabase.query(
            "SELECT s.id, s.title, s.createdAt, " +
                "s.updatedAt, m.id, m.role, m.content, " +
                "m.createdAt FROM (SELECT id, title, " +
                "createdAt, updatedAt FROM sessions " +
                "ORDER BY updatedAt DESC, id DESC " +
                "LIMIT ?) s LEFT JOIN messages m " +
                "ON m.sessionId = s.id AND s.id IN " +
                "(SELECT id FROM sessions ORDER BY " +
                "updatedAt DESC, id DESC LIMIT ?) " +
                "AND m.id IN (SELECT id FROM messages " +
                "WHERE sessionId = s.id ORDER BY id " +
                "DESC LIMIT ?) ORDER BY s.updatedAt " +
                "DESC, s.id DESC, m.id DESC",
            arrayOf<Any>(
                MAX_EXPORT_SESSIONS + 1,
                MAX_EXPORT_SESSIONS,
                MAX_EXPORT_MESSAGES_PER_SESSION + 1
            )
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val sessionId = cursor.getLong(0)
                if (sessionId != currentId) {
                    finishSession()
                    sessionIndex++
                    if (sessionIndex >
                        MAX_EXPORT_SESSIONS
                    ) {
                        truncated = true
                        break
                    }
                    if (messageCount >=
                        MAX_IMPORT_MESSAGES ||
                        usedBytes >= MAX_EXPORT_BYTES
                    ) {
                        truncated = true
                        break
                    }
                    currentId = sessionId
                    started = true
                    curTitle = SecretGuard.scrub(
                        cursor.getString(1) ?: ""
                    )
                    curCreatedAt = cursor.getLong(2)
                    curUpdatedAt = cursor.getLong(3)
                    curSessionBytes = 256L +
                        curTitle.length * 3L
                    curSeenMessages = 0
                    curHasMessages = false
                    curSelectionClosed = false
                    curKept.clear()
                }
                // LEFT JOIN ki khaali kataar: session
                // hai, message nahi.
                if (cursor.isNull(4)) continue
                curHasMessages = true
                curSeenMessages++
                if (curSeenMessages >
                    MAX_EXPORT_MESSAGES_PER_SESSION
                ) {
                    truncated = true
                    continue
                }
                // Chunav ruk gaya ho toh purane message
                // ka content padho hi mat — kataar sirf
                // aage badhti hai.
                if (curSelectionClosed) continue
                if (messageCount + curKept.size >=
                    MAX_IMPORT_MESSAGES
                ) {
                    truncated = true
                    curSelectionClosed = true
                    continue
                }
                val rawContent = cursor.getString(6) ?: ""
                val role = BoundedRead.takeSafe(
                    SecretGuard.scrub(
                        cursor.getString(5) ?: ""
                    ), 32
                )
                // §435: scrub text bada sakta hai
                // (otp:1 -> otp: ***), isliye kata
                // hua hissa scrubbed lambai se ginna
                // hai — pehle raw lambai par flag
                // banta tha aur kata message poora
                // bankar export ho jata tha.
                val scrubbedContent =
                    SecretGuard.scrub(rawContent)
                val content = BoundedRead.takeSafe(
                    scrubbedContent,
                    MAX_IMPORT_CONTENT_CHARS
                )
                val cost = exportMessageBytes(role, content)
                if (usedBytes + curSessionBytes + cost >
                    MAX_EXPORT_BYTES
                ) {
                    truncated = true
                    curSelectionClosed = true
                    continue
                }
                curSessionBytes += cost
                curKept.addLast(
                    ExportMessage(
                        role = role,
                        content = content,
                        createdAt = cursor.getLong(7),
                        truncated =
                            scrubbedContent.length >
                                MAX_IMPORT_CONTENT_CHARS
                    )
                )
            }
        }
        finishSession()

        // JSON cursor ke bahar: chuna hua saaf hissa hi
        // RAM me hai, budget ke andar.
        val sessionArray = JSONArray()
        for (session in exported) {
            val messageArray = JSONArray()
            for (message in session.messages) {
                val item = JSONObject()
                    .put("role", message.role)
                    .put("content", message.content)
                    .put("createdAt", message.createdAt)
                if (message.truncated) {
                    item.put("truncated", true)
                }
                messageArray.put(item)
            }
            sessionArray.put(
                JSONObject()
                    .put("title", session.title)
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

    /** Export ke liye chuna saaf message (scrub ho chuka). */
    private data class ExportMessage(
        val role: String,
        val content: String,
        val createdAt: Long,
        val truncated: Boolean
    )

    /** Export ke liye chuni baatcheet, message purane-se-naye. */
    private data class ExportSession(
        val title: String,
        val createdAt: Long,
        val updatedAt: Long,
        val messages: List<ExportMessage>
    )

    /**
     * Ek message ka JSON me lagbhag byte kharcha: UTF-8 byte +
     * escape hone wale akshar ka badha kharcha + sajawat.
     * Andaza upar ki taraf rakha hai taaki asal file budget
     * se neeche hi rahe. Ginati usi saaf roop par jo asal me
     * export hoga: scrub "otp:1" ko "otp: ***" bana kar text
     * lamba kar deta hai — kachche content ki ginati se file
     * budget se bahar nikal sakti thi aur apni hi export
     * import-seema (5 MB) par atak jati thi.
     */
    private fun exportMessageBytes(
        scrubbedRole: String,
        scrubbedContent: String
    ): Long {
        var bytes = 128L + scrubbedRole.length * 6L
        for (ch in scrubbedContent) {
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

    /** Import ke liye taiyaar saaf baatcheet (DB se pehle). */
    private data class ImportSession(
        val entity: SessionEntity,
        val messages: List<MessageEntity>
    )

    /** Import ki taiyaari ka natija: laane layak
     *  session + chhoote session/message ki ginati.
     *  Preview aur asal import dono yahi taiyaari
     *  chalate hain, isliye dabbe ki ginati aur asal
     *  import ki seema/validity kabhi alag nahi hogi
     *  (pehle preview saare message gin deta tha,
     *  import seema par chup-chaap kaat deta tha). */
    private class ImportPlan(
        val prepared: List<ImportSession>,
        val droppedSessions: Int,
        val droppedMessages: Int
    )

    /** Dabbe ke liye asal ginati — bina kuch laaye. */
    class ImportPreview(
        val sessions: Int,
        val messages: Int,
        val droppedSessions: Int,
        val droppedMessages: Int,
        val titles: List<String>
    )

    fun previewImport(text: String): ImportPreview? = try {
        val plan = prepareImport(text) ?: throw IllegalStateException("kharab import")
        ImportPreview(
            sessions = plan.prepared.size,
            messages = plan.prepared.sumOf { it.messages.size },
            droppedSessions = plan.droppedSessions,
            droppedMessages = plan.droppedMessages,
            titles = plan.prepared
                .map { it.entity.title.trim() }
                .filter { it.isNotBlank() }
                .take(3)
        )
    } catch (ignored: Throwable) {
        null
    }

    private fun prepareImport(text: String): ImportPlan? {
        // §484: ajnabi import file gehri teh wali
        // ho toh parse StackOverflow de sakta tha.
        if (jsonTooDeep(text)) return null
        val root = JSONObject(text)
        if (root.optString("format") != EXPORT_FORMAT) {
            return null
        }
        val sessions = root.optJSONArray("sessions")
            ?: return null
        val now = System.currentTimeMillis()
        val sessionLimit = minOf(
            sessions.length(), MAX_EXPORT_SESSIONS
        )
        var droppedSessions = 0
        var droppedMessages = 0
        var countedRest = false
        // Seema se bahar wale session/message ginati
        // me sach bolenge, chup-chaap nahi girenge.
        fun countDroppedFrom(fromIndex: Int) {
            countedRest = true
            for (i in fromIndex until sessions.length()) {
                droppedSessions++
                droppedMessages += sessions
                    .optJSONObject(i)
                    ?.optJSONArray("messages")?.length() ?: 0
            }
        }
        // Pehle poori file padh/saaf kar lo, DB baad me:
        // parse beech me gire toh kuch bana hi nahi hoga,
        // aadha import saaf karne ka jaal hi nahi bachega.
        val prepared = mutableListOf<ImportSession>()
        var preparedMessages = 0
        var index = 0
        while (index < sessionLimit) {
            if (preparedMessages >= MAX_IMPORT_MESSAGES) {
                countDroppedFrom(index)
                index = sessionLimit
                break
            }
            val session = sessions.optJSONObject(index)
            if (session == null) {
                droppedSessions++
                index++
                continue
            }
            val messages = session.optJSONArray("messages")
            if (messages == null) {
                droppedSessions++
                index++
                continue
            }
            val clean = mutableListOf<MessageEntity>()
            // Session seema se bada ho toh TAAZA message aayein,
            // purane nahi (export ka kram purane-se-naye hai).
            val messageStart = maxOf(
                0, messages.length() -
                    MAX_EXPORT_MESSAGES_PER_SESSION
            )
            droppedMessages += messageStart
            var capHit = false
            for (m in messageStart until messages.length()) {
                if (preparedMessages + clean.size >=
                    MAX_IMPORT_MESSAGES
                ) {
                    droppedMessages += messages.length() - m
                    capHit = true
                    break
                }
                val item = messages.optJSONObject(m)
                if (item == null) {
                    droppedMessages++
                    continue
                }
                val role = item.optString("role")
                if (role != "user" && role != "assistant" &&
                    role != "note"
                ) {
                    droppedMessages++
                    continue
                }
                val rawContent = item.optString("content")
                if (rawContent.isBlank() ||
                    rawContent.length >
                    MAX_IMPORT_CONTENT_CHARS
                ) {
                    droppedMessages++
                    continue
                }
                // Bahar ki file se aayi baatcheet me
                // rahasya-aakar ho toh woh DB me pakka
                // nahi bachega (export pehle se saaf
                // karke deta hai, import bhi waisa hi).
                // Note history me user-role bankar
                // wapas aata hai — bahar ki file ka
                // 50k, kai-line wala note seedha
                // hidayat ban jata tha. Naya note
                // banne wala hi roop: ek line,
                // bandhi-nishan bina, scrub, 160 seema.
                val content = if (role == "note") {
                    BoundedRead.takeSafe(
                        SecretGuard.scrub(
                            PromptFence.strip(
                                rawContent.replace(
                                    Regex("\\s+"), " "
                                ).trim()
                            )
                        ), 160
                    )
                } else {
                    BoundedRead.takeSafe(
                        SecretGuard.scrub(rawContent),
                        MAX_IMPORT_CONTENT_CHARS
                    )
                }
                if (content.isBlank()) {
                    droppedMessages++
                    continue
                }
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
            if (clean.isEmpty() && messages.length() > 0) {
                droppedSessions++
                index++
                if (capHit) {
                    countDroppedFrom(index)
                    index = sessionLimit
                }
                continue
            }
            val createdAt = session.optLong("createdAt", now)
                .takeIf { it in 1..now } ?: now
            val updatedAt = minOf(
                session.optLong("updatedAt", createdAt)
                    .takeIf { it in 1..now } ?: createdAt,
                now - 1_000L
            )
            prepared.add(
                ImportSession(
                    entity = SessionEntity(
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
                    ),
                    messages = clean
                )
            )
            preparedMessages += clean.size
            index++
            if (capHit) {
                countDroppedFrom(index)
                index = sessionLimit
            }
        }
        if (!countedRest &&
            sessions.length() > sessionLimit
        ) {
            // 100-session seema se bahar wale (capHit/
            // kul-seema wala raasta upar countDroppedFrom
            // se inhe gin chuka hota hai — dohra nahi).
            countDroppedFrom(sessionLimit)
        }
        return ImportPlan(
            prepared, droppedSessions, droppedMessages
        )
    }

    /**
     * Export ki gayi baatcheet wapas lao. Hamesha NAYE session
     * bante hain — maujooda baatcheet kabhi upar se nahi likhi
     * jati. Sirf user/assistant message aate hain; ajnabi role,
     * khaali ya hadd se lamba content chhod diya jata hai.
     * Import ki gayi baatcheet chalu chat ko nahi chhinti
     * (updatedAt abhi ke samay se peeche rakha jata hai).
     * Natija: (session, message, (chhoote session,
     * chhoote message)) ya null — chhoot ginati imaandar
     * hai, seema par kata hissa chup nahi rehta.
     */
    suspend fun importJson(
        text: String
    ): Triple<Int, Int, Pair<Int, Int>>? = quietly {
        val plan = prepareImport(text) ?: return@quietly null
        val prepared = plan.prepared
        // Aadha import = dohra import ka jaal: beech me galti
        // ya cancel ho toh is baar bane saare session saaf
        // honge, warna "import nahi hua" sunkar dobara chalane
        // par pehle wale session dohre ban jayenge.
        var sessionCount = 0
        var messageCount = 0
        // Rollback ke liye har bane session ki
        // asal pehchan: naam, updatedAt aur
        // message ginati. Beech me user ne woh
        // chat khol kar kuch likha/naam badla ho
        // toh woh ab sirf import ki copy nahi
        // rahi — rollback use nahi mitayega.
        val imported =
            mutableListOf<Triple<Long, SessionEntity, Int>>()
        try {
            for (session in prepared) {
                // Ek session ka insert usi taale me jo
                // save/delete lete hain: pehle import
                // bina taale ke chalta tha — nayi
                // baatcheet suchi me dikh kar mit jaye
                // ya chalu ban kar saaf ho jaye toh
                // baaki message miti chat ke anath bankar
                // DB/FTS me hamesha reh jate the
                // (saveMessage wala hi jaal). Taala ek
                // session tak hai, poore import tak nahi —
                // chat ka save zyada der nahi rukta.
                WRITE_LOCK.withLock {
                    // Session+message ek transaction me:
                    // process maut par aadha session nahi
                    // bachega (catch-delete exception par
                    // hi tha, maut par nahi).
                    val newId = dao.insertSessionWithMessages(
                        session.entity, session.messages
                    )
                    imported.add(
                        Triple(
                            newId, session.entity,
                            session.messages.size
                        )
                    )
                }
                sessionCount++
                messageCount += session.messages.size
            }
        } catch (error: Throwable) {
            try {
                withContext(NonCancellable) {
                    WRITE_LOCK.withLock {
                        for ((id, entity, count) in imported) {
                            try {
                                // Taale ke andar hi jaanch:
                                // ginati, updatedAt aur naam
                                // teeno import wale hi hon
                                // tabhi mitao. Kuch bhi badla
                                // ho (naya message, naam,
                                // touch) toh session user ka
                                // ho chuka hai, chhod do.
                                val current =
                                    dao.sessionById(id)
                                if (current != null &&
                                    current.title ==
                                        entity.title &&
                                    current.updatedAt ==
                                        entity.updatedAt &&
                                    dao.messageCount(id) ==
                                        count
                                ) {
                                    dao.deleteSessionWithMessages(
                                        id
                                    )
                                }
                            } catch (ignored: Throwable) {
                            }
                        }
                    }
                }
            } catch (ignored: Throwable) {
            }
            throw error
        }
        Triple(
            sessionCount, messageCount,
            plan.droppedSessions to plan.droppedMessages
        )
    }

    private fun searchFts(
        term: String, limit: Int, sinceMs: Long = 0L,
        role: String? = null
    ): List<MessageEntity> {
        val rows = mutableListOf<MessageEntity>()
        val readable = db.openHelper.readableDatabase
        readable.query(
            "SELECT m.id, m.sessionId, m.role, " +
                "substr(m.content,1,2000), m.createdAt " +
                "FROM messages_fts f JOIN messages m ON m.id = f.rowid " +
                "JOIN sessions s ON s.id = m.sessionId " +
                "WHERE messages_fts MATCH ? " +
                "AND m.createdAt >= ? " +
                "AND (? IS NULL OR m.role = ?) " +
                "ORDER BY m.id DESC LIMIT ?",
            arrayOf<Any?>(
                ftsQuery(term), sinceMs, role, role, limit
            )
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
