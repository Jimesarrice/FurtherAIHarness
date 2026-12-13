package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.StringReader
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Separate SDK sandbox so the production singleton can hold a failed startup snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class InvalidDownloadManifestTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun invalidStartupSnapshotDisablesAllDownloadPathsWithoutConnecting() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(DownloadManifests.initialize { StringReader("{\"version\":2}") }.isFailure)
        assertNull(DownloadCatalog.recommendedFor(8192))
        assertTrue(DownloadCatalog.entries.isEmpty())

        val speech = SpeechAssets(syntheticSpeechContext(app, temp.root),
            startDownloadService = { error("Unexpected service start") },
            connect = { error("Unexpected network connection") },
        )
        assertFalse(speech.zipformerSileroReady())
        speech.downloadZipformerSilero()
        assertFalse(speech.running.value)
        assertTrue(speech.progress.value.contains("清单不可用"))
        assertFalse(speech.ready(true))
        assertFalse(speech.ready(false))
        assertFalse(speech.ttsReady(customVoice = true))
        assertFalse(speech.hasFiles(true))
        assertFalse(speech.hasTtsFiles(customVoice = true))
        speech.download(true)
        speech.downloadTts(customVoice = true)
        assertFalse(speech.running.value)
        assertTrue(speech.progress.value.contains("清单不可用"))
        val sources = listOf(MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/test"))
        assertFailsWith<IllegalStateException> {
            speech.downloadAsset(SpeechAsset("test", 1, "0".repeat(64), sources)) { error("Unexpected network connection") }
        }.also { assertTrue(it.message.orEmpty().contains("DOWNLOAD_MANIFEST_INVALID")) }

        val manager = ModelDownloadManager(LocalModelStore(app))
        manager.start(DownloadableModel("test", "test", "test.gguf", 1, "0".repeat(64), 1, sources = sources)) {
            error("Unexpected network connection")
        }
        val failure = withTimeout(5_000) { manager.state.first { it.status == DownloadStatus.FAILED } }
        assertTrue(failure.message.orEmpty().contains("DOWNLOAD_MANIFEST_INVALID"))

        val spec = DevelopmentDownloads.Spec("termux", "https://github.com/test", null, maxBytes = 1024)
        val out = File(app.cacheDir, "invalid-manifest")
        assertFailsWith<IllegalStateException> {
            DevelopmentDownloads.fetch(spec, out, connect = { error("Unexpected network connection") })
        }.also { assertTrue(it.message.orEmpty().contains("DOWNLOAD_MANIFEST_INVALID")) }
        assertFalse(out.exists())
        assertEquals(DownloadStatus.FAILED, manager.state.value.status)
    }
}
