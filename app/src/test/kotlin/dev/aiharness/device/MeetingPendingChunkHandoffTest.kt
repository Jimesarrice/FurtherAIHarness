package dev.aiharness.device

import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

class MeetingPendingChunkHandoffTest {
    private val sessionId = "fixture-session"
    private val pendingKey = "pending-00000000001999-7.wav"
    private val pcm = ShortArray(95) { (it * 31).toShort() }
    private val wav = PcmWav.encode(pcm)
    private val handoff = MeetingPendingChunkHandoff()

    @Test
    fun `only successful publication delivers the exact receipt once`() {
        val generation = handoff.beginGeneration(sessionId)
        val original = receipt()
        assertNull(handoff.acquire(generation, sessionId, pendingKey))
        val reservation = assertNotNull(handoff.register(generation, original))
        assertNull(handoff.acquire(generation, sessionId, pendingKey))

        assertTrue(handoff.completePublication(reservation, succeeded = true))
        assertFalse(handoff.completePublication(reservation, succeeded = true))
        assertFalse(handoff.completePublication(reservation, succeeded = false))
        val delivered = assertNotNull(handoff.acquire(generation, sessionId, pendingKey))
        assertSame(original, delivered)
        val verified = assertNotNull(MeetingPendingChunkReceipt.VerifiedWav.verify(delivered, sessionId, pendingKey, wav))
        assertContentEquals(pcm, PcmWav.decode(verified.copyWavBytes()))
        assertNull(handoff.acquire(generation, sessionId, pendingKey))
        assertFalse(handoff.completePublication(reservation, succeeded = true))
    }

    @Test
    fun `failed publication burns the key and late success cannot reopen it`() {
        val generation = handoff.beginGeneration(sessionId)
        val reservation = assertNotNull(handoff.register(generation, receipt()))
        assertTrue(handoff.completePublication(reservation, succeeded = false))
        assertFalse(handoff.completePublication(reservation, succeeded = false))
        assertFalse(handoff.completePublication(reservation, succeeded = true))
        assertNull(handoff.register(generation, receipt()))
        assertNull(handoff.acquire(generation, sessionId, pendingKey))
    }

    @Test
    fun `duplicate keys never replace or reinterpret the original receipt`() {
        val generation = handoff.beginGeneration(sessionId)
        val original = receipt()
        val changedWav = PcmWav.encode(pcm.copyOf().apply { this[1]++ })
        val duplicate = receipt(bytes = changedWav)
        val reservation = assertNotNull(handoff.register(generation, original))
        assertNull(handoff.register(generation, duplicate))
        assertTrue(handoff.completePublication(reservation, succeeded = true))
        assertNull(handoff.register(generation, duplicate))
        val delivered = assertNotNull(handoff.acquire(generation, sessionId, pendingKey))
        assertSame(original, delivered)
        assertNull(MeetingPendingChunkReceipt.VerifiedWav.verify(delivered, sessionId, pendingKey, changedWav))
        assertNull(handoff.register(generation, duplicate))
    }

    @Test
    fun `registration and acquisition require the exact session and key`() {
        val generation = handoff.beginGeneration(sessionId)
        val otherSession = "Fixture-session"
        assertNull(handoff.register(generation, receipt(session = otherSession)))
        val original = receipt()
        val reservation = assertNotNull(handoff.register(generation, original))
        assertTrue(handoff.completePublication(reservation, succeeded = true))
        assertNull(handoff.acquire(generation, otherSession, pendingKey))
        assertNull(handoff.acquire(generation, sessionId, "./$pendingKey"))
        assertSame(original, handoff.acquire(generation, sessionId, pendingKey))
    }

    @Test
    fun `same-session replacement aborts pending reservations without affecting the new generation`() {
        val old = handoff.beginGeneration(sessionId)
        val oldReservation = assertNotNull(handoff.register(old, receipt()))
        val current = handoff.beginGeneration(sessionId)
        val original = receipt()
        val reservation = assertNotNull(handoff.register(current, original))

        assertNull(handoff.register(old, receipt(segment = 8)))
        assertFalse(handoff.invalidate(old))
        assertFalse(handoff.completePublication(oldReservation, succeeded = true))
        assertFalse(handoff.completePublication(oldReservation, succeeded = false))
        assertNull(handoff.acquire(current, sessionId, pendingKey))
        assertTrue(handoff.completePublication(reservation, succeeded = true))
        assertNull(handoff.acquire(old, sessionId, pendingKey))
        assertSame(original, handoff.acquire(current, sessionId, pendingKey))
    }

    @Test
    fun `invalidation drops pending and eligible entries but cannot recall a delivered receipt`() {
        val generation = handoff.beginGeneration(sessionId)
        val original = receipt()
        val deliveredReservation = assertNotNull(handoff.register(generation, original))
        val eligible = receipt(segment = 8)
        val eligibleReservation = assertNotNull(handoff.register(generation, eligible))
        val pendingReservation = assertNotNull(handoff.register(generation, receipt(segment = 9)))
        assertTrue(handoff.completePublication(deliveredReservation, succeeded = true))
        assertTrue(handoff.completePublication(eligibleReservation, succeeded = true))
        val delivered = assertNotNull(handoff.acquire(generation, sessionId, pendingKey))

        assertTrue(handoff.invalidate(generation))
        assertFalse(handoff.invalidate(generation))
        assertNull(handoff.acquire(generation, sessionId, eligible.pendingChunkKey))
        assertNull(handoff.acquire(generation, sessionId, pendingKey))
        assertFalse(handoff.completePublication(pendingReservation, succeeded = true))
        assertNull(handoff.register(generation, receipt(segment = 10)))
        val verified = assertNotNull(MeetingPendingChunkReceipt.VerifiedWav.verify(delivered, sessionId, pendingKey, wav))
        assertContentEquals(wav, verified.copyWavBytes())
    }

    @Test
    fun `handles from a different helper do not authorize the same session and key`() {
        val generation = handoff.beginGeneration(sessionId)
        val another = MeetingPendingChunkHandoff()
        val foreignGeneration = another.beginGeneration(sessionId)
        val original = receipt()
        val foreignReservation = assertNotNull(another.register(foreignGeneration, original))
        val reservation = assertNotNull(handoff.register(generation, original))

        assertNull(handoff.register(foreignGeneration, receipt(segment = 8)))
        assertFalse(handoff.completePublication(foreignReservation, succeeded = true))
        assertFalse(handoff.invalidate(foreignGeneration))
        assertNull(handoff.acquire(generation, sessionId, pendingKey))
        assertTrue(handoff.completePublication(reservation, succeeded = true))
        assertNull(handoff.acquire(foreignGeneration, sessionId, pendingKey))
        assertSame(original, handoff.acquire(generation, sessionId, pendingKey))
    }

    @Test
    fun `capacity counts spent keys and fails closed without evicting live entries`() {
        val bounded = MeetingPendingChunkHandoff(capacity = 2)
        val generation = bounded.beginGeneration(sessionId)
        val original = receipt()
        val reservation = assertNotNull(bounded.register(generation, original))
        val failed = receipt(segment = 8)
        val aborted = assertNotNull(bounded.register(generation, failed))
        assertTrue(bounded.completePublication(aborted, succeeded = false))
        val extra = receipt(segment = 9)
        assertNull(bounded.register(generation, extra))
        assertTrue(bounded.completePublication(reservation, succeeded = true))
        assertSame(original, bounded.acquire(generation, sessionId, pendingKey))
        assertNull(bounded.register(generation, extra))
        assertNull(bounded.register(generation, failed))
        assertNull(bounded.register(generation, original))

        val replacement = bounded.beginGeneration(sessionId)
        assertNotNull(bounded.register(replacement, original))
        assertNotNull(bounded.register(replacement, extra))
    }

    private fun receipt(session: String = sessionId, segment: Int = 7, bytes: ByteArray = wav) =
        assertNotNull(MeetingPendingChunkReceipt.fromRecorderWavBeforePublication(
            session, "pending-00000000001999-$segment.wav", 2_004L, bytes,
        ))
}
