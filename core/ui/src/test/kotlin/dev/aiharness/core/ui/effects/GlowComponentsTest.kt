package dev.aiharness.core.ui.effects

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlowComponentsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun physicalTapReachesButtonUnderBorderAndPill() {
        var taps = 0
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.size(240.dp, 180.dp)) {
                        Button(
                            onClick = { taps++ },
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).testTag("under-glow"),
                        ) { Text("Underlying button") }
                        RunGlowOverlay(
                            GlowState(GlowEngine.LOCAL, GlowPhase.STREAMING),
                            modifier = Modifier.testTag("overlay"),
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("overlay").assertExists()
        compose.onNodeWithTag("under-glow").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test
    fun touchGlowObservesWithoutConsumingButtonTapOrTextFieldFocus() {
        var taps = 0
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    HomeTouchGlow(enabled = true) {
                        Column {
                            var input by remember { mutableStateOf("") }
                            Button(onClick = { taps++ }, modifier = Modifier.testTag("glow-button")) { Text("Tap") }
                            OutlinedTextField(input, { input = it }, modifier = Modifier.testTag("glow-input"))
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("glow-button").performTouchInput { click() }
        val input = compose.onNodeWithTag("glow-input")
        input.performTouchInput { click() }
        input.performTextInput("hello")
        input.assertTextEquals("hello", includeEditableText = true)
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test
    fun finishedRunRetainsOverlayThroughFadeThenRemovesIt() {
        var running by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    RunGlowOverlay(
                        if (running) GlowState(GlowEngine.CLOUD, GlowPhase.AWAITING_APPROVAL) else null,
                        modifier = Modifier.testTag("overlay"),
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithTag("overlay").assertExists()
        compose.runOnIdle {
            running = false
            Snapshot.sendApplyNotifications()
        }
        // Deliver the state change and start the fade before checking its duration.
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(448)
        compose.onNodeWithTag("overlay").assertExists()
        compose.mainClock.advanceTimeBy(96)
        compose.onNodeWithTag("overlay").assertDoesNotExist()
    }

    @Test
    fun clearingTheRunDoesNotRestartAnErrorFlash() {
        var running by mutableStateOf(true)
        var error by mutableStateOf(false)
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    RunGlowOverlay(
                        if (running) GlowState(GlowEngine.CLOUD, GlowPhase.AWAITING_APPROVAL) else null,
                        error = error,
                        modifier = Modifier.testTag("overlay"),
                    )
                }
            }
        }
        compose.onNodeWithTag("overlay").assertExists()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            error = true
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeBy(240)
        compose.runOnIdle {
            running = false
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeBy(160)
        compose.onNodeWithTag("overlay").assertExists()
        compose.mainClock.advanceTimeBy(240)
        compose.onNodeWithTag("overlay").assertDoesNotExist()
    }

    @Test
    fun localStreamingPublishesAbout30MotionFramesPerSecond() {
        val writes = steadyMotionWrites(GlowEngine.LOCAL)
        assertTrue("Expected 30–31 local writes but got $writes", writes in 30..31)
    }

    @Test
    fun cloudStreamingPublishesAbout60MotionFramesPerSecond() {
        val writes = steadyMotionWrites(GlowEngine.CLOUD)
        assertTrue("Expected 60–63 cloud writes but got $writes", writes in 60..63)
    }

    @Test
    fun staticLocalStreamingPublishesNoSteadyMotionFrames() {
        assertEquals(0, steadyMotionWrites(GlowEngine.LOCAL, static = true))
    }

    private fun steadyMotionWrites(engine: GlowEngine, static: Boolean = false): Int {
        var writes = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    val state = GlowState(engine, GlowPhase.STREAMING)
                    val onWrite: () -> Unit = { writes++ }
                    if (static) {
                        RunGlowOverlayContent(state, animateWhileRunning = false, onMotionFrameWritten = onWrite)
                    } else {
                        RunGlowOverlayContent(state, onMotionFrameWritten = onWrite)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(640) // Let the fade-in finish before measuring steady state.
        val before = compose.runOnIdle { writes }
        compose.mainClock.advanceTimeBy(1_000, ignoreFrameDuration = true)
        return compose.runOnIdle { writes - before }
    }

    @Test
    fun idleOverlayHasNoLayoutNode() {
        compose.setContent { AiHarnessTheme { RunGlowOverlay(null, modifier = Modifier.testTag("idle-glow")) } }
        compose.onNodeWithTag("idle-glow").assertDoesNotExist()
    }
}
