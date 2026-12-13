package dev.aiharness.ui

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.device.SessionArchiveService
import dev.aiharness.feature.chat.SessionRestoreNotice
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

@HiltViewModel
internal class SessionArchiveUiDependencies @Inject constructor(val service: SessionArchiveService) : ViewModel() {
    val archives = service.observeArchives()
}

internal fun showNewChatGroup(newChatId: String?, sessionId: String, committed: Boolean?): Boolean =
    newChatId == sessionId && committed == false

/** Ignore completion for other routes, including a reopened entry with the same session ID. */
internal suspend fun <Entry : Any> removeForSessionNavigation(
    entry: Entry?,
    removesCurrentChat: Boolean,
    currentEntry: () -> Entry?,
    remove: suspend () -> Boolean,
    onRemoved: () -> Unit,
    leave: () -> Unit,
) {
    check(remove()) { "Session was not removed" }
    onRemoved()
    if (entry != null && removesCurrentChat && currentEntry() === entry) leave()
}

internal suspend fun restoreForSessionDrawer(
    id: String,
    restore: suspend (String) -> SessionArchiveService.RestoreResult,
    reloadDraft: suspend (String) -> Unit,
): SessionRestoreNotice {
    val restored = restore(id)
    val draftRefreshPending = try {
        reloadDraft(restored.sessionId)
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The active row was committed. A refresh exception must not report that restore rolled back.
        true
    }
    return SessionRestoreNotice(restored.cleanupPending, draftRefreshPending)
}
