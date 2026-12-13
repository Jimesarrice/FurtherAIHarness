package dev.aiharness.core.ui.components

import android.view.Window
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.DarkExtendedColors
import dev.aiharness.core.ui.theme.LightExtendedColors
import dev.aiharness.core.ui.theme.LocalLiquidGlassEnabled
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedComponentsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun switchRowTogglesFromTheWholeRow() {
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            AiHarnessTheme {
                var checked by remember { mutableStateOf(false) }
                GroupedSwitchRow("Use cloud", checked, { checked = it; changes += it }, tag = "cloud")
            }
        }
        compose.onNodeWithTag("cloud").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("cloud").performClick().assertIsOff()
        compose.runOnIdle { assertEquals(listOf(true, false), changes) }
    }

    @Test
    fun glassSwitchUpdatesThemeAndRetainsRowSemanticsWithReducedMotion() {
        var glass by mutableStateOf(false)
        var glassInTheme = false
        compose.setContent {
            AiHarnessTheme(liquidGlassEnabled = glass) {
                val provided = LocalLiquidGlassEnabled.current
                SideEffect { glassInTheme = provided }
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    GroupedSwitchRow("Liquid glass", glass, { glass = it }, tag = "glass", glassStyle = true)
                }
            }
        }
        val row = compose.onNodeWithTag("glass")
        row.assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertTrue(glassInTheme) }
        row.performClick().assertIsOff()
        compose.runOnIdle { assertEquals(false, glassInTheme) }
    }

    @Test
    fun settingsValuesStackBelowTheirLabelsAtLargeFontOnCompactScreens() {
        val title = "Default inference route"
        val value = "Use the selected provider for online models"
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, 2f),
                    LocalSettingsRowIcon provides { _, _ -> SettingsIcon.Sliders },
                ) {
                    Column(Modifier.width(360.dp)) { NavRow(title, value) {} }
                }
            }
        }
        val titleBounds = compose.onNodeWithText(title, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val valueBounds = compose.onNodeWithText(value, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val iconBounds = compose.onNodeWithTag("settings-svg-Sliders", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(iconBounds.right < titleBounds.left)
        assertTrue(valueBounds.top >= titleBounds.bottom)
        assertEquals(titleBounds.left, valueBounds.left)
    }

    @Test
    fun segmentedControlReportsIndexAndExposesSelection() {
        val changes = mutableListOf<Int>()
        compose.setContent {
            AiHarnessTheme {
                var index by remember { mutableIntStateOf(0) }
                SegmentedControl(listOf("System", "Local", "Cloud"), index, { index = it; changes += it })
            }
        }
        compose.onNodeWithTag("segmented-control-0").assertIsSelected()
        compose.onNodeWithTag("segmented-control-2").assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithTag("segmented-control-0").assertIsNotSelected()
        compose.runOnIdle { assertEquals(listOf(2), changes) }
    }

    @Test
    fun animatedSheetDismissActionNotifiesCaller() {
        var dismissals = 0
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    var visible by remember { mutableStateOf(true) }
                    if (visible) AppSheet(onDismissRequest = { dismissals++; visible = false }) { Text("Sheet body") }
                }
            }
        }
        compose.onNodeWithText("Sheet body").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss) { it() }
        compose.onNodeWithText("Sheet body").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test
    fun reducedMotionSheetRendersWithoutWindowAnimationAndDismisses() {
        var window: Window? = null
        var dismissals = 0
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    var visible by remember { mutableStateOf(true) }
                    if (visible) AppSheet(onDismissRequest = { dismissals++; visible = false }) {
                        val view = LocalView.current
                        SideEffect { window = (view.parent as? DialogWindowProvider)?.window }
                        Text("Static sheet body")
                    }
                }
            }
        }
        val body = compose.onNodeWithText("Static sheet body").assertIsDisplayed()
        val sheet = compose.onNodeWithTag("app-sheet")
        val initialBounds = sheet.getUnclippedBoundsInRoot()
        compose.runOnIdle { assertEquals(0, requireNotNull(window).attributes.windowAnimations) }
        compose.mainClock.advanceTimeBy(500)
        assertEquals(initialBounds, sheet.getUnclippedBoundsInRoot())
        sheet.performSemanticsAction(SemanticsActions.Dismiss) { it() }
        body.assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test
    fun confirmWriteCardDisplaysFieldsAndDispatchesAllActions() {
        val actions = mutableListOf<String>()
        compose.setContent {
            AiHarnessTheme {
                ConfirmWriteCard(
                    "Save draft",
                    listOf("File name" to "Meeting notes", "Folder" to "Library"),
                    source = "Conversation",
                    onConfirm = { actions += "confirm" },
                    onEdit = { actions += "edit" },
                    onCancel = { actions += "cancel" },
                )
            }
        }
        listOf("Save draft", "File name", "Meeting notes", "Folder", "Library").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("Conversation", substring = true).assertIsDisplayed()
        listOf("confirm", "edit", "cancel").forEach { compose.onNodeWithTag("confirm-write-$it").performClick() }
        compose.runOnIdle { assertEquals(listOf("confirm", "edit", "cancel"), actions) }
    }

    @Test
    fun navRowDispatchesClick() {
        var clicks = 0
        compose.setContent { AiHarnessTheme { NavRow("Processing route", "Local", tag = "route") { clicks++ } } }
        compose.onNodeWithTag("route").performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun compactValuesAlignWithTheTrailingContentEdge() {
        compose.setContent {
            AiHarnessTheme {
                Column {
                    ValueRow("Source", "Device", tag = "source")
                    NavRow("Route", "Local", tag = "route") {}
                }
            }
        }
        fun assertTrailingGap(rowTag: String, value: String, expectedGapDp: Float) {
            val row = compose.onNodeWithTag(rowTag).getUnclippedBoundsInRoot()
            val text = compose.onNodeWithText(value, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(expectedGapDp, (row.right - text.right).value, 1.dp.value)
        }
        assertTrailingGap("source", "Device", Tokens.spaceLg.value)
        val navGap = Tokens.spaceLg + Tokens.iconSm + Tokens.spaceSm
        assertTrailingGap("route", "Local", navGap.value)
    }

    @Test
    fun destructiveRowUsesTheThemeDestructiveColor() {
        for (colors in listOf(LightExtendedColors, DarkExtendedColors)) {
            assertEquals(colors.destructive, destructiveRowColor(colors))
        }
    }
}
