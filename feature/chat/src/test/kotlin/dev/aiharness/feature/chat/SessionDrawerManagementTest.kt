package dev.aiharness.feature.chat

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.archive.SessionWriteBarrier
import dev.aiharness.core.data.db.SessionArchiveEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.data.repo.SessionDeletionPreview
import dev.aiharness.core.data.settings.SessionListPreferences
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w420dp-h920dp")
class SessionDrawerManagementTest {
    @get:Rule val compose = createComposeRule()

    private fun session(id: String, title: String = id, group: String? = null) =
        SessionEntity(id, null, title, null, createdAt = 1, updatedAt = 1, groupId = group)

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)
    private fun outcome(id: String, res: Int, restore: Boolean = false) {
        val prefix = if (restore) "drawer-restore-result-" else "drawer-result-"
        compose.onNodeWithTag("$prefix$id").assert(SemanticsMatcher("contains translated outcome") { node ->
            node.children.any { hasText(string(res)).matches(it) } || hasText(string(res)).matches(node)
        })
    }

    @Test fun longPressTogglesSelectionAndCancelRestoresRowMenus() {
        val opened = mutableListOf<String>()
        compose.setContent { AiHarnessTheme {
            SessionDrawer(listOf(session("a"), session("b")), null, null, "App", "2.1", {}, {}, { opened += it }, {},
                onDeleteSession = { _, _ -> }, previewDeletion = { error("unexpected preview") })
        } }
        compose.onNodeWithTag("session-row-a").performTouchInput { longClick() }
        compose.onNodeWithTag("session-row-a").assertIsSelected()
        compose.onNodeWithTag("session-row-b").performClick()
        compose.onNodeWithTag("session-row-b").assertIsSelected()
        compose.onNodeWithTag("session-more-a").assertDoesNotExist()
        compose.onNodeWithTag("drawer-selection-cancel").performClick()
        compose.onNodeWithTag("drawer-batch-more").assertDoesNotExist()
        compose.onNodeWithTag("session-more-a").assertExists()
        compose.onNodeWithTag("session-row-b").performClick()
        compose.runOnIdle { assertEquals(listOf("b"), opened) }
    }

    @Test fun batchArchiveContinuesAfterBusyAndFailure() {
        val touched = mutableListOf<String>()
        compose.setContent { AiHarnessTheme {
            SessionDrawer(listOf(session("a"), session("b"), session("c")), null, null, "App", "2.1", {}, {}, {}, {},
                onDeleteSession = { _, _ -> }, previewDeletion = { error("unexpected preview") }, onArchiveSession = { id ->
                    touched += id
                    when (id) {
                        "a" -> throw SessionWriteBarrier.Busy()
                        "b" -> error("synthetic failure")
                    }
                })
        } }
        compose.onNodeWithTag("session-row-a").performTouchInput { longClick() }
        listOf("b", "c").forEach { compose.onNodeWithTag("session-row-$it").performClick() }
        compose.onNodeWithTag("drawer-batch-more").performClick()
        compose.onNodeWithTag("drawer-batch-archive").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), touched) }
        compose.onNodeWithText(string(R.string.drawer_archive)).performClick()
        outcome("a", R.string.drawer_operation_busy)
        outcome("b", R.string.drawer_operation_failed)
        outcome("c", R.string.drawer_operation_done)
        compose.runOnIdle { assertEquals(listOf("a", "b", "c"), touched) }
    }

    @Test fun batchDeleteRetryRechecksAndRequiresConfirmationOfNewFingerprints() {
        val previews = mutableListOf<String>()
        val deletions = mutableListOf<Pair<String, String>>()
        compose.setContent { AiHarnessTheme {
            SessionDrawer(listOf(session("a"), session("b"), session("c")), null, null, "App", "2.1", {}, {}, {}, {},
                previewDeletion = { id ->
                    previews += id
                    val attempt = previews.count { it == id }
                    if (id == "c" && attempt == 1) throw SessionWriteBarrier.Busy()
                    SessionDeletionPreview(fingerprint = "$id-$attempt", meeting = id == "b", originals = 1, shared = 1)
                }, onDeleteSession = { id, fingerprint ->
                    deletions += id to fingerprint
                    if (id == "b" && fingerprint == "b-1") error("fixture: fingerprint changed")
                })
        } }
        compose.onNodeWithTag("session-row-a").performTouchInput { longClick() }
        listOf("b", "c").forEach { compose.onNodeWithTag("session-row-$it").performClick() }
        compose.onNodeWithTag("drawer-batch-more").performClick()
        compose.onNodeWithTag("drawer-batch-delete").performClick()
        compose.runOnIdle {
            assertEquals(listOf("a", "b", "c"), previews)
            assertEquals(emptyList<Pair<String, String>>(), deletions)
        }
        compose.onNodeWithText(string(CoreR.string.session_trash_confirm)).performClick()
        outcome("a", R.string.drawer_operation_done)
        outcome("b", R.string.drawer_operation_failed)
        outcome("c", R.string.drawer_operation_busy)
        val first = listOf("a" to "a-1", "b" to "b-1")
        compose.runOnIdle { assertEquals(first, deletions) }

        compose.onNodeWithText(string(CoreR.string.session_trash_rechecking)).performClick()
        compose.runOnIdle {
            assertEquals(listOf("a", "b", "c", "b", "c"), previews)
            assertEquals(first, deletions)
        }
        outcome("a", R.string.drawer_operation_done)
        compose.onNodeWithText(string(CoreR.string.session_trash_confirm)).performClick()
        listOf("a", "b", "c").forEach { outcome(it, R.string.drawer_operation_done) }
        compose.runOnIdle { assertEquals(first + listOf("b" to "b-2", "c" to "c-2"), deletions) }
    }

    @Test fun searchingRevealsCollapsedMatchesWithoutChangingSavedCollapse() {
        val prefs = mutableStateOf(SessionListPreferences())
        val group = SessionGroupEntity("g", "Fixture group", 0)
        compose.setContent { AiHarnessTheme {
            SessionDrawer(listOf(session("a", "Needle", "g"), session("b", "Other")), null, null, "App", "2.1", {}, {}, {}, {},
                onDeleteSession = { _, _ -> }, previewDeletion = { error("unexpected preview") }, groups = listOf(group),
                preferences = prefs.value, onGroupCollapsed = { id, collapse ->
                    prefs.value = prefs.value.copy(collapsedGroupIds = if (collapse) setOf(id) else emptySet())
                })
        } }
        compose.onNodeWithTag("drawer-group-g").performClick()
        compose.onNodeWithTag("session-row-a").assertDoesNotExist()
        compose.onNodeWithTag("session-row-b").assertExists()
        val search = compose.onNodeWithTag("drawer-search")
        search.performTextInput("needle")
        compose.onNodeWithTag("session-row-a").assertExists()
        compose.onNodeWithTag("session-row-b").assertDoesNotExist()
        search.performTextClearance()
        compose.onNodeWithTag("session-row-a").assertDoesNotExist()
        assertEquals(setOf("g"), prefs.value.collapsedGroupIds)
    }

    @Test fun archiveListRestoreShowsCommittedCleanupNotice() {
        val restored = mutableListOf<String>()
        val archives = mutableStateOf(listOf(SessionArchiveEntity("archive", "Archived fixture", 1, "fixture.zip", 1, 2, "0".repeat(64))))
        compose.setContent { AiHarnessTheme {
            SessionDrawer(emptyList(), null, null, "App", "2.1", {}, {}, {}, {}, onDeleteSession = { _, _ -> },
                previewDeletion = { error("unexpected preview") }, archives = archives.value, onRestoreSession = { id ->
                    restored += id
                    archives.value = emptyList()
                    SessionRestoreNotice(cleanupPending = true)
                })
        } }
        compose.onNodeWithTag("drawer-list-more").performClick()
        compose.onNodeWithTag("drawer-archives").performClick()
        compose.onNodeWithTag("drawer-restore-archive").performClick()
        outcome("archive", R.string.drawer_operation_done, restore = true)
        compose.onNodeWithText(string(R.string.drawer_restore_cleanup_pending)).assertExists()
        compose.onNodeWithTag("drawer-restore-archive").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("archive"), restored) }
    }
}
