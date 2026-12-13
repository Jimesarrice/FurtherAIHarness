package dev.aiharness.device

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeNoException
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
class PreparedMeetingModelsTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: DownloadManifest
    private val required get() = fixture.asr + fixture.speakers
    private val bundleAccesses = AtomicInteger()

    @Before fun loadFixture() {
        loadBundledDownloadManifest(context) // JSON metadata only, never a model asset.
        val pinned = DownloadManifests.requireLoaded()
        fixture = pinned.copy(
            asr = pinned.asr.map(::tiny).reversed(),
            speakers = pinned.speakers.map(::tiny).reversed(),
            zipformerAsr = pinned.zipformerAsr.map(::tiny),
            sileroVad = pinned.sileroVad.map(::tiny),
        )
    }

    private fun bytes(asset: SpeechAsset) = "fixture ${asset.path}".toByteArray()
    private fun tiny(asset: SpeechAsset) = asset.copy(bytes = bytes(asset).size.toLong(), sha256 = speechFixtureHash(bytes(asset)))
    private fun assets(
        manifest: () -> DownloadManifest? = { fixture },
        start: () -> Unit = { fail("Unexpected download service") },
        onBundleAccess: () -> Unit = {},
        connect: (URL) -> HttpURLConnection = { fail("Unexpected transport: $it") },
    ): SpeechAssets {
        val privateDir = temp.newFolder()
        val synthetic = object : ContextWrapper(context) {
            override fun getFilesDir(): File = privateDir
            override fun getAssets(): AssetManager {
                bundleAccesses.incrementAndGet()
                onBundleAccess()
                throw IOException("No bundled models in this fixture")
            }
        }
        return SpeechAssets(synthetic, start, connect, manifest)
    }

    private fun SpeechAssets.publish(asset: SpeechAsset) {
        file(asset.path).apply { parentFile!!.mkdirs(); writeBytes(bytes(asset)) }
        file(asset.path + ".verified").writeText(asset.sha256)
    }

    private fun SpeechAssets.publishMeeting() = required.forEach { publish(it) }
    private fun SpeechAssets.snapshot() = root.walkTopDown().filter(File::isFile)
        .associate { it.relativeTo(root).invariantSeparatorsPath to speechFixtureHash(it.readBytes()) }
    private suspend fun SpeechAssets.busy() = assertEquals(PreparedMeetingAssetsUnavailable.BUSY,
        withPreparedMeetingModels { fail("Busy files must not be borrowed") })
    private suspend fun SpeechAssets.notReady() = assertEquals(PreparedMeetingAssetsUnavailable.NOT_READY,
        withPreparedMeetingModels { fail("Unprepared files must not be borrowed") })

    @Test fun onlyExactMeetingFilesAreBorrowedAndNothingIsWrittenOrOpenedFromBundle() = runBlocking {
        val assets = assets()
        assets.notReady()
        assertTrue(assets.snapshot().isEmpty())
        assets.publishMeeting() // No Zipformer, Silero or TTS files.
        val before = assets.snapshot()
        assertNull(assets.withPreparedMeetingModels { models ->
            assertEquals(assets.file("qwen3-asr-1.7b/conv_frontend.onnx").canonicalFile, models.qwen.convFrontend)
            assertEquals(assets.file("qwen3-asr-1.7b/encoder.int8.onnx").canonicalFile, models.qwen.encoder)
            assertEquals(assets.file("qwen3-asr-1.7b/decoder.int8.onnx").canonicalFile, models.qwen.decoder)
            assertEquals(assets.file("qwen3-asr-1.7b/tokenizer").canonicalFile, models.qwen.tokenizer)
            assertEquals(assets.file("speakers/segmentation.onnx").canonicalFile, models.segmentation)
            assertEquals(assets.file("speakers/embedding.onnx").canonicalFile, models.embedding)
            assertFalse(assets.running.value)
        })
        assertEquals(before, assets.snapshot())
        assertEquals(0, bundleAccesses.get())
        assertEquals("", assets.progress.value)
    }

    @Test fun everyFileNeedsExactContentsSizeAndPublishedMarker() = runBlocking {
        val assets = assets()
        assets.publishMeeting()
        for (asset in required) {
            val published = assets.file(asset.path)
            val marker = assets.file(asset.path + ".verified")
            val partial = assets.file(asset.path + ".part")
            assertTrue(published.renameTo(partial)) // Even a complete part and a correct marker are insufficient.
            assets.notReady()
            assertTrue(partial.renameTo(published))
            published.writeBytes(ByteArray(asset.bytes.toInt()))
            assets.notReady() // Same size, correct marker, wrong SHA-256.
            published.writeBytes(bytes(asset) + 0.toByte())
            assets.notReady()
            assets.publish(asset)
            marker.writeText("0".repeat(asset.sha256.length))
            assets.notReady()
            assertTrue(marker.delete())
            assets.notReady()
            assets.publish(asset)
        }
        assertNull(assets.withPreparedMeetingModels {}) // Failed validation released both claims.
        assertEquals(0, bundleAccesses.get())
    }

    @Test fun missingOrDifferentManifestPinsCannotUseThePublishedFiles() = runBlocking {
        val first = fixture.asr.first()
        val changed = fixture.asr.drop(1)
        val bad = listOf(null,
            fixture.copy(asr = changed),
            fixture.copy(asr = changed + first.copy(path = "other/${first.path.substringAfter('/')}")),
            fixture.copy(asr = fixture.asr + first.copy(path = "qwen3-asr-1.7b/extra.onnx")),
            fixture.copy(asr = changed + first.copy(sha256 = "0".repeat(64))),
            fixture.copy(speakers = fixture.speakers.drop(1)),
        )
        for (manifest in bad) {
            val assets = assets(manifest = { manifest })
            assets.publishMeeting()
            assets.notReady()
        }
        assertEquals(0, bundleAccesses.get())
    }

    @Test fun modelAndMarkerAliasesCannotSupplyPublishedFiles() = runBlocking {
        val assets = assets()
        assets.publishMeeting()
        val asset = required.first()
        for (path in listOf(asset.path, asset.path + ".verified")) {
            val published = assets.file(path)
            val aliasTarget = temp.newFile().apply { writeBytes(published.readBytes()) }
            assertTrue(published.delete())
            try {
                Files.createSymbolicLink(published.toPath(), aliasTarget.toPath())
            } catch (e: IOException) {
                assumeNoException("Symlink creation unavailable on this host", e)
            } catch (e: UnsupportedOperationException) {
                assumeNoException("Symlink creation unavailable on this host", e)
            }
            assets.notReady()
            Files.delete(published.toPath())
            assets.publish(asset)
        }
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun jobWriterBlocksAdmissionUntilItReleasesTheSlot() = runBlocking {
        val inTransport = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val extra = tiny(SpeechAsset("fixture/writer.onnx", 1, "unused",
            listOf(MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/fixture"))))
        val assets = assets { url ->
            inTransport.complete(Unit)
            check(unblock.await(10, TimeUnit.SECONDS))
            SpeechDownloadResponse(url, bytes(extra))
        }
        assets.publishMeeting()
        val writer = async(Dispatchers.IO) { assets.downloadAsset(extra) }
        try {
            withTimeout(10_000) { inTransport.await() }
            assets.busy()
            assertTrue(assets.running.value)
        } finally {
            unblock.countDown()
            writer.await()
        }
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun inlineWriterStateObserverCannotEnterUnderTheJobMonitor() = runBlocking {
        lateinit var assets: SpeechAssets
        assets = assets(start = { assets.cancel() }) // Complete the lazy job before any writer IO.
        assets.publishMeeting()
        val observer = async(Dispatchers.Unconfined) {
            var sawWriter = false
            assets.running.first { running ->
                sawWriter = sawWriter || running
                sawWriter && !running
            }
            assets.busy()
        }
        assets.download(true)
        withTimeout(5_000) { observer.await() }
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun activeDirectBundleWriterMakesAdmissionBusyWithoutWaiting() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val assets = assets(onBundleAccess = {
            entered.complete(Unit)
            check(unblock.await(10, TimeUnit.SECONDS))
        })
        assets.publishMeeting()
        val writer = async { assets.prepareBundledSpeaker() }
        try {
            withTimeout(5_000) { entered.await() }
            assertFalse(assets.running.value) // Direct preparation owns bundleLock, not the job slot.
            withTimeout(5_000) { assets.busy() }
        } finally {
            unblock.countDown()
            writer.await()
        }
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun bothReadersShareTheJobSlotAndThrowReleasesIt() = runBlocking {
        val assets = assets()
        assets.publishMeeting()
        (fixture.zipformerAsr + fixture.sileroVad).forEach { assets.publish(it) }
        assertNull(assets.withVerifiedTwoPassModels { assets.busy() })
        val failure = IOException("fixture callback fails")
        assertSame(failure, assertFailsWith<IOException> {
            assets.withPreparedMeetingModels {
                assets.busy()
                assertEquals(StreamingAssetsUnavailable.BUSY, assets.withVerifiedTwoPassModels { fail("Other reader") })
                assertFailsWith<IllegalStateException> { assets.downloadAsset(required.first()) }
                throw failure
            }
        })
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun cancellationDuringValidationDoesNotReleaseClaimsBeforeValidationUnwinds() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val assets = assets(manifest = {
            entered.complete(Unit)
            check(unblock.await(10, TimeUnit.SECONDS))
            fixture
        })
        assets.publishMeeting()
        val reader = async { assets.withPreparedMeetingModels { fail("Cancelled validation") } }
        try {
            withTimeout(5_000) { entered.await() }
            reader.cancel()
            assets.busy()
            assertFailsWith<IllegalStateException> { assets.downloadAsset(required.first()) }
        } finally {
            unblock.countDown()
            reader.cancelAndJoin()
        }
        assertFailsWith<CancellationException> { reader.await() }
        assertNull(assets.withPreparedMeetingModels {})
    }

    @Test fun cancellationDuringUseKeepsBothWritersOutThroughCleanup() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val assets = assets()
        assets.publishMeeting()
        val reader = async {
            assets.withPreparedMeetingModels {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cleaning.complete(Unit); finishCleanup.await() }
                }
            }
        }
        try {
            withTimeout(5_000) { entered.await() }
            reader.cancel()
            withTimeout(5_000) { cleaning.await() }
            assets.busy()
            assets.download(true)
            assets.downloadZipformerSilero()
            assets.downloadTts()
            assertFailsWith<IllegalStateException> { assets.importVerified(temp.root) }
            assertFailsWith<IllegalStateException> { assets.delete(asr = false) }
            assertFalse(assets.running.value)
            // Starts inline with the IO dispatcher, so prepareBundledSpeaker reaches its
            // mutex before async returns. No actual bundle is exposed by this fixture.
            val directWriter = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { assets.prepareBundledSpeaker() }
            assertFalse(directWriter.isCompleted)
            assertEquals(0, bundleAccesses.get())
            finishCleanup.complete(Unit)
            withTimeout(5_000) { directWriter.await() }
            assertTrue(bundleAccesses.get() > 0)
        } finally {
            finishCleanup.complete(Unit)
            reader.cancelAndJoin()
        }
        assertFailsWith<CancellationException> { reader.await() }
        assertNull(assets.withPreparedMeetingModels {})
    }
}
