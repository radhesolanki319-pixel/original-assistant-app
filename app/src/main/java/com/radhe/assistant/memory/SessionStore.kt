package com.radhe.assistant.memory

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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

    /** Aakhri session, na ho toh naya. Galti par null. */
    suspend fun currentSessionId(): Long? = quietly {
        dao.latestSession()?.id ?: dao.insertSession(SessionEntity())
    }

    /**
     * Session ka naam pehle user message se banao (agar khaali ho).
     * Aage Jobs/history screen me yahi naam dikhega.
     */
    suspend fun ensureTitle(sessionId: Long?, firstUserText: String) {
        if (sessionId == null) return
        val title = autoTitle(firstUserText)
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
        val clean = newTitle.replace(Regex("\\s+"), " ").trim()
            .trim('"', '\'', '.', ':', '-').take(60)
        if (clean.isBlank()) return
        quietly { dao.setTitleIfCurrent(sessionId, autoTitle(firstUserText), clean) }
    }

    companion object {
        /** Pehle message se banna wala auto-naam (ek hi jagah). */
        fun autoTitle(firstUserText: String): String =
            firstUserText.replace(Regex("\\s+"), " ").trim().take(60)
    }

    /** Message yaad me rakho. Galti chup-chaap niglo. */
    suspend fun saveMessage(sessionId: Long?, role: String, content: String) {
        if (sessionId == null || content.isBlank()) return
        quietly {
            dao.insertMessage(
                MessageEntity(sessionId = sessionId, role = role, content = content)
            )
            dao.touchSession(sessionId, System.currentTimeMillis())
        }
    }

    /** Session ke taaza message, purane-se-naye kram me. */
    suspend fun recentMessages(sessionId: Long?, limit: Int): List<MessageEntity> {
        if (sessionId == null) return emptyList()
        val rows = quietly { dao.recentMessages(sessionId, limit) } ?: return emptyList()
        return rows.reversed()
    }

    /**
     * Saare message me khoj. FTS5 ho toh usse, na ho toh LIKE se —
     * dono ka natija ek jaisa aakar rakhta hai.
     */
    suspend fun search(query: String, limit: Int = 20): List<MessageEntity> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        if (SessionDb.ftsAvailable == true) {
            val ftsRows = quietly { searchFts(term, limit) }
            if (ftsRows != null) return ftsRows
        }
        val escaped = term
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return quietly { dao.searchLike(escaped, limit) } ?: emptyList()
    }

    private fun searchFts(term: String, limit: Int): List<MessageEntity> {
        val rows = mutableListOf<MessageEntity>()
        val readable = db.openHelper.readableDatabase
        readable.query(
            "SELECT m.id, m.sessionId, m.role, m.content, m.createdAt " +
                "FROM messages_fts f JOIN messages m ON m.id = f.rowid " +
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
