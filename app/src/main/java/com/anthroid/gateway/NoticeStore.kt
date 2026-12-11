package com.anthroid.gateway

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A gateway push kept on device. A system notification is the only copy of a push, so
 * once it is dismissed (or the phone reboots) its text is gone unless the app keeps it.
 */
data class StoredNotice(
    val id: String,
    val kind: Kind,
    val title: String,
    val body: String,
    val sender: String?,
    val sentAtMs: Long?,
    val receivedAtMs: Long,
    val questionsJson: String?,
    /** Gateway question id, so a still-pending question can be reopened in question mode. */
    val questionId: String?,
    val read: Boolean,
) {
    enum class Kind { NOTICE, QUESTION }

    /** Same presentation rule as the notification title: sender prefix plus send time. */
    fun displayTitle(): String =
        GatewayNotice(title = title, body = body, sender = sender, sentAtMs = sentAtMs).displayTitle()

    fun displaySendTime(): String = NoticeTime.format(sentAtMs)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind.name)
        put("title", title)
        put("body", body)
        put("sender", sender ?: "")
        put("sentAtMs", sentAtMs ?: 0L)
        put("receivedAtMs", receivedAtMs)
        put("questionsJson", questionsJson ?: "")
        put("questionId", questionId ?: "")
        put("read", read)
    }
}

/**
 * On-device cache of gateway pushes (notices and questions), newest first.
 *
 * Only push notifications are cached. Chat messages already persist in their session and
 * are readable from the conversation history, so caching them again would duplicate them.
 */
class NoticeStore private constructor(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private val _notices = MutableStateFlow(load())
    val notices: StateFlow<List<StoredNotice>> = _notices.asStateFlow()

    fun addNotice(notice: GatewayNotice): StoredNotice {
        val now = System.currentTimeMillis()
        return insert(
            StoredNotice(
                id = "n:" + UUID.randomUUID(),
                kind = StoredNotice.Kind.NOTICE,
                title = notice.title,
                body = notice.body,
                sender = notice.sender,
                sentAtMs = notice.sentAtMs,
                receivedAtMs = now,
                questionsJson = null,
                questionId = null,
                read = false,
            )
        )
    }

    fun addQuestion(
        questionId: String,
        headline: String,
        body: String,
        questionsJson: String?,
        sentAtMs: Long?,
    ): StoredNotice {
        // The same question can arrive twice (live event plus reconnect backfill). Update
        // the existing entry and keep its read state instead of showing two rows.
        synchronized(lock) {
            val existing = _notices.value.firstOrNull { it.questionId == questionId }
            if (existing != null) {
                val refreshed = existing.copy(
                    title = headline,
                    body = body,
                    questionsJson = questionsJson,
                    sentAtMs = sentAtMs ?: existing.sentAtMs,
                )
                val updated = _notices.value.map { if (it.id == existing.id) refreshed else it }
                _notices.value = updated
                save(updated)
                return refreshed
            }
        }
        return insert(
            StoredNotice(
                id = "q:" + UUID.randomUUID(),
                kind = StoredNotice.Kind.QUESTION,
                title = headline,
                body = body,
                sender = null,
                // Gateway creation time when known; the row shows an unknown time otherwise.
                sentAtMs = sentAtMs,
                receivedAtMs = System.currentTimeMillis(),
                // Keep the raw array so the detail view can render the options read-only.
                questionsJson = questionsJson,
                questionId = questionId,
                read = false,
            )
        )
    }

    /** Mark one entry read; the unread dot on the bell follows automatically. */
    fun markRead(id: String) = update { notice ->
        if (notice.id == id && !notice.read) notice.copy(read = true) else notice
    }

    /** A question opened from the notification shade carries only the gateway id. */
    fun markReadByQuestionId(questionId: String) = update { notice ->
        if (notice.questionId == questionId && !notice.read) notice.copy(read = true) else notice
    }

    /**
     * Fallback for a shade tap whose notification predates the cached-id extra: match the
     * newest unread notice with the same content.
     */
    fun markReadMatching(notice: GatewayNotice) = update { stored ->
        val matches = stored.kind == StoredNotice.Kind.NOTICE &&
            !stored.read &&
            stored.title == notice.title &&
            stored.body == notice.body &&
            stored.sender == notice.sender &&
            (notice.sentAtMs == null || stored.sentAtMs == notice.sentAtMs)
        if (matches) stored.copy(read = true) else stored
    }

    fun markAllRead() = update { notice ->
        if (notice.read) notice else notice.copy(read = true)
    }

    private fun insert(notice: StoredNotice): StoredNotice {
        synchronized(lock) {
            // Newest first; the cap keeps SharedPreferences small on a long-lived install.
            val updated = (listOf(notice) + _notices.value).take(MAX_ENTRIES)
            _notices.value = updated
            save(updated)
        }
        return notice
    }

    private fun update(transform: (StoredNotice) -> StoredNotice) {
        synchronized(lock) {
            val updated = _notices.value.map(transform)
            if (updated == _notices.value) return
            _notices.value = updated
            save(updated)
        }
    }

    private fun load(): List<StoredNotice> {
        val raw = preferences.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                StoredNotice(
                    id = id,
                    kind = runCatching { StoredNotice.Kind.valueOf(item.optString("kind")) }
                        .getOrDefault(StoredNotice.Kind.NOTICE),
                    title = item.optString("title", ""),
                    body = item.optString("body", ""),
                    sender = item.optString("sender", "").takeIf { it.isNotEmpty() },
                    sentAtMs = item.optLong("sentAtMs", 0L).takeIf { it > 0 },
                    receivedAtMs = item.optLong("receivedAtMs", 0L),
                    questionsJson = item.optString("questionsJson", "").takeIf { it.isNotEmpty() },
                    questionId = item.optString("questionId", "").takeIf { it.isNotEmpty() },
                    read = item.optBoolean("read", false),
                )
            }
        } catch (_: Exception) {
            emptyList() // A malformed cache must not take the notification entry away.
        }
    }

    private fun save(notices: List<StoredNotice>) {
        val array = JSONArray()
        notices.forEach { array.put(it.toJson()) }
        preferences.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    companion object {
        private const val PREFERENCES_NAME = "gateway_notices"
        private const val KEY_ENTRIES = "entries"
        private const val MAX_ENTRIES = 200

        @Volatile
        private var singleton: NoticeStore? = null

        fun get(context: Context): NoticeStore =
            singleton ?: synchronized(this) {
                singleton ?: NoticeStore(context).also { singleton = it }
            }

        /** Reset the process-wide instance (tests only). */
        internal fun resetForTest() {
            synchronized(this) { singleton = null }
        }
    }
}
