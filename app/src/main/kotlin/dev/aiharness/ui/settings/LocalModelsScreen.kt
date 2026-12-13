package dev.aiharness.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.BuildConfig
import dev.aiharness.R as AppR
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.ValueRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.DownloadCatalog
import dev.aiharness.device.Qwen4MobiModel
import dev.aiharness.engine.local.BackendKind
import dev.aiharness.ui.device.DevicePhase
import dev.aiharness.ui.device.DeviceViewModel
import dev.aiharness.ui.device.ModelUi
import dev.aiharness.ui.device.Qwen4RuntimeUi
import kotlinx.coroutines.launch

@Composable
internal fun LocalModelsScreen(viewModel: DeviceViewModel, onNavigate: (String) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importModel(uri)
    }
    val visionPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importVisionProjector(uri)
    }
    val qwen4Picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) viewModel.importQwen4(it)
    }
    val pickerScope = rememberCoroutineScope()
    var checkingQwen4 by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ModelUi?>(null) }
    val downloadBusy = state.download.active || state.qwen4Download.active
    val qwen4Ready = state.models.any { it.name == Qwen4MobiModel.NAME && it.ready }
    val selectedQwen4 = state.selectedModel == Qwen4MobiModel.NAME
    val recommended = DownloadCatalog.recommendedFor(state.totalMemMb) ?: DownloadCatalog.entries.firstOrNull()
    GroupedList {
        item("download-link") {
            GroupedSection {
                row {
                    if (recommended == null) NavRow(stringResource(R.string.s7_model_downloads)) { onNavigate(MODEL_DOWNLOADS_ROUTE) }
                    else ModelDownloadLink(recommended.id, onNavigate,
                        ready = state.models.any { sameChatModel(recommended.fileName, it.name) })
                }
                row {
                    ModelDownloadLink(
                        QWEN4_DOWNLOAD_TARGET,
                        onNavigate,
                        stringResource(AppR.string.qwen4_download_title),
                        ready = qwen4Ready,
                    )
                }
            }
        }
        item("installed") {
            val importHint = stringResource(R.string.device_import_hint) + "\n" + stringResource(AppR.string.qwen4_import_hint)
            GroupedSection(stringResource(R.string.device_group_models), importHint) {
                row { SettingsAction(stringResource(R.string.device_import_model), !state.busy) { picker.launch(arrayOf("*/*")) } }
                row {
                    val enabled = !state.busy && !downloadBusy && !checkingQwen4 && state.qwen4Runtime?.error == null
                    SettingsAction(stringResource(AppR.string.qwen4_import_folder), enabled) {
                        if (checkingQwen4) return@SettingsAction
                        checkingQwen4 = true
                        pickerScope.launch {
                            try {
                                if (viewModel.canPickQwen4()) qwen4Picker.launch(null)
                            } finally {
                                checkingQwen4 = false
                            }
                        }
                    }
                }
                if (state.phase == DevicePhase.IMPORTING) {
                    row { ModelStatus(stringResource(R.string.device_status_importing)) }
                }
                if (state.canCancelImport) {
                    row { SettingsAction(stringResource(R.string.device_cancel), true) { viewModel.cancelModelImport() } }
                }
                if (state.models.isEmpty()) row { ModelStatus(stringResource(R.string.device_models_empty)) }
                state.models.forEach { model ->
                    row {
                        val label = if (model.ready) {
                            val sizeLabel = "${model.displayName} · ${model.sizeLabel}"
                            if (model.visionReady) stringResource(AppR.string.vision_model_paired, sizeLabel) else sizeLabel
                        }
                        else if (model.name == Qwen4MobiModel.NAME && state.qwen4Runtime?.error != null) {
                            stringResource(AppR.string.local_model_unavailable, model.displayName)
                        } else stringResource(AppR.string.local_model_needs_repair, model.displayName)
                        SettingsChoiceRow(label, model.ready && model.name == state.selectedModel, enabled = !state.busy && model.ready) {
                            viewModel.selectModel(model.name)
                        }
                    }
                    row { SettingsAction(stringResource(R.string.device_delete), !state.busy && !downloadBusy) { pendingDelete = model } }
                }
            }
        }
        if (DownloadCatalog.visionProjectors.isNotEmpty()) item("vision-projectors") {
            GroupedSection(
                header = stringResource(AppR.string.vision_projector_title),
                footer = stringResource(AppR.string.vision_projector_hint),
            ) {
                row {
                    SettingsAction(stringResource(AppR.string.vision_projector_import), !state.busy && !downloadBusy) {
                        visionPicker.launch(arrayOf("*/*"))
                    }
                }
                DownloadCatalog.visionProjectors.forEach { entry ->
                    row {
                        ModelDownloadLink(entry.download.id, onNavigate, entry.download.displayName,
                            ready = entry.download.id in state.installedVisionProjectors)
                    }
                }
            }
        }
        item("route") {
            val route = state.route
            val accelerators = state.backends.mapNotNull { it.kind }
                .distinct().filter { it == BackendKind.NPU || it == BackendKind.GPU }
            val detected = when {
                state.qwen4Runtime == null -> stringResource(AppR.string.local_backend_checking)
                accelerators.isEmpty() -> stringResource(AppR.string.local_backend_no_accelerator)
                else -> accelerators.map { backendLabel(it) }.joinToString(" · ")
            }
            GroupedSection(
                header = stringResource(AppR.string.local_backend_gguf),
                footer = stringResource(AppR.string.local_backend_gguf_hint),
            ) {
                row { ValueRow(stringResource(AppR.string.local_backend_detected), detected) }
                if (route != null && !selectedQwen4) {
                    row { ValueRow(stringResource(AppR.string.local_backend_preview), backendLabel(route.kind)) }
                    if (route.nGpuLayers > 0) {
                        row {
                            ValueRow(
                                stringResource(R.string.device_route_layers),
                                stringResource(R.string.device_route_layers_value, route.nGpuLayers),
                            )
                        }
                    }
                    if (BuildConfig.DEBUG) row { ModelStatus(route.reason) }
                }
            }
        }
        item("qwen4-runtime") {
            val status = qwen4RuntimeStatus(state.qwen4Runtime)
            GroupedSection(
                header = stringResource(AppR.string.qwen4_runtime_title),
                footer = stringResource(AppR.string.qwen4_runtime_requirements) + "\n" + stringResource(AppR.string.qwen4_chat_scope),
            ) {
                row { ValueRow(stringResource(R.string.device_route_kind), backendLabel(BackendKind.NPU)) }
                row { ValueRow(stringResource(AppR.string.qwen4_context), Qwen4MobiModel.contextLabel) }
                row { ModelStatus(status) }
            }
        }
        state.error?.let { error -> item("error") { ModelStatus(error) } }
    }
    pendingDelete?.let { model ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.device_delete_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.device_delete_confirm_message,
                        model.displayName,
                        model.sizeLabel,
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteModel(model.name)
                        pendingDelete = null
                    },
                ) {
                    Text(stringResource(R.string.device_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.device_cancel))
                }
            },
        )
    }
}

@Composable
internal fun qwen4RuntimeStatus(runtime: Qwen4RuntimeUi?): String = when {
    runtime == null -> stringResource(AppR.string.local_backend_checking)
    runtime.error != null -> runtime.error
    else -> stringResource(AppR.string.qwen4_runtime_eligible)
}

@Composable
private fun backendLabel(kind: BackendKind): String =
    if (kind == BackendKind.NPU) stringResource(AppR.string.local_backend_hexagon) else kind.name

@Composable
private fun ModelStatus(text: String) {
    Text(text, Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm), style = MaterialTheme.typography.bodySmall)
}
