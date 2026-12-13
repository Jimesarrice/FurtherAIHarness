package dev.aiharness.device

import dev.aiharness.feature.workspace.MeetingPlaybackProblem
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Test

class MeetingPlaybackControllerTest {
    @Test fun `transport stays inside the verified crop and stops at its exclusive end`() = runTest {
        val f = Fixture()
        f.page.playBlock(0)
        val out = f.outputs.single()
        assertTrue(f.page.state.value.playing)
        assertEquals(1500, f.page.state.value.durationMs)
        out.frame = 16 * 400
        out.tick()
        assertEquals(400, f.page.state.value.positionMs)
        f.page.seek(850)
        assertEquals(16 * 850, out.frame)
        assertTrue(out.playing)
        f.page.skip(10_000)
        assertEquals(1500, f.page.state.value.positionMs)
        assertFalse(out.playing)
        f.page.skip(-10_000)
        assertEquals(0, out.frame)
        assertFalse(out.playing)
        f.page.toggle()
        out.frame = 16 * 1500
        out.tick()
        assertFalse(out.playing)
        assertEquals(1500, f.page.state.value.positionMs)
        f.page.toggle()
        assertEquals(0, out.frame)
        assertTrue(out.playing)
        f.page.close()
        assertTrue(out.closed)
        assertEquals(1, f.disposals)
    }

    @Test fun `focus loss pauses and only a manual resume installs a fresh callback`() = runTest {
        val f = Fixture()
        f.page.playBlock(0)
        val out = f.outputs.single()
        val lost = out.losses.single()
        out.frame = 720
        lost()
        assertFalse(out.playing)
        assertEquals(45, f.page.state.value.positionMs)
        assertEquals(MeetingPlaybackProblem.FOCUS, f.page.state.value.problem)
        assertEquals(1, out.losses.size)
        f.page.toggle()
        lost()
        assertTrue(out.playing)
        assertEquals(2, out.losses.size)
        out.losses.last().invoke()
        assertFalse(out.playing)
        f.page.close()
    }

    @Test fun `microphone reservation releases output and disallows checks until capture ends`() = runTest {
        val f = Fixture()
        f.page.playBlock(0)
        val lease = f.gate.reserveMic()
        assertTrue(f.outputs.single().closed)
        f.page.playBlock(0)
        assertEquals(MeetingPlaybackProblem.RECORDING, f.page.state.value.problem)
        assertEquals(1, f.checks)
        lease.close()
        assertFalse(f.page.state.value.playing)
        f.page.playBlock(0)
        assertEquals(2, f.checks)
        f.gate.invalidate("session")
        assertTrue(f.outputs.last().closed)
        assertTrue(f.page.state.value.closed)
        assertEquals(1, f.disposals)
    }

    @Test fun `late verification cannot install output after newer selection or close`() = runTest {
        val reply = CompletableDeferred<MeetingPlaybackCheck>()
        val f = Fixture(check = { i -> if (i == 0) reply.await() else verified() })
        val old = async(start = CoroutineStart.UNDISPATCHED) { f.page.playBlock(0) }
        assertTrue(f.page.state.value.checking)
        f.page.playBlock(2)
        assertEquals(2, f.page.state.value.block)
        reply.complete(verified())
        old.await()
        assertEquals(1, f.outputs.size)
        val pending = CompletableDeferred<MeetingPlaybackCheck>()
        val other = Fixture(f.gate, check = { pending.await() })
        val stale = async(start = CoroutineStart.UNDISPATCHED) { other.page.playBlock(0) }
        assertTrue(f.outputs.single().closed)
        other.page.close()
        pending.complete(verified())
        stale.await()
        assertTrue(other.outputs.isEmpty())
    }

    @Test fun `rejected or expired checks never create output and absent blocks stay plain`() = runTest {
        val f = Fixture(check = { i -> MeetingPlaybackCheck.Rejected(
            if (i == 0) MeetingPlaybackProblem.MISSING else MeetingPlaybackProblem.INTEGRITY,
        ) })
        f.page.playBlock(0)
        assertEquals(setOf(0), f.page.state.value.missingBlocks)
        f.page.playBlock(0)
        f.page.playBlock(1)
        assertEquals(1, f.checks)
        f.page.playBlock(2)
        assertEquals(MeetingPlaybackProblem.INTEGRITY, f.page.state.value.problem)
        assertTrue(f.outputs.isEmpty())
        val stale = Fixture()
        stale.current = false
        stale.page.playBlock(0)
        assertEquals(MeetingPlaybackProblem.EXPIRED, stale.page.state.value.problem)
        assertTrue(stale.outputs.isEmpty())
    }

    private class Fixture(
        val gate: MeetingPlaybackGate = MeetingPlaybackGate(),
        check: suspend (Int) -> MeetingPlaybackCheck = { verified() },
    ) {
        var checks = 0
        var disposals = 0
        var current = true
        val outputs = mutableListOf<Output>()
        val page = MeetingPlaybackController("session", listOf("one", "\n", "two"), setOf(0, 2), gate,
            selectCheck = { i -> suspend { checks++; check(i) } }, isCurrent = { current }, disposeSource = { disposals++ },
            openOutput = { samples, tick ->
                assertEquals(24_000, samples.size)
                Output(tick).also(outputs::add)
            })
    }

    private class Output(val tick: () -> Unit) : MeetingPlaybackOutput {
        override var frame = 0
        var playing = false
        var closed = false
        val losses = mutableListOf<() -> Unit>()
        override fun start(onFocusLost: () -> Unit): Boolean { playing = true; losses += onFocusLost; return true }
        override fun seek(frame: Int) { this.frame = frame }
        override fun pause() { playing = false }
        override fun close() { closed = true; playing = false }
    }

    private companion object {
        fun verified() = MeetingPlaybackCheck.Verified(ShortArray(24_000))
    }
}
