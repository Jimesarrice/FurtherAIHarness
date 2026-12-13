package dev.aiharness.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.settings.SessionListPreferences
import dev.aiharness.core.ui.theme.AiHarnessTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h560dp-mdpi")
class SessionDrawerHistoryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun reopeningKeepsAllFourSessionsReachableInLastModifiedOrder() {
        val ids = listOf("first", "second", "third", "fourth")
        var sessions by mutableStateOf(ids.mapIndexed { index, id ->
            SessionEntity(id, null, id, null, createdAt = 0, updatedAt = 4L - index)
        })
        var drawerOpen by mutableStateOf(true)
        var selectedId by mutableStateOf<String?>(null)
        var clock = 4L
        compose.setContent {
            AiHarnessTheme {
                SessionDrawer(
                    sessions = sessions,
                    error = null,
                    selectedSessionId = selectedId,
                    appName = "Further AI Harness",
                    versionName = "2.3",
                    onClose = { drawerOpen = false },
                    onNewChat = {},
                    onOpenSession = { selectedId = it },
                    onOpenWorkspace = {},
                    onDeleteSession = { _, _ -> error("Unexpected deletion") },
                    previewDeletion = { error("Unexpected deletion") },
                    onOpenTodo = {},
                    onOpenAutomation = {},
                    preferences = SessionListPreferences(groupingEnabled = false),
                    drawerOpen = drawerOpen,
                )
            }
        }

        for (id in ids.take(2)) {
            compose.onNodeWithTag("session-row-$id").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(id, selectedId)
                clock++
                sessions = sessions.map { if (it.id == id) it.copy(lastUsedAt = clock) else it }
            }
            compose.runOnIdle { drawerOpen = true }
        }

        val list = compose.onNode(hasScrollToIndexAction())
        fun assertOrder(expected: List<String>) {
            expected.forEachIndexed { index, id ->
                list.performScrollToIndex(index)
                compose.onNodeWithTag("session-row-$id").assertIsDisplayed()
            }
        }

        compose.onNodeWithTag("session-row-first").assertIsDisplayed()
        assertOrder(ids)
        compose.onNodeWithTag("session-row-fourth").performClick()
        compose.runOnIdle {
            assertEquals("fourth", selectedId)
            sessions = sessions.map { if (it.id == "fourth") it.copy(updatedAt = ++clock) else it }
        }
        compose.runOnIdle { drawerOpen = true }
        compose.onNodeWithTag("session-row-fourth").assertIsDisplayed()
        assertOrder(listOf("fourth", "first", "second", "third"))
        compose.runOnIdle { assertEquals(ids, sessions.map { it.id }) }
    }
}
