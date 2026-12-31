package com.anthroid.askbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * One row of an askbox thread.
 *
 * Everything on the wire is a chat message. A question is a message the agent
 * chose to send with [options]; its answer comes back as an ordinary reply, so
 * the UI renders a thread rather than two kinds of item.
 */
data class AskboxMessage(
    val seq: Long,
    val id: String,
    val sessionId: String,
    val sessionLabel: String?,
    val role: String,
    val sender: String,
    val body: String,
    val createdAtMs: Long,
    val status: String,
    val options: List<String> = emptyList(),
    val expiresAtMs: Long? = null,
    val answer: String? = null,
    val answerOptionIndex: Int? = null,
    /** True once the agent's read cursor has passed this row. */
    val readByAgent: Boolean = false,
    /** Server flag: this row was sent as a question (options column present). */
    val question: Boolean = false,
) {
    val isMine: Boolean get() = role == ROLE_DEVICE

    /** A question is pending/answered/expired/cancelled, or carries options. */
    val isQuestion: Boolean
        get() = question || options.isNotEmpty() || status != STATUS_SENT

    /** Still answerable: the agent is blocked on this message. */
    fun awaitsAnswer(nowMs: Long = System.currentTimeMillis()): Boolean =
        status == STATUS_PENDING && (expiresAtMs == null || nowMs < expiresAtMs)

    /** Label shown in a thread header and on a notification. */
    val displayThread: String
        get() = sessionLabel?.takeIf { it.isNotBlank() } ?: sessionId

    companion object {
        const val ROLE_AGENT = "agent"
        const val ROLE_DEVICE = "device"
        const val STATUS_SENT = "sent"
        const val STATUS_PENDING = "pending"
        const val STATUS_ANSWERED = "answered"
        const val STATUS_EXPIRED = "expired"
        const val STATUS_CANCELLED = "cancelled"

        fun fromJson(obj: JSONObject): AskboxMessage? {
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) return null
            val options = mutableListOf<String>()
            obj.optJSONArray("options")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { options.add(it) }
                }
            }
            return AskboxMessage(
                seq = obj.optLong("seq", 0L),
                id = id,
                sessionId = obj.optString("sessionId", ""),
                sessionLabel = obj.optString("sessionLabel", "").takeIf { it.isNotEmpty() },
                role = obj.optString("role", ROLE_AGENT),
                sender = obj.optString("sender", ""),
                body = obj.optString("body", ""),
                createdAtMs = obj.optLong("createdAtMs", 0L),
                status = obj.optString("status", STATUS_SENT),
                options = options,
                expiresAtMs = (obj.opt("expiresAtMs") as? Number)?.toLong()?.takeIf { it > 0 },
                answer = obj.optString("answer", "").takeIf { it.isNotEmpty() },
                answerOptionIndex = (obj.opt("answerOptionIndex") as? Number)?.toInt()?.takeIf { it >= 0 },
                readByAgent = obj.optBoolean("readByAgent", false),
                question = obj.optBoolean("isQuestion", false),
            )
        }

        /** Parse an inbox or thread page; unparsable rows are skipped, not invented. */
        fun pageFromJson(text: String): AskboxPage {
            val obj = JSONObject(text)
            val items = mutableListOf<AskboxMessage>()
            obj.optJSONArray("items")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { row -> fromJson(row)?.let { items.add(it) } }
                }
            }
            return AskboxPage(
                items = items,
                nextCursor = obj.optLong("nextCursor", 0L),
                floor = obj.optLong("floor", 0L),
                truncated = obj.optBoolean("truncated", false),
                lastAckedCursor = obj.optLong("lastAckedCursor", 0L),
            )
        }

        /**
         * Render the question in the shape AskUserQuestionActivity parses, so the
         * existing dialog works unchanged.
         */
        fun questionsJson(message: AskboxMessage): String {
            val question = JSONObject()
                .put("questionId", message.id)
                .put("question", message.body)
                .put("header", message.sender)
                .put("multiSelect", false)
                .put("options", JSONArray().apply {
                    message.options.forEach { put(JSONObject().put("label", it)) }
                })
            return JSONArray().put(question).toString()
        }
    }
}

/** One page of a drain, plus the cursor and gap metadata the server reports. */
data class AskboxPage(
    val items: List<AskboxMessage>,
    val nextCursor: Long,
    val floor: Long,
    val truncated: Boolean,
    val lastAckedCursor: Long,
)

/**
 * Delivery state shown beside an outgoing message:
 *  SENDING — the POST is still in flight;
 *  UNREAD  — the server accepted it, the agent has not drained it yet;
 *  READ    — the agent's read cursor has passed it;
 *  FAILED  — the POST never landed.
 */
enum class DeliveryState { SENDING, UNREAD, READ, FAILED }

/**
 * A message the phone is writing (or failed to write). It has no server seq yet,
 * so it lives beside the stored history until the POST is acknowledged.
 */
data class PendingOutgoing(
    val clientId: String,
    val threadId: String,
    val body: String,
    val createdAtMs: Long,
    val state: DeliveryState,
    val error: String? = null,
)

object AskboxCursor {
    /**
     * Advance the drain cursor. When retention pruned rows the phone never saw,
     * jump to the oldest surviving row instead of replaying a gap that is gone.
     */
    fun advance(current: Long, page: AskboxPage): Long =
        if (page.truncated && page.floor > 0) maxOf(current, page.floor - 1)
        else maxOf(current, page.nextCursor)
}

/** Resolve the answer for a question from the dialog's `{questionText: "label"}`. */
object AskboxAnswer {
    fun fromDialog(message: AskboxMessage, answersJson: String): Pair<String, Int?>? = try {
        val raw = JSONObject(answersJson).optString(message.body, "").trim()
        if (raw.isEmpty()) null
        else raw to message.options.indexOf(raw).takeIf { it >= 0 }
    } catch (_: Throwable) {
        null
    }
}
