package dev.aiharness.ui.device

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SyntheticDictationDiagnosticTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun realDebugEntryIsIdleUntilTappedAndShowsFixtureResult() {
        show(ThemeMode.LIGHT)
        visible(hasText(text(R.string.synthetic_dictation_diagnostic_title)))
        visible(hasText(text(R.string.synthetic_dictation_diagnostic_description)))
        status(R.string.synthetic_dictation_diagnostic_ready)
        absent(R.string.synthetic_dictation_diagnostic_passed)
        absent(R.string.synthetic_dictation_diagnostic_failed)
        val button = action().assertIsEnabled()
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 48.dp && bounds.right - bounds.left >= 48.dp)
        button.performTouchInput { click() }
        status(R.string.synthetic_dictation_diagnostic_passed)
        absent(R.string.synthetic_dictation_diagnostic_failed)
        action().assertIsEnabled().performTouchInput { click() }
        status(R.string.synthetic_dictation_diagnostic_passed)
        action().assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun repeatedTapsDoNotRerunAndLeavingCancelsWithoutRestoringAStaleResult() {
        var starts = 0
        var cancellations = 0
        show(ThemeMode.DARK, run = {
            starts++
            if (starts == 1) {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    cancellations++
                    true // A stale success from a runner that ignores cancellation must not publish.
                }
            } else {
                false
            }
        })
        status(R.string.synthetic_dictation_diagnostic_ready)
        val clickAction = action().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            assertEquals(0, starts)
            clickAction()
            clickAction() // Queued before recomposition can disable the button.
        }
        status(R.string.synthetic_dictation_diagnostic_running)
        action().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, starts)
            showPage = false
        }
        absent(R.string.synthetic_dictation_diagnostic_title)
        compose.runOnIdle {
            assertEquals(1, cancellations)
            showPage = true
        }
        status(R.string.synthetic_dictation_diagnostic_ready)
        absent(R.string.synthetic_dictation_diagnostic_passed)
        compose.runOnIdle { assertEquals(1, starts) }
        action().assertIsEnabled().performTouchInput { click() }
        status(R.string.synthetic_dictation_diagnostic_failed)
        compose.runOnIdle { assertEquals(2, starts) }
    }

    private var showPage by mutableStateOf(true)

    private fun show(theme: ThemeMode, run: (suspend () -> Boolean)? = null) {
        compose.setContent {
            AiHarnessTheme(mode = theme) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    if (showPage) {
                        if (run == null) {
                            DeviceScreenContent(fixture, {}, {}, {}, {})
                        } else {
                            CompositionLocalProvider(LocalSyntheticDictationDiagnostic provides run) {
                                DeviceScreenContent(fixture, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
        }
    }

    private fun text(id: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(id)

    private fun absent(id: Int) = compose.onNodeWithText(text(id)).assertDoesNotExist()

    private fun action() = visible(hasText(text(R.string.synthetic_dictation_diagnostic_run)) and hasClickAction())

    private fun status(id: Int) = visible(
        hasText(text(id)) and SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
    )

    private fun visible(matcher: SemanticsMatcher) = compose.onNode(hasScrollAction()).let { list ->
        list.performScrollToNode(matcher)
        compose.onNode(matcher).performScrollTo().assertIsDisplayed().also { node ->
            val bounds = node.getUnclippedBoundsInRoot()
            val viewport = list.getUnclippedBoundsInRoot()
            assertTrue(bounds.left >= viewport.left && bounds.right <= viewport.right, "$bounds outside $viewport")
            assertTrue(bounds.top >= viewport.top && bounds.bottom <= viewport.bottom, "$bounds outside $viewport")
        }
    }

    private val fixture = DeviceUiState(
        deviceModel = "Synthetic device",
        soc = "Synthetic SoC",
        sdk = 34,
        abi = "arm64-v8a",
        availMemMb = 2048,
        totalMemMb = 4096,
        startupMs = 92,
        pssMb = 256,
        storageFree = "5 GB",
        backends = emptyList(),
    )
}
