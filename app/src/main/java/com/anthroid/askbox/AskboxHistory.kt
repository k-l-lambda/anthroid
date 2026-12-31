package com.anthroid.askbox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/**
 * Durable chat history on the phone.
 *
 * The server keeps a transport cache that is pruned on a schedule; this store is
 * the copy that survives. It holds only rows the server acknowledged, so
 * "received" is a property of being here, while an outgoing message still in
 * flight is rendered from memory as [DeliveryState.SENDING].
 */
class AskboxHistory(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "askbox.db"
        private const val DB_VERSION = 2
        private const val MAX_ROWS = 20000
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE threads (
                id TEXT PRIMARY KEY,
                label TEXT,
                last_at_ms INTEGER NOT NULL DEFAULT 0,
                last_seq INTEGER NOT NULL DEFAULT 0,
                read_seq INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                seq INTEGER PRIMARY KEY,
                id TEXT NOT NULL,
                thread_id TEXT NOT NULL,
                role TEXT NOT NULL,
                sender TEXT NOT NULL,
                body TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                status TEXT NOT NULL,
                options TEXT,
                expires_at_ms INTEGER,
                answer TEXT,
                read_by_agent INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX ix_messages_thread ON messages(thread_id, seq)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN read_by_agent INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** Highest server seq stored; the drain cursor after a restart. */
    fun maxSeq(): Long =
        readableDatabase.rawQuery("SELECT COALESCE(MAX(seq), 0) FROM messages", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    /** Store a drained page. Returns how many rows were new. */
    fun insertAll(items: List<AskboxMessage>): Int {
        if (items.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (m in items) {
                val values = ContentValues().apply {
                    put("seq", m.seq)
                    put("id", m.id)
                    put("thread_id", m.sessionId)
                    put("role", m.role)
                    put("sender", m.sender)
                    put("body", m.body)
                    put("created_at_ms", m.createdAtMs)
                    put("status", m.status)
                    put("options", if (m.options.isEmpty()) null else JSONArray(m.options).toString())
                    put("expires_at_ms", m.expiresAtMs)
                    put("answer", m.answer)
                    put("read_by_agent", if (m.readByAgent) 1 else 0)
                }
                if (db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    inserted++
                } else if (m.readByAgent) {
                    // The row already exists; the agent has since drained past it.
                    db.execSQL("UPDATE messages SET read_by_agent = 1 WHERE seq = ?", arrayOf<Any>(m.seq))
                }
                val thread = ContentValues().apply {
                    put("id", m.sessionId)
                    put("label", m.sessionLabel ?: m.sessionId)
                    put("last_at_ms", m.createdAtMs)
                    put("last_seq", m.seq)
                }
                db.insertWithOnConflict("threads", null, thread, SQLiteDatabase.CONFLICT_IGNORE)
                db.execSQL(
                    "UPDATE threads SET last_at_ms = MAX(last_at_ms, ?), last_seq = MAX(last_seq, ?) WHERE id = ?",
                    arrayOf<Any>(m.createdAtMs, m.seq, m.sessionId),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        prune(db)
        return inserted
    }

    /** A thread's messages, oldest first. */
    fun messages(threadId: String, limit: Int = 200): List<AskboxMessage> {
        val out = mutableListOf<AskboxMessage>()
        readableDatabase.rawQuery(
            "SELECT seq, id, thread_id, role, sender, body, created_at_ms, status, options, expires_at_ms, answer, read_by_agent" +
                " FROM messages WHERE thread_id = ? ORDER BY seq DESC LIMIT ?",
            arrayOf(threadId, limit.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(readRow(c))
        }
        return out.asReversed()
    }

    /** Look a message up by its server id (question taps carry the id). */
    fun messageById(id: String): AskboxMessage? =
        readableDatabase.rawQuery(
            "SELECT seq, id, thread_id, role, sender, body, created_at_ms, status, options, expires_at_ms, answer, read_by_agent" +
                " FROM messages WHERE id = ? LIMIT 1",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) readRow(c) else null }

    fun message(seq: Long): AskboxMessage? =
        readableDatabase.rawQuery(
            "SELECT seq, id, thread_id, role, sender, body, created_at_ms, status, options, expires_at_ms, answer, read_by_agent" +
                " FROM messages WHERE seq = ?",
            arrayOf(seq.toString()),
        ).use { c -> if (c.moveToFirst()) readRow(c) else null }

    /** The agent has drained up to [seq] on the server: our rows below it are read. */
    fun markAgentRead(threadId: String, seq: Long) {
        if (seq <= 0) return
        writableDatabase.execSQL(
            "UPDATE messages SET read_by_agent = 1 WHERE thread_id = ? AND seq <= ?",
            arrayOf<Any>(threadId, seq),
        )
    }

    /** Mark a thread read up to [seq]; the bell and its notification follow. */
    fun markRead(threadId: String, seq: Long) {
        writableDatabase.execSQL(
            "UPDATE threads SET read_seq = MAX(read_seq, ?) WHERE id = ?", arrayOf<Any>(seq, threadId)
        )
    }

    fun markAllRead() {
        writableDatabase.execSQL("UPDATE threads SET read_seq = last_seq")
    }

    fun unreadCount(): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages m JOIN threads t ON t.id = m.thread_id" +
                " WHERE m.seq > t.read_seq AND m.role = ?",
            arrayOf(AskboxMessage.ROLE_AGENT),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** True while an agent is blocked on an answer: the poller then long-polls. */
    fun hasPendingQuestion(nowMs: Long = System.currentTimeMillis()): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM messages WHERE status = ? AND (expires_at_ms IS NULL OR expires_at_ms > ?) LIMIT 1",
            arrayOf(AskboxMessage.STATUS_PENDING, nowMs.toString()),
        ).use { it.moveToFirst() }

    fun unreadCount(threadId: String): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages m JOIN threads t ON t.id = m.thread_id" +
                " WHERE m.thread_id = ? AND m.seq > t.read_seq AND m.role = ?",
            arrayOf(threadId, AskboxMessage.ROLE_AGENT),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** Threads for the conversation list, most recent first. */
    fun threads(): List<ThreadSummary> {
        val out = mutableListOf<ThreadSummary>()
        readableDatabase.rawQuery(
            "SELECT t.id, t.label, t.last_seq, t.read_seq, t.last_at_ms," +
                " (SELECT COUNT(*) FROM messages m WHERE m.thread_id = t.id AND m.seq > t.read_seq" +
                "   AND m.role = 'agent') AS unread," +
                " (SELECT body FROM messages m WHERE m.thread_id = t.id ORDER BY seq DESC LIMIT 1) AS preview" +
                " FROM threads t ORDER BY t.last_at_ms DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ThreadSummary(
                        id = c.getString(0),
                        label = c.getString(1) ?: c.getString(0),
                        lastSeq = c.getLong(2),
                        readSeq = c.getLong(3),
                        unread = c.getInt(5),
                        lastAtMs = c.getLong(4),
                        preview = c.getString(6) ?: "",
                    )
                )
            }
        }
        return out
    }

    private fun readRow(c: android.database.Cursor): AskboxMessage {
        val options = mutableListOf<String>()
        c.getString(8)?.let { raw ->
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { options.add(it) }
            }
        }
        return AskboxMessage(
            seq = c.getLong(0),
            id = c.getString(1),
            sessionId = c.getString(2),
            sessionLabel = null,
            role = c.getString(3),
            sender = c.getString(4),
            body = c.getString(5),
            createdAtMs = c.getLong(6),
            status = c.getString(7),
            options = options,
            expiresAtMs = if (c.isNull(9)) null else c.getLong(9),
            answer = c.getString(10),
            readByAgent = c.getInt(11) != 0,
        )
    }

    /** Keep the newest rows only; older conversations are a server-side gap anyway. */
    private fun prune(db: SQLiteDatabase) {
        db.execSQL(
            "DELETE FROM messages WHERE seq <= (SELECT MAX(seq) FROM messages) - ?",
            arrayOf<Any>(MAX_ROWS),
        )
    }

    data class ThreadSummary(
        val id: String,
        val label: String,
        val lastSeq: Long,
        val readSeq: Long,
        val unread: Int,
        val lastAtMs: Long,
        val preview: String,
    )
}
