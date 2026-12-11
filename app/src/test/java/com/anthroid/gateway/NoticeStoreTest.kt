package com.anthroid.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NoticeStoreTest {
    private lateinit var store: NoticeStore

    @Before
    fun setUp() {
        NoticeStore.resetForTest()
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("gateway_notices", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = NoticeStore.get(RuntimeEnvironment.getApplication())
    }

    private fun notice(title: String, sentAtMs: Long? = 1_700_000_000_000L) =
        GatewayNotice(title, "Body of $title", "Agent", sentAtMs)

    @Test
    fun newEntriesAreUnreadAndNewestFirst() {
        store.addNotice(notice("first"))
        store.addNotice(notice("second"))
        val notices = store.notices.value
        assertEquals(listOf("second", "first"), notices.map { it.title })
        assertTrue(notices.all { !it.read })
    }

    @Test
    fun markingOneReadLeavesTheOthersUnread() {
        val first = store.addNotice(notice("first"))
        store.addNotice(notice("second"))
        store.markRead(first.id)
        val notices = store.notices.value
        assertTrue(notices.single { it.title == "first" }.read)
        assertFalse(notices.single { it.title == "second" }.read)
    }

    @Test
    fun readStateAndContentSurviveARestart() {
        val saved = store.addNotice(notice("persisted"))
        store.markRead(saved.id)
        // A new process has no in-memory copy; the store must reload from preferences.
        NoticeStore.resetForTest()
        val reloaded = NoticeStore.get(RuntimeEnvironment.getApplication()).notices.value.single()
        assertEquals("persisted", reloaded.title)
        assertEquals("Body of persisted", reloaded.body)
        assertEquals("Agent", reloaded.sender)
        assertEquals(1_700_000_000_000L, reloaded.sentAtMs)
        assertTrue(reloaded.read)
    }

    @Test
    fun cacheIsCappedAndKeepsTheNewest() {
        repeat(205) { store.addNotice(notice("n$it")) }
        val notices = store.notices.value
        assertEquals(200, notices.size)
        assertEquals("n204", notices.first().title)
    }

    @Test
    fun questionKeepsItsRawOptionsAndGatewayTime() {
        val json = """[{"question":"Deploy?","header":"Release","options":[{"label":"Yes"},{"label":"No"}]}]"""
        val question = store.addQuestion("q-1", "Deploy?", "1 question", json, 1_700_000_123_000L)
        assertEquals(StoredNotice.Kind.QUESTION, question.kind)
        assertEquals("q-1", question.questionId)
        assertEquals(1_700_000_123_000L, question.sentAtMs)
        assertEquals(json, store.notices.value.single().questionsJson)
        assertEquals(
            "[Release] Deploy?\n• Yes\n• No",
            NoticeDetailText.detail(store.notices.value.single()),
        )
    }

    @Test
    fun questionWithoutGatewayTimeAndWithBrokenJsonFallsBackToItsBody() {
        store.addQuestion("q-1", "Deploy?", "Body only", null, null)
        val question = store.notices.value.single()
        assertEquals(null, question.sentAtMs)
        assertEquals(NoticeTime.UNKNOWN, question.displaySendTime())
        assertEquals("Body only", NoticeDetailText.detail(question))
    }

    @Test
    fun repeatedQuestionUpdatesOneRowAndKeepsItsReadState() {
        val first = store.addQuestion("q-1", "Deploy?", "1 question", "[]", 1L)
        store.markRead(first.id)
        store.addQuestion("q-1", "Deploy?", "1 question", "[]", 1L)
        val notices = store.notices.value
        assertEquals(1, notices.size)
        assertTrue(notices.single().read)
    }

    @Test
    fun shadeTapMarksTheQuestionReadByGatewayId() {
        store.addQuestion("q-9", "Deploy?", "1 question", "[]", 1L)
        store.markReadByQuestionId("q-9")
        assertTrue(store.notices.value.single().read)
    }

    @Test
    fun shadeTapOnALegacyNoticeMarksTheMatchingRowRead() {
        store.addNotice(notice("other"))
        store.addNotice(notice("target"))
        store.markReadMatching(GatewayNotice("target", "Body of target", "Agent", 1_700_000_000_000L))
        val notices = store.notices.value
        assertTrue(notices.single { it.title == "target" }.read)
        assertFalse(notices.single { it.title == "other" }.read)
    }
}
