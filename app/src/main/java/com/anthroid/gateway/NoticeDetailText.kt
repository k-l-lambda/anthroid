package com.anthroid.gateway

import org.json.JSONArray

/**
 * Read-only plain-text rendering of a cached push, for the notice list's detail view.
 * A question is shown as text only: the interactive controls belong to the live question
 * panel, and an answered or expired question must not offer inputs that no longer apply.
 */
object NoticeDetailText {
    fun detail(notice: StoredNotice): String = when (notice.kind) {
        StoredNotice.Kind.NOTICE -> notice.body
        StoredNotice.Kind.QUESTION -> questionText(notice.questionsJson, notice.body)
    }

    private fun questionText(questionsJson: String?, fallbackBody: String): String {
        if (questionsJson.isNullOrBlank()) return fallbackBody
        return try {
            val questions = JSONArray(questionsJson)
            val blocks = (0 until questions.length()).mapNotNull { index ->
                val question = questions.optJSONObject(index) ?: return@mapNotNull null
                val text = question.optString("question").trim()
                if (text.isEmpty()) return@mapNotNull null
                buildString {
                    val header = question.optString("header").trim()
                    if (header.isNotEmpty()) append("[".plus(header).plus("] "))
                    append(text)
                    val options = question.optJSONArray("options") ?: JSONArray()
                    for (i in 0 until options.length()) {
                        val option = options.optJSONObject(i) ?: continue
                        val label = option.optString("label").trim()
                        if (label.isEmpty()) continue
                        append('\n').append("• ").append(label)
                        val description = option.optString("description").trim()
                        if (description.isNotEmpty()) append(" — ").append(description)
                    }
                }
            }
            // Keep the pushed body as context when the raw array is unusable.
            if (blocks.isEmpty()) fallbackBody else blocks.joinToString("\n\n")
        } catch (_: Exception) {
            fallbackBody
        }
    }
}
