package dev.aiharness.ui.device

import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Progress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SyntheticDictationRunnerTest {
    @Test
    fun fixedAdmissionChecksOneShotGenerationAndCaptureOnEveryRun() = runTest {
        var fixtureRuns = 0
        repeat(2) { index ->
            // Keep the actual gate scenario; count the memory-only continuation.
            assertTrue(runSyntheticDictationDiagnostic(runFixture = {
                fixtureRuns++
                true
            }))
            assertEquals(index + 1, fixtureRuns)
        }
    }

    @Test
    fun rejectedAdmissionNeverStartsTheFixture() = runTest {
        var fixtureRuns = 0
        assertFalse(runSyntheticDictationDiagnostic(checkAdmission = { false }, runFixture = {
            fixtureRuns++
            true
        }))
        assertEquals(0, fixtureRuns)
    }

    @Test
    fun fixtureFailureIsNotReportedAsAPass() = runTest {
        assertFalse(runSyntheticDictationDiagnostic(runFixture = { false }))
    }

    @Test
    fun ordinaryExceptionsBecomeOnlyFailure() = runTest {
        var fixtureRuns = 0
        assertFalse(runSyntheticDictationDiagnostic(checkAdmission = { error("synthetic failure") }, runFixture = {
            fixtureRuns++
            true
        }))
        assertEquals(0, fixtureRuns)
        assertFalse(runSyntheticDictationDiagnostic(runFixture = { error("synthetic failure") }))
    }

    @Test
    fun cancellationIsNotReportedAsAFailure() = runTest {
        assertFailsWith<CancellationException> {
            runSyntheticDictationDiagnostic(runFixture = { throw CancellationException() })
        }
    }

    @Test
    fun defaultDiagnosticPassesOnEachIndependentRun() = runTest {
        repeat(2) { assertTrue(runSyntheticDictationDiagnostic()) }
    }

    @Test
    fun compositionIsNotInvokedWhenPreflightOrFixtureFails() = runTest {
        var compositions = 0
        val compose: suspend () -> Boolean = { compositions++; true }
        assertFalse(runSyntheticDictationDiagnostic(checkAdmission = { false }, runComposition = compose))
        assertFalse(runSyntheticDictationDiagnostic(runFixture = { false }, runComposition = compose))
        assertEquals(0, compositions)
    }

    @Test
    fun compositionFailureReturnsOnlyFalse() = runTest {
        assertFalse(runSyntheticDictationDiagnostic(runComposition = { false }))
        assertFalse(runSyntheticDictationDiagnostic(runComposition = { error("synthetic failure") }))
    }

    @Test
    fun cancellingOwnerWhileLeasedChildIsQueuedDoesNotStrandTheRun() = runTest {
        // The owner enters the real composition now; the test dispatcher queues its leased child.
        val run = async(start = CoroutineStart.UNDISPATCHED) { runSyntheticDictationDiagnostic() }
        assertFalse(run.isCompleted)
        run.cancelAndJoin()
        assertFailsWith<CancellationException> { run.await() }
        assertTrue(runSyntheticDictationDiagnostic())
    }

    @Test
    fun defaultSocketStepRunsTheFixedScriptAndRejectsAnActualEarlyClose() = runTest {
        repeat(2) {
            assertTrue(runSyntheticDictationDiagnostic())
            assertEquals(SyntheticDictationSocketResult(true, Progress.Completed, 1, 3, 1),
                checkSyntheticDictationSocket())
            // Use the runner's real final step, not an injected Boolean. Only the last peer callback changes.
            val earlyClose = SyntheticDictationSocketScenario.CloseBeforeFinishAck
            assertFalse(runSyntheticDictationDiagnostic(socketScenario = earlyClose))
            assertEquals(SyntheticDictationSocketResult(false, Progress.Failed, 1, 3, 1),
                checkSyntheticDictationSocket(earlyClose))
        }
    }

    @Test
    fun socketStepIsSkippedWhenAnyEarlierStageFails() = runTest {
        var socketRuns = 0
        val socket: suspend () -> Boolean = { socketRuns++; true }
        assertFalse(runSyntheticDictationDiagnostic(checkAdmission = { false }, runSocketCheck = socket))
        assertFalse(runSyntheticDictationDiagnostic(runFixture = { false }, runSocketCheck = socket))
        assertFalse(runSyntheticDictationDiagnostic(runComposition = { false }, runSocketCheck = socket))
        assertEquals(0, socketRuns)
    }

    @Test
    fun cancellationDuringCompositionNeverEntersSocketStep() = runTest {
        var socketRuns = 0
        val run = async(start = CoroutineStart.UNDISPATCHED) {
            runSyntheticDictationDiagnostic(runSocketCheck = { socketRuns++; true })
        }
        assertFalse(run.isCompleted)
        run.cancelAndJoin()
        assertFailsWith<CancellationException> { run.await() }
        assertEquals(0, socketRuns)
    }

    @Test
    fun socketStepFalseOrExceptionIsNotReportedAsPass() = runTest {
        assertFalse(runSyntheticDictationDiagnostic(runSocketCheck = { false }))
        assertFalse(runSyntheticDictationDiagnostic(runSocketCheck = { error("synthetic failure") }))
    }

    @Test
    fun socketStepCancellationPropagatesUnchanged() = runTest {
        val cancelled = CancellationException("synthetic cancellation")
        val actual = assertFailsWith<CancellationException> {
            runSyntheticDictationDiagnostic(runSocketCheck = { throw cancelled })
        }
        assertTrue(actual === cancelled)
    }
}
