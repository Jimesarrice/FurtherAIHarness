package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.data.settings.FlatSessionSort
import dev.aiharness.core.data.settings.SessionListPreferences
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PersistentSessionGroupingTest {
    private val groups = listOf(
        SessionGroupEntity("z", "Unset tie", 1),
        SessionGroupEntity("a", "Unset first", 1),
        SessionGroupEntity("b", "Manual first", 2, manualPosition = 0),
    )
    private val rows = listOf(
        row("c", 10, "b", position = 0),
        row("b", 20, "b", position = 1),
        row("z", 50, pinned = true),
        row("a", 50),
        row("d", 30, "deleted", position = 2),
    )

    @Test
    fun `persistent groups precede ungrouped and ignore flat manual ranks`() {
        val prefs = SessionListPreferences(flatSort = FlatSessionSort.MANUAL, collapsedGroupIds = setOf("b"))
        val view = assertIs<SessionListProjection.Grouped>(projectSessionList(rows, groups, prefs, ""))
        assertEquals(listOf("b", "a", "z"), view.groups.map { it.group.id })
        assertEquals(listOf("c", "b"), view.groups.first().sessions.map { it.id })
        assertTrue(view.groups.first().collapsed)
        assertEquals(listOf("d", "a", "z"), view.ungrouped.map { it.id })
        assertTrue(view.ungrouped.first { it.id == "z" }.pinned)
        val before = view.copy()
        val results = assertIs<SessionListProjection.Grouped>(projectSessionList(rows, groups, prefs, "  title-c  "))
        assertEquals(listOf("b"), results.groups.map { it.group.id })
        assertEquals(listOf("c"), results.groups.single().sessions.map { it.id })
        assertFalse(results.groups.single().collapsed)
        assertEquals(before, projectSessionList(rows.reversed(), groups.reversed(), prefs, ""))
    }

    @Test
    fun `flat modes include every session and use stable recent fallback`() {
        val prefs = SessionListPreferences(groupingEnabled = false, flatSort = FlatSessionSort.MANUAL)
        fun ids(mode: SessionListPreferences, query: String = "") =
            assertIs<SessionListProjection.Flat>(projectSessionList(rows, groups, mode, query)).sessions.map { it.id }
        assertEquals(listOf("c", "b", "d", "a", "z"), ids(prefs))
        assertEquals(listOf("c", "b", "d", "a", "z"), ids(prefs.copy(flatSort = FlatSessionSort.RECENT)))
        val modified = rows.map { if (it.id == "z") it.copy(updatedAt = 150) else it }
        val recent = assertIs<SessionListProjection.Flat>(projectSessionList(modified, groups,
            prefs.copy(flatSort = FlatSessionSort.RECENT), ""))
        val manual = assertIs<SessionListProjection.Flat>(projectSessionList(modified, groups, prefs, ""))
        assertEquals(listOf("z", "c", "b", "d", "a"), recent.sessions.map { it.id })
        assertEquals(listOf("c", "b", "d", "z", "a"), manual.sessions.map { it.id })
        assertEquals(listOf("b"), ids(prefs, "TITLE-B"))
    }

    private fun row(id: String, lastUsed: Long, group: String? = null, position: Int? = null, pinned: Boolean = false) =
        SessionEntity(id, null, "Title-$id", null, pinned = pinned, createdAt = 1, updatedAt = 100 - lastUsed,
            groupId = group, manualPosition = position, lastUsedAt = lastUsed)
}
