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

    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestSession(): SessionEntity?

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun sessionById(sessionId: Long): SessionEntity?

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId")
    suspend fun messageCount(sessionId: Long): Int

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteMessages(sessionId: Long): Int

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long): Int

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

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId " +
            "ORDER BY id DESC LIMIT :limit"
    )
    suspend fun recentMessages(sessionId: Long, limit: Int): List<MessageEntity>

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
    @Query(
        "SELECT messages.* FROM messages " +
            "JOIN sessions ON sessions.id = messages.sessionId " +
            "WHERE messages.content LIKE '%' || :term || '%' ESCAPE '\\' " +
            "ORDER BY messages.id DESC LIMIT :limit"
    )
    suspend fun searchLike(term: String, limit: Int): List<MessageEntity>

    /** Export ke liye: taaza sessions pehle, seema ke andar. */
    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun allSessions(limit: Int): List<SessionEntity>

    /**
     * Export ke liye: ek session ke TAAZA message, purane-se-naye
     * kram me. Seedha ASC LIMIT purane 2000 rakhta tha aur taaza
     * baat gayab ho jati thi — pehle DESC se taaza chuno, phir
     * kram seedha karo.
     */
    @Query(
        "SELECT * FROM (SELECT * FROM messages " +
            "WHERE sessionId = :sessionId " +
            "ORDER BY id DESC LIMIT :limit) ORDER BY id ASC"
    )
    suspend fun messagesForSession(
        sessionId: Long,
        limit: Int
    ): List<MessageEntity>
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
                        installFts(db)
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        if (ftsAvailable == null) installFts(db)
                    }
                })
                .build()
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
