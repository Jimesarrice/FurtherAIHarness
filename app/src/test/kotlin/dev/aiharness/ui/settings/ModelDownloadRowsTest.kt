package dev.aiharness.ui.settings

import dev.aiharness.device.DownloadMirror
import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.MirrorSource
import dev.aiharness.device.SpeechAssets.ModelPack
import dev.aiharness.device.StreamingSpeechDownload
import dev.aiharness.device.image.LocalImageDownloader
import dev.aiharness.device.image.LocalImagePack
import dev.aiharness.navigation.Destination
import org.junit.Assert.*
import org.junit.Test

class ModelDownloadRowsTest {
    @Test fun `target finds a unique row with group headers in the index`() {
        val rows = modelDownloadRows(listOf("gguf-a", "gguf-b"))
        val targets = listOf("gguf-b") + ModelPack.entries.map { it.target } + LocalImagePack.entries.map { it.target }
        assertEquals(rows.size, rows.map { it.id }.distinct().size)
        targets.forEach { target ->
            assertEquals(target, rows[requireNotNull(downloadTargetIndex(rows, target))].id)
            assertEquals(Destination.MODEL_DOWNLOADS, Destination.fromRoute(modelDownloadsRoute(target)))
        }
        assertNull(downloadTargetIndex(rows, null))
        assertNull(downloadTargetIndex(rows, "missing"))
        assertNull(downloadTargetIndex(rows, rows.first().id))
    }

    @Test fun `projector download target has its own row outside the chat catalog`() {
        val target = "qwen3.5-4b-mmproj-f16"
        val rows = modelDownloadRows(listOf("gguf-a"), listOf(target))
        val index = requireNotNull(downloadTargetIndex(rows, target))
        assertTrue(rows[index] is ModelDownloadRow.VisionProjector)
        assertEquals(listOf("gguf-a"), rows.filterIsInstance<ModelDownloadRow.Chat>().map { it.id })
        assertEquals(Destination.MODEL_DOWNLOADS, Destination.fromRoute(modelDownloadsRoute(target)))
    }

    @Test fun `speech transfer and verification map to common progress`() {
        val transfer = StreamingSpeechDownload.Downloading(1, 4, 300, 1_200, 200)
        val state = transfer.asDownloadState(ModelPack.OCR.target)
        assertTrue(state.active)
        assertEquals(DownloadStatus.DOWNLOADING, state.status)
        assertEquals(TransferProgress(0.25f, 25, 5), state.transferProgress())
        assertEquals(DownloadStatus.VERIFYING, transfer.copy(verifying = true).asDownloadState("ocr").status)
        assertNull(transfer.copy(bytesPerSec = 0).asDownloadState("ocr").transferProgress().secondsLeft)
        assertEquals("offline", StreamingSpeechDownload.Failed("offline").asDownloadState("ocr").message)
        assertEquals(DownloadStatus.CANCELLED, StreamingSpeechDownload.Cancelled().asDownloadState("ocr").status)
    }

    @Test fun `image uses Hugging Face mirror then official then optional HTTPS origin`() {
        val defaults = LocalImageDownloader.sources("")
        assertEquals(listOf(DownloadMirror.HUGGINGFACE_MIRROR, DownloadMirror.HUGGINGFACE), defaults.map { it.mirror })
        assertEquals(listOf(
            "https://hf-mirror.com/evankuo/Qwen-Image-2.1-MNN/resolve/main/",
            "https://huggingface.co/evankuo/Qwen-Image-2.1-MNN/resolve/main/",
        ), defaults.map { it.url })
        assertEquals(defaults, LocalImageDownloader.sources("   "))
        assertEquals(defaults + MirrorSource(DownloadMirror.SELF_HOSTED, "https://models.example/image/"),
            LocalImageDownloader.sources("https://models.example/image"))
        assertThrows(IllegalArgumentException::class.java) { LocalImageDownloader.sources("http://models.example/") }
        assertThrows(IllegalArgumentException::class.java) { LocalImageDownloader.sources("https://user@models.example/") }
    }
}
