package dev.aiharness.feature.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationLevelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reducedMotionUsesOnlyTheStaticLevelBar() {
        val reduced = mutableStateOf(false)
        val meter = MutableStateFlow(.4f)
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides reduced.value) { DictationLevel(meter) }
            }
        }
        compose.onNodeWithTag("chat-dictation-level-wave").assertExists()
        compose.runOnIdle { reduced.value = true; meter.value = .8f }
        compose.onNodeWithTag("chat-dictation-level-wave").assertDoesNotExist()
        compose.onNodeWithTag("chat-dictation-level-static").assertExists()
    }
}
