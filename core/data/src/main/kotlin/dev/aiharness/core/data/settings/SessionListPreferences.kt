package dev.aiharness.core.data.settings

enum class FlatSessionSort(val wireKey: String) {
    RECENT("recent"),
    MANUAL("manual"),
}

data class SessionListPreferences(
    val groupingEnabled: Boolean = true,
    val flatSort: FlatSessionSort = FlatSessionSort.RECENT,
    val collapsedGroupIds: Set<String> = emptySet(),
)
