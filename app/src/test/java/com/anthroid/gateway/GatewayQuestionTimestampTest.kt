package com.anthroid.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
class GatewayQuestionTimestampTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val now = 1_700_003_600_000L // 2023-11-14 23:13:20 UTC

    private fun dispatchQuestion(payload: String?): GatewayManager.PendingGatewayQuestion? {
        val manager = GatewayManager(
            RuntimeEnvironment.getApplication(),
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        var received: GatewayManager.PendingGatewayQuestion? = null
        manager.onQuestionRequested = { received = it }
        GatewayManager::class.java.getDeclaredMethod(
            "handleGatewayEvent", String::class.java, String::class.java,
        ).apply { isAccessible = true }.invoke(manager, "question.requested", payload)
        return received
    }

    @Test
    fun requestedQuestionCarriesGatewayCreatedAt() {
        val question = dispatchQuestion(
            """{"id":"q1","status":"pending","createdAtMs":1700000000123,"expiresAtMs":1700003600000,
               "questions":[{"question":"Continue?","header":"Deploy"}]}""",
        )
        assertEquals(1700000000123L, question?.createdAtMs)
    }

    @Test
    fun missingOrUnusableCreatedAtStaysNullInsteadOfInventingOne() {
        for (createdAt in listOf("", ""","createdAtMs":null""", ""","createdAtMs":"1700000000123"""", ""","createdAtMs":0""")) {
            assertNull(
                "createdAtMs case: $createdAt",
                dispatchQuestion(
                    """{"id":"q1","status":"pending","expiresAtMs":1700003600000,
                       "questions":[{"question":"Continue?"}]$createdAt}""",
                )?.createdAtMs,
            )
        }
    }

    @Test
    fun questionTimeUsesTheSameLocalRenderingAsNotices() {
        // now is 2023-11-14 23:13:20 UTC; a same-day timestamp shows the time only.
        assertEquals("17:01:23", NoticeTime.format(1_699_981_283_000L, Locale.US, utc, now))
        assertEquals(
            "2023-11-13 17:01:23",
            NoticeTime.format(1_699_894_883_000L, Locale.US, utc, now),
        )
        assertEquals(NoticeTime.UNKNOWN, NoticeTime.format(null, Locale.US, utc, now))
    }
}
