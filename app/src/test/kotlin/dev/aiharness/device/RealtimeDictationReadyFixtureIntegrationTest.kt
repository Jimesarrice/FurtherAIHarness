package dev.aiharness.device

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.createRealtimeDictationFixtureCapture
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationConnectionHandoff.MemoryLease
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Readiness.Failed
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Readiness.Ready
import dev.aiharness.device.RealtimeDictationConnectionHandoff.ReadinessSink
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Result
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeDictationReadyFixtureIntegrationTest {
    @Test
    fun `accepted and signalled capture stays cold until exact Ready is claimed once`() = runTest {
        withHandoff {
            val attempt = accepted()
            assertNull(attempt.claim())
            runCurrent()
            attempt.assertNotCollected()

            attempt.sink!!.signal(Ready)
            assertNull(attempt.claim(CaptureIdentity()))
            runCurrent()
            attempt.assertNotCollected()

            assertEquals(Ready, attempt.claim())
            runCurrent()
            assertEquals(expectedEvents, attempt.events)
            assertTrue(attempt.child!!.isCompleted)
            assertFalse(attempt.child!!.isCancelled)
            attempt.sink!!.signal(Ready)
            assertNull(attempt.claim())
            runCurrent()
            assertEquals(1, attempt.collections)
            assertEquals(expectedEvents, attempt.events)
            assertEquals(0, attempt.closes)
            attempt.revoke()
            assertEquals(1, attempt.closes)
        }
    }

    @Test
    fun `failed readiness closes accepted lease without collecting even after late Ready`() = runTest {
        withHandoff {
            val attempt = accepted()
            assertNull(attempt.claim())
            runCurrent()
            attempt.assertNotCollected()

            attempt.sink!!.signal(Failed)
            attempt.sink!!.signal(Ready)
            assertEquals(Failed, attempt.claim())
            assertEquals(1, attempt.closes)
            assertNull(attempt.claim())
            attempt.revoke()
            runCurrent()
            attempt.assertNotCollected()
            assertTrue(attempt.child!!.isCancelled)
            assertEquals(1, attempt.closes)
            assertTrue(isActive)
        }
    }

    @Test
    fun `no consent never invokes the port or prepares the capture`() = runTest {
        withHandoff {
            val attempt = Attempt()
            assertEquals(Result.Rejected, attempt.handoff(consent = false))
            assertNull(attempt.sink)
            assertNull(attempt.child)
            assertNull(attempt.claim())
            attempt.revoke()
            runCurrent()
            attempt.assertNotCollected()
            assertEquals(0, attempt.closes)
        }
    }

    @Test
    fun `revoking at the first Partial cancels only that collector before later events`() = runTest {
        withHandoff {
            val attempt = accepted { awaitCancellation() }
            attempt.sink!!.signal(Ready)
            assertEquals(Ready, attempt.claim())
            runCurrent()
            assertEquals(expectedEvents.take(1), attempt.events)
            assertTrue(attempt.child!!.isActive)

            attempt.revoke()
            attempt.revoke()
            runCurrent()
            // A downstream event already handed over cannot be retracted.
            assertEquals(expectedEvents.take(1), attempt.events)
            assertTrue(attempt.child!!.isCancelled && attempt.child!!.isCompleted)
            assertEquals(1, attempt.collections)
            assertEquals(1, attempt.closes)
            assertTrue(isActive)
        }
    }

    @Test
    fun `replacement completes during old unwinding and ignores the retired sink`() = runTest {
        withHandoff {
            val unwinding = CompletableDeferred<Unit>()
            val releaseOld = CompletableDeferred<Unit>()
            val old = accepted {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        unwinding.complete(Unit)
                        releaseOld.await()
                    }
                }
            }
            try {
                old.sink!!.signal(Ready)
                assertEquals(Ready, old.claim())
                runCurrent()
                assertEquals(expectedEvents.take(1), old.events)

                val fresh = accepted() // A new proposal closes the old lease.
                runCurrent()
                assertEquals(1, old.closes)
                assertTrue(unwinding.isCompleted)
                assertFalse(old.child!!.isCompleted)

                old.sink!!.signal(Ready)
                assertNull(old.claim())
                assertNull(fresh.claim())
                runCurrent()
                fresh.assertNotCollected()
                fresh.sink!!.signal(Ready)
                old.sink!!.signal(Failed)
                old.revoke()
                assertEquals(Ready, fresh.claim())
                runCurrent()
                assertEquals(expectedEvents, fresh.events)
                assertTrue(fresh.child!!.isCompleted)
                assertFalse(fresh.child!!.isCancelled)
                assertFalse(old.child!!.isCompleted)

                releaseOld.complete(Unit)
                runCurrent()
                assertTrue(old.child!!.isCompleted && old.child!!.isCancelled)
                assertEquals(expectedEvents.take(1), old.events)
                assertEquals(1, old.collections)
                assertEquals(1, old.closes)
                assertEquals(1, fresh.collections)
                assertNull(fresh.claim())
                assertEquals(0, fresh.closes)
                fresh.revoke()
                assertEquals(1, fresh.closes)
                assertTrue(isActive)
            } finally {
                releaseOld.complete(Unit)
            }
        }
    }

    private inline fun TestScope.withHandoff(block: Harness.() -> Unit) {
        val harness = Harness(this)
        try {
            harness.block()
        } finally {
            harness.leave()
        }
    }

    // Test-only composition: the owner polls the real handoff; no socket or production host is
    // simulated by the dispatcher. The port never launches work or reenters the handoff.
    private class Harness(private val scope: TestScope) {
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        private val owner = RealtimeDictationConnectionHandoff()
        private val activation = owner.activate()

        fun leave() = owner.leave(activation)

        fun accepted(onEvent: suspend () -> Unit = {}): Attempt = Attempt(onEvent).also {
            assertEquals(Result.AcceptedByPort, it.handoff(consent = true))
        }

        inner class Attempt(private val onEvent: suspend () -> Unit = {}) {
            private val configuration = ConfigurationIdentity()
            private val target = observedTarget()
            private val proposal = checkNotNull(owner.propose(activation, target))
            var sink: ReadinessSink? = null
                private set
            var child: Job? = null
                private set
            var closes = 0
                private set
            var collections = 0
                private set
            val events = mutableListOf<SpeechInputEvent>()

            fun handoff(consent: Boolean): Result {
                assertTrue(owner.bindStartingLease(activation, proposal, proposal.capture, target) { bound, signal ->
                    assertSame(target, bound)
                    sink = signal
                    // No completion hooks call the owner, even when cancellation happens inline.
                    MemoryLease { closes++; child?.cancel() }
                })
                if (consent) assertTrue(owner.confirm(activation, proposal, proposal.display))
                val result = owner.handoff(activation, proposal, proposal.capture, observedTarget())
                if (result == Result.AcceptedByPort) {
                    val capture = createRealtimeDictationFixtureCapture()
                    child = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                        collections++
                        capture.events.collect { event ->
                            events += event
                            onEvent()
                        }
                    }
                }
                return result
            }

            fun claim(capture: CaptureIdentity = proposal.capture) =
                owner.claimReadiness(activation, proposal, capture, observedTarget()).also {
                    // Adapter policy, not behavior supplied by the handoff itself.
                    if (it == Ready) checkNotNull(child).start()
                }

            fun revoke() = owner.revoke(activation, proposal)

            fun assertNotCollected() {
                assertEquals(0, collections)
                assertTrue(events.isEmpty())
            }

            private fun observedTarget() = Target(
                checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel("sample-workspace")),
                configuration,
            )
        }
    }

    private companion object {
        // CLOUD is a label on the fixture events, not an active transport.
        val expectedEvents = listOf(Partial(0, "synthetic", CLOUD), Partial(0, "", CLOUD),
            Final(0, "fixture final", CLOUD), Completed)
    }
}
