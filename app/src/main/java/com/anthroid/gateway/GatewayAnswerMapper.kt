package com.anthroid.gateway

import org.json.JSONArray
import org.json.JSONObject

/**
 * Map AskUserQuestionActivity's answer shape (question text -> joined labels) onto the
 * gateway's shape (question id -> string[]). Shared by the main screen and the notice
 * list, because a still-pending question can be opened from either one.
 */
object GatewayAnswerMapper {

    fun map(pending: GatewayManager.PendingGatewayQuestion, answersJson: String): Map<String, List<String>>? =
        try {
            val answered = JSONObject(answersJson)
            val questions = JSONArray(pending.questionsJson)
            val out = mutableMapOf<String, List<String>>()
            for (i in 0 until questions.length()) {
                val q = questions.optJSONObject(i) ?: continue
                val qid = q.optString("questionId", "").takeIf { it.isNotEmpty() } ?: continue
                val questionText = q.optString("question", "")
                val raw = answered.optString(questionText, "")
                if (raw.isEmpty()) continue
                val multiSelect = q.optBoolean("multiSelect", false)
                out[qid] = if (multiSelect) {
                    splitMultiSelect(raw, q.optJSONArray("options"))
                } else {
                    listOf(raw)
                }
            }
            out.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }

    /**
     * Recover the selected labels from AskUserQuestionActivity's ", "-joined string.
     *
     * A naive split on "," is lossy: an option label may itself contain a comma, and
     * splitting would report two selections that were never offered. Prefer matching
     * against the question's declared option labels, and fall back to a split only for
     * the remainder (a free-text "Other" value).
     */
    private fun splitMultiSelect(raw: String, options: JSONArray?): List<String> {
        val labels = mutableListOf<String>()
        if (options != null) {
            for (i in 0 until options.length()) {
                options.optJSONObject(i)?.optString("label", "")
                    ?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
            }
        }
        // Longest first so "Ship it now" is matched before "Ship it".
        labels.sortByDescending { it.length }
        val selected = mutableListOf<String>()
        var rest = raw
        for (label in labels) {
            val idx = rest.indexOf(label)
            if (idx < 0) continue
            selected.add(label)
            rest = (rest.substring(0, idx) + rest.substring(idx + label.length))
        }
        // Whatever is left over is a free-text answer, minus the join separators.
        rest.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { selected.add(it) }
        return if (selected.isNotEmpty()) selected else listOf(raw)
    }
}
