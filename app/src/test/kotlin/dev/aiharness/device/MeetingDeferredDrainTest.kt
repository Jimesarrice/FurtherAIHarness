package dev.aiharness.device

import dev.aiharness.device.MeetingDeferredDrain.Outcome
import dev.aiharness.device.MeetingDeferredDrain.Selection
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class MeetingDeferredDrainTest {
    @Test fun `committed prefix skips audio and inference and next chunk commits before cleanup`() = runTest {
        val host = FakeHost()
        val (first, second) = host.keys
        host.journal[first] = 1L
        assertEquals(Outcome.Complete, host.visit())
        assertEquals(listOf("select:$first", "select:$second", "open:$second", "close:$second",
            "infer", "commit:$second", "cleanup:$second"), host.events)
        assertContentEquals(host.frames[1], host.inferred.single())
        // 31 samples are floored to 1 ms, just as in capture and the recorder checkpoint.
        assertEquals(mapOf(first to 1L, second to 10_001L), host.journal)
        assertEquals(setOf(first), host.pending.keys)
    }

    @Test fun `visit processes at most two chunks in ticket order`() = runTest {
        val host = FakeHost(count = 12)
        assertEquals(Outcome.VisitLimit, host.visit())
        assertEquals(host.keys.take(2), host.journal.keys.toList())
        assertEquals(host.keys.drop(2).toSet(), host.pending.keys)
        assertEquals(host.keys.take(2).map { "select:$it" }, host.events.filter { it.startsWith("select:") })
        host.frames.take(2).zip(host.inferred).forEach { (expected, actual) -> assertContentEquals(expected, actual) }
        assertEquals(2, host.inferred.size)
    }

    @Test fun `committed chunks still count against visit cap`() = runTest {
        val host = FakeHost(count = 3)
        val (first, second) = host.keys
        host.journal[first] = 1L
        host.journal[second] = 10_001L
        assertEquals(Outcome.VisitLimit, host.visit())
        assertEquals(listOf("select:$first", "select:$second"), host.events)
    }

    @Test fun `accepts maximum recorder chunk and rejects invalid declared lengths without opening`() = runTest {
        val maximum = FakeHost(count = 1, samples = 160_000)
        assertEquals(Outcome.Complete, maximum.visit())
        assertContentEquals(maximum.frames.single(), maximum.inferred.single())
        assertEquals(10_000L, maximum.journal.getValue(maximum.keys.single()))
        for (size in listOf(75, 77, 320_046, Int.MAX_VALUE)) {
            val host = FakeHost()
            val ticket = host.ticket.copy(chunks = listOf(host.ticket.chunks.first().copy(wavBytes = size)))
            assertEquals(Outcome.ManualRecovery, host.visit(ticket = ticket))
            assertEquals(listOf("select:${host.keys.first()}"), host.events)
        }
    }

    @Test fun `short long and same-size substituted streams fail closed with exact read bound`() = runTest {
        for (case in listOf("short", "long", "substitute")) {
            val host = FakeHost()
            val first = host.keys.first()
            val original = host.pending.getValue(first)
            val changed = when (case) {
                "short" -> original.copyOf(original.size - 1)
                "long" -> original.copyOf(original.size + 1_000)
                else -> PcmWav.encode(ShortArray(host.frames.first().size) { 789 })
            }
            var bytesRead = 0
            host.stream = { bytes -> object : ByteArrayInputStream(bytes) {
                override fun read(): Int = super.read().also { if (it != -1) bytesRead++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) bytesRead += it
                }
            } }
            host.pending[first] = changed
            assertEquals(Outcome.ManualRecovery, host.visit(), case)
            assertEquals(minOf(changed.size, original.size + 1), bytesRead, case)
            assertEquals(listOf("select:$first", "open:$first", "close:$first"), host.events, case)
        }
    }

    @Test fun `a matching digest does not admit noncanonical WAV structure`() = runTest {
        val host = FakeHost()
        val first = host.keys.first()
        // Corrupt byte rate: the permissive decoder would accept it, canonical recorder WAV must not.
        val malformed = host.pending.getValue(first).copyOf().also { it[28] = 1 }
        host.pending[first] = malformed
        val chunks = host.ticket.chunks.toMutableList().also { it[0] = it[0].copy(captureSha256 = sha256(malformed)) }
        assertEquals(Outcome.ManualRecovery, host.visit(ticket = host.ticket.copy(chunks = chunks)))
        assertEquals(listOf("select:$first", "open:$first", "close:$first"), host.events)
    }

    @Test fun `replacement at stream close never changes decoded snapshot or passes exact-source fence`() = runTest {
        val host = FakeHost()
        val first = host.keys.first()
        host.stream = { bytes -> object : ByteArrayInputStream(bytes) {
            override fun close() { host.pending[first] = PcmWav.encode(ShortArray(host.frames.first().size) { -123 }) }
        } }
        assertEquals(Outcome.ManualRecovery, host.visit())
        assertContentEquals(host.frames.first(), host.inferred.single())
        assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer", "reject:$first"), host.events)
        assertTrue(host.journal.isEmpty())
    }

    @Test fun `cutoff prevents starting work but in-flight result can commit at a clean boundary`() = runTest {
        val alreadyPast = FakeHost().apply { now = 50 }
        assertEquals(Outcome.VisitLimit, alreadyPast.visit(deadline = 50))
        assertTrue(alreadyPast.events.isEmpty())

        val beforeInference = FakeHost().apply {
            stream = { bytes -> object : ByteArrayInputStream(bytes) { override fun close() { now = 50 } } }
        }
        assertEquals(Outcome.VisitLimit, beforeInference.visit(deadline = 50))
        val first = beforeInference.keys.first()
        assertEquals(listOf("select:$first", "open:$first", "close:$first"), beforeInference.events)

        val inFlight = FakeHost().apply { infer = { yield(); now = 50; result } }
        assertEquals(Outcome.VisitLimit, inFlight.visit(deadline = 50))
        assertEquals(listOf(first), inFlight.journal.keys.toList())
        assertEquals("cleanup:$first", inFlight.events.last())
    }

    @Test fun `already expired or no longer live claims cannot select anything`() = runTest {
        val expired = FakeHost().apply { now = ticket.expiresAtElapsedMs }
        assertEquals(Outcome.AuthorityLost, expired.visit())
        assertTrue(expired.events.isEmpty())
        val stopped = FakeHost().apply { liveJob = false }
        assertEquals(Outcome.AuthorityLost, stopped.visit())
        assertTrue(stopped.events.isEmpty())
    }

    @Test fun `source change discovered after selection prevents opening`() = runTest {
        val host = FakeHost()
        host.afterSelect = { host.currentSource = host.currentSource.copy(sourceId = "other-run") }
        assertEquals(Outcome.AuthorityLost, host.visit())
        assertEquals(listOf("select:${host.keys.first()}"), host.events)
    }

    @Test fun `expiry or revocation during suspended inference discards the late result`() = runTest {
        for (invalidate in listOf<FakeHost.() -> Unit>({ now = ticket.expiresAtElapsedMs }, { revoked = true })) {
            val host = FakeHost().apply { infer = { yield(); invalidate(); result } }
            assertEquals(Outcome.AuthorityLost, host.visit())
            val first = host.keys.first()
            assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer"), host.events)
            assertTrue(host.journal.isEmpty())
        }
    }

    @Test fun `cancelled noncancellable inference cannot commit and visit stays in flight until return`() = runTest {
        val host = FakeHost()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        host.infer = { withContext(NonCancellable) { entered.complete(Unit); finish.await(); host.result } }
        val job = launch { host.visit(); error("cancelled visit returned normally") }
        entered.await()
        job.cancel()
        assertFalse(job.isCompleted)
        finish.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        val first = host.keys.first()
        assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer"), host.events)
        assertTrue(host.journal.isEmpty())
    }

    @Test fun `authority and checkpoint changed after last advisory check reject atomically`() = runTest {
        val races = listOf<FakeHost.() -> Unit>({ revoked = true }, { checkpoint++ }, { now = ticket.expiresAtElapsedMs })
        for (race in races) {
            val host = FakeHost().apply { beforeCommit = { race() } }
            assertEquals(Outcome.ManualRecovery, host.visit())
            val first = host.keys.first()
            assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer", "reject:$first"), host.events)
            assertTrue(host.journal.isEmpty())
            assertEquals(host.keys.toSet(), host.pending.keys)
        }
    }

    @Test fun `failed callback stops at current chunk without commit or later processing`() = runTest {
        val host = FakeHost().apply { infer = { yield(); throw IOException("synthetic inference failure") } }
        assertEquals(Outcome.ManualRecovery, host.visit())
        val first = host.keys.first()
        assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer"), host.events)
        assertTrue(host.journal.isEmpty())
        assertEquals(host.keys.toSet(), host.pending.keys)
    }

    @Test fun `ambiguous write is neither retried nor cleaned up`() = runTest {
        val host = FakeHost().apply { throwAfterWrite = true }
        assertEquals(Outcome.ManualRecovery, host.visit())
        val first = host.keys.first()
        assertEquals(listOf("select:$first", "open:$first", "close:$first", "infer", "commit:$first"), host.events)
        assertEquals(listOf(first), host.journal.keys.toList())
        assertEquals(host.keys.toSet(), host.pending.keys)
    }

    private class FakeHost(count: Int = 2, samples: Int = 31) : MeetingDeferredDrain.Host {
        var now = 0L
        var currentSource = MeetingDeferredDrainPolicy.Source("synthetic-meeting", "stopped-run")
        var liveJob = true
        var revoked = false
        val keys = List(count) { "pending-${(it * 10_000L).toString().padStart(14, '0')}-1.wav" }
        val frames = List(count) { index -> ShortArray(samples) { (index * 17 - it).toShort() } }
        val pending = keys.zip(frames.map(PcmWav::encode)).toMap().toMutableMap()
        val ticket = MeetingDeferredTickets.Ticket(UUID(0, 1), currentSource, 100,
            keys.map { key -> pending.getValue(key).let { MeetingDeferredChunk(key, it.size, sha256(it)) } })
        private val lock = Any()
        val journal = linkedMapOf<String, Long>()
        var checkpoint = 0
        val events = mutableListOf<String>()
        val inferred = mutableListOf<ShortArray>()
        val result = listOf(MeetingUtterance(0, 1, "speaker", "synthetic"))
        var infer: suspend () -> List<MeetingUtterance> = { result }
        var stream: (ByteArray) -> InputStream = ::ByteArrayInputStream
        var afterSelect: () -> Unit = {}
        var beforeCommit: () -> Unit = {}
        var throwAfterWrite = false

        suspend fun visit(deadline: Long = 90, ticket: MeetingDeferredTickets.Ticket = this.ticket) =
            MeetingDeferredDrain { now }.visit(ticket, deadline, this)

        override fun isCurrent(ticket: MeetingDeferredTickets.Ticket) = synchronized(lock) { current(ticket) }
        private fun current(ticket: MeetingDeferredTickets.Ticket) =
            liveJob && !revoked && ticket.nonce == this.ticket.nonce && ticket.source == currentSource

        override fun select(ticket: MeetingDeferredTickets.Ticket, chunk: MeetingDeferredChunk): Selection? {
            val key = chunk.key
            return synchronized(lock) {
                events += "select:$key"
                if (key in journal) return Selection.Committed
                val selected = pending[key] ?: return null
                val expectedCheckpoint = checkpoint
                afterSelect()
                object : Selection.Pending {
                    override fun openWav(): InputStream {
                        events += "open:$key"
                        return object : java.io.FilterInputStream(stream(selected)) {
                            override fun close() { events += "close:$key"; super.close() }
                        }
                    }

                    override fun commitIfCurrent(endOffsetMs: Long, result: List<MeetingUtterance>): Boolean {
                        beforeCommit() // Deterministically inject a race after the last advisory check.
                        return synchronized(lock) {
                            if (!current(ticket) || now >= ticket.expiresAtElapsedMs || pending[key] !== selected ||
                                checkpoint != expectedCheckpoint || key in journal) {
                                events += "reject:$key"
                                return@synchronized false
                            }
                            assertEquals(this@FakeHost.result, result)
                            journal[key] = endOffsetMs
                            checkpoint++
                            events += "commit:$key"
                            if (throwAfterWrite) throw IOException("synthetic post-write failure")
                            pending.remove(key)
                            events += "cleanup:$key"
                            true
                        }
                    }
                }
            }
        }

        override suspend fun transcribeLocal(pcm: ShortArray): List<MeetingUtterance> {
            events += "infer"
            inferred += pcm
            return infer()
        }
    }

    companion object {
        private fun sha256(wav: ByteArray) = MessageDigest.getInstance("SHA-256").digest(wav).toHexString()
    }
}
