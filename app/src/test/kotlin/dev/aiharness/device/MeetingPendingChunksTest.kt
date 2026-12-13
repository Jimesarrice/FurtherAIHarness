package dev.aiharness.device

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import kotlin.test.*
import org.junit.Test

class MeetingPendingChunksTest {
    private val first = File("pending-00000000000000-1.wav")
    private val second = File("pending-00000000000100-1.wav")
    private val pcm = ShortArray(1_600) { it.toShort() }
    private val wav = PcmWav.encode(pcm)

    @Test fun `selection defers while bytes are visible but publication is in flight`() {
        lateinit var chunks: MeetingPendingChunks
        lateinit var owner: MeetingPendingChunks.Run
        var visible: ByteArray? = null
        chunks = MeetingPendingChunks(write = { file, bytes ->
            visible = bytes
            assertNull(chunks.select(owner, file))
            true
        }, open = { ByteArrayInputStream(checkNotNull(visible)) })
        owner = chunks.begin("meeting")
        chunks.publish(owner, first, 100, pcm, retain = true)
        val selected = checkNotNull(chunks.select(owner, first))
        assertNotNull(selected.receipt)
        assertContentEquals(pcm, chunks.decode(selected))
    }

    @Test fun `thrown or unconfirmed promotion never completes a receipt`() {
        for (throws in listOf(true, false)) {
            lateinit var chunks: MeetingPendingChunks
            lateinit var owner: MeetingPendingChunks.Run
            var writes = 0
            chunks = MeetingPendingChunks(write = { file, bytes ->
                assertContentEquals(wav, bytes)
                assertNull(chunks.select(owner, file))
                writes++
                if (throws) throw IOException("fake rollback")
                false
            })
            owner = chunks.begin("meeting")
            if (throws) assertFailsWith<IOException> { chunks.publish(owner, first, 100, pcm, true) }
            else chunks.publish(owner, first, 100, pcm, true)
            assertEquals(1, writes)
            assertNull(checkNotNull(chunks.select(owner, first)).receipt)
        }
    }

    @Test fun `metadata rejection non-retain and full capacity preserve original publication`() {
        val written = mutableListOf<Pair<File, ByteArray>>()
        val chunks = MeetingPendingChunks(MeetingPendingChunkHandoff(1), write = { file, bytes ->
            written += file to bytes
            true
        })
        val owner = chunks.begin("meeting")
        val subMillisecond = shortArrayOf(6)
        chunks.publish(owner, first, 0, subMillisecond, true)
        assertNull(checkNotNull(chunks.select(owner, first)).receipt)
        chunks.publish(owner, first, 100, pcm, false)
        assertNull(checkNotNull(chunks.select(owner, first)).receipt)
        chunks.publish(owner, first, 100, pcm, true)
        assertNotNull(checkNotNull(chunks.select(owner, first)).receipt)
        chunks.publish(owner, second, 200, pcm, true)
        assertNull(checkNotNull(chunks.select(owner, second)).receipt)
        assertEquals(listOf(first, first, first, second), written.map { it.first })
        assertContentEquals(PcmWav.encode(subMillisecond), written.first().second)
        written.drop(1).forEach { assertContentEquals(wav, it.second) }
    }

    @Test fun `receipt path rejects short oversized or same-size replacements within one bounded open`() {
        for (replacement in listOf(wav.copyOf(wav.size - 1), wav + ByteArray(1_000_000), wav.copyOf().apply { this[44] = 42 })) {
            var opens = 0
            var bytesRead = 0
            val chunks = MeetingPendingChunks(write = { _, _ -> true }, open = {
                opens++
                object : FilterInputStream(ByteArrayInputStream(replacement)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesRead += it }
                    override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }
                }
            })
            val owner = chunks.begin("meeting")
            chunks.publish(owner, first, 100, pcm, true)
            assertFailsWith<ChangedPendingWav> { chunks.decode(checkNotNull(chunks.select(owner, first))) }
            assertEquals(1, opens)
            assertEquals(minOf(replacement.size, wav.size + 1), bytesRead)
        }
    }

    @Test fun `late read and stale callbacks cannot use or invalidate a different run`() {
        lateinit var chunks: MeetingPendingChunks
        lateinit var old: MeetingPendingChunks.Run
        lateinit var next: MeetingPendingChunks.Run
        var writes = 0
        chunks = MeetingPendingChunks(write = { _, _ -> writes++; true }, open = {
            chunks.end(old)
            next = chunks.begin("same-session")
            ByteArrayInputStream(wav)
        })
        old = chunks.begin("same-session")
        chunks.publish(old, first, 100, pcm, true)
        val selected = checkNotNull(chunks.select(old, first))
        assertNotNull(selected.receipt)
        assertFailsWith<IllegalStateException> { chunks.decode(selected) }
        chunks.end(old)
        assertNull(chunks.select(old, first))
        assertFailsWith<IllegalStateException> { chunks.publish(old, first, 100, pcm, true) }
        chunks.publish(next, first, 100, pcm, true)
        assertTrue(chunks.isLive(next))
        assertNotNull(checkNotNull(chunks.select(next, first)).receipt)
        assertEquals(2, writes)
    }
}
