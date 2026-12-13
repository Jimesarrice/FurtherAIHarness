package dev.aiharness.ui.device

import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.AppLocalChatModelSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import dev.aiharness.device.Qwen4MobiModel
import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.AppStartup
import dev.aiharness.R as AppR
import dev.aiharness.device.BenchRecord
import dev.aiharness.device.DownloadCatalog
import dev.aiharness.device.DownloadService
import dev.aiharness.device.DownloadState
import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.LocalInferenceManager
import dev.aiharness.device.LocalModelStore
import dev.aiharness.device.ModelDownloadManager
import dev.aiharness.device.Qwen4DownloadProgress
import dev.aiharness.device.Qwen4DownloadSources
import dev.aiharness.device.Qwen4DownloadSpace
import dev.aiharness.device.StorageBudget
import dev.aiharness.device.formatBytes
import dev.aiharness.core.ui.R
import dev.aiharness.engine.local.BackendDevice
import dev.aiharness.engine.local.BackendKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class BackendUi(val name: String, val description: String, val kind: BackendKind? = null)

internal fun BackendDevice.toBackendUi() = BackendUi(name, description, when {
    isHexagon -> BackendKind.NPU
    isGpu -> BackendKind.GPU
    type == "cpu" -> BackendKind.CPU
    else -> null
})

data class Qwen4RuntimeUi(val error: String?)

internal fun Qwen4DownloadProgress.toTransferState(): DownloadState = DownloadState(
    status = when {
        totalBytes > 0 && downloadedBytes >= totalBytes -> DownloadStatus.VERIFYING
        source != null -> DownloadStatus.DOWNLOADING
        currentFile != null && downloadedBytes > 0 -> DownloadStatus.VERIFYING
        else -> DownloadStatus.PREPARING
    },
    downloadedBytes = downloadedBytes,
    totalBytes = totalBytes,
)

data class ModelUi(
    val name: String,
    val sizeLabel: String,
    val displayName: String = name,
    val ready: Boolean = true,
    val visionReady: Boolean = false,
)

internal fun readyModelSelection(models: List<ModelUi>, current: String?): String? =
    models.firstOrNull { it.ready && it.name == current }?.name ?: models.firstOrNull { it.ready }?.name

data class PartialUi(val name: String, val sizeLabel: String, val sizeBytes: Long)

data class RouteUi(val kind: BackendKind, val nGpuLayers: Int, val reason: String)

data class RunUi(
    val model: String,
    val kind: String,
    val nGpuLayers: Int,
    val loadMs: Long,
    val tokPerSec: Double,
    val tokens: Int,
    val finish: String,
)

enum class DevicePhase { IDLE, IMPORTING, RUNNING }

data class DeviceUiState(
    val deviceModel: String = "",
    val soc: String = "",
    val sdk: Int = 0,
    val abi: String = "",
    val totalMemMb: Int = 0,
    val availMemMb: Int = 0,
    val storageFree: String = "",
    val storageFreeBytes: Long = 0L,
    val backends: List<BackendUi> = emptyList(),
    val qwen4Runtime: Qwen4RuntimeUi? = null,
    val models: List<ModelUi> = emptyList(),
    val partials: List<PartialUi> = emptyList(),
    val selectedModel: String? = null,
    val route: RouteUi? = null,
    val download: DownloadState = DownloadState(),
    val qwen4Download: DownloadState = DownloadState(),
    val qwen4HasPartial: Boolean = false,
    val qwen4DownloadSpace: Qwen4DownloadSpace? = null,
    val qwen4DownloadError: String? = null,
    val busy: Boolean = false,
    val phase: DevicePhase = DevicePhase.IDLE,
    val canCancelImport: Boolean = false,
    val output: String = "",
    val lastRun: RunUi? = null,
    val pssMb: Int = 0,
    val startupMs: Long = 0L,
    val error: String? = null,
    val installedVisionProjectors: Set<String> = emptySet(),
)

@HiltViewModel
class DeviceViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: LocalModelStore,
    private val manager: LocalInferenceManager,
    private val downloadManager: ModelDownloadManager,
    private val localModels: AppLocalChatModelSource,
) : ViewModel() {

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<DeviceUiState> = _state.asStateFlow()

    init {
        refresh()
        viewModelScope.launch(Dispatchers.IO) {
            BenchRecord.read(benchFile())?.let { record ->
                _state.update { current ->
                    current.copy(
                        lastRun = RunUi(
                            model = record.model,
                            kind = record.kind,
                            nGpuLayers = record.layers,
                            loadMs = record.loadMs,
                            tokPerSec = record.tokPerSec,
                            tokens = record.tokens,
                            finish = record.finish,
                        ),
                        pssMb = record.pssMb,
                        startupMs = record.startupMs,
                    )
                }
            }
        }
        viewModelScope.launch {
            store.visionProjectors.collect { snapshot ->
                _state.update { state ->
                    state.copy(
                        installedVisionProjectors = snapshot.installed.keys,
                        models = state.models.map { it.copy(visionReady = it.name in snapshot.byModel) },
                    )
                }
            }
        }
        viewModelScope.launch {
            downloadManager.state.collect { download ->
                _state.update { it.copy(download = download) }
                val terminal = download.status == DownloadStatus.COMPLETED ||
                    download.status == DownloadStatus.FAILED ||
                    download.status == DownloadStatus.CANCELLED
                if (terminal) withContext(Dispatchers.IO) { refreshInternal() }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshInternal()
        }
    }

    fun selectModel(name: String) {
        _state.update {
            if (it.models.none { model -> model.name == name && model.ready }) it
            else it.copy(selectedModel = name, route = null, output = "", error = null, lastRun = null)
        }
        if (_state.value.selectedModel != name) return
        viewModelScope.launch(Dispatchers.IO) {
            routeFor(name)
        }
    }

    private var qwen4Import: Job? = null
    private var qwen4DownloadJob: Job? = null

    private fun qwen4Downloading() = qwen4DownloadJob?.isCompleted == false

    suspend fun canPickQwen4(): Boolean {
        if (_state.value.busy || qwen4Downloading()) return false
        val runtime = withContext(Dispatchers.IO) { Qwen4RuntimeUi(store.qwen4ImportError()) }
        if (_state.value.busy || qwen4Downloading()) return false
        _state.update { it.copy(qwen4Runtime = runtime, error = runtime.error) }
        return runtime.error == null
    }

    fun importQwen4(tree: Uri) {
        if (_state.value.busy || qwen4Downloading()) return
        _state.update { it.copy(busy = true, phase = DevicePhase.IMPORTING, canCancelImport = true, error = null) }
        qwen4Import = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    val imported = store.importQwen4(tree)
                    _state.update { it.copy(selectedModel = imported.name, route = null) }
                    refreshInternal()
                }
            } catch (e: CancellationException) {
                // If cancellation raced the atomic publish, keep the now-published bundle manageable.
                refresh()
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "Qwen4 导入失败") }
            } finally {
                _state.update { it.copy(busy = false, phase = DevicePhase.IDLE, canCancelImport = false) }
            }
        }
    }

    fun cancelModelImport() { qwen4Import?.cancel() }

    fun importModel(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, phase = DevicePhase.IMPORTING, error = null) }
            runCatching { store.import(uri) }
                .onSuccess { imported ->
                    _state.update { it.copy(selectedModel = imported.name) }
                    refreshInternal()
                }
                .onFailure { t ->
                    _state.update { it.copy(error = t.message ?: "导入失败") }
                }
            _state.update { it.copy(busy = false, phase = DevicePhase.IDLE) }
        }
    }

    fun importVisionProjector(uri: Uri) {
        if (_state.value.busy || qwen4Downloading() || downloadManager.downloading()) return
        _state.update { it.copy(busy = true, phase = DevicePhase.IMPORTING, error = null) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) { store.importVisionProjector(uri) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: context.getString(AppR.string.vision_projector_invalid)) }
            } finally {
                _state.update { it.copy(busy = false, phase = DevicePhase.IDLE) }
            }
        }
    }

    fun deleteVisionProjector(id: String, clearPart: Boolean = false) {
        if (_state.value.busy || qwen4Downloading() || downloadManager.downloading()) return
        val entry = DownloadCatalog.visionProjectorById(id)?.download ?: return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    LocalInferenceGuard.maintainModels {
                        if (id in store.visionProjectors.value.installed) localModels.unloadForMeeting()
                        check(store.deleteVisionProjector(id))
                    }
                    if (clearPart) check(downloadManager.clearPartial(entry.fileName))
                    refreshInternal()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: context.getString(AppR.string.vision_projector_delete_failed)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun deleteModel(name: String) {
        if (_state.value.busy || (name == Qwen4MobiModel.NAME && qwen4Downloading())) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                LocalInferenceGuard.maintainModels {
                    val model = store.listForManagement().firstOrNull { it.name == name } ?: return@maintainModels
                    localModels.unloadForMeeting()
                    check(store.delete(model)) { "删除失败：$name" }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: "删除失败：$name") }
                return@launch
            }
            _state.update {
                it.copy(
                    selectedModel = it.selectedModel?.takeIf { selected -> selected != name },
                    route = null,
                    output = "",
                    lastRun = null,
                )
            }
            refreshInternal()
        }
    }

    fun runSelfTest() {
        if (_state.value.busy) return
        val name = _state.value.selectedModel ?: return
        val model = store.byName(name)
        if (model == null) {
            _state.update { it.copy(error = "模型不存在：$name") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(busy = true, phase = DevicePhase.RUNNING, output = "", error = null, lastRun = null)
            }
            runCatching {
                manager.runSelfTest(model, maxTokens = 16) { text ->
                    _state.update { it.copy(output = text) }
                }
            }.onSuccess { result ->
                val pssMb = currentPssMb()
                val record = BenchRecord(
                    model = name,
                    kind = result.backendKind,
                    layers = result.nGpuLayers,
                    loadMs = result.loadMs,
                    tokPerSec = result.tokPerSec,
                    tokens = result.outputTokens,
                    finish = result.finish,
                    pssMb = pssMb,
                    startupMs = AppStartup.toFirstFrameMs,
                    at = System.currentTimeMillis(),
                )
                runCatching { benchFile().writeText(record.toJson()) }
                _state.update {
                    it.copy(
                        busy = false,
                        phase = DevicePhase.IDLE,
                        lastRun = RunUi(
                            model = name,
                            kind = result.backendKind,
                            nGpuLayers = result.nGpuLayers,
                            loadMs = result.loadMs,
                            tokPerSec = result.tokPerSec,
                            tokens = result.outputTokens,
                            finish = result.finish,
                        ),
                        pssMb = pssMb,
                        startupMs = AppStartup.toFirstFrameMs,
                        error = result.error,
                    )
                }
            }.onFailure { t ->
                _state.update {
                    it.copy(busy = false, phase = DevicePhase.IDLE, error = t.message ?: "试跑失败")
                }
            }
        }
    }

    fun stopRun() {
        viewModelScope.launch(Dispatchers.IO) {
            manager.stop()
        }
    }

    fun startDownload(id: String) {
        if (_state.value.busy || qwen4Downloading()) return
        val projector = DownloadCatalog.visionProjectorById(id)
        val entry = projector?.download ?: DownloadCatalog.byId(id) ?: return
        val dir = store.downloadDirectory(projector != null)
        val part = File(dir, StorageBudget.partialName(entry.fileName))
        val need = if (entry.sizeBytes > 0) (entry.sizeBytes - part.length()).coerceAtLeast(0) else 0
        if (need > 0) {
            val check = StorageBudget.check(dir.usableSpace, need)
            if (!check.ok) {
                _state.update {
                    it.copy(
                        error = context.getString(
                            R.string.device_storage_low,
                            formatBytes(check.missingBytes),
                            formatBytes(check.availableBytes),
                        )
                    )
                }
                return
            }
        }
        _state.update { it.copy(error = null) }
        downloadManager.start(entry)
        DownloadService.start(context)
    }

    fun cancelDownload() {
        downloadManager.cancel()
    }

    fun startQwen4Download(customRoot: String? = null) {
        if (_state.value.busy || qwen4Downloading()) return
        val sources = if (customRoot == null) Qwen4DownloadSources.DEFAULT else Qwen4DownloadSources(modelScope = customRoot)
        _state.update { it.copy(error = null, qwen4Download = DownloadState(status = DownloadStatus.PREPARING)) }
        qwen4DownloadJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var status = DownloadStatus.CANCELLED
            var message: String? = null
            try {
                store.downloadQwen4(sources) { progress ->
                    _state.update { it.copy(qwen4Download = progress.toTransferState()) }
                }
                status = DownloadStatus.COMPLETED
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                status = DownloadStatus.FAILED
                message = error.message ?: context.getString(dev.aiharness.R.string.qwen4_download_failed)
            } finally {
                try {
                    withContext(NonCancellable + Dispatchers.IO) { refreshInternal() }
                } finally {
                    _state.update { it.copy(qwen4Download = it.qwen4Download.copy(status = status, message = message)) }
                }
            }
        }
    }

    fun cancelQwen4Download() { qwen4DownloadJob?.cancel() }

    fun clearQwen4Partial() {
        if (_state.value.busy || qwen4Downloading()) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    store.deleteQwen4PartialDownload()
                    _state.update { it.copy(qwen4Download = DownloadState()) }
                    refreshInternal()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: context.getString(dev.aiharness.R.string.qwen4_partial_delete_error)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun clearPartial(partName: String) {
        if (_state.value.busy) return
        viewModelScope.launch(Dispatchers.IO) {
            val fileName = StorageBudget.modelNameForPartial(partName)
            if (!downloadManager.clearPartial(fileName)) {
                _state.update { it.copy(error = context.getString(R.string.device_partial_active)) }
                return@launch
            }
            refreshInternal()
        }
    }

    private suspend fun refreshInternal() {
        val models = store.listForManagement().map {
            ModelUi(it.name, formatBytes(it.sizeBytes), if (it.isQwen4) Qwen4MobiModel.DISPLAY_NAME else it.name, ready = it.ready)
        }
        val qwen4Runtime = Qwen4RuntimeUi(store.qwen4ImportError())
        val qwen4HasPartial = runCatching { store.qwen4PartialDownload() != null }.getOrDefault(false)
        val qwen4DownloadSpace = runCatching { store.qwen4DownloadSpace() }.getOrNull()
        val qwen4DownloadError = qwen4Runtime.error ?: runCatching { store.qwen4DownloadError() }
            .getOrElse { it.message ?: context.getString(dev.aiharness.R.string.qwen4_check_download_error) }
        val backends = runCatching { manager.probeDevices() }
            .getOrElse { emptyList() }
            .map { it.toBackendUi() }
        val freeBytes = context.filesDir.usableSpace
        val refreshed = _state.updateAndGet {
            val selected = readyModelSelection(models, it.selectedModel)
            it.copy(
                models = models.map { model -> model.copy(visionReady = store.visionProjectorFor(model.name) != null) },
                selectedModel = selected,
                route = it.route.takeIf { _ -> selected != null && selected == it.selectedModel },
                backends = backends,
                qwen4Runtime = qwen4Runtime,
                qwen4HasPartial = qwen4HasPartial,
                qwen4DownloadSpace = qwen4DownloadSpace,
                qwen4DownloadError = qwen4DownloadError,
                partials = store.partials().map { part ->
                    PartialUi(part.name, formatBytes(part.sizeBytes), part.sizeBytes)
                },
                storageFree = formatBytes(freeBytes),
                storageFreeBytes = freeBytes,
                pssMb = currentPssMb(),
                startupMs = AppStartup.toFirstFrameMs,
            )
        }
        refreshed.selectedModel?.let { routeFor(it) }
    }

    private fun benchFile(): File = BenchRecord.file(context.filesDir)

    private fun currentPssMb(): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = runCatching {
            am.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()
        }.getOrNull() ?: return 0
        return info.totalPss / 1024
    }

    private suspend fun routeFor(name: String) {
        val model = store.byName(name) ?: return
        if (model.isQwen4) return
        runCatching { manager.previewRoute(model) }
            .onSuccess { choice ->
                _state.update {
                    if (it.selectedModel != name) it
                    else it.copy(route = RouteUi(choice.kind, choice.nGpuLayers, choice.reason))
                }
            }
            .onFailure { t ->
                _state.update {
                    if (it.selectedModel != name) it else it.copy(error = t.message ?: "后端探测失败")
                }
            }
    }

    private fun initialState(): DeviceUiState {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return DeviceUiState(
            deviceModel = Build.MODEL,
            soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
            } else {
                Build.HARDWARE
            },
            sdk = Build.VERSION.SDK_INT,
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            totalMemMb = (mi.totalMem / 1048576).toInt(),
            availMemMb = (mi.availMem / 1048576).toInt(),
            storageFree = formatBytes(File(context.filesDir.absolutePath).usableSpace),
            storageFreeBytes = File(context.filesDir.absolutePath).usableSpace,
        )
    }
}
