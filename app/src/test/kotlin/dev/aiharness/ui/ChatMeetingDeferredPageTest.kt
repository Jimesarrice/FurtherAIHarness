package dev.aiharness.ui

import dev.aiharness.device.MeetingDeferredTickets.ArmResult
import dev.aiharness.device.MeetingDeferredTickets.Reconciliation
import dev.aiharness.device.MeetingRecordingForeground
import dev.aiharness.device.MeetingRecordingForeground.Command
import dev.aiharness.ui.ChatMeetingDeferredPage.Feedback
import dev.aiharness.ui.ChatMeetingDeferredPage.Offer
import dev.aiharness.ui.ChatMeetingDeferredPage.StopResult
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatMeetingDeferredPageTest {
    private class Fixture(scope: CoroutineScope) {
        var resumed = true
        var pinned = true
        private val foreground = MeetingRecordingForeground()
        val exact = command()
        fun command(id: String = "meeting", eligible: Boolean = true) = Command(foreground, Job(), id, eligible)
        var current: Command? = exact
        var status: Reconciliation = Reconciliation.NothingToRetire
        var stopped: suspend (Command) -> StopResult = { current = null; offer }
        var reconciled: suspend (() -> Boolean) -> Reconciliation = { status }
        var armed: suspend () -> ArmResult = { ArmResult.Armed(UUID(1, 2)) }
        var stops = 0
        var reconciles = 0
        var arms = 0
        var publications = 0
        val offer = Offer(2, { pinned }) { gate ->
            arms++
            val result = armed()
            if (result is ArmResult.Armed && !gate.publish { publications++; true }) ArmResult.NotArmed else result
        }
        val page = ChatMeetingDeferredPage("meeting", scope, { resumed }, { current },
            { stops++; stopped(it) }, { reconciles++; reconciled(it) }).also { it.refresh() }
        fun leave() { resumed = false; page.refresh() }
        fun resume() { resumed = true; page.refresh() }
    }

    @Test fun `only fresh service handle selectable and dismissal cannot schedule`() = runTest {
        val f = Fixture(this)
        f.page.prepare(f.command()) // Stale handle with the same session and parameters.
        f.current = f.command(id = "another")
        f.page.prepare(assertNotNull(f.current))
        f.current = f.command(eligible = false)
        f.page.prepare(assertNotNull(f.current))
        advanceUntilIdle()
        assertEquals(0, f.stops)
        f.current = f.exact
        f.page.prepare(f.exact)
        advanceUntilIdle()
        val first = assertNotNull(f.page.prepared)
        f.page.dismiss(first)
        f.page.confirm(first)
        f.current = f.command()
        f.page.prepare(assertNotNull(f.current))
        advanceUntilIdle()
        val second = assertNotNull(f.page.prepared)
        assertNotSame(first, second)
        f.page.confirm(first)
        assertEquals(0, f.reconciles)
        assertEquals(0, f.arms)
        f.page.confirm(second)
        f.page.confirm(second)
        advanceUntilIdle()
        assertEquals(1, f.reconciles)
        assertEquals(1, f.arms)
        assertEquals(Feedback.Registered, f.page.feedback)
    }

    @Test fun `no-op stop differs from actually stopped and neither does scheduler IO`() = runTest {
        val f = Fixture(this)
        f.stopped = { StopResult.NotStopped }
        f.page.prepare(f.exact)
        advanceUntilIdle()
        assertEquals(Feedback.NotStopped, f.page.feedback)
        f.stopped = { f.current = null; StopResult.StoppedWithoutOffer }
        f.page.prepare(f.exact)
        advanceUntilIdle()
        assertEquals(Feedback.StoppedWithoutOffer, f.page.feedback)
        assertNull(f.page.prepared)
        assertEquals(0, f.reconciles)
    }

    @Test fun `stop exception reports uncertainty and leaving while stopping never reopens`() = runTest {
        val f = Fixture(this)
        f.stopped = { error("fake stop fault") }
        f.page.prepare(f.exact)
        advanceUntilIdle()
        assertEquals(Feedback.StopUnconfirmed, f.page.feedback)
        val release = CompletableDeferred<Unit>()
        f.stopped = { release.await(); f.offer }
        f.page.prepare(f.exact)
        runCurrent()
        f.leave()
        f.resume()
        release.complete(Unit)
        advanceUntilIdle()
        assertNull(f.page.feedback)
        assertNull(f.page.prepared)
        assertFalse(f.page.stopping)
        assertEquals(0, f.arms)
    }

    @Test fun `new owner during stop and invalidated pin after stop never arm`() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.stopped = { release.await(); f.offer }
        f.page.prepare(f.exact)
        runCurrent()
        f.current = f.command()
        f.page.refresh()
        release.complete(Unit)
        advanceUntilIdle()
        assertNull(f.page.prepared)
        f.stopped = { f.current = null; f.offer }
        f.page.prepare(assertNotNull(f.current))
        advanceUntilIdle()
        val prepared = assertNotNull(f.page.prepared)
        f.pinned = false
        f.page.confirm(prepared)
        assertEquals(Feedback.OfferExpired, f.page.feedback)
        assertEquals(0, f.reconciles)
    }

    @Test fun `every reconciliation block fails closed without scheduling`() = runTest {
        for ((result, note) in listOf(
            Reconciliation.Active to Feedback.Active,
            Reconciliation.DurableRetirementUnconfirmed to Feedback.DurableUnconfirmed,
            Reconciliation.CancellationUnconfirmed to Feedback.CancellationUnconfirmed,
            Reconciliation.UnknownRegistration to Feedback.UnknownRegistration,
        )) {
            val f = Fixture(this)
            f.status = result
            f.page.prepare(f.exact)
            advanceUntilIdle()
            f.page.confirm(assertNotNull(f.page.prepared))
            advanceUntilIdle()
            assertEquals(note, f.page.feedback)
            assertEquals(0, f.arms)
        }
    }

    @Test fun `leave while reconciliation waits closes the offer and cannot arm after resume`() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.reconciled = { guard -> release.await(); assertFalse(guard()); Reconciliation.Retired }
        f.page.prepare(f.exact)
        advanceUntilIdle()
        val prepared = assertNotNull(f.page.prepared)
        f.page.confirm(prepared)
        runCurrent()
        f.leave()
        f.resume()
        f.page.confirm(prepared)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, f.arms)
        assertNull(f.page.feedback)
    }

    @Test fun `dismiss or replacement during registration prevents publication and success`() = runTest {
        for (replace in listOf(true, false)) {
            val f = Fixture(this)
            val release = CompletableDeferred<Unit>()
            f.armed = { release.await(); ArmResult.Armed(UUID(1, 2)) }
            f.page.prepare(f.exact)
            advanceUntilIdle()
            val prepared = assertNotNull(f.page.prepared)
            f.page.confirm(prepared)
            runCurrent()
            if (replace) {
                f.current = f.command(id = "other")
                f.page.refresh()
            } else f.page.dismiss(prepared)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, f.arms)
            assertEquals(0, f.publications)
            assertNull(f.page.feedback)
        }
    }

    @Test fun `committed result survives leave and only exact explicit cancellation is sent`() = runTest {
        val f = Fixture(this)
        f.page.prepare(f.exact)
        advanceUntilIdle()
        f.page.confirm(assertNotNull(f.page.prepared))
        advanceUntilIdle()
        f.leave()
        f.resume()
        assertEquals(1, f.publications)
        assertNull(f.page.feedback)
        f.page.cancel({ false }) { fail("Stale cancellation") }
        f.page.cancel({ true }) { false }
        advanceUntilIdle()
        assertEquals(Feedback.CancelUnconfirmed, f.page.feedback)
        f.page.cancel({ true }) { true }
        advanceUntilIdle()
        assertEquals(Feedback.Cancelled, f.page.feedback)
    }

    @Test fun `failed arm including each rollback uncertainty is typed`() = runTest {
        for ((result, note) in listOf(
            ArmResult.NotArmed to Feedback.NotArmed,
            ArmResult.CleanupFailed(true, false) to Feedback.RevokeUnconfirmed,
            ArmResult.CleanupFailed(false, true) to Feedback.RollbackCancelUnconfirmed,
            ArmResult.CleanupFailed(true, true) to Feedback.ArmUnconfirmed,
        )) {
            val f = Fixture(this)
            f.armed = { result }
            f.page.prepare(f.exact)
            advanceUntilIdle()
            f.page.confirm(assertNotNull(f.page.prepared))
            advanceUntilIdle()
            assertEquals(note, f.page.feedback)
            assertEquals(0, f.publications)
        }
    }
}
