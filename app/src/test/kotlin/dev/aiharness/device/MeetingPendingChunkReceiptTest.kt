package dev.aiharness.device

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingPendingChunkReceiptTest {
    private val sessionId = "fixture-session"
    private val pendingKey = "pending-00000000001999-7.wav"
    private val endMs = 2_004L
    private val pcm = syntheticPcm(95) // 5.9375 ms, checked end uses 5 ms.
    private val originalWav = PcmWav.encode(pcm)

    @Test
    fun `recorder bytes produce an exact receipt and a snapshot for decode`() {
        val receipt = assertNotNull(issue())
        assertEquals(sessionId, receipt.recordingSessionId)
        assertEquals(pendingKey, receipt.pendingChunkKey)
        assertEquals(endMs, receipt.checkedEndOffsetMs)
        assertEquals(originalWav.size, receipt.wavByteLength)
        val verified = assertNotNull(verify(receipt, wav = originalWav.copyOf()))
        assertContentEquals(pcm, PcmWav.decode(verified.copyWavBytes()))
    }

    @Test
    fun `requires exact independent session and pending key selections`() {
        val receipt = assertNotNull(issue())
        for (id in listOf("other-session", "Fixture-session", "fixture-session ", "")) {
            assertNull(verify(receipt, selectedSession = id), id)
        }
        for (key in listOf("pending-00000000001999-8.wav", "./$pendingKey", "audio-00000000001999-7.wav")) {
            assertNull(verify(receipt, selectedKey = key), key)
        }
    }

    @Test
    fun `does not issue receipts for invalid recorder identity`() {
        for (id in listOf("", " fixture-session", "../fixture-session", "fixture-session\n", "a".repeat(101))) {
            assertNull(issue(id = id), id)
        }
        for (key in listOf(
            "pending-1999-7.wav", "pending-000000000001999-7.wav", "pending-00000000001999-07.wav",
            "pending-00000000001999-2147483648.wav", "pending-9223372036854775808-7.wav",
            "pending-00000000001999-7.WAV", "audio-00000000001999-7.wav", "../$pendingKey",
        )) {
            assertNull(issue(key = key), key)
        }
    }

    @Test
    fun `requires recorder WAV structure and checked floored timing at issuance`() {
        assertNull(issue(wav = originalWav.copyOf().apply { this[24]++ })) // Invalid sample rate.
        assertNull(issue(wav = originalWav.copyOf(originalWav.size - 2))) // Header length mismatch.
        assertNull(issue(end = endMs - 1))
        assertNull(issue(end = endMs + 1))
        assertNull(issue(key = "pending-${Long.MAX_VALUE}-7.wav", end = Long.MIN_VALUE + 4))
        assertNotNull(issue(key = "pending-${Long.MAX_VALUE - 5}-2147483647.wav", end = Long.MAX_VALUE))
    }

    @Test
    fun `whole WAV digest rejects same length changes to header or payload`() {
        val receipt = assertNotNull(issue())
        val changedHeader = originalWav.copyOf().apply { this[0]++ }
        val changedPayload = originalWav.copyOf().apply { this[lastIndex]++ }
        assertNull(verify(receipt, wav = changedHeader))
        assertNull(verify(receipt, wav = changedPayload))
    }

    @Test
    fun `checks exact length and recorder bounds at handoff`() {
        val receipt = assertNotNull(issue())
        assertNull(verify(receipt, wav = originalWav.copyOf(originalWav.size - 1)))
        assertNull(verify(receipt, wav = PcmWav.encode(syntheticPcm(94)))) // Still valid with the same timing.
        assertNull(verify(receipt, wav = ByteArray(44 + 160_001 * 2)))
        for (count in listOf(15, 16, 160_000, 160_001)) {
            val wav = PcmWav.encode(syntheticPcm(count))
            val candidate = issue(end = 1_999 + count / 16L, wav = wav)
            if (count in 16..160_000) assertNotNull(verify(assertNotNull(candidate), wav = wav))
            else assertNull(candidate)
        }
    }

    @Test
    fun `mutation of recorder input later input or returned copies cannot change the result`() {
        val recorderWav = originalWav.copyOf()
        val receipt = assertNotNull(issue(wav = recorderWav))
        recorderWav.fill(0)
        assertNull(verify(receipt, wav = recorderWav))

        val laterWav = originalWav.copyOf()
        val verified = assertNotNull(verify(receipt, wav = laterWav))
        laterWav.fill(0)
        verified.copyWavBytes().fill(0)
        assertContentEquals(originalWav, verified.copyWavBytes())
        assertContentEquals(pcm, PcmWav.decode(verified.copyWavBytes()))
    }

    private fun issue(
        id: String = sessionId,
        key: String = pendingKey,
        end: Long = endMs,
        wav: ByteArray = originalWav,
    ) = MeetingPendingChunkReceipt.fromRecorderWavBeforePublication(id, key, end, wav)

    private fun verify(
        receipt: MeetingPendingChunkReceipt,
        selectedSession: String = sessionId,
        selectedKey: String = pendingKey,
        wav: ByteArray = originalWav,
    ) = MeetingPendingChunkReceipt.VerifiedWav.verify(receipt, selectedSession, selectedKey, wav)

    private fun syntheticPcm(samples: Int) = ShortArray(samples) { (it * 31).toShort() }
}
