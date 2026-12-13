package dev.aiharness.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TtsPlaybackLeaseTest {
    private val main = TestCoroutineScheduler()
    private val io = TestCoroutineScheduler()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + StandardTestDispatcher(main))
    private val disk = StandardTestDispatcher(io)

    @Test fun `parent cancellation releases the player before closing its lease off main`() {
        val steps = mutableListOf<String>()
        val playback = scope.launch {
            withTtsPlaybackLease(disk, {
                steps += "acquire"
                AutoCloseable { steps += "close" }
            }) {
                steps += "play"
                try { awaitCancellation() } finally { steps += "release player" }
            }
        }
        main.runCurrent()
        assertTrue(steps.isEmpty())
        io.runCurrent()
        main.runCurrent()
        assertEquals(listOf("acquire", "play"), steps)
        owner.cancel()
        main.runCurrent()
        assertEquals(listOf("acquire", "play", "release player"), steps)
        io.runCurrent()
        main.runCurrent()
        assertEquals(listOf("acquire", "play", "release player", "close"), steps)
        assertTrue(playback.isCompleted)
    }

    @Test fun `a superseded result closes its own lease without reaching playback`() {
        val steps = mutableListOf<String>()
        fun start(name: String) = scope.launch {
            withTtsPlaybackLease(disk, {
                steps += "acquire $name"
                AutoCloseable { steps += "close $name" }
            }) {
                steps += "play $name"
                awaitCancellation()
            }
        }
        val old = start("old")
        main.runCurrent()
        io.runCurrent() // First result is ready, but main has not received it yet.
        old.cancel()
        val new = start("new")
        main.runCurrent()
        io.runCurrent()
        main.runCurrent()
        assertEquals(listOf("acquire old", "close old", "acquire new", "play new"), steps)
        new.cancel()
        main.runCurrent()
        io.runCurrent()
        main.runCurrent()
        assertEquals("close new", steps.last())
        assertTrue(old.isCompleted && new.isCompleted)
        owner.cancel()
    }
}
