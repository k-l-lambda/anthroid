package com.anthroid.gateway

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Local rendering of a gateway timestamp (notice `sentAtMs`, question `createdAtMs`).
 * The timestamp always comes from the gateway; receiving a push is not evidence of
 * when it was sent, so a missing value must stay visibly unknown.
 */
object NoticeTime {
    const val UNKNOWN = "Unknown send time"

    /** Time only for today, date and time otherwise, in the system timezone. */
    fun format(
        timestampMs: Long?,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): String = timestampMs?.let { timestamp ->
        val sent = Calendar.getInstance(timeZone, locale).apply { timeInMillis = timestamp }
        val now = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMs }
        val sameDay = sent.get(Calendar.ERA) == now.get(Calendar.ERA) &&
            sent.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
            sent.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
        SimpleDateFormat(if (sameDay) "HH:mm:ss" else "yyyy-MM-dd HH:mm:ss", locale).apply {
            this.timeZone = timeZone
        }.format(Date(timestamp))
    } ?: UNKNOWN
}
