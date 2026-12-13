package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingDeferredCommitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `post commit projects exact checkpoint without rewriting journal or summary and cleans only one confirmed WAV`() = fixture(count = 2, existingProjection = true) {
        val projected = transcript.readText()
        assertFalse(clean(0))
        assertEquals(projected, transcript.readText())
        assertTrue(openSelected().commitIfCurrent(2, result))
        val checkpoint = journal.readText()
        val unrelated = directory.resolve("audio-unrelated.wav").apply { writeBytes(wavs.first()) }
        assertFalse(clean(1)) // In offer, but not committed by this source.
        assertTrue(clean(0))
        assertFalse(pending[0].exists())
        assertContentEquals(wavs[1], pending[1].readBytes())
        assertContentEquals(wavs[0], unrelated.readBytes())
        assertEquals(checkpoint, journal.readText())
        assertContains(checkpoint, "未检测到可识别的语音。")
        val body = transcript.readText()
        assertContains(body, "speaker：synthetic")
        assertFalse(body.contains("未检测到可识别的语音。"))
        assertEquals(body, assertNotNull(db.documentDao().byId("meeting-$id")).contentMd)
        val row = assertNotNull(db.meetingDao().byId("meeting-$id"))
        assertEquals(body, row.transcriptJson)
        assertEquals("existing summary", row.summaryMd)
        pending[0].writeBytes(wavs[0]) // Cleanup cannot spend the same confirmed append twice.
        assertFalse(clean(0))
        assertContentEquals(wavs[0], pending[0].readBytes())
    }

    @Test fun `silent confirmed append can clean without creating workspace listings`() = fixture {
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit { emptyList() })
        val checkpoint = journal.readText()
        assertTrue(clean(0))
        assertFalse(pending[0].exists())
        assertEquals(checkpoint, journal.readText())
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
        assertNull(db.meetingDao().byId("meeting-$id"))
    }

    @Test fun `post commit refuses changed WAV missing WAV changed checkpoint and changed manifest`() = fixture(count = 4) {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit(full = true))
        val checkpoint = journal.readText()
        val projected = transcript.readText()
        val changed = PcmWav.encode(ShortArray(32) { 321 })
        pending[0].writeBytes(changed)
        assertFalse(clean(0))
        assertContentEquals(changed, pending[0].readBytes())
        assertTrue(pending[1].delete())
        assertFalse(clean(1))
        assertFalse(pending[1].exists())
        val altered = checkpoint.replace("synthetic", "different")
        journal.writeText(altered)
        assertFalse(clean(2))
        assertEquals(altered, journal.readText())
        journal.writeText(checkpoint)
        files.update(id, "retain" to JsonPrimitive(true))
        assertFalse(clean(3))
        pending.drop(2).zip(wavs.drop(2)).forEach { (file, wav) -> assertContentEquals(wav, file.readBytes()) }
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `post commit with missing session does not recover or delete`() = fixture {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        db.sessionDao().delete(assertNotNull(db.sessionDao().byId(id)))
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertTrue(files.exists(id))
        assertNull(db.sessionDao().byId(id))
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `post commit retains WAV on actual Room failure without retry`() = fixture {
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_meeting BEFORE INSERT ON meetings BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id")) // Document insert rolls back too.
        assertNull(db.meetingDao().byId("meeting-$id"))
        sql.execSQL("DROP TRIGGER fail_meeting")
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertEquals(1, inferred)
    }

    @Test fun `post commit requires a successful transcript file projection as well as Room`() = fixture {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        val original = transcript.readText()
        assertTrue(transcript.delete())
        assertTrue(transcript.mkdir())
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertTrue(transcript.isDirectory)
        assertTrue(transcript.delete())
        transcript.writeText(original)
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
    }

    @Test fun `post commit cannot clean on a nested Room transaction result`() = fixture {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        db.withTransaction { assertFalse(clean(0)) }
        assertUnchanged(checkpoint)
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `post commit rejects a revoked dispatch and its replacement`() = fixture {
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        assertTrue(tickets.revoke(nonce))
        val other = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
            offer.source, MeetingDeferredDrainPolicy.Route.LocalOnly, false, expiry, offer.chunks,
        ))
        val replacement = assertNotNull(tickets.armConfirmed(other, other))
        val live = assertNotNull(tickets.bindDispatch(assertNotNull(tickets.claim(MeetingDeferredTrigger.Charging, replacement)), job))
        assertFalse(source.projectAndCleanIfCurrent(live, offer.chunks[0]))
        assertFalse(clean(0))
        assertTrue(live.isCurrent())
        assertUnchanged(checkpoint)
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `post commit rejects expired and cancelled authority`() = fixture(count = 2) {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        val projected = transcript.readText()
        clock = { expiry }
        assertFalse(clean(0))
        clock = { 1L }
        job.cancel()
        assertFalse(clean(1))
        assertUnchanged(checkpoint)
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `revoke during a suspended projection prevents removal and managed deletion waits for the owner mutex`() = fixture {
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        coroutineScope {
            val transactionEntered = CompletableDeferred<Unit>()
            val releaseTransaction = CompletableDeferred<Unit>()
            val blocker = async {
                db.withTransaction { transactionEntered.complete(Unit); releaseTransaction.await() }
            }
            try {
                withTimeout(10_000) { transactionEntered.await() }
                val admitted = CompletableDeferred<Unit>()
                // Observe the claim check under the projection mutex without competing for it.
                // Another source.select() could win tryLock and cause cleanup to refuse admission.
                clock = { admitted.complete(Unit); 1L }
                val cleanup = async { clean(0) }
                withTimeout(10_000) { admitted.await() }
                val deletion = async(start = CoroutineStart.UNDISPATCHED) { files.deleteIfEmpty(id) }
                assertFalse(deletion.isCompleted)
                assertTrue(tickets.revoke(nonce))
                releaseTransaction.complete(Unit)
                assertFalse(withTimeout(10_000) { cleanup.await() })
                assertFalse(withTimeout(10_000) { deletion.await() })
                blocker.await()
            } finally {
                releaseTransaction.complete(Unit)
            }
        }
        assertUnchanged(checkpoint)
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `expiry at final unlink retains the WAV even after both projections complete`() = fixture {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        clock = { if (transcript.readText().contains("speaker：synthetic")) expiry else 1L }
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertContains(transcript.readText(), "speaker：synthetic")
        assertEquals(transcript.readText(), assertNotNull(db.documentDao().byId("meeting-$id")).contentMd)
    }

    @Test fun `post commit rejects managed delete and restore even with byte-identical manifest and checkpoint`() = fixture {
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        val manifest = directory.resolve("meeting.json").readText()
        assertTrue(files.trashSession(id))
        val ops = FileOperations(SafeFileSystem(File(context.filesDir, "agent-files")))
        val token = ops.trashEntries().single { File(it.target).canonicalFile == directory.canonicalFile }.token
        assertFalse(files.restoreFileUndo(ops, token).isError)
        directory.resolve("meeting.json").writeText(manifest)
        assertTrue(dispatch.isCurrent())
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
    }

    @Test fun `post commit rejects managed replacement of the stopped run`() = fixture {
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        val checkpoint = journal.readText()
        files.beginPlaybackRun(MeetingPendingChunks().begin(id))
        assertTrue(dispatch.isCurrent())
        assertFalse(clean(0))
        assertUnchanged(checkpoint)
        assertEquals(projected, transcript.readText())
        assertNull(db.documentDao().byId("meeting-$id"))
    }

    @Test fun `claimed bounded visit appends exact records and known keys skip inference`() = fixture(count = 2) {
        val before = journal.readText()
        val projected = transcript.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        assertEquals(before + record(0, 2) + record(1, 4), journal.readText())
        assertEquals(2, inferred)
        assertEquals(projected, transcript.readText()) // Append-only, not projection.
        assertNull(db.documentDao().byId("meeting-$id"))
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        assertEquals(2, inferred)
        assertUnchanged(before + record(0, 2) + record(1, 4))
        assertNoRearm()
    }

    @Test fun `silent chunk still gets a checked end and cannot repeat inference`() = fixture {
        val before = journal.readText()
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit { emptyList() })
        val line = "{\"key\":\"${offer.chunks.first().key}\",\"text\":\"\",\"endOffset\":2}\n"
        assertUnchanged(before + line)
        assertEquals(MeetingDeferredDrain.Outcome.Complete, visit())
        assertEquals(1, inferred)
    }

    @Test fun `only the exact confirmed offer and delivered claimed object bind`() = fixture(bind = false) {
        val before = journal.readText()
        assertNull(tickets.bindDispatch(assertNotNull(tickets.currentTicket()), job)) // Armed.
        val ticket = claim()
        assertNull(tickets.bindDispatch(ticket.copy(), job))
        assertNull(tickets.bindDispatch(assertNotNull(tickets.currentTicket()), job))
        assertNull(tickets.bindDispatch(ticket, Job().apply { cancel() }))
        bind(ticket)
        assertNull(tickets.bindDispatch(ticket, job))
        dispatch.close()
        assertNull(tickets.bindDispatch(ticket, Job()))
        assertEquals(MeetingDeferredDrain.Outcome.AuthorityLost, visit())
        assertUnchanged(before)
        assertNoRearm()
    }

    @Test fun `exact checkpoint change after inference cannot be repaired or mistaken for a duplicate`() = fixture {
        val before = journal.readText()
        // Same-length valid checkpoint edit defeats size-only checks. LR4G must preserve it.
        val changed = before.replace("会议转写", "录音转写")
        assertNotEquals(before, changed)
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit { journal.writeText(changed); result })
        assertUnchanged(changed)
        // Even an exact-looking key/end/text written by someone else is not our confirmed append.
        journal.writeText(before + record(0, 2))
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit())
        assertEquals(1, inferred)
        assertUnchanged(before + record(0, 2))
    }

    @Test fun `late same-length WAV replacement and nonlocal route reject after inference`() = fixture {
        val before = journal.readText()
        val changed = PcmWav.encode(ShortArray(32) { 321 })
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit { pending.first().writeBytes(changed); result })
        assertUnchanged(before, listOf(changed))
        pending.first().writeBytes(wavs.first())
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit {
            files.update(id, "local" to JsonPrimitive(false), "retain" to JsonPrimitive(true)); result
        })
        assertUnchanged(before)
        assertNoRearm()
    }

    @Test fun `expiry and job cancellation are checked at the final fence`() = fixture {
        val before = journal.readText()
        var checks = 0
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit {
            clock = { if (++checks == 2) expiry else 1L }
            result
        })
        assertEquals(2, checks)
        assertUnchanged(before)
        clock = { 1L }
        checks = 0
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit {
            clock = { if (++checks == 2) job.cancel(); 1L }
            result
        })
        assertEquals(2, checks)
        assertUnchanged(before)
        assertNoRearm()
    }

    @Test fun `new capture for the same session invalidates the old source even with identical files`() = fixture {
        val before = journal.readText()
        val replacement = MeetingPendingChunks().begin(id)
        assertEquals(MeetingDeferredDrain.Outcome.AuthorityLost, visit { files.beginPlaybackRun(replacement); result })
        assertUnchanged(before)
        assertTrue(dispatch.isCurrent()) // The ticket alone is insufficient.
    }

    @Test fun `managed delete and restore invalidate a pin independently of restored bytes`() = fixture {
        val before = journal.readText()
        val manifest = directory.resolve("meeting.json").readText()
        val ops = FileOperations(SafeFileSystem(File(context.filesDir, "agent-files")))
        assertEquals(MeetingDeferredDrain.Outcome.AuthorityLost, visit {
            assertTrue(files.trashSession(id))
            assertFalse(files.exists(id))
            val token = ops.trashEntries().single { File(it.target).canonicalFile == directory.canonicalFile }.token
            assertFalse(files.restoreFileUndo(ops, token).isError)
            // Remove restore-only metadata to exercise an otherwise identical file snapshot.
            directory.resolve("meeting.json").writeText(manifest)
            result
        })
        assertUnchanged(before)
        assertNotNull(db.sessionDao().byId(id))
        assertTrue(dispatch.isCurrent())
    }

    @Test fun `wrong checked end cannot append or remove audio`() = fixture {
        val before = journal.readText()
        val selected = openSelected()
        assertFalse(selected.commitIfCurrent(3, result))
        assertUnchanged(before)
    }

    @Test fun `ambiguous append never projects cleans or transcribes again`() = fixture {
        val before = journal.readText()
        force = { throw IOException("synthetic sync failure after write") }
        assertEquals(MeetingDeferredDrain.Outcome.ManualRecovery, visit())
        assertFalse(clean(0))
        assertUnchanged(before + record(0, 2))
        assertEquals(MeetingDeferredDrain.Outcome.AuthorityLost, visit())
        assertEquals(1, inferred)
        assertNull(db.documentDao().byId("meeting-$id"))
        assertNoRearm()
    }

    @Test fun `revoke holding the record fence defeats a concurrently waiting append`() = fixture {
        val before = journal.readText()
        val selected = openSelected()
        val inRevoke = CountDownLatch(1)
        val permitRevoke = CountDownLatch(1)
        syncTicket = { inRevoke.countDown(); permitRevoke.awaitOrFail() }
        val revocation = worker { tickets.revoke(nonce) }
        try {
            inRevoke.awaitOrFail()
            val append = worker { selected.commitIfCurrent(2, result) }
            append.thread.awaitBlocked()
            permitRevoke.countDown()
            assertTrue(revocation.result.get(10, TimeUnit.SECONDS))
            assertFalse(append.result.get(10, TimeUnit.SECONDS))
        } finally {
            permitRevoke.countDown()
        }
        assertUnchanged(before)
        assertNoRearm()
    }

    @Test fun `append holding the record fence wins before concurrently waiting revoke`() = fixture {
        val before = journal.readText()
        val selected = openSelected()
        val inForce = CountDownLatch(1)
        val permitForce = CountDownLatch(1)
        force = { inForce.countDown(); permitForce.awaitOrFail() }
        val append = worker { selected.commitIfCurrent(2, result) }
        try {
            inForce.awaitOrFail()
            val revocation = worker { tickets.revoke(nonce) }
            revocation.thread.awaitBlocked()
            permitForce.countDown()
            assertTrue(append.result.get(10, TimeUnit.SECONDS))
            assertTrue(revocation.result.get(10, TimeUnit.SECONDS))
        } finally {
            permitForce.countDown()
        }
        assertUnchanged(before + record(0, 2))
        assertFalse(dispatch.isCurrent())
        assertNoRearm()
    }

    @Test fun `replacement ticket cannot lend its claimed authority to old pending operation`() = fixture {
        val before = journal.readText()
        val selected = openSelected()
        assertTrue(tickets.revoke(nonce))
        val otherOffer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
            offer.source, MeetingDeferredDrainPolicy.Route.LocalOnly, false, expiry, offer.chunks,
        ))
        val newNonce = assertNotNull(tickets.armConfirmed(otherOffer, otherOffer))
        val newTicket = assertNotNull(tickets.claim(MeetingDeferredTrigger.DeviceIdle, newNonce))
        val newDispatch = assertNotNull(tickets.bindDispatch(newTicket, job))
        assertFalse(tickets.revoke(nonce))
        assertNull(tickets.claim(MeetingDeferredTrigger.DeviceIdle, nonce))
        assertFalse(selected.commitIfCurrent(2, result))
        assertNull(source.select(newDispatch, offer.chunks.first()))
        assertTrue(newDispatch.isCurrent())
        assertUnchanged(before)
        assertEquals(4, registration.registers)
    }

    private fun fixture(count: Int = 1, bind: Boolean = true, existingProjection: Boolean = false, test: suspend Fixture.() -> Unit) = runBlocking(Dispatchers.IO) {
        val fixture = Fixture(temp.newFolder())
        try {
            fixture.setup(count, bind, existingProjection)
            fixture.test()
        } finally {
            fixture.job.cancel()
            fixture.directory.deleteRecursively()
            fixture.db.close()
        }
    }

    private class Fixture(ticketDirectory: File) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        @Volatile var force: () -> Unit = {}
        val files = MeetingFiles(context, db, MeetingPlaybackMetadata({ context.noBackupFilesDir }, syncParent = {})) {
            force()
            it.force(true)
        }
        val id = UUID.randomUUID().toString()
        val directory = files.dir(id)
        val journal = directory.resolve("events.jsonl")
        val transcript = directory.resolve("transcript.md")
        val registration = Registration()
        val expiry = 1_000L
        @Volatile var clock: () -> Long = { 1L }
        @Volatile var syncTicket: () -> Unit = {}
        val tickets = MeetingDeferredTickets(ticketDirectory, registration, { clock() }, { syncTicket() })
        val job = Job()
        lateinit var offer: MeetingDeferredTickets.Offer
        lateinit var source: MeetingFiles.DeferredSource
        lateinit var nonce: UUID
        lateinit var dispatch: MeetingDeferredTickets.Dispatch
        lateinit var pending: List<File>
        lateinit var wavs: List<ByteArray>
        var inferred = 0
        val result = listOf(MeetingUtterance(0, 2, "speaker", "synthetic"))

        suspend fun setup(count: Int, bind: Boolean, existingProjection: Boolean) {
            db.sessionDao().insert(SessionEntity(id, null, "Synthetic", null, createdAt = 1, updatedAt = 1))
            files.create(id)
            if (existingProjection) {
                assertTrue(files.append(id, "previous", "previous speech", speech = true))
                files.project(id)
                val row = assertNotNull(db.meetingDao().byId("meeting-$id"))
                db.meetingDao().update(row.copy(summaryMd = "existing summary"))
                // Current ordinary reader would normalize and rewrite this legacy line.
                journal.appendText("{\"key\":\"legacy-silence\",\"text\":\"[00:00:00] 未检测到可识别的语音。\"}\n")
            }
            files.update(id, "segment" to JsonPrimitive(1), "local" to JsonPrimitive(true))
            val chunks = MeetingPendingChunks(write = { file, wav -> file.writeBytes(wav); true })
            val run = chunks.begin(id, trackDeferredTail = true)
            files.beginPlaybackRun(run)
            pending = List(count) { directory.resolve("pending-${(it * 2).toString().padStart(14, '0')}-1.wav") }
            val frames = List(count) { ShortArray(32) { n -> (17 + n).toShort() } }
            wavs = frames.map(PcmWav::encode)
            pending.forEachIndexed { i, file -> chunks.publish(run, file, (i + 1) * 2L, frames[i], false) }
            assertTrue(chunks.fenceForDeferredStop(run))
            offer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
                MeetingDeferredDrainPolicy.Source(id, "synthetic-live-source"), MeetingDeferredDrainPolicy.Route.LocalOnly,
                false, expiry, assertNotNull(chunks.verifiedDeferredTail(run, directory)),
            ))
            source = assertNotNull(files.pinStoppedDeferredSource(chunks, run, offer))
            files.playbackMetadata.end(run)
            chunks.end(run)
            nonce = assertNotNull(tickets.armConfirmed(offer, offer))
            if (bind) bind(claim())
        }

        fun claim() = assertNotNull(tickets.claim(MeetingDeferredTrigger.Charging, nonce))
        fun bind(ticket: MeetingDeferredTickets.Ticket) { dispatch = assertNotNull(tickets.bindDispatch(ticket, job)) }

        suspend fun visit(full: Boolean = false, recognize: suspend () -> List<MeetingUtterance> = { result }): MeetingDeferredDrain.Outcome {
            val drain = MeetingDeferredDrain { 1L }
            val host = object : MeetingDeferredDrain.Host {
                override fun isCurrent(ticket: MeetingDeferredTickets.Ticket) = ticket === dispatch.ticket && source.isCurrent(dispatch)
                override fun select(ticket: MeetingDeferredTickets.Ticket, chunk: MeetingDeferredChunk) = source.select(dispatch, chunk)
                override suspend fun transcribeLocal(pcm: ShortArray): List<MeetingUtterance> {
                    assertEquals(32, pcm.size)
                    inferred++
                    return recognize()
                }
            }
            // Exercise the append-only seam so post-commit fences can be tested in isolation.
            return if (full) drain.drainClaim(dispatch.ticket, expiry, host) { true } else drain.visit(dispatch.ticket, expiry, host)
        }

        suspend fun clean(index: Int) = source.projectAndCleanIfCurrent(dispatch, offer.chunks[index])

        fun openSelected(): MeetingDeferredDrain.Selection.Pending = assertIs<MeetingDeferredDrain.Selection.Pending>(
            source.select(dispatch, offer.chunks.first()),
        ).also { selection -> selection.openWav().use { assertContentEquals(wavs.first(), it.readBytes()) } }

        fun record(index: Int, end: Long): String = "{\"key\":\"${offer.chunks[index].key}\",\"text\":" +
            "\"[00:00:00–00:00:00] speaker：synthetic\",\"speech\":true,\"endOffset\":$end}\n"

        fun assertUnchanged(expectedJournal: String, expectedWavs: List<ByteArray> = wavs) {
            assertEquals(expectedJournal, journal.readText())
            pending.zip(expectedWavs).forEach { (path, bytes) -> assertContentEquals(bytes, path.readBytes()) }
        }

        fun assertNoRearm() {
            assertNull(tickets.claim(MeetingDeferredTrigger.DeviceIdle, nonce))
            assertNull(tickets.armConfirmed(offer, offer))
            assertEquals(2, registration.registers)
        }
    }

    private class Registration : MeetingDeferredRegistration {
        private val active = mutableSetOf<Pair<MeetingDeferredTrigger, UUID>>()
        var registers = 0
            private set
        override fun register(trigger: MeetingDeferredTrigger, nonce: UUID) = active.add(trigger to nonce).also { registers++ }
        override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID) = trigger to nonce in active
        override fun isSlotOccupied(trigger: MeetingDeferredTrigger) = active.any { it.first == trigger }
        override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) { active.remove(trigger to nonce) }
    }

    private data class Worker<T>(val result: FutureTask<T>, val thread: Thread)
    private fun <T> worker(block: () -> T): Worker<T> {
        val task = FutureTask(block)
        return Worker(task, Thread(task).apply { isDaemon = true; start() })
    }

    private fun CountDownLatch.awaitOrFail() = assertTrue(await(10, TimeUnit.SECONDS), "fixture latch was not released")
    private fun Thread.awaitBlocked() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals(Thread.State.BLOCKED, state)
    }
}
