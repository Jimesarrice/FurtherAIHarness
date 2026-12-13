package dev.aiharness.ui

import dev.aiharness.core.data.archive.SessionWriteBarrier
import dev.aiharness.device.SessionArchiveService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionManagementNavigationTest {
    @Test fun `group picker only opens for an ordinary new session before durable acceptance`() {
        assertTrue(showNewChatGroup("ordinary-new", "ordinary-new", false))
        assertFalse(showNewChatGroup("ordinary-new", "ordinary-new", null))
        assertFalse(showNewChatGroup("ordinary-new", "ordinary-new", true))
        assertFalse(showNewChatGroup("ordinary-new", "other", false))
        assertFalse(showNewChatGroup(null, "meeting-fork-restored-or-existing", false))
    }

    @Test fun `failed and busy removals never leave the current chat`() = runBlocking {
        val entry = Any()
        var leaves = 0
        var removed = 0
        val attempts = listOf<suspend () -> Boolean>({ false }, { throw SessionWriteBarrier.Busy() }, { error("fixture") })
        for (attempt in attempts) {
            val result = runCatching {
                removeForSessionNavigation(entry, true, { entry }, attempt, { removed++ }, { leaves++ })
            }
            assertTrue(result.isFailure)
        }
        assertEquals(0, removed)
        assertEquals(0, leaves)
    }

    @Test fun `success only leaves the original current entry`() = runBlocking {
        val original = Any()
        val newer = Any()
        var current = original
        var leaves = 0
        var removed = 0
        removeForSessionNavigation(original, true, { current }, { current = newer; true }, { removed++ }, { leaves++ })
        removeForSessionNavigation(newer, false, { current }, { true }, { removed++ }, { leaves++ })
        assertEquals(0, leaves)
        removeForSessionNavigation(newer, true, { current }, { true }, { removed++ }, { leaves++ })
        assertEquals(3, removed)
        assertEquals(1, leaves)
    }

    @Test fun `committed restore refreshes that draft even if archive cleanup remains`() = runBlocking {
        val steps = mutableListOf<String>()
        val notice = restoreForSessionDrawer("fixture", { id ->
            steps += "restore:$id"
            SessionArchiveService.RestoreResult(id, cleanupPending = true)
        }, { id -> steps += "reload:$id" })
        assertEquals(listOf("restore:fixture", "reload:fixture"), steps)
        assertTrue(notice.cleanupPending)
        assertFalse(notice.draftRefreshPending)
    }

    @Test fun `failed restore does not reload but post-commit refresh failure is only a warning`() = runBlocking {
        val failed = runCatching {
            restoreForSessionDrawer("fixture", { throw SessionWriteBarrier.Busy() }, { error("must not reload") })
        }
        assertTrue(failed.exceptionOrNull() is SessionWriteBarrier.Busy)
        val notice = restoreForSessionDrawer("fixture", { SessionArchiveService.RestoreResult(it, false) }, {
            error("synthetic draft read error")
        })
        assertFalse(notice.cleanupPending)
        assertTrue(notice.draftRefreshPending)
    }
}
