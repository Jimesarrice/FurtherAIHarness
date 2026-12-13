package dev.aiharness.device

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OcrAssetsTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: DownloadManifest
    private fun payload(asset: SpeechAsset) = "synthetic ${asset.path}".toByteArray()

    @Before fun setup() {
        loadBundledDownloadManifest(context)
        val manifest = DownloadManifests.requireLoaded()
        fixture = manifest.copy(ocr = manifest.ocr.map { asset ->
            val bytes = payload(asset)
            asset.copy(bytes = bytes.size.toLong(), sha256 = speechFixtureHash(bytes))
        })
    }

    private fun assets(
        manifest: () -> DownloadManifest? = { fixture },
        connect: (URL) -> HttpURLConnection = { fail("Unexpected network: $it") },
    ) = SpeechAssets(syntheticSpeechContext(context, temp.root), { fail("Unexpected speech service") }, connect, manifest)

    private fun SpeechAssets.write(path: String, bytes: ByteArray) {
        file(path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
    }

    private suspend fun SpeechAssets.awaitDownload(): StreamingSpeechDownload = withTimeout(10_000) {
        ocrProgress.first { it !is StreamingSpeechDownload.Downloading && it != StreamingSpeechDownload.Idle }
    }

    @Test fun fallbackResumesChecksHashesAndDeletesOnlyOcrFiles() = runBlocking {
        val first = fixture.ocr.first()
        val voice = fixture.senseVoice.first().path + ".part"
        val bge = fixture.semantic.first().path + ".part"
        val calls = mutableListOf<String>()
        val assets = assets { url ->
            calls += url.toExternalForm()
            val model = fixture.ocr.single { it.sources.any { source -> source.url == url.toExternalForm() } }
            when {
                model != first -> SpeechDownloadResponse(url, payload(model))
                url.host != "huggingface.co" -> SpeechDownloadResponse(url, byteArrayOf(), 503)
                else -> object : SpeechDownloadResponse(url, payload(first).drop(3).toByteArray(), 206,
                    "bytes 3-${first.bytes - 1}/${first.bytes}") {
                    override fun getInputStream(): InputStream {
                        assertEquals("bytes=3-", getRequestProperty("Range"))
                        return super.getInputStream()
                    }
                }
            }
        }
        assets.write(first.path + ".part", payload(first).copyOf(3))
        assets.write(voice, byteArrayOf(1))
        assets.write(bge, byteArrayOf(2))
        assertTrue(assets.downloadOcr())
        assertIs<StreamingSpeechDownload.Completed>(assets.awaitDownload())
        assertEquals(first.sources.map { it.url } + fixture.ocr.drop(1).map { it.sources.first().url }, calls)
        assertTrue(assets.ocrStorage().ready)
        assets.withVerifiedOcr { models ->
            assertContentEquals(payload(first), models.detector.readBytes())
            assertEquals("OCR_BUSY", assertFailsWith<OcrEngineException> { assets.clearOcr() }.code)
            assertFalse(assets.downloadOcr())
        }
        assets.write(first.path, ByteArray(first.bytes.toInt()))
        assertEquals("OCR_MODEL_NOT_READY", assertFailsWith<OcrEngineException> { assets.withVerifiedOcr { fail("Bad hash") } }.code)
        assets.clearOcr()
        assertEquals(0L, assets.ocrStorage().usedBytes)
        assertContentEquals(byteArrayOf(1), assets.file(voice).readBytes())
        assertContentEquals(byteArrayOf(2), assets.file(bge).readBytes())
    }

    @Test fun checksumFailureDoesNotPublishAFileOrMarker() = runBlocking {
        val first = fixture.ocr.first()
        val assets = assets { url -> SpeechDownloadResponse(url, ByteArray(first.bytes.toInt())) }
        assertTrue(assets.downloadOcr())
        assertIs<StreamingSpeechDownload.Failed>(assets.awaitDownload())
        for (suffix in listOf("", ".verified")) assertFalse(assets.file(first.path + suffix).exists())
    }

    @Test fun cancellationKeepsPartialAndSpeechCancellationDoesNotTouchOcr() = runBlocking {
        val first = fixture.ocr.first()
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val assets = assets { url -> SpeechDownloadResponse(url, object : InputStream() {
            private var sent = false
            override fun read(): Int = error("Expected buffered reads")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) { sent = true; b[off] = payload(first)[0]; return 1 }
                entered.complete(Unit)
                check(unblock.await(10, TimeUnit.SECONDS))
                return -1
            }
        }) }
        assertTrue(assets.downloadOcr())
        try {
            withTimeout(10_000) { entered.await() }
            assets.cancel()
            assets.cancelSemantic()
            assertIs<StreamingSpeechDownload.Downloading>(assets.ocrProgress.value)
            assets.cancelOcr()
        } finally { unblock.countDown() }
        assertIs<StreamingSpeechDownload.Cancelled>(assets.awaitDownload())
        assertContentEquals(payload(first).copyOf(1), assets.file(first.path + ".part").readBytes())
        assertFalse(assets.file(first.path + ".verified").exists())
    }

    @Test fun deletionHoldsLeaseAgainstRecognition() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val assets = assets(manifest = {
            entered.complete(Unit)
            check(unblock.await(10, TimeUnit.SECONDS))
            fixture
        })
        val delete = async { assets.clearOcr() }
        try {
            withTimeout(10_000) { entered.await() }
            assertEquals("OCR_BUSY", assertFailsWith<OcrEngineException> { assets.withVerifiedOcr { fail("Concurrent read") } }.code)
        } finally { unblock.countDown(); delete.await() }
        assertEquals(StreamingSpeechDownload.Idle, assets.ocrProgress.value)
    }
}
