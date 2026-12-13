package dev.aiharness.ui.settings

import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.Qwen4DownloadProgress
import dev.aiharness.engine.local.BackendDevice
import dev.aiharness.engine.local.BackendKind
import dev.aiharness.navigation.Destination
import dev.aiharness.ui.device.toBackendUi
import dev.aiharness.ui.device.toTransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Qwen4ModelSettingsTest {
    @Test fun `download and backend settings are searchable in release`() {
        val rows = modelDownloadRows(listOf("gguf-a"))
        val cases = listOf(
            Triple("Qwen4 download", "download-qwen4", modelDownloadsRoute(QWEN4_DOWNLOAD_TARGET)),
            Triple("Qwen4 HTTPS", "download-qwen4", modelDownloadsRoute(QWEN4_DOWNLOAD_TARGET)),
            Triple("Qwen4 offline", "import-qwen4", "settings/local-models"),
            Triple("Qwen4 Hexagon", "qwen4-runtime", "settings/local-models"),
            Triple("GGUF NPU", "inference-route", "settings/local-models"),
        )
        for (sideload in listOf(false, true)) {
            for ((query, id, route) in cases) {
                val item = SettingsIndex.search(query, sideload, deepSeekConfigured = false, debug = false)
                    .single { it.id == id }
                assertEquals(route, SettingsIndex.routeFor(item))
            }
        }
        val target = requireNotNull(downloadTargetIndex(rows, QWEN4_DOWNLOAD_TARGET))
        assertEquals(ModelDownloadRow.Qwen4, rows[target])
        assertEquals(Destination.MODEL_DOWNLOADS, Destination.fromRoute(modelDownloadsRoute(rows[target].id)))
    }

    @Test fun `Hexagon is categorized as an NPU even when ggml reports a GPU`() {
        val hexagon = BackendDevice(name = "HTP0:0", description = "Hexagon", type = "gpu")
        val adreno = BackendDevice(name = "GPUOpenCL", description = "Adreno", type = "gpu")
        assertEquals(BackendKind.NPU, hexagon.toBackendUi().kind)
        assertEquals(BackendKind.GPU, adreno.toBackendUi().kind)
    }

    @Test fun `complete byte count stays in verification until publication`() {
        val total = 23_892_555_970L
        val cached = total / 2
        val preparing = Qwen4DownloadProgress(cached, total, 20, 43)
        val downloading = preparing.copy(currentFile = "models/file.gguf", source = "www.modelscope.cn")
        val verifying = downloading.copy(downloadedBytes = total, completedFiles = 43, source = null)

        assertEquals(DownloadStatus.PREPARING, preparing.toTransferState().status)
        assertEquals(DownloadStatus.DOWNLOADING, downloading.toTransferState().status)
        assertEquals(50, downloading.toTransferState().transferProgress().percent)
        assertEquals(DownloadStatus.VERIFYING, verifying.toTransferState().status)
        assertTrue(verifying.toTransferState().active)
    }
}
