package dev.aiharness.ui.device

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.aiharness.ui.createRobolectricComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceScreenTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun disabledWithoutModelThenCanStartAndStopWithStatusAndOutput() {
        val model = "synthetic-device-test-model-with-long-name.gguf"
        val partialOutput = "Synthetic partial output."
        val actions = mutableListOf<String>()
        var state by mutableStateOf(fixture)
        show(ThemeMode.LIGHT) {
            DeviceScreenContent(
                state = state,
                onManageModels = {
                    actions += "models"
                    state = state.copy(selectedModel = model)
                },
                onRun = {
                    actions += "run"
                    state = state.copy(busy = true, phase = DevicePhase.RUNNING, output = partialOutput)
                },
                onStop = {
                    actions += "stop"
                    state = state.copy(busy = false, phase = DevicePhase.IDLE)
                },
                onCopyBenchmark = { error("There is no result to copy") },
            )
        }
        visible(hasText(text(R.string.device_selftest_no_model)) and hasClickAction()).assertIsEnabled()
        action(R.string.device_selftest_run).assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
        action(R.string.settings_p1_local_test_picker).performTouchInput { click() }
        visible(hasText(model) and hasClickAction())
        action(R.string.device_selftest_run).assertIsEnabled().performTouchInput { click() }
        visible(hasText(text(R.string.device_status_running)))
        visible(hasText(partialOutput))
        compose.onNode(hasText(text(R.string.device_selftest_run)) and hasClickAction()).assertDoesNotExist()
        action(R.string.device_selftest_stop).assertIsEnabled().performTouchInput { click() }
        compose.onNodeWithText(text(R.string.device_status_running)).assertDoesNotExist()
        action(R.string.device_selftest_run).assertIsEnabled()

        compose.runOnIdle { state = fixture.copy(busy = true, phase = DevicePhase.IMPORTING) }
        visible(hasText(text(R.string.device_status_importing)))
        action(R.string.device_selftest_stop).assertIsEnabled().performTouchInput { click() }
        action(R.string.device_selftest_run).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("models", "run", "stop", "stop"), actions) }
    }

    @Test
    fun latestResultAndErrorAreReachableAndOnlyManualCopyEmitsExactReport() {
        val latest = RunUi("synthetic-latest.gguf", "CPU", 0, 125, 12.3456, 16, "length")
        val output = "Synthetic completed output."
        val error = (1..8).joinToString("\n") { "Fixture error line $it" }
        var state by mutableStateOf(fixture.copy(lastRun = latest.copy(model = "synthetic-previous.gguf")))
        val reports = mutableListOf<String>()
        show(ThemeMode.DARK) {
            DeviceScreenContent(state, {}, {}, {}, reports::add)
        }
        action(R.string.device_copy_benchmark)
        compose.runOnIdle {
            assertTrue(reports.isEmpty())
            state = state.copy(lastRun = latest, output = output, error = error)
        }
        visible(hasText(error))
        visible(hasText(output))
        visible(hasText("${latest.model} · CPU · ${text(R.string.device_route_layers_value, 0)} · 125 ms · 12.35 tok/s · 16 tokens · length"))
        compose.onNodeWithText(text(R.string.device_benchmark_copied)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(reports.isEmpty()) }
        action(R.string.device_copy_benchmark).assertIsEnabled().performTouchInput { click() }
        visible(hasText(text(R.string.device_benchmark_copied)))
        visible(hasText("CPU (Synthetic backend description)"))
        visible(hasText(text(R.string.device_benchmark_copied)))
        compose.runOnIdle {
            assertEquals(
                listOf(
                    "Further AI Harness 性能基准",
                    "版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                    "设备：Synthetic device · Synthetic SoC",
                    "系统：API 34 · arm64-v8a",
                    "内存：2048/4096 MB",
                    "启动到首帧：92 ms",
                    "进程 PSS：256 MB",
                    "端侧模型：synthetic-latest.gguf",
                    "后端：CPU · 0 层",
                    "加载：125 ms",
                    "速度：12.35 tok/s · 16 tokens · length",
                    "存储可用：5 GB",
                ).joinToString("\n"),
                reports.single(),
            )
            state = state.copy(lastRun = latest.copy(loadMs = 126))
        }
        action(R.string.device_copy_benchmark)
        compose.onNodeWithText(text(R.string.device_benchmark_copied)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, reports.size) }
    }

    private fun show(theme: ThemeMode, content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme(mode = theme) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    content()
                }
            }
        }
    }

    private fun text(id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id, *args)

    private fun action(id: Int) = visible(hasText(text(id)) and hasClickAction()).also { node ->
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp, "Touch target: $bounds")
    }

    private fun visible(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(matcher)
        val node = compose.onNode(matcher).performScrollTo().assertIsDisplayed()
        val bounds = node.getUnclippedBoundsInRoot()
        val viewport = list.getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= viewport.left && bounds.right <= viewport.right, "$bounds outside $viewport")
        assertTrue(bounds.top >= viewport.top && bounds.bottom <= viewport.bottom, "$bounds outside $viewport")
        return node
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
        backends = listOf(BackendUi("CPU", "Synthetic backend description")),
    )
}
