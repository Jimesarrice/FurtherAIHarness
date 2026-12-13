package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.SenseVoiceDecoder
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingRecorderHandoffTest {
    @Test fun `stop flush passes one verified PCM snapshot to the actual worker and archives normally`() = runBlocking {
        val original = ShortArray(1_600) { (it * 37).toShort() }
        val replacement = ShortArray(original.size) { 2345 }
        val opens = AtomicInteger()
        withRecorder(open = { file ->
            opens.incrementAndGet()
            object : FilterInputStream(file.inputStream()) {
                override fun close() {
                    super.close()
                    file.writeBytes(PcmWav.encode(replacement))
                }
            }
        }) {
            start(local = true).feed(original)
            recorder.stop()
            val result = transcribed.receive()
            waitStatus("stopped")
            assertTrue(result.local)
            assertContentEquals(original, result.samples)
            assertEquals(1, opens.get())
            assertTrue(files.committed(id, "pending-00000000000000-1.wav"))
            assertContentEquals(PcmWav.encode(replacement), File(files.dir(id), "audio-00000000000000-1.wav").readBytes())
            assertFalse(LocalInferenceGuard.meetingActive)
            assertTrue(files.playbackMetadata.entries(id).isEmpty()) // Archived bytes were replaced.
        }
    }

    @Test fun `fresh verified retain persists exact ordered intervals without ASR content`() = runBlocking {
        val original = ShortArray(1_600) { (it * 37).toShort() }
        withRecorder {
            start().feed(original)
            recorder.stop()
            assertContentEquals(original, transcribed.receive().samples)
            waitStatus("stopped")
            val newStore = MeetingPlaybackMetadata({ metadataFile.parentFile!! })
            val row = newStore.entries(id).single()
            assertEquals(PENDING, row.pendingKey)
            assertEquals(100L, row.committedEndOffsetMs)
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(PcmWav.encode(original)).toHexString(), row.wavSha256Hex)
            assertEquals(listOf(MeetingPlaybackUtterance(0, 7, 19), MeetingPlaybackUtterance(1, 31, 63)), row.utterances)
            assertFalse(metadataFile.readBytes().decodeToString().contains("Synthetic"))
            assertFalse(metadataFile.readBytes().decodeToString().contains("Speaker"))
            assertContains(files.transcript(id), "Synthetic transcript")
            files.hideWorkspaceMeeting(id)
            files.hideWorkspaceDocument(id)
            files.project(id)
            assertEquals(listOf(row), newStore.entries(id))
        }
    }

    @Test fun `persisted UTF-16 spans keep identical multiline utterances distinct`() = runBlocking {
        val speech = "  Synthetic café 🚀\nsecond line\n"
        val result = listOf(MeetingUtterance(7, 19, "Speaker", speech), MeetingUtterance(31, 63, "Speaker", speech))
        withRecorder(result = result) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            val row = MeetingPlaybackMetadata({ metadataFile.parentFile!! }).entries(id).single()
            val text = journalBody()
            val line = "[${MeetingRecorder.stamp(7)}–${MeetingRecorder.stamp(19)}] Speaker：$speech"
            assertEquals("$line\n$line", text)
            val binding = assertNotNull(row.journalSpans)
            assertEquals(listOf(MeetingPlaybackUtterance(0, 7, 19), MeetingPlaybackUtterance(1, 31, 63)), row.utterances)
            assertEquals(listOf(
                MeetingJournalUtteranceSpans.Span(0, 0, line.length),
                MeetingJournalUtteranceSpans.Span(1, line.length + 1, text.length),
            ), binding.verify(PENDING, 100, text))
            val altered = text.replaceFirst("second", "Second")
            assertEquals(text.length, altered.length)
            assertNull(binding.verify(PENDING, 100, altered))
            assertNull(binding.verify(PENDING, 100, text.replace("é", "é")))
            assertNull(binding.verify(PENDING.replace("-1.wav", "-2.wav"), 100, text))
            assertNull(binding.verify(PENDING, 101, text))
        }
    }

    @Test fun `journal normalization leaves audio metadata but cannot bind altered text`() = runBlocking {
        val speech = "Synthetic first\r\n[00:00:00–00:00:00] 未检测到可识别的语音。\nSynthetic second"
        withRecorder(result = listOf(MeetingUtterance(7, 19, "Speaker", speech))) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            val row = files.playbackMetadata.entries(id).single()
            assertEquals(listOf(MeetingPlaybackUtterance(0, 7, 19)), row.utterances)
            assertNull(row.journalSpans)
            assertContains(journalBody(), "Synthetic first\nSynthetic second")
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
        }
    }

    @Test fun `span size bound leaves the entire ordinary transcription and audio row intact`() = runBlocking {
        val speech = "Synthetic bound " + "x".repeat(65_536) + "\n  final line  "
        withRecorder(result = listOf(MeetingUtterance(7, 19, "Speaker", speech))) {
            val pcm = ShortArray(1_600) { 1234 }
            start().feed(pcm)
            recorder.stop()
            assertContentEquals(pcm, transcribed.receive().samples)
            waitStatus("stopped")
            assertEquals(speech, journalBody().substringAfter('：'))
            assertNull(files.playbackMetadata.entries(id).single().journalSpans)
            assertContentEquals(PcmWav.encode(pcm), File(files.dir(id), ARCHIVE).readBytes())
        }
    }

    @Test fun `fresh non-retained capture transcribes without writing playback metadata`() = runBlocking {
        withRecorder {
            start(retain = false).feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            assertContains(journalBody(), "Synthetic transcript")
            assertFalse(File(files.dir(id), ARCHIVE).exists())
            assertFalse(metadataFile.exists())
        }
    }

    @Test fun `ASR racing another journal append cannot issue despite verified WAV and retain`() = runBlocking {
        withRecorder(beforeAsrReturns = {
            assertTrue(files.append(id, PENDING, "Concurrent fixture commit", 100, speech = true))
        }) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            transcribed.receive()
            waitStatus("stopped")
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            assertContains(files.transcript(id), "Concurrent fixture commit")
            assertFalse(files.transcript(id).contains("Synthetic transcript"))
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
        }
    }

    @Test fun `failed retain and committed retry never backfill playback`() = runBlocking {
        withRecorder(beforeAsrReturns = {
            File(files.dir(id), ARCHIVE).apply { mkdir(); resolve("fixture").writeText("block rename") }
        }) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            assertContains(waitStatus("failed").message, "音频归档失败")
            assertTrue(files.committed(id, PENDING))
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            File(files.dir(id), ARCHIVE).deleteRecursively()
            recorder.retry(id).join()
            waitStatus("stopped")
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            transcribed.receive()
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `restart drain can transcribe legacy pending WAV but cannot issue`() = runBlocking {
        withRecorder {
            val pcm = ShortArray(1_600) { 1234 }
            files.update(id, "retain" to kotlinx.serialization.json.JsonPrimitive(true))
            File(files.dir(id), PENDING).writeBytes(PcmWav.encode(pcm))
            recorder.retry(id).join()
            assertContentEquals(pcm, transcribed.receive().samples)
            waitStatus("stopped")
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
        }
    }

    @Test fun `restart retries only the uncommitted suffix and archives all pending WAVs when retained`() = runBlocking {
        assertCheckpointResume(retain = true, failMiddle = false)
    }

    @Test fun `restart retries past a middle read failure without replay and deletes WAVs when not retained`() = runBlocking {
        assertCheckpointResume(retain = false, failMiddle = true)
    }

    @Test fun `dense hour-scale journal survives restart and only the uncommitted tail is decoded`() = runBlocking {
        val committed = 357
        val windowMs = 10_000
        val tail = (committed until committed + 6).map { n ->
            CheckpointChunk(n * windowMs.toLong(), windowMs, (n + 1).toShort())
        }
        // Also leave a WAV whose commit made it to disk before the old process could delete it.
        val pending = listOf(CheckpointChunk((committed - 1) * windowMs.toLong(), windowMs, committed.toShort())) + tail
        val finalOffset = 3_630_000L
        fun marker(n: Int) = "LR5 window $n · synthetic 检查点"
        fun expectedLine(n: Int): String {
            val start = java.time.LocalTime.ofSecondOfDay(n * 10L)
            val clock = java.time.format.DateTimeFormatter.ISO_LOCAL_TIME
            return "[${start.format(clock)}–${start.plusSeconds(1).format(clock)}] Speaker：${marker(n)}"
        }
        val opens = ConcurrentLinkedQueue<String>()
        lateinit var checkpoint: ByteArray
        withRecorder(open = { file ->
            opens.add(file.name)
            file.inputStream()
        }, recognize = { samples ->
            listOf(MeetingUtterance(0, 1_000, "Speaker", marker(samples.first().toInt() - 1)))
        }, prepare = { id, files ->
            // Seed real on-disk commits, not an hour of PCM. Only the short retry batch has WAVs.
            repeat(committed) { n ->
                val start = n * windowMs.toLong()
                assertTrue(files.append(id, checkpointPendingKey(start), expectedLine(n), start + windowMs, speech = true))
            }
            val dir = files.dir(id)
            for (chunk in pending.asReversed()) File(dir, chunk.pending).writeBytes(PcmWav.encode(chunk.pcm))
            files.update(id, "status" to JsonPrimitive("draining"), "segment" to JsonPrimitive(1),
                "offset" to JsonPrimitive(finalOffset), "local" to JsonPrimitive(true), "retain" to JsonPrimitive(false))
            checkpoint = File(dir, "events.jsonl").readBytes()
            // The fixture constructs a fresh recorder and its process-local pending registry after prepare.
        }) {
            val dir = files.dir(id)
            val journal = File(dir, "events.jsonl")
            fun wavs() = dir.listFiles().orEmpty().filter { it.extension == "wav" }.sortedBy { it.name }
            suspend fun assertProjectedWindows(count: Int) {
                // Read the already-written projection; do not call transcript(), which would re-render it.
                val body = File(dir, "transcript.md").readText()
                assertEquals(List(count, ::expectedLine), body.lineSequence().filter { it.startsWith('[') }.toList())
                assertEquals(body, assertNotNull(db.documentDao().byId("meeting-$id")).contentMd)
                assertEquals(body, assertNotNull(db.meetingDao().byId("meeting-$id")).transcriptJson)
            }
            suspend fun retryToStopped() {
                recorder.retry(id).join()
                val terminal = recorder.state.first { it.sessionId == id && it.status in setOf("stopped", "failed") }
                assertEquals("stopped", terminal.status, terminal.message)
                assertEquals(0, terminal.pending)
            }

            awaitStartupRecovery()
            assertEquals("interrupted", files.meta(id).getValue("status").jsonPrimitive.content)
            val recovered = journal.readBytes()
            assertTrue(checkpoint.contentEquals(recovered.copyOfRange(0, checkpoint.size)), "Startup rewrote the checkpoint prefix")
            val recoveredRows = files.readJournal(id)
            assertEquals(committed + 2, recoveredRows.size) // Creation header, committed windows, interruption notice.
            assertTrue(recoveredRows.last().getValue("key").jsonPrimitive.content.startsWith("interrupted-"))
            assertEquals(pending.map { it.pending }, wavs().map { it.name })
            pending.zip(wavs()).forEach { (chunk, wav) -> assertContentEquals(PcmWav.encode(chunk.pcm), wav.readBytes()) }
            assertTrue(opens.isEmpty())
            assertTrue(transcribed.tryReceive().isFailure)
            assertNoMicrophoneOpened()
            assertFalse(LocalInferenceGuard.meetingActive)
            assertProjectedWindows(committed)

            retryToStopped()
            val finished = journal.readBytes()
            assertTrue(recovered.contentEquals(finished.copyOfRange(0, recovered.size)), "Retry rewrote the recovered journal prefix")
            val rows = files.readJournal(id)
            assertEquals(recoveredRows, rows.take(recoveredRows.size))
            val windows = rows.filter { it.getValue("key").jsonPrimitive.content.startsWith("pending-") }
            val count = committed + tail.size
            assertEquals(List(count) { checkpointPendingKey(it * 10_000L) }, windows.map { it.getValue("key").jsonPrimitive.content })
            assertEquals(List(count) { (it + 1) * 10_000L }, windows.map { it.getValue("endOffset").jsonPrimitive.long })
            assertEquals(List(count, ::expectedLine), windows.map { it.getValue("text").jsonPrimitive.content })
            assertEquals(tail.size, rows.size - recoveredRows.size)
            assertEquals(finalOffset, files.meta(id).getValue("offset").jsonPrimitive.long)
            assertProjectedWindows(count)

            // An empty subsequent retry cannot reopen, decode, append, or archive anything.
            retryToStopped()
            assertTrue(finished.contentEquals(journal.readBytes()), "An empty retry changed the journal")
            assertEquals(tail.map { it.pending }, opens.toList())
            for (chunk in tail) {
                val recognition = assertNotNull(transcribed.tryReceive().getOrNull(), "Missing ASR call for ${chunk.pending}")
                assertTrue(recognition.local)
                assertContentEquals(chunk.pcm, recognition.samples, "ASR call order at ${chunk.pending}")
            }
            assertTrue(transcribed.tryReceive().isFailure)
            assertNoMicrophoneOpened()
            assertFalse(LocalInferenceGuard.meetingActive)
            assertTrue(wavs().isEmpty()) // The committed leftover and every newly committed WAV were deleted.
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            assertFalse(metadataFile.exists())
        }
    }

    private suspend fun assertCheckpointResume(retain: Boolean, failMiddle: Boolean) {
        // Seed a checkpoint near the hour mark with < 2 seconds of synthetic samples.
        val archived = CheckpointChunk(3_599_500, 100, 101)
        val committedPending = CheckpointChunk(3_599_600, 160, 202)
        val suffix = listOf(
            CheckpointChunk(3_599_760, 240, 303),
            CheckpointChunk(3_600_000, 300, 404),
            CheckpointChunk(3_600_300, 400, 505),
        )
        val pending = listOf(committedPending) + suffix
        val finalOffset = suffix.last().end
        val opens = ConcurrentLinkedQueue<String>()
        val failNextMiddleOpen = AtomicBoolean(failMiddle)
        var priorJournal = emptyList<JsonObject>()
        withRecorder(open = { file ->
            opens.add(file.name)
            if (file.name == suffix[1].pending && failNextMiddleOpen.getAndSet(false)) {
                throw IOException("synthetic middle chunk read failure")
            }
            file.inputStream()
        }, prepare = { id, files ->
            val dir = files.dir(id)
            if (retain) File(dir, archived.archive).writeBytes(PcmWav.encode(archived.pcm))
            // Reverse creation order to distinguish chronological drain from directory iteration.
            for (chunk in pending.asReversed()) File(dir, chunk.pending).writeBytes(PcmWav.encode(chunk.pcm))
            assertTrue(files.append(id, archived.pending, "Earlier synthetic speech", archived.end, speech = true))
            assertTrue(files.append(id, committedPending.pending, "Committed before cleanup", committedPending.end, speech = true))
            files.update(id, "status" to JsonPrimitive("draining"), "segment" to JsonPrimitive(1),
                "offset" to JsonPrimitive(finalOffset), "local" to JsonPrimitive(true), "retain" to JsonPrimitive(retain))
            priorJournal = files.readJournal(id)
        }) {
            fun pendingNames() = files.dir(id).listFiles().orEmpty().map { it.name }
                .filter { it.startsWith("pending-") }.sorted()
            fun committedChunks() = files.readJournal(id).filter { it.getValue("key").jsonPrimitive.content.startsWith("pending-") }
                .map { it.getValue("key").jsonPrimitive.content to it.getValue("endOffset").jsonPrimitive.long }

            awaitStartupRecovery()
            assertEquals("interrupted", files.meta(id).getValue("status").jsonPrimitive.content)
            val recovered = files.readJournal(id)
            assertEquals(priorJournal, recovered.dropLast(1))
            assertTrue(recovered.last().getValue("key").jsonPrimitive.content.startsWith("interrupted-"))
            assertEquals(pending.map { it.pending }, pendingNames())
            assertTrue(opens.isEmpty())
            assertTrue(transcribed.tryReceive().isFailure)
            assertNoMicrophoneOpened()

            val prefix = listOf(archived, committedPending)
            recorder.retry(id).join()
            if (failMiddle) {
                assertContains(waitStatus("failed").message, "synthetic middle chunk read failure")
                assertEquals((prefix + suffix.first()).map { it.pending to it.end }, committedChunks())
                assertEquals(suffix.drop(1).map { it.pending }, pendingNames())
                assertEquals(suffix.take(2).map { it.pending }, opens.toList())
                recorder.retry(id).join()
            }
            assertEquals(0, waitStatus("stopped").pending)
            val expectedOpens = if (failMiddle) suffix.take(2) + suffix.drop(1) else suffix
            assertEquals(expectedOpens.map { it.pending }, opens.toList())
            for (chunk in suffix) {
                val recognition = assertNotNull(transcribed.tryReceive().getOrNull(), "Missing ASR call for ${chunk.pending}")
                assertTrue(recognition.local)
                assertContentEquals(chunk.pcm, recognition.samples, "ASR call order at ${chunk.pending}")
            }
            assertTrue(transcribed.tryReceive().isFailure)
            assertNoMicrophoneOpened()
            assertEquals(recovered, files.readJournal(id).take(recovered.size))
            assertEquals((prefix + suffix).map { it.pending to it.end }, committedChunks())
            assertEquals(finalOffset, files.meta(id).getValue("offset").jsonPrimitive.long)
            assertEquals(files.transcript(id), db.documentDao().byId("meeting-$id")?.contentMd)

            val retained = if (retain) prefix + suffix else emptyList()
            val wavs = files.dir(id).listFiles().orEmpty().filter { it.extension == "wav" }.sortedBy { it.name }
            assertEquals(retained.map { it.archive }, wavs.map { it.name })
            for ((chunk, wav) in retained.zip(wavs)) assertContentEquals(PcmWav.encode(chunk.pcm), wav.readBytes())
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            assertFalse(metadataFile.exists())
        }
    }

    @Test fun `atomic metadata write failure leaves ordinary capture successful`() = runBlocking {
        withRecorder {
            File(metadataFile.path + ".tmp").apply { mkdir(); resolve("synthetic").writeText("block temp replacement") }
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            assertContains(files.transcript(id), "Synthetic transcript")
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            assertFalse(metadataFile.exists())
        }
    }

    @Test fun `managed delete and restore never resurrect metadata and do preserve archive`() = runBlocking {
        withRecorder {
            val pcm = ShortArray(1_600) { 1234 }
            start().feed(pcm)
            recorder.stop()
            waitStatus("stopped")
            assertNotNull(files.playbackMetadata.entries(id).single().journalSpans).also {
                assertNotNull(it.verify(PENDING, 100, journalBody()))
            }
            val preview = files.previewDeletion(id)
            assertFailsWith<IllegalStateException> { files.trashSession(id, "unapproved", true) }
            assertEquals(1, files.playbackMetadata.entries(id).size)
            assertTrue(files.trashSession(id, preview.fingerprint, true))
            withTrashToken { ops, token ->
                assertTrue(files.playbackMetadata.entries(id).isEmpty())
                val restored = files.restoreFileUndo(ops, token)
                assertFalse(restored.isError, restored.content)
                assertTrue(files.playbackMetadata.entries(id).isEmpty())
                assertTrue(MeetingPlaybackMetadata({ metadataFile.parentFile!! }).entries(id).isEmpty())
                assertContains(files.transcript(id), "Synthetic transcript")
                assertContentEquals(PcmWav.encode(pcm), File(files.dir(id), ARCHIVE).readBytes())
            }
        }
    }

    @Test fun `revocation sync failure blocks managed delete and managed restore stages`() = runBlocking {
        var fail = true
        withRecorder(syncParent = { if (fail) throw IOException("synthetic sync failure") }) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            assertEquals(1, files.playbackMetadata.entries(id).size)
            assertContains(assertFailsWith<IllegalStateException> { files.trashSession(id) }.message.orEmpty(), "撤销失败")
            assertTrue(files.exists(id))
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            fail = false
            assertTrue(files.trashSession(id))
            withTrashToken { ops, token ->
                fail = true
                val blocked = files.restoreFileUndo(ops, token)
                assertTrue(blocked.isError)
                assertContains(blocked.content, "撤销失败")
                assertTrue(checkNotNull(ops.directoryUndo(token)).backup.isDirectory)
                assertFalse(files.exists(id))
                assertNull(db.sessionDao().byId(id))
                fail = false
                val restored = files.restoreFileUndo(ops, token)
                assertFalse(restored.isError, restored.content)
                assertNotNull(db.sessionDao().byId(id))
                assertTrue(files.playbackMetadata.entries(id).isEmpty())
            }
        }
    }

    @Test fun `corrupt store fails closed for issuance and managed orphan while ordinary capture succeeds`() = runBlocking {
        withRecorder {
            val damaged = byteArrayOf(0x4d, 0x54, 0x39, 0x49)
            metadataFile.writeBytes(damaged)
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            assertContentEquals(damaged, metadataFile.readBytes())
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
            assertContains(files.transcript(id), "Synthetic transcript")
            db.sessionDao().delete(checkNotNull(db.sessionDao().byId(id)))
            assertContains(assertFailsWith<IllegalStateException> { files.project(id) }.message.orEmpty(), "撤销失败")
            assertTrue(files.exists(id))
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
        }
    }

    @Test fun `actual rollback restores ordinary state but not metadata`() = runBlocking {
        withRecorder {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            waitStatus("stopped")
            assertEquals(1, files.playbackMetadata.entries(id).size)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_fixture_delete BEFORE DELETE ON sessions BEGIN SELECT RAISE(ABORT, 'synthetic deletion failure'); END")
            val failure = assertFails { files.trashSession(id) }
            assertTrue(failure.suppressed.isEmpty())
            assertTrue(files.exists(id))
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            assertFalse(File(files.dir(id), "deleted-session.json").exists())
            assertNotNull(db.sessionDao().byId(id))
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
        }
    }

    @Test fun `actual recovery invalidates a verified in-flight ASR result before its late append`() = runBlocking {
        val releaseAsr = CompletableDeferred<Unit>()
        withRecorder(beforeAsrReturns = { releaseAsr.await() }) {
            start().feed(ShortArray(1_600) { 1234 })
            recorder.stop()
            transcribed.receive()
            // Simulate a prepared meeting snapshot that the generic file layer already copied.
            File(files.dir(id), "deleted-session.json").writeText("""{"schema":1,"id":"$id"}""")
            try { files.restoreRecoveredSessions() } finally { releaseAsr.complete(Unit) }
            waitStatus("stopped")
            assertTrue(files.committed(id, PENDING))
            assertTrue(File(files.dir(id), ARCHIVE).isFile)
            assertTrue(files.playbackMetadata.entries(id).isEmpty())
        }
    }

    @Test fun `stale same ID generation cannot run validation after revoke or re-admission`() = runBlocking {
        withRecorder {
            val chunks = MeetingPendingChunks()
            val old = chunks.begin(id)
            files.beginPlaybackRun(old)
            assertTrue(files.trashSession(id))
            withTrashToken { ops, token ->
                val restored = files.restoreFileUndo(ops, token)
                assertFalse(restored.isError, restored.content)
            }
            var validations = 0
            files.playbackMetadata.publish(old) { validations++; null }
            chunks.end(old)
            val next = chunks.begin(id)
            files.beginPlaybackRun(next)
            files.playbackMetadata.end(old)
            files.playbackMetadata.publish(old) { validations++; null }
            assertEquals(0, validations)
            files.playbackMetadata.publish(next) { validations++; null }
            assertEquals(1, validations)
        }
    }

    @Test fun `visible in-flight file waits and same-size replacement fails before explicit legacy retry`() = runBlocking {
        val original = ShortArray(160_000) { 1234 }
        val replacement = ShortArray(original.size) { 5678 }
        val visible = CompletableDeferred<Unit>()
        val opened = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        withRecorder(write = { file, bytes ->
            assertContentEquals(PcmWav.encode(original), bytes)
            file.writeBytes(PcmWav.encode(replacement))
            visible.complete(Unit)
            check(finish.await(10, TimeUnit.SECONDS))
            true
        }, open = { file -> opened.complete(Unit); file.inputStream() }) {
            try {
                start(local = false).feed(original)
                visible.await()
                // The worker polls every 250 ms, but the reservation is not eligible yet.
                assertNull(withTimeoutOrNull(750) { opened.await() })
            } finally {
                finish.countDown()
            }
            assertContains(waitStatus("failed").message, "重试将按未校验缓存处理")
            assertTrue(opened.isCompleted)
            assertTrue(transcribed.tryReceive().isFailure)
            assertFalse(files.committed(id, "pending-00000000000000-1.wav"))
            assertTrue(File(files.dir(id), "pending-00000000000000-1.wav").exists())
            assertFalse(LocalInferenceGuard.meetingActive)
            recorder.retry(id).join()
            val result = transcribed.receive()
            assertFalse(result.local)
            assertContentEquals(replacement, result.samples)
            waitStatus("stopped")
            assertTrue(File(files.dir(id), "audio-00000000000000-1.wav").exists())
        }
    }

    @Test fun `pause and resume keep spent capacity while a new recording owns a fresh generation`() = runBlocking {
        val original = ShortArray(160_000) { 1234 }
        val replacement = ShortArray(original.size) { 5678 }
        val writes = AtomicInteger()
        withRecorder(handoff = MeetingPendingChunkHandoff(1), write = { file, bytes ->
            file.writeBytes(if (writes.incrementAndGet() == 1) bytes else PcmWav.encode(replacement))
            true
        }) {
            start().feed(original)
            assertContentEquals(original, transcribed.receive().samples)
            recorder.pause()
            waitStatus("paused")
            assertTrue(LocalInferenceGuard.meetingActive)
            start().feed(original)
            // The first receipt consumed the capacity. A resume must not reset it.
            assertContentEquals(replacement, transcribed.receive().samples)
            assertEquals(1, files.meta(id)["segment"]!!.jsonPrimitive.int)
            recorder.stop()
            waitStatus("stopped")
            start().feed(original)
            // A genuinely new recording gets a new run and rejects this replacement.
            waitStatus("failed")
            assertEquals(2, files.meta(id)["segment"]!!.jsonPrimitive.int)
            assertTrue(transcribed.tryReceive().isFailure)
            recorder.discard(id)
            waitStatus("stopped")
            assertFalse(files.dir(id).listFiles().orEmpty().any { it.name.startsWith("pending-") })
            assertEquals(2, files.dir(id).listFiles().orEmpty().count { it.name.startsWith("audio-") })
        }
    }

    @Test fun `an ordinary input failure preserves the uncommitted chunk for legacy retry and deletion`() = runBlocking {
        val original = ShortArray(160_000) { 1234 }
        val opens = AtomicInteger()
        withRecorder(open = { file ->
            if (opens.incrementAndGet() == 1) throw IOException("synthetic read failure")
            file.inputStream()
        }) {
            start(retain = false).feed(original)
            assertContains(waitStatus("failed").message, "synthetic read failure")
            assertTrue(transcribed.tryReceive().isFailure)
            assertFalse(LocalInferenceGuard.meetingActive)
            recorder.retry(id).join()
            assertContentEquals(original, transcribed.receive().samples)
            waitStatus("stopped")
            assertFalse(files.dir(id).listFiles().orEmpty().any { it.extension == "wav" })
            assertEquals(2, opens.get())
        }
    }

    @Test fun `explicit stop releases mic settles admitted ASR and offers exact remaining tail without picking it`() = runBlocking {
        withBusyDeferredTail { tail, mic, offer ->
            val stopped = assertNotNull(offer).offer
            assertEquals(id, stopped.source.sessionId)
            assertTrue(stopped.source.sourceId.isNotBlank())
            assertEquals(tail.map { MeetingDeferredChunk(it.pending, PcmWav.encode(it.pcm).size,
                java.security.MessageDigest.getInstance("SHA-256").digest(PcmWav.encode(it.pcm)).toHexString()) }, stopped.chunks)
            assertTrue(mic.released.isCompleted)
            assertEquals(1, speechReleases.get())
            assertFalse(LocalInferenceGuard.meetingActive)
            assertEquals(tail.size, waitStatus("stopped").pending)
            assertTrue(files.committed(id, PENDING))
            assertTrue(tail.none { files.committed(id, it.pending) })
            assertTrue(transcribed.tryReceive().isFailure)
            assertFalse(metadataFile.exists())
            // Holding an ephemeral offer does not schedule anything or disable manual recovery.
            recorder.retry(id).join()
            waitStatus("stopped").also { assertEquals(0, it.pending) }
            tail.forEach { assertContentEquals(it.pcm, transcribed.receive().samples) }
        }
    }

    @Test fun `foreground commands from old service and stale same session notifications cannot stop newer capture`() = runBlocking {
        withRecorder {
            val oldService = MeetingRecordingForeground()
            val (oldStart, oldMic) = startOwned(retain = false, foreground = oldService)
            val old = assertNotNull(recorder.foregroundCapture.value)
            assertSame(oldStart, old.start)
            assertTrue(old.freshLocalCapture)
            assertTrue(oldService.accepts(old, old.notificationToken))
            assertFalse(oldService.accepts(old, null))
            recorder.stop() // The visible plain Stop still uses the ordinary drain.
            waitStatus("stopped")
            assertTrue(oldMic.released.isCompleted)
            assertNull(files.deferredWithdrawalTarget(id))
            assertNull(recorder.foregroundCapture.value)

            val newService = MeetingRecordingForeground()
            val (newStart, newMic) = startOwned(retain = false, foreground = newService)
            val current = assertNotNull(recorder.foregroundCapture.value)
            assertSame(newStart, current.start)
            assertFalse(newService.accepts(current, old.notificationToken))
            assertFalse(oldService.accepts(current, current.notificationToken))
            recorder.controlForeground(old, stop = true).join()
            recorder.teardownForeground(oldService).join()
            recorder.start(id, true, false, oldService).join()
            recorder.retry(id, oldService).join()
            assertSame(MeetingDeferredStop.NotStopped, recorder.stopForDeferredOffer(old, expiry()))
            assertSame(current, recorder.foregroundCapture.value)
            assertEquals("recording", recorder.state.value.status)
            assertFalse(newMic.released.isCompleted)
            assertSame(MeetingDeferredStop.StoppedWithoutOffer, recorder.stopForDeferredOffer(current, expiry()))
            assertTrue(newMic.released.isCompleted)
            assertNull(recorder.foregroundCapture.value)
        }
    }

    @Test fun `closed service cannot start a capture queued behind the idle recorder lease`() = runBlocking {
        withRecorder {
            awaitStartupRecovery()
            val service = MeetingRecordingForeground()
            val lease = assertNotNull(recorder.tryReserveIdleRecorder())
            val queued = recorder.start(id, true, false, service)
            try {
                val teardown = recorder.teardownForeground(service)
                lease.close()
                queued.join()
                teardown.join()
                assertNull(recorder.foregroundCapture.value)
                assertNoMicrophoneOpened()
            } finally {
                lease.close()
            }
        }
    }

    @Test fun `only explicit confirmation of the recorder stopped pin exposes the fake job pair`() = runBlocking {
        val jobs = mutableMapOf<MeetingDeferredTrigger, UUID>()
        val registrar = object : MeetingDeferredRegistration {
            override fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
                checkMeetingDeferredIoThread()
                return jobs.putIfAbsent(trigger, nonce) == null
            }
            override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID) = jobs[trigger] == nonce
            override fun isSlotOccupied(trigger: MeetingDeferredTrigger) = trigger in jobs
            override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) { jobs.remove(trigger, nonce) }
        }
        withBusyDeferredTail(serviceOwned = true) { tail, _, pin ->
            var opens = 0
            val owner = MeetingDeferredDelivery(
                registration = { opens++; registrar },
                openTickets = { MeetingDeferredTickets(metadataFile.parentFile!!, it, android.os.SystemClock::elapsedRealtime, {}) },
                tryReserveRecorder = recorder::tryReserveIdleRecorder,
                isCharging = { fail("No Android delivery") },
                execute = { _, _ -> fail("No deferred ASR") },
            )
            val exact = assertNotNull(pin)
            assertTrue(exact.isPinned())
            assertEquals(0, opens)
            assertTrue(jobs.isEmpty())
            val gate = MeetingDeferredConfirmation()
            val armed = assertIs<MeetingDeferredTickets.ArmResult.Armed>(owner.confirmAndArm(exact, gate))
            gate.close() // Leaving after publication is not a withdrawal.
            val receipt = assertNotNull(owner.registered.value)
            assertSame(exact, receipt.source)
            assertEquals(armed.nonce, receipt.nonce)
            assertEquals(tail.size, receipt.segmentCount)
            assertEquals(1, opens)
            assertEquals(MeetingDeferredTrigger.entries.associateWith { armed.nonce }, jobs)
            assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(exact))
            assertFalse(owner.withdraw(exact, UUID.randomUUID()))
            assertSame(receipt, owner.registered.value)
            assertTrue(owner.withdraw(receipt.source, receipt.nonce))
            assertNull(owner.registered.value)
            assertTrue(jobs.isEmpty())
            tail.forEach { assertContentEquals(PcmWav.encode(it.pcm), File(files.dir(id), it.pending).readBytes()) }
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `closing foreground confirmation in registration rolls back exact legs with no live receipt`() = runBlocking {
        withBusyDeferredTail(serviceOwned = true) { _, _, pin ->
            val gate = MeetingDeferredConfirmation()
            val jobs = mutableMapOf<MeetingDeferredTrigger, UUID>()
            var submissions = 0
            val registrar = object : MeetingDeferredRegistration {
                override fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
                    checkMeetingDeferredIoThread()
                    submissions++
                    jobs[trigger] = nonce
                    gate.close() // Simulate dismissal/leave while the platform call is in flight.
                    return true
                }
                override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID) = jobs[trigger] == nonce
                override fun isSlotOccupied(trigger: MeetingDeferredTrigger) = trigger in jobs
                override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) { jobs.remove(trigger, nonce) }
            }
            val delivery = MeetingDeferredDelivery(
                registration = { registrar },
                openTickets = { MeetingDeferredTickets(metadataFile.parentFile!!, it, android.os.SystemClock::elapsedRealtime, {}) },
                tryReserveRecorder = recorder::tryReserveIdleRecorder,
                isCharging = { fail("No Android delivery") },
                execute = { _, _ -> fail("No deferred ASR") },
            )
            assertSame(MeetingDeferredTickets.ArmResult.NotArmed, delivery.confirmAndArm(assertNotNull(pin), gate))
            assertEquals(1, submissions)
            assertTrue(jobs.isEmpty())
            assertNull(delivery.registered.value)
        }
    }

    @Test fun `same-sized tail replacement denies the entire offer and leaves original manual path`() = runBlocking {
        withBusyDeferredTail(changeAfterFence = { tail ->
            File(files.dir(id), tail.first().pending).writeBytes(PcmWav.encode(ShortArray(tail.first().pcm.size) { 4567 }))
        }) { tail, _, offer ->
            assertNull(offer)
            assertEquals(tail.size, waitStatus("stopped").pending)
            assertTrue(transcribed.tryReceive().isFailure)
            recorder.retry(id).join()
            waitStatus("stopped").also { assertEquals(0, it.pending) }
            assertEquals(4567.toShort(), transcribed.receive().samples.first())
        }
    }

    @Test fun `foreign or committed tail denies the entire offer`() = runBlocking {
        for (foreign in listOf(true, false)) {
            withBusyDeferredTail(changeAfterFence = { tail ->
                if (foreign) File(files.dir(id), tail.last().pending.replace("-1.wav", "-2.wav")).writeBytes(PcmWav.encode(tail.last().pcm))
                else assertTrue(files.append(id, tail.last().pending, "Synthetic prior commit", tail.last().end, speech = true))
            }) { _, _, offer ->
                assertNull(offer)
                assertTrue(transcribed.tryReceive().isFailure)
                assertTrue(waitStatus("stopped").pending >= 2)
            }
        }
    }

    @Test fun `route or source change while admitted ASR finishes denies the offer`() = runBlocking {
        for (key in listOf("local", "created")) {
            withBusyDeferredTail(changeAfterFence = {
                files.update(id, key to if (key == "local") JsonPrimitive(false) else JsonPrimitive(1L))
            }) { _, _, offer ->
                assertNull(offer)
                assertTrue(transcribed.tryReceive().isFailure)
                assertEquals(2, waitStatus("stopped").pending)
            }
        }
    }

    @Test fun `worker failure while stopping keeps all audio manual only`() = runBlocking {
        withBusyDeferredTail(asrFails = true) { tail, mic, offer ->
            assertNull(offer)
            assertTrue(mic.released.isCompleted)
            assertFalse(LocalInferenceGuard.meetingActive)
            assertEquals(tail.size + 1, waitStatus("failed").pending)
            assertFalse(files.committed(id, PENDING))
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `unconfirmed final flush is not evidence even if the exact WAV is visible`() = runBlocking {
        withBusyDeferredTail(write = { file, bytes ->
            file.writeBytes(bytes)
            bytes.size > 3200 + 44 // Inject failed publication only for the short stop flush.
        }) { _, _, offer ->
            assertNull(offer)
            assertEquals(2, waitStatus("stopped").pending)
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `capture read failure during explicit stop denies the offer after release`() = runBlocking {
        withBusyDeferredTail(micReadFailsOnStop = true) { _, mic, offer ->
            assertNull(offer)
            assertTrue(mic.released.isCompleted)
            assertEquals(2, waitStatus("stopped").pending)
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `explicit stop of an empty live capture returns no offer and does not invoke ASR`() = runBlocking {
        withRecorder {
            val (command, mic) = startOwned(retain = false)
            assertNull(recorder.stopForDeferredOffer(command, expiry()))
            assertTrue(mic.released.isCompleted)
            assertFalse(LocalInferenceGuard.meetingActive)
            assertEquals(0, waitStatus("stopped").pending)
            assertTrue(transcribed.tryReceive().isFailure)
        }
    }

    @Test fun `explicit stop does not stop online retained or legacy cache recordings`() = runBlocking {
        for ((local, retain, legacy) in listOf(Triple(false, false, false), Triple(true, true, false), Triple(true, false, true))) {
            withRecorder(prepare = { id, files ->
                if (legacy) File(files.dir(id), PENDING).writeBytes(PcmWav.encode(ShortArray(1_600) { 1234 }))
            }) {
                val (command, mic) = startOwned(local, retain)
                assertNull(recorder.stopForDeferredOffer(command, expiry()))
                assertFalse(mic.released.isCompleted)
                assertEquals("recording", recorder.state.value.status)
                recorder.stop()
                waitStatus("stopped")
                assertTrue(mic.released.isCompleted)
            }
        }
    }

    @Test fun `stale start cannot stop a new same session recording and resumed runs are manual only`() = runBlocking {
        withRecorder {
            val (old, _) = startOwned(retain = false)
            recorder.stop()
            waitStatus("stopped")
            val (fresh, mic) = startOwned(retain = false)
            assertNull(recorder.stopForDeferredOffer(old, expiry()))
            assertFalse(mic.released.isCompleted)
            recorder.pause()
            waitStatus("paused")
            val (resumed, resumedMic) = startOwned(local = true, retain = false)
            assertNull(recorder.stopForDeferredOffer(fresh, expiry()))
            assertNull(recorder.stopForDeferredOffer(resumed, expiry()))
            assertFalse(resumedMic.released.isCompleted)
            recorder.stop()
            waitStatus("stopped")
        }
    }

    @Test fun `deferred recorder lease excludes start retry and short microphone in both directions`() = runBlocking {
        for (retry in listOf(false, true)) {
            val finishAsr = CompletableDeferred<Unit>()
            withRecorder(dispatcher = Dispatchers.Unconfined, beforeAsrReturns = { finishAsr.await() }) {
                awaitStartupRecovery()
                if (retry) File(files.dir(id), PENDING).writeBytes(PcmWav.encode(ShortArray(1_600) { 1234 }))
                val lease = assertNotNull(recorder.tryReserveIdleRecorder())
                val command = lease.use {
                    // The unconfined command enters immediately, and must stop at the mutex.
                    val queued = if (retry) recorder.retry(id) else recorder.start(id, true, false)
                    assertFalse(queued.isCompleted)
                    assertFalse(LocalInferenceGuard.meetingActive)
                    assertNoMicrophoneOpened()
                    assertTrue(transcribed.tryReceive().isFailure)
                    assertFalse(recorder.withIdleMicrophone { fail("Deferred work owns the microphone") })
                    queued
                }
                command.join()
                try {
                    if (retry) transcribed.receive() else waitStatus("recording")
                    assertNull(recorder.tryReserveIdleRecorder())
                    if (!retry) {
                        recorder.pause()
                        waitStatus("paused")
                        assertNull(recorder.tryReserveIdleRecorder())
                        recorder.stop()
                    }
                } finally {
                    finishAsr.complete(Unit)
                }
                waitStatus("stopped")
                // Wait for the final commands owner, not just the published status.
                recorder.withIdleSession(id) {}
                assertTrue(recorder.withIdleMicrophone {
                    assertNull(recorder.tryReserveIdleRecorder())
                    lease.close() // Stale close cannot release the short microphone's reservation.
                    assertNull(recorder.tryReserveIdleRecorder())
                })
                assertNotNull(recorder.tryReserveIdleRecorder()).close()
            }
        }
    }

    @Test fun `host admission reserves the recorder until released`() = runBlocking {
        withRecorder {
            awaitStartupRecovery()
            val admission = MeetingDeferredHostAdmission(recorder)
            assertTrue(recorder.withIdleMicrophone { assertNull(admission.tryAcquire()) })
            val lease = assertNotNull(admission.tryAcquire())
            assertFalse(recorder.withIdleMicrophone { error("Recorder lease was released early") })
            lease.close()
            assertTrue(recorder.withIdleMicrophone {})
        }
    }

    private suspend fun withBusyDeferredTail(
        serviceOwned: Boolean = false,
        asrFails: Boolean = false,
        micReadFailsOnStop: Boolean = false,
        write: ((File, ByteArray) -> Boolean)? = null,
        changeAfterFence: suspend Fixture.(List<CheckpointChunk>) -> Unit = {},
        checkResult: suspend Fixture.(List<CheckpointChunk>, FakeMicrophone, MeetingFiles.DeferredSource?) -> Unit,
    ) = coroutineScope {
        val releaseAsr = CompletableDeferred<Unit>()
        val admitted = CheckpointChunk(0, 10_000, 1010)
        val tail = listOf(CheckpointChunk(admitted.end, 10_000, 2020), CheckpointChunk(20_000, 100, 3030))
        withRecorder(write = write, beforeAsrReturns = {
            releaseAsr.await()
            if (asrFails) throw IOException("synthetic ASR failure")
        }) {
            val service = if (serviceOwned) MeetingRecordingForeground() else null
            val (command, mic) = startOwned(retain = false, foreground = service)
            val handle = recorder.foregroundCapture.value
            if (serviceOwned) assertSame(command, assertNotNull(handle).start)
            mic.failReadOnStop = micReadFailsOnStop
            mic.feed(admitted.pcm)
            assertContentEquals(admitted.pcm, transcribed.receive().samples)
            mic.feed(tail.first().pcm)
            mic.feed(tail.last().pcm).await() // Final partial buffer is waiting on the next read.
            val stopped = async {
                if (handle == null) recorder.stopForDeferredOffer(command, expiry()) else
                    (recorder.stopForDeferredOffer(handle, expiry()) as? MeetingDeferredStop.Offer)?.source
            }
            try {
                waitStatus("draining")
                assertTrue(mic.released.isCompleted)
                assertFalse(stopped.isCompleted)
                assertTrue(LocalInferenceGuard.meetingActive)
                assertFalse(recorder.withIdleMicrophone { fail("Stop still owns the run") })
                changeAfterFence(tail)
            } finally {
                releaseAsr.complete(Unit)
            }
            checkResult(tail, mic, stopped.await())
        }
    }

    @Test fun fastMeetingMissingAssetsNeitherCaptureNorFallBack() = runBlocking {
        val ready = AtomicBoolean(false)
        val preparing = CompletableDeferred<Unit>()
        val failPreparation = CompletableDeferred<Unit>()
        withRecorder(fastReady = ready::get, withFastSpeech = {
            preparing.complete(Unit)
            failPreparation.await()
            throw SenseVoiceDecoder.AssetsMissing()
        }) {
            recorder.start(id, false, true, null, senseVoice = true).join()
            assertEquals(MEETING_SENSEVOICE_ASSETS, recorder.state.value.status)
            assertFalse(files.meta(id).usesSenseVoice()) // Selection alone must not pin the route.
            assertNoMicrophoneOpened()
            ready.set(true) // Marker and size pass, but deferred hash verification will fail.
            val foreground = MeetingRecordingForeground()
            recorder.start(id, false, true, foreground, senseVoice = true).join()
            try {
                preparing.await()
                assertTrue(files.meta(id).usesSenseVoice())
                assertNoMicrophoneOpened()
                val stopped = recorder.teardownForeground(foreground)
                failPreparation.complete(Unit)
                stopped.join()
                assertTrue(waitStatus(MEETING_SENSEVOICE_ASSETS).senseVoice)
            } finally {
                failPreparation.complete(Unit)
            }
            assertEquals(MEETING_SENSEVOICE_ASSETS, files.meta(id).getValue("status").jsonPrimitive.content)
            assertNoMicrophoneOpened()
            assertTrue(transcribed.tryReceive().isFailure)
            assertFalse(LocalInferenceGuard.meetingActive)
        }
    }

    @Test fun `fast meeting archives verified playback clips at a nonzero chunk offset`() = runBlocking {
        val first = ShortArray(160_000) { (it * 17).toShort() }
        val tail = ShortArray(24_000) { (it * 37 + 1).toShort() }
        val decoded = ConcurrentLinkedQueue<Short>()
        withRecorder(fastReady = { true }, withFastSpeech = { consume ->
            consume { pcm ->
                decoded.add(pcm.first())
                when (pcm.size) {
                    first.size -> {
                        assertContentEquals(first, pcm)
                        listOf(MeetingUtterance(100, 200, "SenseVoice 快速", "first block"))
                    }
                    tail.size -> {
                        assertContentEquals(tail, pcm)
                        listOf(
                            MeetingUtterance(120, 240, "SenseVoice 快速", "tail one"),
                            MeetingUtterance(800, 1100, "SenseVoice 快速", "tail two"),
                        )
                    }
                    else -> fail("Unexpected chunk size: ${pcm.size}")
                }
            }
        }) {
            val mic = startOwned(local = false, senseVoice = true).second
            mic.feed(first).await()
            mic.feed(tail).await()
            recorder.stop()
            assertEquals(0, waitStatus("stopped").pending)
            assertTrue(files.meta(id).usesSenseVoice())
            assertTrue(transcribed.tryReceive().isFailure)
            assertEquals(listOf(first.first(), tail.first()), decoded.toList())

            // Refresh the final status and transcript as RecordedWorkspaceStore does before reading.
            files.project(id)
            val meetingId = "meeting-$id"
            val transcript = assertNotNull(db.meetingDao().byId(meetingId)).transcriptJson
            val clips = mutableListOf<ShortArray>()
            val page = assertNotNull(files.openPlayback(meetingId, transcript) { clip, _ ->
                clips += clip.copyOf()
                object : MeetingPlaybackOutput {
                    override var frame = 0
                    override fun start(onFocusLost: () -> Unit) = true
                    override fun seek(frame: Int) { this.frame = frame }
                    override fun pause() = Unit
                    override fun close() = Unit
                }
            })
            page.use {
                val rows = page.playableBlocks.sorted()
                assertEquals(listOf(
                    "[00:00:00–00:00:00] SenseVoice 快速：first block",
                    "[00:00:10–00:00:10] SenseVoice 快速：tail one",
                    "[00:00:10–00:00:11] SenseVoice 快速：tail two",
                ), rows.map { page.blocks[it] })
                assertTrue(clips.isEmpty())
                val expected = listOf(first.copyOfRange(100 * 16, 200 * 16),
                    tail.copyOfRange(120 * 16, 240 * 16), tail.copyOfRange(800 * 16, 1100 * 16))
                rows.zip(expected).forEachIndexed { index, (row, samples) ->
                    page.playBlock(row)
                    assertTrue(page.state.value.playing, "Playback must pass verification: ${page.state.value.problem}")
                    assertEquals(index + 1, clips.size)
                    assertContentEquals(samples, clips.last())
                    assertEquals(samples.size / 16, page.state.value.durationMs)
                }
            }
        }
    }

    @Test fun fastMeetingRetryPreservesPendingOnlyAndUsesOriginalTimestamps() = runBlocking {
        val committed = CheckpointChunk(9_000, 200, 101)
        val first = CheckpointChunk(10_000, 200, 202)
        val second = CheckpointChunk(35_000, 300, 303)
        val ready = AtomicBoolean(false)
        val failSecond = AtomicBoolean(true)
        val attempts = ConcurrentLinkedQueue<Short>()
        withRecorder(fastReady = ready::get, withFastSpeech = { consume ->
            assertTrue(LocalInferenceGuard.meetingActive)
            consume { pcm ->
                val sample = pcm.first()
                attempts.add(sample)
                if (sample == second.sample && failSecond.getAndSet(false)) error("synthetic decode failure")
                listOf(MeetingUtterance(7, 19, "SenseVoice 快速", "sample $sample"))
            }
        }, prepare = { id, files ->
            assertTrue(files.append(id, committed.pending, "Prior result", committed.end, speech = true))
            for (chunk in listOf(committed, first, second)) {
                File(files.dir(id), chunk.pending).writeBytes(PcmWav.encode(chunk.pcm))
            }
            files.update(id, "status" to JsonPrimitive("interrupted"), "segment" to JsonPrimitive(1),
                "offset" to JsonPrimitive(second.end), "retain" to JsonPrimitive(false), MEETING_SENSEVOICE to JsonPrimitive(true))
        }) {
            awaitStartupRecovery()
            recorder.retry(id).join()
            assertEquals(3, waitStatus(MEETING_SENSEVOICE_ASSETS).pending)
            for (chunk in listOf(committed, first, second)) {
                assertContentEquals(PcmWav.encode(chunk.pcm), File(files.dir(id), chunk.pending).readBytes())
            }
            assertTrue(attempts.isEmpty())
            ready.set(true)
            recorder.retry(id).join()
            assertEquals(1, waitStatus("failed").pending)
            assertTrue(files.committed(id, first.pending))
            assertFalse(files.committed(id, second.pending))
            recorder.retry(id).join()
            assertEquals(0, waitStatus("stopped").pending)
            assertTrue(files.meta(id).usesSenseVoice())
            assertEquals(listOf(first.sample, second.sample, second.sample), attempts.toList())
            assertEquals(listOf("Prior result", "[00:00:10–00:00:10] SenseVoice 快速：sample 202",
                "[00:00:35–00:00:35] SenseVoice 快速：sample 303"), files.readJournal(id)
                .filter { it.getValue("key").jsonPrimitive.content.startsWith("pending-") }
                .map { it.getValue("text").jsonPrimitive.content })
            assertNoMicrophoneOpened()
            assertTrue(transcribed.tryReceive().isFailure)
            assertFalse(LocalInferenceGuard.meetingActive)
        }
    }

    private suspend fun withRecorder(
        handoff: MeetingPendingChunkHandoff = MeetingPendingChunkHandoff(),
        write: ((File, ByteArray) -> Boolean)? = null,
        open: (File) -> InputStream = { it.inputStream() },
        syncParent: (File) -> Unit = {}, // Android's directory fsync is not emulated on Windows.
        result: List<MeetingUtterance> = listOf(MeetingUtterance(7, 19, "Speaker", "Synthetic transcript"),
            MeetingUtterance(31, 63, "Speaker B", "Synthetic reply")),
        beforeAsrReturns: suspend Fixture.() -> Unit = {},
        recognize: (ShortArray) -> List<MeetingUtterance> = { result },
        prepare: suspend (String, MeetingFiles) -> Unit = { _, _ -> },
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        fastReady: suspend () -> Boolean = { false },
        withFastSpeech: suspend (suspend (suspend (ShortArray) -> List<MeetingUtterance>) -> Unit) -> Unit = {
            fail("Legacy routes must not start SenseVoice")
        },
        action: suspend Fixture.() -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val id = UUID.randomUUID().toString()
        val directory = java.nio.file.Files.createTempDirectory(context.noBackupFilesDir.toPath(), "mt9i-").toFile()
        val metadataFile = File(directory, MeetingPlaybackMetadata.FILE_NAME)
        val files = MeetingFiles(context, db, MeetingPlaybackMetadata({ directory }, syncParent))
        try {
            db.sessionDao().insert(SessionEntity(id, null, "Synthetic meeting", null, createdAt = 1, updatedAt = 1))
            files.create(id)
            prepare(id, files)
            val chunks = if (write == null) MeetingPendingChunks(handoff, open = open) else MeetingPendingChunks(handoff, write, open)
            val fixture = Fixture(id, files, db, metadataFile, context, SpeechAssets(context), scope, chunks,
                recognize, beforeAsrReturns, fastReady, withFastSpeech)
            withTimeout(20_000) { fixture.action() }
        } finally {
            withContext(NonCancellable) { scope.coroutineContext.job.cancelAndJoin() }
            files.dir(id).deleteRecursively()
            directory.deleteRecursively()
            db.close()
        }
    }

    private class Fixture(
        val id: String, val files: MeetingFiles, val db: AiHarnessDatabase,
        val metadataFile: File, val context: Context, assets: SpeechAssets,
        private val scope: CoroutineScope, chunks: MeetingPendingChunks, recognize: (ShortArray) -> List<MeetingUtterance>,
        beforeAsrReturns: suspend Fixture.() -> Unit,
        fastReady: suspend () -> Boolean,
        withFastSpeech: suspend (suspend (suspend (ShortArray) -> List<MeetingUtterance>) -> Unit) -> Unit,
    ) {
        val transcribed = Channel<Transcribed>(Channel.UNLIMITED)
        val speechReleases = AtomicInteger()
        private val microphones = Channel<FakeMicrophone>(Channel.UNLIMITED)
        val recorder = MeetingRecorder(files, assets, MeetingRecorder.Runtime(
            checkPermission = {}, available = { true }, unloadForMeeting = {},
            openMic = { FakeMicrophone().also { check(microphones.trySend(it).isSuccess) } },
            transcribe = { session, samples, local ->
                assertEquals(id, session)
                transcribed.send(Transcribed(samples.copyOf(), local))
                beforeAsrReturns()
                recognize(samples)
            },
            releaseSpeech = { speechReleases.incrementAndGet() },
            fastReady = fastReady,
            withFastSpeech = withFastSpeech,
        ), scope, chunks).also { it.onVisibleSessionChanged(id) }

        suspend fun start(local: Boolean = true, retain: Boolean = true): FakeMicrophone = startOwned(local, retain).second

        suspend fun startOwned(
            local: Boolean = true, retain: Boolean = true, foreground: MeetingRecordingForeground? = null,
            senseVoice: Boolean = false,
        ): Pair<Job, FakeMicrophone> {
            val command = recorder.start(id, local, retain, foreground, senseVoice = senseVoice)
            command.join()
            return command to microphones.receive()
        }

        suspend fun waitStatus(status: String) = recorder.state.first { it.sessionId == id && it.status == status }

        suspend fun awaitStartupRecovery() {
            // Before any command, startup recovery is the recorder scope's only child.
            scope.coroutineContext.job.children.toList().joinAll()
        }

        fun assertNoMicrophoneOpened() = assertTrue(microphones.tryReceive().isFailure)

        fun journalBody() = files.readJournal(id).single { it["key"]?.jsonPrimitive?.content == PENDING }
            .getValue("text").jsonPrimitive.content

        suspend fun withTrashToken(action: suspend (FileOperations, String) -> Unit) {
            val ops = FileOperations(SafeFileSystem(File(context.filesDir, "agent-files")))
            val token = ops.trashEntries().single { File(it.target).name == id }.token
            try { action(ops, token) }
            finally { if (ops.trashEntries().any { it.token == token }) ops.purgeTrash(token, true) }
        }
    }

    private fun expiry(): Long = android.os.SystemClock.elapsedRealtime() + 60_000L

    private companion object {
        const val PENDING = "pending-00000000000000-1.wav"
        const val ARCHIVE = "audio-00000000000000-1.wav"
        fun checkpointPendingKey(start: Long) = "pending-${start.toString().padStart(14, '0')}-1.wav"
    }

    private data class CheckpointChunk(val start: Long, val durationMs: Int, val sample: Short) {
        val pcm = ShortArray(durationMs * 16) { sample }
        val end = start + durationMs
        val pending = checkpointPendingKey(start)
        val archive = pending.replaceFirst("pending-", "audio-")
    }

    private data class Transcribed(val samples: ShortArray, val local: Boolean)

    private class FakeMicrophone : MeetingRecorder.Microphone {
        private data class Input(
            val pcm: ShortArray,
            val consumed: CompletableDeferred<Unit> = CompletableDeferred(),
            val nextRead: CompletableDeferred<Unit> = CompletableDeferred(),
        )
        val released = CompletableDeferred<Unit>()
        @Volatile var failReadOnStop = false
        private val queue = Channel<Input>(Channel.UNLIMITED)
        private var input: Input? = null
        private var lastConsumed: Input? = null
        private var index = 0

        suspend fun feed(pcm: ShortArray): CompletableDeferred<Unit> {
            val next = Input(pcm)
            queue.send(next)
            next.consumed.await()
            return next.nextRead
        }

        override suspend fun read(buffer: ShortArray, offset: Int, length: Int): Int {
            lastConsumed?.nextRead?.complete(Unit)
            lastConsumed = null
            val current = input ?: (queue.receiveCatching().getOrNull() ?: return if (failReadOnStop) -1 else 0)
                .also { input = it; index = 0 }
            val count = minOf(length, current.pcm.size - index)
            current.pcm.copyInto(buffer, offset, index, index + count)
            index += count
            if (index == current.pcm.size) { input = null; lastConsumed = current; current.consumed.complete(Unit) }
            return count
        }

        override fun stop() { queue.close() }
        override fun release() { queue.close(); released.complete(Unit) }
    }
}
