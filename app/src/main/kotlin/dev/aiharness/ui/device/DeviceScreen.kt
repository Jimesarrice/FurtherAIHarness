package dev.aiharness.ui.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import java.util.Locale

@Composable
fun DeviceScreen(
    modifier: Modifier = Modifier,
    viewModel: DeviceViewModel = hiltViewModel(),
    onManageModels: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    DeviceScreenContent(
        state = state,
        onManageModels = onManageModels,
        onRun = viewModel::runSelfTest,
        onStop = viewModel::stopRun,
        onCopyBenchmark = { report ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("benchmark", report))
        },
        modifier = modifier,
    )
}

@Composable
internal fun DeviceScreenContent(
    state: DeviceUiState,
    onManageModels: () -> Unit,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onCopyBenchmark: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val run = state.lastRun
    // Keep confirmation while scrolling; clear it when the result changes.
    var copied by remember(run) { mutableStateOf(false) }
    GroupedList(modifier) {
        item("self-test") {
            SelfTestSection(state, onManageModels, onRun, onStop)
        }
        state.error?.let { error ->
            item("error") {
                GroupedSection(header = stringResource(R.string.device_error)) {
                    row { DiagnosticText(error, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        if (run != null) {
            item("result") {
                val speed = if (run.tokPerSec > 0) String.format(Locale.ROOT, "%.2f", run.tokPerSec) else "-"
                GroupedSection(header = stringResource(R.string.device_group_last_result)) {
                    row {
                        DiagnosticText(
                            "${run.model} · ${run.kind} · " +
                                "${stringResource(R.string.device_route_layers_value, run.nGpuLayers)} · " +
                                "${run.loadMs} ms · $speed tok/s · ${run.tokens} tokens · ${run.finish}",
                        )
                    }
                    row {
                        Column(
                            modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                        ) {
                            AppButton(
                                text = stringResource(R.string.device_copy_benchmark),
                                onClick = {
                                    onCopyBenchmark(benchmarkReport(state, run, speed))
                                    copied = true
                                },
                                style = AppButtonStyle.Tinted,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (copied) {
                                Text(
                                    stringResource(R.string.device_benchmark_copied),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    style = AppType.Footnote,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (state.output.isNotBlank()) {
            item("output") {
                GroupedSection(header = stringResource(R.string.device_selftest_output)) {
                    row { DiagnosticText(state.output) }
                }
            }
        }
        syntheticDictationDiagnosticItem()
        item("hardware") {
            HardwareSection(state)
        }
    }
}

@Composable
private fun SelfTestSection(
    state: DeviceUiState,
    onManageModels: () -> Unit,
    onRun: () -> Unit,
    onStop: () -> Unit,
) {
    val phaseLabel = when (state.phase) {
        DevicePhase.IDLE -> null
        DevicePhase.IMPORTING -> stringResource(R.string.device_status_importing)
        DevicePhase.RUNNING -> stringResource(R.string.device_status_running)
    }
    GroupedSection(
        header = stringResource(R.string.device_group_selftest),
        footer = stringResource(R.string.device_selftest_hint),
    ) {
        row {
            NavRow(
                title = stringResource(R.string.settings_p1_local_test_picker),
                subtitle = state.selectedModel ?: stringResource(R.string.device_selftest_no_model),
                onClick = onManageModels,
            )
        }
        row {
            AppButton(
                text = stringResource(if (state.busy) R.string.device_selftest_stop else R.string.device_selftest_run),
                onClick = if (state.busy) onStop else onRun,
                style = if (state.busy) AppButtonStyle.Tinted else AppButtonStyle.Filled,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                enabled = state.busy || state.selectedModel != null,
            )
        }
        if (phaseLabel != null) {
            row {
                DiagnosticText(phaseLabel, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}

@Composable
private fun HardwareSection(state: DeviceUiState) {
    GroupedSection(header = stringResource(R.string.device_group_hardware)) {
        // Use wrapping label/value rows: ABI, backend descriptions and model names can be long.
        row { InfoRow(stringResource(R.string.device_hardware_model), state.deviceModel) }
        row { InfoRow(stringResource(R.string.device_hardware_soc), state.soc) }
        row { InfoRow(stringResource(R.string.device_hardware_android), "API ${state.sdk} · ${state.abi}") }
        row {
            InfoRow(
                stringResource(R.string.device_hardware_ram),
                stringResource(R.string.device_ram_value, state.availMemMb, state.totalMemMb),
            )
        }
        row { InfoRow(stringResource(R.string.device_hardware_storage), state.storageFree) }
        row { InfoRow(stringResource(R.string.device_startup), if (state.startupMs > 0) "${state.startupMs} ms" else "-") }
        row { InfoRow(stringResource(R.string.device_pss), if (state.pssMb > 0) "${state.pssMb} MB" else "-") }
        row {
            InfoRow(
                stringResource(R.string.device_hardware_backends),
                state.backends.joinToString(" · ") { "${it.name} (${it.description})" }
                    .ifBlank { stringResource(R.string.device_backends_empty) },
            )
        }
    }
}

@Composable
private fun DiagnosticText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = AppTheme.extendedColors.secondaryLabel,
) {
    Text(
        text,
        modifier = modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
        style = AppType.Subhead,
        color = color,
    )
}

private fun benchmarkReport(state: DeviceUiState, run: RunUi, speed: String): String = buildString {
    appendLine("Further AI Harness 性能基准")
    appendLine("版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
    appendLine("设备：${state.deviceModel} · ${state.soc}")
    appendLine("系统：API ${state.sdk} · ${state.abi}")
    appendLine("内存：${state.availMemMb}/${state.totalMemMb} MB")
    appendLine("启动到首帧：${state.startupMs} ms")
    appendLine("进程 PSS：${state.pssMb} MB")
    appendLine("端侧模型：${run.model}")
    appendLine("后端：${run.kind} · ${run.nGpuLayers} 层")
    appendLine("加载：${run.loadMs} ms")
    appendLine("速度：$speed tok/s · ${run.tokens} tokens · ${run.finish}")
    append("存储可用：${state.storageFree}")
}
