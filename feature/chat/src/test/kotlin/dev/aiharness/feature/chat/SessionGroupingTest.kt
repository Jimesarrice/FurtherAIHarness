package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.SessionEntity
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionGroupingTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-11-15T04:00:00Z").toEpochMilli()
    private val day = 24L * 60 * 60 * 1000

    private fun session(id: String, title: String, ageDays: Long) = SessionEntity(
        id = id,
        assistantId = null,
        title = title,
        modelRef = null,
        createdAt = now - ageDays * day,
        updatedAt = now - ageDays * day,
    )

    @Test
    fun `groups sessions by local calendar day`() {
        assertEquals(SessionGroup.TODAY, sessionGroup(now, now, zone))
        assertEquals(SessionGroup.YESTERDAY, sessionGroup(now - day, now, zone))
        assertEquals(SessionGroup.LAST_7_DAYS, sessionGroup(now - 3 * day, now, zone))
        assertEquals(SessionGroup.EARLIER, sessionGroup(now - 10 * day, now, zone))
    }

    @Test
    fun `future timestamp stays in today instead of disappearing`() {
        assertEquals(SessionGroup.TODAY, sessionGroup(now + day, now, zone))
    }

    @Test
    fun `groupSessions keeps section order and filters by title`() {
        val sessions = listOf(
            session("a", "今天聊 UI", 0),
            session("b", "昨天的 API", 1),
            session("c", "三天前", 3),
            session("d", "很久以前", 12),
        )

        assertEquals(
            listOf(SessionGroup.TODAY, SessionGroup.YESTERDAY, SessionGroup.LAST_7_DAYS, SessionGroup.EARLIER),
            groupSessions(sessions, now = now, zoneId = zone).map { it.group },
        )

        val filtered = groupSessions(sessions, query = "api", now = now, zoneId = zone)
        assertEquals(listOf("b"), filtered.flatMap { section -> section.sessions.map { it.id } })
    }
}
