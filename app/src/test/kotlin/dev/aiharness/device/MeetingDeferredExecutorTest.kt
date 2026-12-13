package dev.aiharness.device

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.MeetingDeferredExecutor.Outcome
import dev.aiharness.device.speech.Qwen3AsrModelFiles
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Reading
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Recognizer
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Stream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MeetingDeferredExecutorTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `idle claim makes ordered progress across windows through all twelve chunks`() = fixture(count = 12) {
        loadManifest = {
            assertFalse(held.get())
            LocalInferenceGuard.acquireLocal() // Neither recorder nor inference is reserved during validation.
            LocalInferenceGuard.releaseLocal()
            manifest
        }
        val unrelated = directory.resolve("audio-unrelated.wav").apply { writeBytes(wavs.first()) }
        native.onDecode = {
            val prior = native.samples.size - 1
            // Check the file, both Room rows and every pending WAV before each subsequent decode.
            runBlocking { assertFinishedPrefix(prior, extraFiles = setOf(unrelated.name)) }
        }
        assertEquals(Outcome.Complete, execute())
        assertEquals(1, manifestLoads)
        assertEquals(1, admissions)
        assertEquals(1, releases)
        assertEquals((1..12).toList(), native.samples)
        assertEquals(List(12) { listOf("stream", "recognizer") }.flatten(), native.closed)
        val actual = appended()
        assertEquals(pending.map(File::getName), actual.map { it.getValue("key").jsonPrimitive.content })
        actual.forEachIndexed { index, record ->
            assertEquals(JsonPrimitive((index + 1) * CHUNK_MS), record["endOffset"])
            assertTrue(record.getValue("text").jsonPrimitive.content.endsWith("说话人未确定：synthetic ${index + 1}"))
        }
        assertFinishedPrefix(12, extraFiles = setOf(unrelated.name))
        assertContentEquals(wavs.first(), unrelated.readBytes())
        assertReleased()
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(12, native.samples.size)
    }

    @Test fun `soft deadline after validation starts no chunk and does not allow reopening`() = fixture {
        loadManifest = { now = CUTOFF; manifest }
        assertEquals(Outcome.SoftDeadline, execute())
        assertEquals(1, manifestLoads)
        assertEquals(0, admissions)
        now = 1L
        assertEquals(Outcome.AuthorityLost, execute())
        assertNoWork()
    }

    @Test fun `soft deadline in flight permits projection and cleanup but no next chunk`() = fixture(count = 5) {
        native.onDecode = { if (native.samples.size == 2) now = CUTOFF }
        assertEquals(Outcome.SoftDeadline, execute())
        assertEquals(listOf(1, 2), native.samples)
        assertEquals(pending.take(2).map(File::getName), appended().map { it.getValue("key").jsonPrimitive.content })
        assertFinishedPrefix(2)
        now = 1L
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(2, native.samples.size)
        assertReleased()
    }

    @Test fun `busy asset borrow fails immediately without admission or inference`() = fixture {
        assertNull(assets.withPreparedMeetingModels { assertEquals(Outcome.AssetsBusy, execute()) })
        assertEquals(1, manifestLoads) // Only the outer borrow hashed.
        assertEquals(0, admissions)
        assertNoWork()
        assertReleased()
    }

    @Test fun `same-length bad model is not admitted despite the expected verification marker`() = fixture {
        val corrupt = assets.file(manifest.asr.first().path)
        corrupt.writeBytes(ByteArray(corrupt.length().toInt()))
        assertEquals(Outcome.AssetsNotReady, execute())
        assertEquals(0, admissions)
        assertNoWork()
    }

    @Test fun `guard contention does not acquire host admission`() = fixture {
        LocalInferenceGuard.acquireLocal()
        try { assertEquals(Outcome.InferenceBusy, execute()) }
        finally { LocalInferenceGuard.releaseLocal() }
        assertEquals(1, manifestLoads)
        assertEquals(0, admissions)
        assertNoWork()
        assertReleased()
    }

    @Test fun `host refuses admission for independent contention`() = fixture {
        hostAvailable = false // E.g. no way to fence an independent LAN server.
        assertEquals(Outcome.HostBusy, execute())
        assertEquals(1, admissions)
        assertEquals(0, releases)
        assertNoWork()
        assertReleased()
    }

    @Test fun `expired delivery before admission does not even validate models`() = fixture {
        now = EXPIRY
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(0, manifestLoads)
        assertEquals(0, admissions)
        assertNoWork()
    }

    @Test fun `pin invalidated during asset validation never takes a lease`() = fixture {
        loadManifest = {
            runBlocking { replacePin() }
            assertTrue(dispatch.isCurrent())
            manifest
        }
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(1, manifestLoads)
        assertEquals(0, admissions)
        assertNoWork()
    }

    @Test fun `pin invalidated during inference discards the result and never starts a second chunk`() = fixture(count = 3) {
        native.onDecode = { runBlocking { replacePin() }; assertTrue(dispatch.isCurrent()) }
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(0, native.results) // Do not ask the fake native recognizer for its result after invalidation.
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `in-flight expiry discards the synthetic result`() = fixture {
        native.onDecode = { now = EXPIRY }
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
    }

    @Test fun `in-flight revocation discards the synthetic result`() = fixture {
        native.onDecode = { assertTrue(tickets.revoke(nonce)) }
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
    }

    @Test fun `ambiguous append does not project or clean that chunk and stops before the next`() = fixture(count = 4) {
        force = { if (native.samples.size == 3) throw IOException("synthetic sync failure") }
        assertEquals(Outcome.ManualRecovery, execute())
        assertEquals(listOf(1, 2, 3), native.samples)
        assertEquals(pending.take(3).map(File::getName), appended().map { it.getValue("key").jsonPrimitive.content })
        assertFinishedPrefix(2)
        assertReleased()
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(3, native.samples.size)
        assertEquals(1, manifestLoads)
    }

    @Test fun `silent known append cleans the WAV without creating either workspace listing`() = fixture(count = 3) {
        native.text = { "   " }
        assertEquals(Outcome.Complete, execute())
        assertEquals(listOf(1, 2, 3), native.samples)
        assertEquals(pending.map(File::getName), appended().map { it.getValue("key").jsonPrimitive.content })
        appended().forEachIndexed { index, row ->
            assertEquals(JsonPrimitive((index + 1) * CHUNK_MS), row["endOffset"])
            assertEquals(JsonPrimitive(""), row["text"])
            assertNull(row["speech"])
        }
        assertWavsRetained(retained = emptyList())
        assertUnchangedProjection()
        assertReleased()
    }

    @Test fun `already confirmed chunk is skipped without spending its earlier append`() = fixture(count = 3) {
        val first = dispatch.ticket.chunks.first()
        val selected = assertIs<MeetingDeferredDrain.Selection.Pending>(source.select(dispatch, first))
        selected.openWav().use { assertContentEquals(wavs.first(), it.readBytes()) }
        assertTrue(selected.commitIfCurrent(CHUNK_MS, listOf(MeetingUtterance(0, CHUNK_MS, "speaker", "previous append"))))
        native.onDecode = { if (native.samples.size == 1) runBlocking { assertNoSideEffects() } }
        assertEquals(Outcome.Complete, execute())
        assertEquals(listOf(2, 3), native.samples)
        assertEquals(pending.map(File::getName), appended().map { it.getValue("key").jsonPrimitive.content })
        assertWavsRetained(retained = listOf(0))
        assertProjectedPrefix(3)
        assertReleased()
    }

    @Test fun `an externally appended exact-looking pending key is not inferred projected or cleaned`() = fixture(count = 3) {
        val other = """{"key":"${pending.first().name}","text":"external speech","speech":true,"endOffset":$CHUNK_MS}"""
        journal.appendText("$other\n")
        assertEquals(Outcome.ManualRecovery, execute())
        assertTrue(native.samples.isEmpty())
        assertEquals("$beforeJournal$other\n", journal.readText())
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `late WAV substitution rejects append and never starts post commit work`() = fixture(count = 3) {
        val changed = PcmWav.encode(ShortArray(CHUNK_MS.toInt() * 16) { 123 })
        native.onDecode = { pending.first().writeBytes(changed) }
        assertEquals(Outcome.ManualRecovery, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(beforeJournal, journal.readText())
        assertContentEquals(changed, pending.first().readBytes())
        pending.drop(1).zip(wavs.drop(1)).forEach { (file, bytes) -> assertContentEquals(bytes, file.readBytes()) }
        assertUnchangedProjection()
        assertReleased()
    }

    @Test fun `Room failure after known append stops in the same window and does not retry`() = fixture(count = 4) {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_meeting BEFORE INSERT ON meetings BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        assertEquals(Outcome.ManualRecovery, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(listOf(pending.first().name), appended().map { it.getValue("key").jsonPrimitive.content })
        assertNoSideEffects() // Both Room writes rolled back; no transcript publication or unlink.
        sql.execSQL("DROP TRIGGER fail_meeting")
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(listOf(1), native.samples)
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `transcript publication failure can leave derived Room rows but keeps pending WAVs`() = fixture(count = 4) {
        assertTrue(transcript.delete())
        assertTrue(transcript.mkdir())
        assertEquals(Outcome.ManualRecovery, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(1, appended().size)
        assertTrue(transcript.isDirectory)
        assertProjectedRows(expectedProjection(1))
        assertWavsRetained()
        assertReleased()
    }

    @Test fun `revoke after confirmed append stops suspended projection and preserves pending WAVs`() = fixture(count = 4) {
        val transactionEntered = CompletableDeferred<Unit>()
        val releaseTransaction = CompletableDeferred<Unit>()
        val blocker = async { db.withTransaction { transactionEntered.complete(Unit); releaseTransaction.await() } }
        val projectionEntered = CompletableDeferred<Unit>()
        try {
            withTimeout(10_000) { transactionEntered.await() }
            // After force, the first ticket check is the drain's post-append check; the second is
            // inside the projection mutex. The Room writer cannot finish until released below.
            var checks = 0
            force = { ticketClock = { if (++checks == 2) projectionEntered.complete(Unit); now } }
            val task = async { execute() }
            withTimeout(10_000) { projectionEntered.await() }
            assertTrue(held.get())
            assertNull(LocalInferenceGuard.tryWithDeferredExclusive { Unit })
            assertEquals(PreparedMeetingAssetsUnavailable.BUSY, assets.withPreparedMeetingModels { fail("Borrow released early") })
            assertTrue(tickets.revoke(nonce))
            releaseTransaction.complete(Unit)
            assertEquals(Outcome.AuthorityLost, withTimeout(10_000) { task.await() })
        } finally {
            releaseTransaction.complete(Unit)
            blocker.join()
        }
        assertEquals(listOf(1), native.samples)
        assertEquals(1, appended().size)
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `hard expiry at final unlink keeps all pending WAVs even with both projections published`() = fixture(count = 3) {
        ticketClock = { if (transcript.readText().contains("synthetic 1")) EXPIRY else now }
        assertEquals(Outcome.AuthorityLost, execute())
        assertEquals(listOf(1), native.samples)
        assertEquals(1, appended().size)
        assertProjectedPrefix(1)
        assertWavsRetained()
        assertReleased()
    }

    @Test fun `execution cancellation at final unlink is not masked by live delivery`() = fixture(count = 3) {
        val start = CompletableDeferred<Unit>()
        val task = async { start.await(); execute() }
        ticketClock = {
            if (transcript.readText().contains("synthetic 1")) task.cancel()
            now
        }
        start.complete(Unit)
        assertFailsWith<CancellationException> { withTimeout(10_000) { task.await() } }
        assertTrue(task.isCancelled)
        assertTrue(delivery.isActive)
        assertEquals(listOf(1), native.samples)
        assertEquals(1, appended().size)
        assertProjectedPrefix(1)
        assertWavsRetained()
        assertEquals(Outcome.AuthorityLost, execute())
        assertReleased()
    }

    @Test fun `native failure without any write cannot reopen the dispatch even on a different executor`() = fixture(count = 3) {
        native.onDecode = { throw IOException("synthetic native failure") }
        assertEquals(Outcome.ManualRecovery, execute())
        native.onDecode = {}
        assertTrue(delivery.isActive)
        assertEquals(Outcome.AuthorityLost, execute()) // execute constructs a fresh executor each time.
        assertEquals(1, manifestLoads)
        assertEquals(listOf(1), native.samples)
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `cancellation during fake native keeps every lease until native and cleanup both unwind`() = fixture(withHost = true) {
        val nativeEntered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val unblockNative = CountDownLatch(1)
        val unblockCleanup = CountDownLatch(1)
        native.onDecode = { nativeEntered.complete(Unit); check(unblockNative.await(10, TimeUnit.SECONDS)) }
        native.onRecognizerClose = { cleanupEntered.complete(Unit); check(unblockCleanup.await(10, TimeUnit.SECONDS)) }
        val task = async { execute() }
        suspend fun assertStillHeld() {
            assertFalse(task.isCompleted)
            assertTrue(held.get())
            assertEquals(0, releases)
            assertFalse(recorder.withIdleMicrophone { fail("Recorder reservation released early") })
            assertEquals(PreparedMeetingAssetsUnavailable.BUSY, assets.withPreparedMeetingModels { fail("Borrow released early") })
            assertNull(LocalInferenceGuard.tryWithDeferredExclusive { Unit })
        }
        try {
            withTimeout(5_000) { nativeEntered.await() }
            assertEquals(Outcome.AuthorityLost, execute()) // Concurrent invocation cannot close the running attempt.
            assertTrue(dispatch.isCurrent())
            task.cancel()
            assertTrue(delivery.isActive) // The delivered Job need not be the execution Job.
            assertFalse(dispatch.isCurrent())
            assertStillHeld()
            unblockNative.countDown()
            withTimeout(5_000) { cleanupEntered.await() }
            assertStillHeld()
        } finally {
            unblockNative.countDown()
            unblockCleanup.countDown()
            task.join()
        }
        assertFailsWith<CancellationException> { task.await() }
        assertTrue(recorder.withIdleMicrophone {})
        assertEquals(listOf("stream", "recognizer"), native.closed)
        assertEquals(1, releases)
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
        assertReleased()
    }

    @Test fun `cancellation of execution Job at final append fence is not masked by live delivery`() = fixture {
        val start = CompletableDeferred<Unit>()
        val task = async { start.await(); execute() }
        var checks = 0
        native.onRecognizerClose = {
            ticketClock = {
                if (++checks == 2) task.cancel() // First is post-inference; second is LR4G's final record fence.
                now
            }
        }
        start.complete(Unit)
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(2, checks)
        assertTrue(delivery.isActive)
        assertEquals(beforeJournal, journal.readText())
        assertNoSideEffects()
        assertReleased()
    }

    private fun fixture(count: Int = 1, withHost: Boolean = false, test: suspend Fixture.() -> Unit) = runBlocking(Dispatchers.IO) {
        val f = Fixture(temp.newFolder(), temp.newFolder(), this)
        try {
            if (withHost) f.prepareHost()
            f.setup(count)
            f.test()
        } finally {
            f.delivery.cancel()
            f.recorderJob.cancelAndJoin()
            f.db.close()
        }
    }

    private class Fixture(privateDir: File, stateDir: File, scope: kotlinx.coroutines.CoroutineScope) : kotlinx.coroutines.CoroutineScope by scope {
        private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getFilesDir() = privateDir
            override fun getNoBackupFilesDir() = stateDir
        }
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        var force: () -> Unit = {}
        val files = MeetingFiles(context, db, MeetingPlaybackMetadata({ stateDir }, syncParent = {})) {
            force()
            it.force(true)
        }
        val id = "synthetic-meeting"
        val directory = files.dir(id)
        val journal = directory.resolve("events.jsonl")
        val transcript = directory.resolve("transcript.md")
        private val registration = Registration()
        @Volatile var now = 1L
        @Volatile var ticketClock: () -> Long = { now }
        val tickets = MeetingDeferredTickets(stateDir, registration, { ticketClock() }, {})
        val delivery = Job()
        lateinit var dispatch: MeetingDeferredTickets.Dispatch
        lateinit var source: MeetingFiles.DeferredSource
        lateinit var nonce: UUID
        lateinit var pending: List<File>
        lateinit var wavs: List<ByteArray>
        lateinit var beforeJournal: String
        private lateinit var beforeTranscript: String
        private lateinit var beforeOtherFiles: Set<String>
        private val speechPin = DownloadManifest.PackageRelease("unused", null, 1, emptyList())
        val manifest = DownloadManifest(emptyList(), emptyList(), emptyList(), listOf(
            "conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer/merges.txt",
            "tokenizer/vocab.json", "tokenizer/tokenizer_config.json",
        ).map { pin("qwen3-asr-1.7b/$it") }, listOf(pin("speakers/segmentation.onnx"), pin("speakers/embedding.onnx")),
            emptyList(), emptyList(), speechPin, speechPin, emptyMap())
        var loadManifest: () -> DownloadManifest = { manifest }
        var manifestLoads = 0
        val held = AtomicBoolean()
        var admissions = 0
        var releases = 0
        var hostAvailable = true
        val assets = SpeechAssets(context, { fail("Unexpected download service") }, { fail("Unexpected transport") }) {
            manifestLoads++
            loadManifest()
        }
        val native = FakeNative(held)
        val recorderJob = Job()
        lateinit var recorder: MeetingRecorder
        private var realAdmission: MeetingDeferredExecutor.Admission? = null

        suspend fun prepareHost() {
            val recorderScope = CoroutineScope(Dispatchers.IO + recorderJob)
            recorder = MeetingRecorder(files, assets, MeetingRecorder.Runtime(
                checkPermission = { fail("No microphone permission request") },
                available = { fail("No manual availability check") },
                unloadForMeeting = { fail("No eviction") },
                openMic = { fail("No microphone") },
                transcribe = { _, _, _ -> fail("No recorder ASR") },
                releaseSpeech = { fail("No recorder speech release") },
            ), recorderScope)
            recorderJob.children.toList().joinAll() // Finish recovery before creating the source.
            realAdmission = MeetingDeferredHostAdmission(recorder)
        }

        private val admission = MeetingDeferredExecutor.Admission {
            admissions++
            if (!hostAvailable || !held.compareAndSet(false, true)) return@Admission null
            assertFailsWith<IllegalStateException> { LocalInferenceGuard.acquireLocal() }
            val managed = realAdmission?.let { assertNotNull(it.tryAcquire()) }
            AutoCloseable {
                managed?.close()
                assertTrue(held.compareAndSet(true, false))
                releases++
            }
        }

        suspend fun setup(count: Int) {
            for (pin in manifest.asr + manifest.speakers) {
                assets.file(pin.path).apply { parentFile!!.mkdirs(); writeBytes(modelBytes(pin.path)) }
                assets.file(pin.path + ".verified").writeText(pin.sha256)
            }
            db.sessionDao().insert(SessionEntity(id, null, "Synthetic", null, createdAt = 1, updatedAt = 1))
            files.create(id)
            files.update(id, "segment" to JsonPrimitive(1), "local" to JsonPrimitive(true))
            val capture = MeetingPendingChunks(write = { file, wav -> file.writeBytes(wav); true })
            val run = capture.begin(id, trackDeferredTail = true)
            files.beginPlaybackRun(run)
            val pcm = List(count) { index -> ShortArray(CHUNK_MS.toInt() * 16) { (index + 1).toShort() } }
            pending = pcm.indices.map { directory.resolve("pending-${(it * CHUNK_MS).toString().padStart(14, '0')}-1.wav") }
            wavs = pcm.map(PcmWav::encode)
            pending.forEachIndexed { index, path -> capture.publish(run, path, (index + 1) * CHUNK_MS, pcm[index], false) }
            assertTrue(capture.fenceForDeferredStop(run))
            val offer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
                MeetingDeferredDrainPolicy.Source(id, "synthetic-stopped-run"), MeetingDeferredDrainPolicy.Route.LocalOnly,
                false, EXPIRY, assertNotNull(capture.verifiedDeferredTail(run, directory)),
            ))
            source = assertNotNull(files.pinStoppedDeferredSource(capture, run, offer))
            files.playbackMetadata.end(run)
            capture.end(run)
            nonce = assertNotNull(tickets.armConfirmed(offer, offer))
            dispatch = assertNotNull(tickets.bindDispatch(assertNotNull(tickets.claim(MeetingDeferredTrigger.DeviceIdle, nonce)), delivery))
            beforeJournal = journal.readText()
            beforeTranscript = transcript.readText()
            beforeOtherFiles = directory.list()!!.toSet()
        }

        suspend fun execute() = MeetingDeferredExecutor(assets, PreparedMeetingRecognition(native), { now })
            .execute(dispatch, source, CUTOFF, admission)

        suspend fun replacePin() {
            val replacement = MeetingPendingChunks().begin(id)
            files.beginPlaybackRun(replacement)
            files.playbackMetadata.end(replacement)
        }

        fun appended() = journal.readText().removePrefix(beforeJournal).lineSequence().filter(String::isNotBlank)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()

        fun expectedProjection(count: Int) = (listOf(beforeTranscript) + appended().take(count)
            .map { it.getValue("text").jsonPrimitive.content }.filter(String::isNotBlank)).joinToString("\n")

        suspend fun assertProjectedRows(expected: String) {
            assertEquals(expected, assertNotNull(db.documentDao().byId("meeting-$id")).contentMd)
            assertEquals(expected, assertNotNull(db.meetingDao().byId("meeting-$id")).transcriptJson)
        }

        suspend fun assertProjectedPrefix(count: Int) {
            val expected = expectedProjection(count)
            assertEquals(expected, transcript.readText())
            assertProjectedRows(expected)
        }

        fun assertWavsRetained(retained: Iterable<Int> = pending.indices, extraFiles: Set<String> = emptySet()) {
            val removed = pending.indices.filterNot { it in retained }.map { pending[it].name }
            assertEquals(beforeOtherFiles - removed.toSet() + extraFiles, directory.list()!!.toSet())
            retained.forEach { assertContentEquals(wavs[it], pending[it].readBytes()) }
            assertEquals(2, registration.registered)
        }

        suspend fun assertUnchangedProjection() {
            assertEquals(beforeTranscript, transcript.readText())
            assertNull(db.documentDao().byId("meeting-$id"))
            assertNull(db.meetingDao().byId("meeting-$id"))
        }

        suspend fun assertNoSideEffects() {
            assertWavsRetained()
            assertUnchangedProjection()
        }

        suspend fun assertFinishedPrefix(count: Int, extraFiles: Set<String> = emptySet()) {
            assertWavsRetained(count until pending.size, extraFiles)
            if (count == 0) assertUnchangedProjection() else assertProjectedPrefix(count)
        }

        suspend fun assertNoWork() {
            assertEquals(beforeJournal, journal.readText())
            assertTrue(native.samples.isEmpty())
            assertNoSideEffects()
        }

        suspend fun assertReleased() {
            assertFalse(held.get())
            assertEquals(Unit, LocalInferenceGuard.tryWithDeferredExclusive { Unit })
            loadManifest = { manifest }
            val previousLoads = manifestLoads
            assertNull(assets.withPreparedMeetingModels {})
            manifestLoads = previousLoads
        }
    }

    private class FakeNative(private val held: AtomicBoolean) : PreparedMeetingRecognition.Factory {
        val samples = mutableListOf<Int>()
        val closed = mutableListOf<String>()
        var results = 0
        var text: (Int) -> String = { "synthetic $it" }
        var onDecode: () -> Unit = {}
        var onRecognizerClose: () -> Unit = {}
        override fun openSegmenter(models: PreparedMeetingModels): PreparedMeetingRecognition.Segmenter {
            assertTrue(held.get())
            return object : PreparedMeetingRecognition.Segmenter {
                override fun process(samples: FloatArray) = arrayOf(OfflineSpeakerDiarizationSegment(0f, 0.2f, 7))
                override fun close() { assertTrue(held.get()) }
            }
        }
        override fun openRecognizer(files: Qwen3AsrModelFiles): Recognizer = object : Recognizer {
            override fun createStream(): Stream = object : Stream {
                override fun acceptWaveform(samples: FloatArray) {
                    assertTrue(held.get())
                    assertEquals(3200, samples.size)
                    this@FakeNative.samples += (samples.first() * 32768f).toInt()
                }
                override fun decode() = onDecode()
                override fun result(): Reading {
                    results++
                    return Reading(text(samples.last()), 4)
                }
                override fun close() { assertTrue(held.get()); closed += "stream" }
            }
            override fun close() { assertTrue(held.get()); closed += "recognizer"; onRecognizerClose() }
        }
    }

    private class Registration : MeetingDeferredRegistration {
        val active = mutableSetOf<Pair<MeetingDeferredTrigger, UUID>>()
        var registered = 0
        override fun register(trigger: MeetingDeferredTrigger, nonce: UUID) = active.add(trigger to nonce).also { registered++ }
        override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID) = trigger to nonce in active
        override fun isSlotOccupied(trigger: MeetingDeferredTrigger) = active.any { it.first == trigger }
        override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) { active.remove(trigger to nonce) }
    }

    private companion object {
        const val CHUNK_MS = 200L
        const val EXPIRY = 1_000L
        const val CUTOFF = 500L
        fun modelBytes(path: String) = "synthetic $path".toByteArray()
        fun pin(path: String) = modelBytes(path).let { SpeechAsset(path, it.size.toLong(), speechFixtureHash(it), emptyList()) }
    }
}
