package dev.aiharness.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.ui.createRobolectricComposeRule
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SetupChecklistStatusTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun permissionIconsUpdateOnRefreshAndRowsKeepTextAndClickAction() {
        var calendarGranted by mutableStateOf(false)
        val destinations = mutableListOf<String>()
        compose.setContent {
            AiHarnessTheme {
                SettingsRowAppearance("setup") {
                    SetupChecklistContent(
                        SetupChecklist(
                            rows = listOf(setupPermissionRow("日历", calendarGranted), setupPermissionRow("通知", true)),
                            refresh = { calendarGranted = true },
                        ),
                        open = { destinations += it },
                    )
                }
            }
        }

        val calendar = compose.onNodeWithTag("日历")
        calendar.assertTextContains("待授权")
        val warning = iconInRow("日历", "setup-status-Warning").assertIsDisplayed()
        assertNull(warning.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription))
        iconInRow("日历", "settings-svg-Setup").assertDoesNotExist()
        compose.onNodeWithTag("通知").assertTextContains("已授权")
        iconInRow("通知", "setup-status-Check").assertIsDisplayed()

        calendar.performClick()
        compose.runOnIdle { assertEquals(listOf("settings/permissions"), destinations) }
        compose.onNodeWithTag("刷新状态").performClick()
        calendar.assertTextContains("已授权")
        iconInRow("日历", "setup-status-Check").assertIsDisplayed()
        warning.assertDoesNotExist()
    }

    @Test
    fun mediaOnlyShowsReadyWhenEveryRouteIsConfigured() {
        val partial = mediaSetupRow("configured", modeCount = 5, missingRoutes = 2)
        assertEquals("已配置 3 / 5 种模式", partial.summary)
        assertEquals(SetupStatus.PENDING, partial.status)
        assertEquals(SetupStatus.PENDING, mediaSetupRow("credential_required", 5, 0).status)
        assertEquals(SetupStatus.PENDING, mediaSetupRow("route_setup_required", 5, 5).status)
        assertEquals(SetupStatus.READY, mediaSetupRow("configured", 5, 0).status)
    }

    @Test
    fun disabledServiceShowsWarningWithoutIncreasingPendingCount() {
        val disabled = mediaSetupRow("disabled", modeCount = 5, missingRoutes = 0)
        val checklist = SetupChecklist(rows = listOf(disabled))
        compose.setContent {
            AiHarnessTheme {
                Column {
                    Text(checklist.pendingLabel())
                    SetupChecklistContent(checklist, open = {})
                }
            }
        }

        compose.onNodeWithText("0 pending").assertIsDisplayed()
        compose.onNodeWithTag(disabled.title).assertTextContains("服务已关闭")
        iconInRow(disabled.title, "setup-status-Warning").assertIsDisplayed()
    }

    private fun iconInRow(row: String, tag: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true)
}
