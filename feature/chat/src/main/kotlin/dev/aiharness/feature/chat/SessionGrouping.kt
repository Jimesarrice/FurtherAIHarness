package dev.aiharness.feature.chat

import androidx.annotation.StringRes
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.data.settings.FlatSessionSort
import dev.aiharness.core.data.settings.SessionListPreferences
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal enum class SessionGroup(@param:StringRes val labelRes: Int) {
    TODAY(R.string.drawer_today),
    YESTERDAY(R.string.drawer_yesterday),
    LAST_7_DAYS(R.string.drawer_last_7_days),
    EARLIER(R.string.drawer_earlier),
}

internal data class SessionSection(
    val group: SessionGroup,
    val sessions: List<SessionEntity>,
)

internal fun sessionGroup(
    updatedAt: Long,
    now: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): SessionGroup {
    val today = Instant.ofEpochMilli(now).atZone(zoneId).toLocalDate()
    val updated = Instant.ofEpochMilli(updatedAt).atZone(zoneId).toLocalDate()
    val days = ChronoUnit.DAYS.between(updated, today)
    return when {
        days <= 0L -> SessionGroup.TODAY
        days == 1L -> SessionGroup.YESTERDAY
        days <= 7L -> SessionGroup.LAST_7_DAYS
        else -> SessionGroup.EARLIER
    }
}

internal fun groupSessions(
    sessions: List<SessionEntity>,
    query: String = "",
    now: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<SessionSection> {
    val needle = query.trim()
    val filtered = sessions.filter {
        needle.isEmpty() || it.title.contains(needle, ignoreCase = true)
    }
    return SessionGroup.entries.mapNotNull { group ->
        val members = filtered.filter { sessionGroup(it.updatedAt, now, zoneId) == group }
        if (members.isEmpty()) null else SessionSection(group, members)
    }
}

sealed interface SessionListProjection {
    data class Flat(val sessions: List<SessionEntity>) : SessionListProjection
    data class Grouped(
        val groups: List<PersistentSessionSection>,
        val ungrouped: List<SessionEntity>,
    ) : SessionListProjection
}

data class PersistentSessionSection(
    val group: SessionGroupEntity,
    val sessions: List<SessionEntity>,
    val collapsed: Boolean,
)

private val recentSessions = compareByDescending<SessionEntity> { it.updatedAt }.thenBy { it.id }
private val manualSessions = compareBy<SessionEntity> { it.manualPosition == null }
    .thenBy { it.manualPosition }.then(recentSessions)
private val manualGroups = compareBy<SessionGroupEntity> { it.manualPosition == null }
    .thenBy { it.manualPosition }.thenBy { it.createdAt }.thenBy { it.id }

/** Pure display projection: searching never rewrites a rank or the saved collapse state. */
internal fun projectSessionList(
    sessions: List<SessionEntity>,
    groups: List<SessionGroupEntity>,
    preferences: SessionListPreferences,
    query: String,
): SessionListProjection {
    val needle = query.trim()
    val visible = if (needle.isEmpty()) sessions else sessions.filter { it.title.contains(needle, ignoreCase = true) }
    if (!preferences.groupingEnabled) {
        val order = if (preferences.flatSort == FlatSessionSort.MANUAL) manualSessions else recentSessions
        return SessionListProjection.Flat(visible.sortedWith(order))
    }
    val groupIds = groups.mapTo(hashSetOf()) { it.id }
    val members = visible.sortedWith(recentSessions).groupBy { it.groupId?.takeIf(groupIds::contains) }
    val sections = groups.sortedWith(manualGroups).mapNotNull { group ->
        val rows = members[group.id].orEmpty()
        if (needle.isNotEmpty() && rows.isEmpty()) null
        else PersistentSessionSection(group, rows, needle.isEmpty() && group.id in preferences.collapsedGroupIds)
    }
    return SessionListProjection.Grouped(sections, members[null].orEmpty())
}

internal fun List<String>.moveSessionOrder(id: String, delta: Int): List<String>? {
    require(delta == -1 || delta == 1)
    val from = indexOf(id)
    val to = from + delta
    if (from < 0 || to !in indices) return null
    return toMutableList().apply { add(to, removeAt(from)) }
}
