package com.anthroid.askbox

import android.content.Context
import com.anthroid.gateway.NoticeStore

/**
 * One row of the conversation list.
 *
 * A row is either an askbox thread (id = thread UUID, name = `host/tmux`, opens
 * the two-way chat) or a cluster of legacy askme notifications from one sender
 * (id = `legacy:<sender>`, names the sender, read-only).
 */
data class ConversationItem(
    val id: String,
    val name: String,
    val preview: String,
    val unread: Int,
    val lastAtMs: Long,
    val isThread: Boolean,
)

object AskboxConversations {
    private const val LEGACY_PREFIX = "legacy:"
    private const val UNKNOWN_SENDER = "unknown"

    /**
     * All conversations, newest first.
     *
     * The legacy askme notifications carried their conversation id in the sender
     * field, so every notice from one sender belongs to one conversation; they
     * cluster here under that sender. Askbox threads keep the id+name pair the
     * server stores, which is what an agent can verify for itself.
     */
    fun load(context: Context): List<ConversationItem> {
        val app = context.applicationContext
        val items = mutableListOf<ConversationItem>()

        val history = AskboxHistory(app)
        try {
            history.threads().forEach { thread ->
                items.add(
                    ConversationItem(
                        id = thread.id,
                        name = thread.label,
                        preview = thread.preview,
                        unread = thread.unread,
                        lastAtMs = thread.lastAtMs,
                        isThread = true,
                    )
                )
            }
        } finally {
            history.close()
        }

        NoticeStore.get(app).notices.value
            .groupBy { it.sender?.takeIf { s -> s.isNotBlank() } ?: UNKNOWN_SENDER }
            .forEach { (sender, group) ->
                val latest = group.maxByOrNull { it.receivedAtMs } ?: return@forEach
                items.add(
                    ConversationItem(
                        id = LEGACY_PREFIX + sender,
                        name = sender,
                        preview = latest.body,
                        unread = group.count { !it.read },
                        lastAtMs = group.maxOf { it.sentAtMs ?: it.receivedAtMs },
                        isThread = false,
                    )
                )
            }

        return items.sortedByDescending { it.lastAtMs }
    }

    /** The one-way history of a legacy conversation, oldest first. */
    fun legacyNotices(context: Context, sender: String) =
        NoticeStore.get(context.applicationContext).notices.value
            .filter { (it.sender?.takeIf { s -> s.isNotBlank() } ?: UNKNOWN_SENDER) == sender }
            .sortedBy { it.sentAtMs ?: it.receivedAtMs }
}
