package com.radhe.assistant.memory

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteDatabase

/** Ek baatcheet (session). */
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** Ek message — user ya assistant ka. */
@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val role: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface SessionDao {

    @Insert
    suspend fun insertSession(session: SessionEntity): Long

    // Barabar updatedAt (ek hi millisecond me bani/
    // chhui baatcheetein) par badi pehchan pehle:
    // pehle kram SQLite ke andaaz par tha aur "aakhri
    // session" purani baatcheet chun kar chunav me
    // pakka likh sakta tha.
    @Query(
        "SELECT * FROM sessions ORDER BY updatedAt DESC, " +
            "id DESC LIMIT 1"
    )
    suspend fun latestSession(): SessionEntity?

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun sessionById(sessionId: Long): SessionEntity?

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId")
    suspend fun messageCount(sessionId: Long): Int

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteMessages(sessionId: Long): Int

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long): Int

    /** Message + session ek hi transaction me: beech me
     *  crash/cancel ho toh aadhi miti baatcheet (khaali
     *  session ya anath message) nahi bachegi. */
    @Transaction
    suspend fun deleteSessionWithMessages(sessionId: Long): Int {
        deleteMessages(sessionId)
        return deleteSession(sessionId)
    }

    /** Ek message mitao (FTS trigger khoj se bhi hata deta hai). */
    @Query("DELETE FROM messages WHERE id = :messageId")
    suspend fun deleteMessage(messageId: Long): Int

    /** User ka rakha naam — auto-naam wale jaal se alag, seedha. */
    @Query("UPDATE sessions SET title = :title WHERE id = :sessionId")
    suspend fun renameSession(sessionId: Long, title: String): Int

    @Query("UPDATE sessions SET updatedAt = :now WHERE id = :sessionId")
    suspend fun touchSession(sessionId: Long, now: Long)

    /** Naam sirf tab jab khaali ho — pehla message hi pehchan hai. */
    @Query(
        "UPDATE sessions SET title = :title WHERE id = :sessionId " +
            "AND title = ''"
    )
    suspend fun setTitleIfEmpty(sessionId: Long, title: String)

    /** Naam tabhi badlo jab abhi wahi purana (auto) naam ho. */
    @Query(
        "UPDATE sessions SET title = :title WHERE id = :sessionId " +
            "AND title = :expected"
    )
    suspend fun setTitleIfCurrent(sessionId: Long, expected: String, title: String)

    @Insert
    suspend fun insertMessage(message: MessageEntity): Long

    @Insert
    suspend fun insertMessages(messages: List<MessageEntity>)

    /**
     * Session + uske saare message ek hi transaction
     * me: pehle alag-alag insert the — process beech
     * me mar jaye toh aadhi copy/import suchi me reh
     * jati thi aur dobara chalane par dohra banta tha.
     * Message ke sessionId yahi naye id se badalte hain.
     */
    @Transaction
    suspend fun insertSessionWithMessages(
        session: SessionEntity,
        messages: List<MessageEntity>
    ): Long {
        val newId = insertSession(session)
        // Batch tukdo me: ek badi list ka ek hi
        // statement bhi memory/statement seema phula
        // sakta tha; transaction ek hi rahega.
        // §487: 100 -> 20 (har content 200k akshar
        // tak — 100 wala tukda 20M akshar ki copy
        // list banata tha; 20 par 4M, bartav wahi).
        for (chunk in messages.chunked(20)) {
            insertMessages(
                chunk.map { it.copy(id = 0, sessionId = newId) }
            )
        }
        return newId
    }

    /** Taaza [offset]ve message ki pehchan (duplicate
     *  ki shuruaat), na ho toh null. */
    @Query(
        "SELECT id FROM messages WHERE sessionId = :sessionId " +
            "ORDER BY id DESC LIMIT 1 OFFSET :offset"
    )
    suspend fun nthRecentMessageId(
        sessionId: Long,
        offset: Int
    ): Long?

    /**
     * Baatcheet ki copy ek hi transaction me, tukdo me:
     * pehle taaza 2000 message poore RAM me aate the
     * (har content 200k akshar tak — 400M akshar ka
     * jaal) aur insert alag-alag the, process maut par
     * aadhi copy bachti thi. Ab seema wali pehchan se
     * 4-4 ke tukde padh-likh hote hain, sab ek
     * transaction me. Khaali chat par null, kuch nahi
     * banta.
     */
    @Transaction
    suspend fun duplicateSession(
        sourceId: Long,
        copy: SessionEntity,
        maxMessages: Int
    ): Long? {
        if (messageCount(sourceId) == 0) return null
        // Taaza maxMessages ki sabse purani pehchan;
        // usse kam message hon toh shuru se.
        val boundary = if (maxMessages > 0) {
            nthRecentMessageId(sourceId, maxMessages - 1)
        } else {
            null
        }
        var afterId = if (boundary != null) {
            boundary - 1
        } else {
            0L
        }
        val newId = insertSession(copy)
        var copied = 0
        while (copied < maxMessages) {
            // §487: 20 -> 4 (20 x 200k = 4M akshar
            // ek tukde me; 4 par 0.8M, bartav wahi,
            // transaction ek hi rehta hai).
            val chunk = messagesAfter(
                sourceId, afterId,
                minOf(4, maxMessages - copied)
            )
            if (chunk.isEmpty()) break
            insertMessages(
                chunk.map {
                    it.copy(id = 0, sessionId = newId)
                }
            )
            copied += chunk.size
            afterId = chunk.last().id
        }
        if (copied == 0) {
            // Khaali khol peeche nahi chhoote ga.
            deleteSession(newId)
            return null
        }
        return newId
    }

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId " +
            "ORDER BY id DESC LIMIT :limit"
    )
    suspend fun recentMessages(sessionId: Long, limit: Int): List<MessageEntity>

    // Agent history ke liye kata content: ek
    // message 200k akshar tak rakha ja sakta hai
    // aur 120 message poore RAM/context me aana
    // bekaar hai — model tak waise bhi seema me
    // jata hai. UI wala poora raasta
    // (recentMessages) waisa hi hai.
    // §449: kata ho toh aakhir me nishan lazmi —
    // warna aadha message model ko poora lagta tha
    // aur woh kati baat par pakka jawab deta tha.
    // Yeh roop sirf agent history me jata hai,
    // DB me wapas save nahi hota.
    @Query(
        "SELECT id, sessionId, role, " +
            "substr(content,1,9000) || " +
            "CASE WHEN length(content) > 9000 " +
            "THEN char(10) || '... [yeh message " +
            "lamba tha, aage ka hissa kata gaya]' " +
            "ELSE '' END AS content, " +
            "createdAt FROM messages " +
            "WHERE sessionId = :sessionId " +
            "ORDER BY id DESC LIMIT :limit"
    )
    suspend fun recentMessagesForAgent(
        sessionId: Long,
        limit: Int
    ): List<MessageEntity>

    /** Ek pehchan ke baad wale naye message — khuli chat taaza karne ke liye. */
    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId " +
            "AND id > :afterId ORDER BY id ASC LIMIT :limit"
    )
    suspend fun messagesAfter(
        sessionId: Long,
        afterId: Long,
        limit: Int
    ): List<MessageEntity>

    /** Dikh rahe sabse purane message se pehle wale — upar scroll par. */
    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId " +
            "AND id < :beforeId ORDER BY id DESC LIMIT :limit"
    )
    suspend fun messagesBefore(
        sessionId: Long,
        beforeId: Long,
        limit: Int
    ): List<MessageEntity>

    // JOIN sessions: miti hui chat ke anath message khoj me
    // kabhi wapas nahi aayenge.
    // Khoj natija model tak jata hai aur waha
    // 300 akshar hi dikhte hain — poora content
    // (200k/message tak) RAM me laana bekaar
    // hai. Milan poore content par hi hoga,
    // kata sirf laaya gaya hissa hai.
    @Query(
        "SELECT m.id, m.sessionId, m.role, " +
            "substr(m.content,1,2000) AS content, " +
            "m.createdAt FROM messages m " +
            "JOIN sessions s ON s.id = m.sessionId " +
            "WHERE m.content LIKE '%' || :term || '%' ESCAPE '\\' " +
            "ORDER BY m.id DESC LIMIT :limit"
    )
    suspend fun searchLike(term: String, limit: Int): List<MessageEntity>

    // Din-seema wali khoj: seema query ke andar hai,
    // natije par baad me nahi — warna taaza-50 ki
    // khidki purane din ke milanon se bhar kar aaj ka
    // saboot bahar dhakel deti thi.
    @Query(
        "SELECT m.id, m.sessionId, m.role, " +
            "substr(m.content,1,2000) AS content, " +
            "m.createdAt FROM messages m " +
            "JOIN sessions s ON s.id = m.sessionId " +
            "WHERE m.content LIKE '%' || :term || '%' ESCAPE '\\' " +
            "AND m.createdAt >= :sinceMs " +
            "AND (:role IS NULL OR m.role = :role) " +
            "ORDER BY m.id DESC LIMIT :limit"
    )
    suspend fun searchLikeSince(
        term: String, sinceMs: Long, limit: Int,
        role: String?
    ): List<MessageEntity>

    /** Taaza sessions pehle, seema ke andar (barabar
     *  updatedAt par badi pehchan pehle, latestSession
     *  wala hi pakka kram). */
    @Query(
        "SELECT * FROM sessions ORDER BY updatedAt DESC, " +
            "id DESC LIMIT :limit"
    )
    suspend fun allSessions(limit: Int): List<SessionEntity>
}

/**
 * Session database — Room, version 1.
 *
 * FTS5 khoj OPTIONAL hai pehle din se: user ke phone ke SQLite me
 * fts5 module hai hi nahi (sabit ho chuka hai). Isiliye FTS table
 * aur triggers try/catch ke peeche bante hain; na bane toh
 * ftsAvailable jhooth ho jata hai aur khoj LIKE se hoti hai.
 * Database ki koi galti kabhi turn nahi rokegi — SessionStore
 * har kaam jaal me rakhta hai.
 *
 * Room niyam: entity badle toh version badhega. Abhi destructive
 * fallback hai taaki purani aadhi bani DB app ko na roke.
 */
@Database(
    entities = [SessionEntity::class, MessageEntity::class],
    version = 1,
    exportSchema = false
)
abstract class SessionDb : RoomDatabase() {

    abstract fun sessionDao(): SessionDao

    companion object {

        /** null = abhi anjaan, true = FTS5 hai, false = LIKE khoj. */
        @Volatile
        var ftsAvailable: Boolean? = null
            private set

        fun create(context: Context): SessionDb {
            return Room.databaseBuilder(
                context.applicationContext,
                SessionDb::class.java,
                "assistant_sessions.db"
            )
                .fallbackToDestructiveMigration()
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        installMessageIndex(db)
                        installFts(db)
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        installMessageIndex(db)
                        if (ftsAvailable == null) installFts(db)
                    }
                })
                .build()
        }

        /**
         * messages(sessionId, id) index — FTS ki tarah
         * entity ke bahar, jaal ke saath, version badhaye
         * bina (migration/validation ka jokhim phone ki
         * asal DB par nahi lena). Bina index ke har
         * session-query (taaza message, ginati, mitana,
         * export ka JOIN) poori messages table scan
         * karti thi — badi DB par export wala ek-statement
         * JOIN toh har kataar par subquery scan karke
         * chaukor (quadratic) ho jata tha. Index na bane
         * (disk bhari aadi) toh query waisi hi sahi
         * chalegi, sirf dheemi — app nahi rukegi.
         * Naam Room wala rakha hai: aage kabhi version
         * badhe toh entity me yahi index ghoshit karna
         * hoga, warna migration validation atke gi.
         */
        private fun installMessageIndex(db: SupportSQLiteDatabase) {
            try {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "index_messages_sessionId_id " +
                        "ON messages (sessionId, id)"
                )
            } catch (ignored: Throwable) {
            }
        }

        /**
         * FTS5 table + triggers lagao, jaal ke saath. Module na ho
         * toh chup-chaap LIKE raaste par aa jao — app chalti rahegi.
         */
        private fun installFts(db: SupportSQLiteDatabase) {
            try {
                // Table pehle se tha ya abhi bana — yeh jaanna
                // zaroori hai: external-content FTS nayi table
                // ke saath purane message khud index nahi karta,
                // khoj purani baat chup-chaap chhod deti thi.
                val existed = db.query(
                    "SELECT 1 FROM sqlite_master WHERE type='table' " +
                        "AND name='messages_fts'"
                ).use { it.moveToFirst() }
                // Aadhi bani haalat: table hai par trigger
                // kam hain (pichli baar beech me fail hua
                // tha) — beech ke message index me aaye hi
                // nahi honge. Trigger pure karke rebuild
                // lazmi hai, warna khoj purani baat
                // chup-chaap chhodti rahegi.
                val triggerCount = db.query(
                    "SELECT COUNT(*) FROM sqlite_master " +
                        "WHERE type='trigger' AND name IN " +
                        "('messages_fts_insert'," +
                        "'messages_fts_delete'," +
                        "'messages_fts_update')"
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getInt(0)
                    } else {
                        0
                    }
                }
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts " +
                        "USING fts5(content, content='messages', content_rowid='id')"
                )
                // Rebuild trigger se PEHLE: pehle trigger
                // bankar rebuild fail ho jaye toh agli baar
                // trigger pure (3) milte the aur rebuild
                // kabhi dobara hota hi nahi tha — khoj
                // purani baat hamesha chhodti rehti thi.
                // Ab rebuild fail ho toh trigger adhure
                // rahenge aur agli khulne par phir koshish
                // hogi. DB khulne ke taale me hain, beech
                // me koi insert nahi ghusega.
                if (!existed || triggerCount < 3) {
                    db.execSQL(
                        "INSERT INTO messages_fts(messages_fts) " +
                            "VALUES ('rebuild')"
                    )
                }
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS messages_fts_insert " +
                        "AFTER INSERT ON messages BEGIN " +
                        "INSERT INTO messages_fts(rowid, content) " +
                        "VALUES (new.id, new.content); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS messages_fts_delete " +
                        "AFTER DELETE ON messages BEGIN " +
                        "INSERT INTO messages_fts(messages_fts, rowid, content) " +
                        "VALUES ('delete', old.id, old.content); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS messages_fts_update " +
                        "AFTER UPDATE ON messages BEGIN " +
                        "INSERT INTO messages_fts(messages_fts, rowid, content) " +
                        "VALUES ('delete', old.id, old.content); " +
                        "INSERT INTO messages_fts(rowid, content) " +
                        "VALUES (new.id, new.content); END"
                )
                ftsAvailable = true
            } catch (ignored: Throwable) {
                // Is phone ke SQLite me fts5 nahi hai — LIKE khoj chalegi.
                ftsAvailable = false
            }
        }
    }
}
