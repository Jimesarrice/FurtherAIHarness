package dev.aiharness.core.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** append-only 事件存储（计划书 §3.4）：seq 递增 / 时间戳 / 按 session 隔离 / 只读快照。 */
class EventStoreTest {

    @Test
    fun appendAssignsIncreasingSeq() {
        val store = InMemoryEventStore(clock = { 1000L })
        val a = store.append("s", SessionEvent.UserMessage("一"))
        val b = store.append("s", SessionEvent.UserMessage("二"))
        val c = store.append("s", SessionEvent.UserMessage("三"))
        assertEquals(1L, a.seq)
        assertEquals(2L, b.seq)
        assertEquals(3L, c.seq)
    }

    @Test
    fun appendAssignsTimestampAndSession() {
        val store = InMemoryEventStore(clock = { 42L })
        val le = store.append("sess-1", SessionEvent.UserMessage("hi"))
        assertEquals(42L, le.timestamp)
        assertEquals("sess-1", le.sessionId)
    }

    @Test
    fun eventsInAppendOrder() {
        val store = InMemoryEventStore()
        store.append("s", SessionEvent.UserMessage("一"))
        store.append("s", SessionEvent.UserMessage("二"))
        val contents = store.events("s").map { (it.event as SessionEvent.UserMessage).content }
        assertEquals(listOf("一", "二"), contents)
    }

    @Test
    fun sessionsIsolated() {
        val store = InMemoryEventStore()
        store.append("a", SessionEvent.UserMessage("A"))
        store.append("b", SessionEvent.UserMessage("B"))
        assertEquals(1, store.events("a").size)
        assertEquals(1, store.events("b").size)
        assertTrue(store.events("c").isEmpty())
    }

    @Test
    fun eventsSnapshotImmutable() {
        val store = InMemoryEventStore()
        store.append("s", SessionEvent.UserMessage("一"))
        val snapshot = store.events("s")
        store.append("s", SessionEvent.UserMessage("二"))
        assertEquals(1, snapshot.size, "已取快照不受后续 append 影响")
        assertEquals(2, store.events("s").size)
    }

    @Test
    fun seqGlobalAcrossSessions() {
        val store = InMemoryEventStore()
        val a = store.append("x", SessionEvent.UserMessage("x"))
        val b = store.append("y", SessionEvent.UserMessage("y"))
        assertTrue(b.seq > a.seq, "seq 全局单调")
    }
}