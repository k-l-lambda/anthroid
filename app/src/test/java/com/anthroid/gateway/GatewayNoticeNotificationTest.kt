package com.anthroid.gateway

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.text.TextUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.anthroid.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GatewayNoticeNotificationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun postedNotice(): Notification = shadowOf(
        context.getSystemService(NotificationManager::class.java),
    ).allNotifications.single()

    private fun inflate(views: RemoteViews): View = views.apply(context, FrameLayout(context))
    private fun View.text(id: Int): String = findViewById<TextView>(id).text.toString()

    @Test
    fun titleRowKeepsSendTimeOutOfTheEllipsizedHeading() {
        val notice = GatewayNotice("A long title ".repeat(20).trim(), "Body", "Agent", 1_700_000_000_123L)
        GatewayNotificationHelper(context).showStandaloneNotification(notice)
        val posted = postedNotice()
        assertEquals(
            "android.app.Notification\$DecoratedCustomViewStyle",
            posted.extras.getString(Notification.EXTRA_TEMPLATE),
        )

        for (views in listOf(posted.contentView, posted.bigContentView, posted.headsUpContentView)) {
            val root = inflate(views)
            assertEquals(notice.displayHeading(), root.text(R.id.gateway_notice_heading))
            assertEquals("(${notice.displaySendTime()})", root.text(R.id.gateway_notice_time))
            assertEquals("Body", root.text(R.id.gateway_notice_body))
            // Only the heading may be ellipsized; the time view has no ellipsis.
            assertEquals(TextUtils.TruncateAt.END, root.findViewById<TextView>(R.id.gateway_notice_heading).ellipsize)
            assertNull(root.findViewById<TextView>(R.id.gateway_notice_time).ellipsize)
        }
        assertEquals(1, inflate(posted.contentView).findViewById<TextView>(R.id.gateway_notice_body).maxLines)
        assertEquals(9, inflate(posted.bigContentView).findViewById<TextView>(R.id.gateway_notice_body).maxLines)
    }

    @Test
    fun blankBodyHidesBodyLine() {
        GatewayNotificationHelper(context).showStandaloneNotification(GatewayNotice("Title", " ", "Agent", 0L))
        val root = inflate(postedNotice().contentView)
        assertEquals(View.GONE, root.findViewById<TextView>(R.id.gateway_notice_body).visibility)
    }

    @Test
    fun systemNotificationAndTapKeepTextSenderAndTimestamp() {
        val notice = GatewayNotice("Build complete", "First line\nSecond line", "Build agent", 1_700_000_000_123L)
        GatewayNotificationHelper(context).showStandaloneNotification(notice)

        val posted = postedNotice()
        assertEquals(notice.displayTitle(), posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(notice.body, posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(notice.body, inflate(posted.bigContentView).text(R.id.gateway_notice_body))
        assertNull(posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertFalse(posted.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)

        val tapIntent = shadowOf(posted.contentIntent).savedIntent
        assertFalse(tapIntent.hasExtra(GatewayNotificationHelper.EXTRA_SESSION_KEY))
        assertEquals(notice, GatewayNotificationHelper.consumeStandaloneNotice(tapIntent))
        assertNull(GatewayNotificationHelper.consumeStandaloneNotice(tapIntent))
        assertFalse(tapIntent.hasExtra(GatewayNotificationHelper.EXTRA_NOTIFICATION_SENDER))
        assertFalse(tapIntent.hasExtra(GatewayNotificationHelper.EXTRA_NOTIFICATION_SENT_AT_MS))
    }

    @Test
    fun newerLegacyNoticeDoesNotReusePreviousPendingIntentMetadata() {
        val helper = GatewayNotificationHelper(context)
        helper.showStandaloneNotification(GatewayNotice("New", "Body", "Agent", 1_700_000_000_123L))
        helper.showStandaloneNotification(GatewayNotice("Legacy", "Legacy body"))

        val posted = postedNotice()
        assertEquals("Legacy body", inflate(posted.bigContentView).text(R.id.gateway_notice_body))
        assertEquals("［Unknown sender］Legacy (Unknown send time)", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("(Unknown send time)", inflate(posted.contentView).text(R.id.gateway_notice_time))
        assertNull(posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertFalse(posted.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
        val tapIntent = shadowOf(posted.contentIntent).savedIntent
        assertEquals(GatewayNotice("Legacy", "Legacy body"), GatewayNotificationHelper.consumeStandaloneNotice(tapIntent))
    }

    @Test
    fun legacyTapAndMalformedTimeRemainUnknownWithoutConsumingOtherExtras() {
        val intent = Intent()
            .putExtra(GatewayNotificationHelper.EXTRA_NOTIFICATION_BODY, "Legacy body")
            .putExtra(GatewayNotificationHelper.EXTRA_NOTIFICATION_SENT_AT_MS, "not a timestamp")
            .putExtra("unrelated", "preserved")
        val notice = GatewayNotificationHelper.consumeStandaloneNotice(intent)!!
        assertEquals("OpenClaw", notice.title)
        assertNull(notice.sender)
        assertNull(notice.sentAtMs)
        assertTrue(notice.displayTitle().contains("Unknown send time"))
        assertEquals("Legacy body", notice.body)
        assertEquals("preserved", intent.getStringExtra("unrelated"))
        assertFalse(intent.hasExtra(GatewayNotificationHelper.EXTRA_NOTIFICATION_SENT_AT_MS))
    }

    @Test
    fun tapPreservesEpochZeroRatherThanTreatingItAsMissing() {
        val notice = GatewayNotice("Title", "Body", sentAtMs = 0L)
        val intent = GatewayNotificationHelper.standaloneNoticeIntent(context, notice)
        assertEquals(notice, GatewayNotificationHelper.consumeStandaloneNotice(intent))
    }
}
