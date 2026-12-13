package dev.aiharness.device

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.SenseVoiceDecoder
import dev.aiharness.device.speech.SileroVadSegmenter
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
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
class ZipformerSileroAssetsTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val pinned get() = DownloadManifests.requireLoaded()
    private fun bytes(asset: SpeechAsset) = "synthetic ${asset.path}".toByteArray()
    private fun tiny(asset: SpeechAsset) = asset.copy(bytes = bytes(asset).size.toLong(), sha256 = speechFixtureHash(bytes(asset)))
    private val fixture get() = pinned.copy(zipformerAsr = pinned.zipformerAsr.map(::tiny), sileroVad = pinned.sileroVad.map(::tiny))
    private val group get() = fixture.zipformerAsr + fixture.sileroVad
    private fun assets(
        manifest: () -> DownloadManifest? = { fixture },
        start: () -> Unit = { fail("Unexpected service start") },
        connect: (URL) -> HttpURLConnection = { fail("Unexpected connection: $it") },
    ) = SpeechAssets(syntheticSpeechContext(context, temp.root), start, connect, manifest)

    @Before fun load() { loadBundledDownloadManifest(context) }

    private fun SpeechAssets.write(relativePath: String, content: ByteArray) {
        file(relativePath).apply { parentFile!!.mkdirs(); writeBytes(content) }
    }

    private fun SpeechAssets.publish(asset: SpeechAsset) {
        write(asset.path, bytes(asset))
        write(asset.path + ".verified", asset.sha256.toByteArray())
    }

    private suspend fun SpeechAssets.awaitIdle() = withTimeout(10_000) { running.first { !it } }

    @Test fun senseVoiceResumesOnBackupAndDeletesOnlyItsOwnFiles() = runBlocking {
        val models = fixture.copy(senseVoice = pinned.senseVoice.map(::tiny))
        val group = models.senseVoice + models.sileroVad
        val first = group.first()
        val calls = mutableListOf<String>()
        val assets = assets(manifest = { models }, start = {}) { url ->
            calls += url.toExternalForm()
            val asset = group.single { model -> model.sources.any { it.url == url.toExternalForm() } }
            if (asset != first) SpeechDownloadResponse(url, bytes(asset), 200)
            else if (url.host != "huggingface.co") SpeechDownloadResponse(url, byteArrayOf(), 503)
            else object : SpeechDownloadResponse(url, bytes(asset).drop(3).toByteArray(), 206) {
                override fun getHeaderField(name: String): String? =
                    if (name == "Content-Range") "bytes 3-${asset.bytes - 1}/${asset.bytes}" else super.getHeaderField(name)
            }
        }
        assertFalse(assets.senseVoiceReady(withVad = true))
        assets.write(first.path + ".part", bytes(first).take(3).toByteArray())
        assets.downloadSenseVoice()
        assets.awaitIdle()
        assertIs<StreamingSpeechDownload.Completed>(assets.senseVoiceDownload.value)
        assertEquals(first.sources.map { it.url } + group.drop(1).map { it.sources.first().url }, calls)
        assertNull(assets.withVerifiedSenseVoiceModels(withVad = true) { loaded ->
            assertContentEquals(bytes(first), loaded.model.readBytes())
            assertFailsWith<IllegalStateException> { assets.deleteSenseVoice() }
        })
        assets.write(first.path, ByteArray(first.bytes.toInt()))
        assertEquals(TwoPassAssetsUnavailable.NOT_READY, assets.withVerifiedSenseVoiceModels(true) { fail("Bad hash") })
        assets.deleteSenseVoice()
        assertTrue(models.senseVoice.none { assets.file(it.path).exists() || assets.file(it.path + ".verified").exists() })
        assertTrue(assets.file(models.sileroVad.single().path).isFile)
    }

    @Test fun senseVoiceCancellationKeepsPartialAndDoesNotCancelOtherGroups() = runBlocking {
        val models = fixture.copy(senseVoice = pinned.senseVoice.map(::tiny))
        val model = models.senseVoice.first()
        val payload = bytes(model)
        val blocked = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        var calls = 0
        val assets = assets(manifest = { models }, start = {}) { url ->
            assertEquals(model.sources.first().url, url.toExternalForm())
            if (++calls == 1) SpeechDownloadResponse(url, object : InputStream() {
                private var first = true
                override fun read(): Int = error("Expected buffered reads")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (first) {
                        first = false
                        b[off] = payload[0]
                        return 1
                    }
                    blocked.complete(Unit)
                    check(unblock.await(10, TimeUnit.SECONDS))
                    return -1
                }
            }) else object : SpeechDownloadResponse(url, payload.copyOfRange(1, payload.size), 206,
                "bytes 1-${payload.lastIndex}/${payload.size}") {
                override fun getInputStream(): InputStream {
                    assertEquals("bytes=1-", getRequestProperty("Range"))
                    return super.getInputStream()
                }
            }
        }
        (models.zipformerAsr + models.sileroVad + models.senseVoice.drop(1)).forEach { assets.publish(it) }
        assets.downloadSenseVoice()
        try {
            withTimeout(10_000) { blocked.await() }
            assets.cancelZipformerSilero()
            assertIs<StreamingSpeechDownload.Downloading>(assets.senseVoiceDownload.value)
            assets.cancelSenseVoice()
            assertTrue(assets.running.value)
        } finally {
            unblock.countDown()
            assets.awaitIdle()
        }
        assertIs<StreamingSpeechDownload.Cancelled>(assets.senseVoiceDownload.value)
        assertEquals(StreamingSpeechDownload.Idle, assets.streamingDownload.value)
        assertContentEquals(payload.copyOf(1), assets.file(model.path + ".part").readBytes())
        assertFalse(assets.file(model.path + ".verified").exists())
        assets.downloadZipformerSilero()
        assets.cancelSenseVoice()
        assets.awaitIdle()
        assertIs<StreamingSpeechDownload.Completed>(assets.streamingDownload.value)
        assets.downloadSenseVoice()
        assets.awaitIdle()
        assertEquals(2, calls)
        assertIs<StreamingSpeechDownload.Completed>(assets.senseVoiceDownload.value)
        assertTrue(assets.senseVoiceReady(withVad = true))
    }

    @Test fun senseVoiceRevalidatesContentAndKeepsBothClaimsUntilNativeCleanup() = runBlocking {
        val models = fixture.copy(senseVoice = pinned.senseVoice.map(::tiny))
        val assets = assets(manifest = { models })
        models.senseVoice.forEach { assets.publish(it) }
        val model = models.senseVoice.first()
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val closing = CompletableDeferred<Unit>()
        val finishClose = CountDownLatch(1)
        var closed = false
        val decoder = SenseVoiceDecoder(assets, unloadIdleChat = {}) {
            object : SenseVoiceDecoder.Recognizer {
                override fun decode(samples: FloatArray): String {
                    entered.complete(Unit)
                    check(unblock.await(10, TimeUnit.SECONDS))
                    return "late result"
                }
                override fun close() {
                    closing.complete(Unit)
                    check(finishClose.await(10, TimeUnit.SECONDS))
                    closed = true
                }
            }
        }
        assets.write(model.path, ByteArray(model.bytes.toInt()))
        assertTrue(assets.senseVoiceReady(withVad = false)) // Fast marker/size check is not trusted for use.
        assertFailsWith<SenseVoiceDecoder.AssetsMissing> { decoder.dictation(shortArrayOf(1)) }
        assertFalse(entered.isCompleted)
        assertFalse(LocalInferenceGuard.meetingActive)
        assets.publish(model)
        val task = async { decoder.dictation(shortArrayOf(1)) }
        try {
            withTimeout(10_000) { entered.await() }
            task.cancel()
            assertFalse(task.isCompleted)
            assertFailsWith<SenseVoiceDecoder.Busy> { decoder.dictation(shortArrayOf(1)) }
            assertFailsWith<IllegalStateException> { assets.deleteSenseVoice() }
            unblock.countDown()
            withTimeout(10_000) { closing.await() }
            assertTrue(LocalInferenceGuard.meetingActive)
            assertFailsWith<IllegalStateException> { assets.deleteSenseVoice() }
        } finally {
            unblock.countDown()
            finishClose.countDown()
            task.join()
        }
        assertTrue(task.isCancelled)
        assertTrue(closed)
        assertFalse(LocalInferenceGuard.meetingActive)
        assets.deleteSenseVoice()
    }

    @Test fun senseVoiceLongDictationUsesVadRatherThanDecodingSilence() = runBlocking {
        val models = fixture.copy(senseVoice = pinned.senseVoice.map(::tiny))
        val assets = assets(manifest = { models })
        models.senseVoice.forEach { assets.publish(it) }
        val sizes = mutableListOf<Int>()
        var vadClosed = false
        val decoder = SenseVoiceDecoder(assets, unloadIdleChat = {}, openVad = { file ->
            assertEquals(assets.file(models.sileroVad.single().path).canonicalFile, file)
            val segments = ArrayDeque<SpeechSegment>()
            object : SileroVadSegmenter.Detector {
                override fun acceptWaveform(samples: FloatArray) = Unit
                override fun isEmpty() = segments.isEmpty()
                override fun front() = segments.first()
                override fun pop() { segments.removeFirst() }
                override fun flush() {
                    segments += SpeechSegment(16_000, FloatArray(4_000))
                    segments += SpeechSegment(400_000, FloatArray(16_000))
                }
                override fun close() { vadClosed = true }
            }
        }) {
            object : SenseVoiceDecoder.Recognizer {
                override fun decode(samples: FloatArray): String {
                    sizes += samples.size
                    return "piece ${sizes.size}"
                }
                override fun close() = Unit
            }
        }
        val pcm = ShortArray(16_000 * 32)
        assertFailsWith<SenseVoiceDecoder.AssetsMissing> { decoder.dictation(pcm) }
        assertTrue(sizes.isEmpty())
        assets.publish(models.sileroVad.single())
        assertEquals("piece 1\npiece 2", decoder.dictation(pcm))
        assertEquals(listOf(4_000, 16_000), sizes)
        assertTrue(vadClosed)
    }

    @Test fun cloudVadBorrowsOnlyPublishedSileroWithMatchingMarkerAndHash() = runBlocking {
        val vad = fixture.sileroVad.single()
        val assets = assets(manifest = { fixture.copy(zipformerAsr = emptyList(), asr = emptyList()) })
        suspend fun unavailable() = assets.withVerifiedCloudVad { fail("Must not borrow unverified Silero") }
        assertEquals(TwoPassAssetsUnavailable.NOT_READY, unavailable())
        assets.write(vad.path, bytes(vad))
        assertEquals(TwoPassAssetsUnavailable.NOT_READY, unavailable())
        assets.write(vad.path + ".verified", "0".repeat(vad.sha256.length).toByteArray())
        assertEquals(TwoPassAssetsUnavailable.NOT_READY, unavailable())
        assets.publish(vad)
        assets.write(vad.path, ByteArray(vad.bytes.toInt()))
        assertEquals(TwoPassAssetsUnavailable.NOT_READY, unavailable())
        assets.publish(vad)
        assertNull(assets.withVerifiedCloudVad { file ->
            assertEquals(assets.file(vad.path).canonicalFile, file)
            assertContentEquals(bytes(vad), file.readBytes())
        })
        assertFalse(assets.running.value)
    }

    @Test fun cloudVadRetainsReaderClaimThroughCancellationCleanupAndThenReleases() = runBlocking {
        val assets = assets()
        assets.publish(fixture.sileroVad.single())
        val entered = CompletableDeferred<Unit>()
        val unwinding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reader = async {
            assets.withVerifiedCloudVad {
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() }
                finally { withContext(NonCancellable) { unwinding.complete(Unit); release.await() } }
            }
        }
        try {
            withTimeout(10_000) { entered.await() }
            reader.cancel()
            withTimeout(10_000) { unwinding.await() }
            assertEquals(TwoPassAssetsUnavailable.BUSY, assets.withVerifiedCloudVad { fail("Second reader") })
            assertEquals(StreamingAssetsUnavailable.BUSY, assets.withVerifiedTwoPassModels { fail("Shared reader claim") })
            assertFailsWith<IllegalStateException> { assets.importVerified(temp.root) }
            assertFalse(assets.running.value)
        } finally {
            release.complete(Unit)
            reader.cancel()
            reader.join()
        }
        assertNull(assets.withVerifiedCloudVad { })
    }

    @Test fun streamingOnlyClaimsZipformerAndSileroWithoutQwen() = runBlocking {
        val models = fixture.copy(asr = pinned.asr.map(::tiny))
        val assets = assets(manifest = { models })
        group.forEach { assets.publish(it) }
        assertNull(assets.withVerifiedStreamingModels {
            assertEquals("tokens.txt", it.zipformer.tokens.name)
            assertEquals("silero_vad.onnx", it.vad.name)
        })
        assertTrue(assets.chatStreamingReady(streamingOnly = true))
        assertFalse(assets.chatStreamingReady(streamingOnly = false))
        assertEquals(StreamingAssetsUnavailable.QWEN_NOT_READY,
            assets.withVerifiedTwoPassModels { fail("Qwen was not published") })
        val vad = models.sileroVad.single()
        assets.write(vad.path, ByteArray(vad.bytes.toInt()))
        assertEquals(TwoPassAssetsUnavailable.NOT_READY,
            assets.withVerifiedStreamingModels { fail("Corrupt Silero must not be borrowed") })
    }

    @Test fun twoPassRequiresEveryModelAndResolvesRolesFromUnorderedManifest() = runBlocking {
        val models = fixture.copy(zipformerAsr = fixture.zipformerAsr.reversed(), asr = pinned.asr.map(::tiny).reversed())
        val assets = assets(manifest = { models })
        suspend fun unavailable() = assets.withVerifiedTwoPassModels { fail("Must not use unverified assets") }
        group.forEach { assets.publish(it) }
        assertEquals(StreamingAssetsUnavailable.QWEN_NOT_READY, unavailable())
        models.asr.forEach { assets.publish(it) }
        val failures = mapOf(
            models.zipformerAsr.first() to StreamingAssetsUnavailable.NOT_READY,
            models.sileroVad.single() to StreamingAssetsUnavailable.NOT_READY,
            models.asr.first() to StreamingAssetsUnavailable.QWEN_NOT_READY,
        )
        for ((asset, expected) in failures) {
            assets.write(asset.path, ByteArray(asset.bytes.toInt()))
            assertFalse(assets.chatStreamingReady(streamingOnly = false))
            assertEquals(expected, unavailable())
            assets.publish(asset)
        }
        assertTrue(assets.chatStreamingReady(streamingOnly = false))
        assertNull(assets.withVerifiedTwoPassModels {
            assertTrue(it.zipformer.encoder.name.startsWith("encoder-"))
            assertTrue(it.zipformer.decoder.name.startsWith("decoder-"))
            assertTrue(it.zipformer.joiner.name.startsWith("joiner-"))
            assertEquals("tokens.txt", it.zipformer.tokens.name)
            assertEquals("silero_vad.onnx", it.vad.name)
            assertEquals("encoder.int8.onnx", it.qwen.encoder.name)
            assertEquals("tokenizer", it.qwen.tokenizer.name)
        })
    }

    @Test fun twoPassClaimRejectsWritersUntilCancelledUseFinishesCleanup() = runBlocking {
        val models = fixture.copy(asr = pinned.asr.map(::tiny))
        val assets = assets(manifest = { models })
        (group + models.asr).forEach { assets.publish(it) }
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val session = async {
            assets.withVerifiedTwoPassModels {
                try {
                    entered.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cancelled.complete(Unit); finishCleanup.await() }
                }
            }
        }
        try {
            withTimeout(10_000) { entered.await() }
            session.cancel()
            withTimeout(10_000) { cancelled.await() }
            assertFalse(assets.running.value) // The reader does not impersonate a downloader.
            assertEquals(StreamingAssetsUnavailable.BUSY, assets.withVerifiedTwoPassModels { fail("Second reader") })
            assets.downloadZipformerSilero()
            assets.download(true)
            assets.downloadTts()
            assertFailsWith<IllegalStateException> { assets.downloadAsset(models.asr.first()) }
            assertFailsWith<IllegalStateException> { assets.importVerified(temp.root) }
            assertFailsWith<IllegalStateException> { assets.delete(asr = true) }
            assertFalse(assets.running.value)
        } finally {
            finishCleanup.complete(Unit)
            session.cancel()
            session.join()
        }
        assertNull(assets.withVerifiedTwoPassModels { })
    }

    private fun SpeechAssets.touch(asset: SpeechAsset, millisAgo: Long) {
        assertTrue(file(asset.path).setLastModified(System.currentTimeMillis() - millisAgo))
    }

    @Test fun warmUpTrustsQuietFilesUntilTheirTimestampChanges() = runBlocking {
        val assets = assets()
        val vad = fixture.sileroVad.single()
        group.forEach { assets.publish(it); assets.touch(it, 60_000) }
        assets.warmUpHashes()
        val stamp = assets.file(vad.path).lastModified()
        // Same size and the same timestamp: the cached stamp is trusted, so nothing is rehashed.
        assets.file(vad.path).writeBytes(ByteArray(vad.bytes.toInt()))
        assertTrue(assets.file(vad.path).setLastModified(stamp))
        assertTrue(assets.zipformerSileroReady())
        // A different timestamp invalidates the entry and the corrupt content is rejected.
        assertTrue(assets.file(vad.path).setLastModified(stamp + 5_000))
        assertFalse(assets.zipformerSileroReady())
    }

    @Test fun recentlyWrittenFilesAreNeverServedFromCache() = runBlocking {
        val assets = assets()
        val vad = fixture.sileroVad.single()
        group.forEach { assets.publish(it); assets.touch(it, 0) }
        assets.warmUpHashes()
        assertTrue(assets.zipformerSileroReady())
        val stamp = assets.file(vad.path).lastModified()
        assets.file(vad.path).writeBytes(ByteArray(vad.bytes.toInt()))
        assertTrue(assets.file(vad.path).setLastModified(stamp))
        assertFalse(assets.zipformerSileroReady())
    }

    @Test fun warmUpSkipsMissingFilesAndTakesNoReaderClaim() = runBlocking {
        val assets = assets()
        assets.warmUpHashes()
        assertFalse(assets.zipformerSileroReady())
        assertTrue(assets.root.listFiles()!!.isEmpty())
        group.forEach { assets.publish(it); assets.touch(it, 60_000) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reader = async {
            assets.withVerifiedStreamingModels { entered.complete(Unit); release.await() }
        }
        try {
            withTimeout(10_000) { entered.await() }
            assets.warmUpHashes() // Must neither block on nor release the active reader claim.
            assertEquals(TwoPassAssetsUnavailable.BUSY, assets.withVerifiedStreamingModels { fail("Second reader") })
        } finally {
            release.complete(Unit)
            reader.join()
        }
        assertNull(assets.withVerifiedStreamingModels { })
    }

    @Test fun constructionAndReadinessNeverStartDownload() = runBlocking {
        val assets = assets()
        val sizes = assertNotNull(assets.zipformerSileroSizes())
        assertEquals(fixture.zipformerAsr.sumOf { it.bytes }, sizes.zipformerBytes)
        assertEquals(fixture.sileroVad.sumOf { it.bytes }, sizes.sileroBytes)
        assertEquals(group.sumOf { it.bytes }, sizes.totalBytes)
        assertFalse(assets.zipformerSileroReady())
        assertFalse(assets.running.value)
        assertEquals(StreamingSpeechDownload.Idle, assets.streamingDownload.value)
        assertEquals("", assets.progress.value)
        assertTrue(assets.root.listFiles()!!.isEmpty())
    }

    @Test fun missingSnapshotOrEitherGroupDisablesDownloadAndReadiness() = runBlocking {
        val v2 = fixture
        for (manifest in listOf(null, v2.copy(zipformerAsr = emptyList(), sileroVad = emptyList()),
            v2.copy(sileroVad = emptyList()), v2.copy(zipformerAsr = emptyList()))) {
            val assets = assets(manifest = { manifest })
            group.forEach { assets.publish(it) }
            assertNull(assets.zipformerSileroSizes())
            assertFalse(assets.zipformerSileroReady())
            assets.downloadZipformerSilero()
            assertFalse(assets.running.value)
            assertEquals(StreamingSpeechDownload.Idle, assets.streamingDownload.value)
            assertContains(assets.progress.value, if (manifest == null) "清单不可用" else "缺少")
        }
    }

    @Test fun downloadsOnlyPinnedCombinationAndSkipsVerifiedFiles() = runBlocking {
        val calls = mutableListOf<String>()
        var starts = 0
        // The required vocabulary used to have only the primary source.
        val tokens = group.single { it.path.endsWith("/tokens.txt") }
        val assets = assets(start = { starts++ }) { url ->
            assertEquals(1, starts)
            calls += url.toExternalForm()
            val asset = group.single { it.sources.any { source -> source.url == url.toExternalForm() } }
            val status = if (asset == tokens && url.host != "huggingface.co") 503 else 200
            SpeechDownloadResponse(url, bytes(asset), status)
        }
        assertEquals(201_383_729L, (pinned.zipformerAsr + pinned.sileroVad).sumOf { it.bytes })
        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertIs<StreamingSpeechDownload.Completed>(assets.streamingDownload.value)
        assertTrue(assets.zipformerSileroReady())
        assertContains(assets.progress.value, "下载并校验完成")
        val expected = group.flatMap { asset ->
            if (asset == tokens) asset.sources.map { it.url } else listOf(asset.sources.first().url)
        }
        assertEquals(expected, calls)
        val paths = assets.root.walkTopDown().filter { it.isFile }.map { it.relativeTo(assets.root).invariantSeparatorsPath }.toSet()
        assertEquals(group.flatMap { listOf(it.path, it.path + ".verified") }.toSet(), paths)

        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertEquals(2, starts)
        assertEquals(expected, calls)
        assertTrue(assets.zipformerSileroReady())
    }

    @Test fun readinessRequiresEveryPublishedFileAndMatchingMarkerAndHash() = runBlocking {
        val assets = assets()
        fixture.zipformerAsr.forEach { assets.publish(it) }
        val vad = fixture.sileroVad.single()
        assertFalse(assets.zipformerSileroReady())
        assets.write(vad.path + ".part", bytes(vad))
        assets.write(vad.path + ".verified", vad.sha256.toByteArray())
        assertFalse(assets.zipformerSileroReady()) // Marker and full-sized partial are not publication.
        assets.file(vad.path + ".part").delete()
        assets.write(vad.path, ByteArray(vad.bytes.toInt()))
        assertFalse(assets.zipformerSileroReady()) // Correct marker and size are insufficient.
        assets.write(vad.path, bytes(vad))
        assets.write(vad.path + ".verified", "wrong marker".toByteArray())
        assertFalse(assets.zipformerSileroReady())
        assets.file(vad.path + ".verified").delete()
        assertFalse(assets.zipformerSileroReady())
        assets.publish(vad)
        assertTrue(assets.zipformerSileroReady())
    }

    @Test fun hashFailurePublishesNothingAndRetryRepairsOnlyTheInvalidAsset() = runBlocking {
        val vad = fixture.sileroVad.single()
        val calls = mutableListOf<String>()
        var corrupt = true
        val assets = assets(start = {}) { url ->
            calls += url.toExternalForm()
            assertTrue(vad.sources.any { it.url == url.toExternalForm() })
            SpeechDownloadResponse(url, if (corrupt) ByteArray(vad.bytes.toInt()) else bytes(vad))
        }
        fixture.zipformerAsr.forEach { assets.publish(it) }
        val legacyFile = pinned.asr.first().path
        val legacyBytes = "keep legacy".toByteArray()
        assets.write(legacyFile, legacyBytes)
        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertFalse(assets.zipformerSileroReady())
        assertContains(assets.progress.value, "SHA-256 校验失败")
        assertEquals(vad.sources.map { it.url }, calls)
        for (suffix in listOf("", ".part", ".verified")) assertFalse(assets.file(vad.path + suffix).exists())

        // A stale marker plus same-size bad final bytes must not short circuit retry either.
        assets.write(vad.path, ByteArray(vad.bytes.toInt()))
        assets.write(vad.path + ".verified", vad.sha256.toByteArray())
        corrupt = false
        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertEquals(vad.sources.map { it.url } + vad.sources.first().url, calls)
        assertTrue(assets.zipformerSileroReady())
        assertContentEquals(legacyBytes, assets.file(legacyFile).readBytes())
    }

    @Test fun cancellationKeepsPartialAndHoldsWriterSlotUntilIoUnwindsThenResumes() = runBlocking {
        val vad = fixture.sileroVad.single()
        val payload = bytes(vad)
        val suspendedRead = CompletableDeferred<Unit>()
        val unblockRead = CountDownLatch(1)
        var starts = 0
        val calls = mutableListOf<String>()
        val assets = assets(start = { starts++ }) { url ->
            calls += url.toExternalForm()
            if (calls.size == 1) SpeechDownloadResponse(url, object : InputStream() {
                private var first = true
                override fun read(): Int = error("Expected buffered reads")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (first) {
                        first = false
                        b[off] = payload[0]
                        return 1
                    }
                    suspendedRead.complete(Unit)
                    check(unblockRead.await(10, TimeUnit.SECONDS))
                    return -1
                }
            }) else object : SpeechDownloadResponse(url, payload.copyOfRange(1, payload.size), 206, "bytes 1-${payload.lastIndex}/${payload.size}") {
                override fun getInputStream(): InputStream {
                    assertEquals("bytes=1-", getRequestProperty("Range"))
                    return super.getInputStream()
                }
            }
        }
        fixture.zipformerAsr.forEach { assets.publish(it) }
        assets.downloadZipformerSilero()
        try {
            withTimeout(10_000) { suspendedRead.await() }
            val progress = assertIs<StreamingSpeechDownload.Downloading>(assets.streamingDownload.value)
            assertEquals(group.size - 1, progress.filesDone)
            assertEquals(group.size, progress.filesTotal)
            assertEquals(group.sumOf { it.bytes }, progress.bytesTotal)
            assertTrue(progress.bytesDone in (progress.bytesTotal - vad.bytes) until progress.bytesTotal)
            assets.cancelZipformerSilero()
            assertTrue(assets.running.value)
            assets.downloadZipformerSilero()
            assets.download(true)
            assets.downloadTts()
            assertContains(assertFailsWith<IllegalStateException> { assets.importVerified(temp.root) }.message.orEmpty(), "取消")
            assertEquals(1, starts)
            assertFalse(assets.zipformerSileroReady())
        } finally {
            unblockRead.countDown()
            assets.awaitIdle()
        }
        assertIs<StreamingSpeechDownload.Cancelled>(assets.streamingDownload.value)
        assertContains(assets.progress.value, "取消")
        assertEquals(1, calls.size)
        assertContentEquals(payload.copyOf(1), assets.file(vad.path + ".part").readBytes())
        assertFalse(assets.file(vad.path + ".verified").exists())
        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertEquals(2, starts)
        assertEquals(List(2) { vad.sources.first().url }, calls)
        assertTrue(assets.zipformerSileroReady())
    }

    @Test fun optInCannotStartDuringLegacyStartupAndImmediateCancelDoesNotStartIo() = runBlocking {
        var starts = 0
        lateinit var assets: SpeechAssets
        assets = assets(start = {
            starts++
            assertTrue(assets.running.value)
            assets.downloadZipformerSilero()
            assertContains(assets.progress.value, "已有模型下载或导入")
            assets.cancel()
        })
        assets.downloadTts()
        assets.awaitIdle()
        assertEquals(1, starts)
        assertContains(assets.progress.value, "取消")
        assertTrue(assets.root.listFiles()!!.isEmpty())
    }

    @Test fun scopedCancelDoesNotCancelLegacyWork() = runBlocking {
        lateinit var assets: SpeechAssets
        var connections = 0
        assets = assets(start = {
            assertEquals(StreamingSpeechDownload.Idle, assets.streamingDownload.value)
            assets.cancelZipformerSilero() // A stale click must not cancel this legacy job.
        }) { url ->
            connections++
            SpeechDownloadResponse(url, byteArrayOf(), 503)
        }
        assets.downloadTts()
        assets.awaitIdle()
        assertTrue(connections > 0)
        assertEquals(StreamingSpeechDownload.Idle, assets.streamingDownload.value)
        assertContains(assets.progress.value, "下载失败")
    }

    @Test fun serviceStartFailureReleasesWriterAndNeverStartsIo() = runBlocking {
        var starts = 0
        lateinit var assets: SpeechAssets
        assets = assets(start = {
            assertTrue(assets.running.value)
            if (++starts == 1) throw IllegalStateException("fixture service denied")
            assets.cancel()
        })
        assets.downloadZipformerSilero()
        assertFalse(assets.running.value)
        assertEquals("fixture service denied", assets.progress.value)
        assets.downloadZipformerSilero()
        assets.awaitIdle()
        assertEquals(2, starts)
        assertContains(assets.progress.value, "取消")
        assertTrue(assets.root.listFiles()!!.isEmpty())
    }
}
