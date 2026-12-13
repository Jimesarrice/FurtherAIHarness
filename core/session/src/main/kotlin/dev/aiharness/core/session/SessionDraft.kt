package dev.aiharness.core.session

import dev.aiharness.core.engine.LocalContentSource

/** Host-owned draft snapshot. Revision distinguishes even edits that return to identical text. */
data class SessionDraft(
    val text: String = "",
    val localSources: Set<LocalContentSource> = emptySet(),
    val revision: String = "",
)
