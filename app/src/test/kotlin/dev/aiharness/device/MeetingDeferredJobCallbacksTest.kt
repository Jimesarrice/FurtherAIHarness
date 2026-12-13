package dev.aiharness.device

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.os.PersistableBundle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.device.MeetingDeferredTickets.Reconciliation
import dev.aiharness.device.MeetingDeferredTrigger.Charging
import dev.aiharness.device.MeetingDeferredTrigger.DeviceIdle
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

/** Synthetic callback metadata, fake scheduler and runner; never bind or schedule an Android job. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MeetingDeferredJobCallbacksTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `unknown jobs and malformed extras never resolve the owner`() = scenario {
        val job = params(DeviceIdle, UNRELATED)
        assertFalse(callbacks.start(30130, job.extras) { fail() })
        for (extras in listOf(
            PersistableBundle(),
            PersistableBundle().apply { putInt("nonce", 7) },
            PersistableBundle().apply { putString("nonce", "0-0-0-0-0") },
            PersistableBundle().apply { putString("nonce", UNRELATED.toString().uppercase()) },
            PersistableBundle(job.extras).apply { putString("session", "not allowed") },
        )) assertFalse(callbacks.start(job.id, extras) { fail() })
        assertEquals(0, ownerLookups)
        assertCold()
    }

    @Test fun `cold callback does not even open tickets when a durable armed record exists`() = scenario {
        val armed = arm(publish = false)
        assertEquals(2, scheduler.registered.size)
        val before = scheduler.checks
        val cold = newOwner { fail("No ticket reader on cold callback") }
        assertFalse(start(DeviceIdle, armed.nonce, controller(cold)))
        assertFalse(start(Charging, armed.nonce)) // The live ticket owner also lacks the handoff.
        assertEquals(before, scheduler.checks)
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(0, chargingChecks)
        assertEquals(0, executions)
        assertEquals(0, finishes)
        assertEquals(armed.nonce, ticketNonce())
    }

    @Test fun `only explicit cold reconciliation opens tickets and a stale callback cannot target replacement`() = scenario {
        val offer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
            MeetingDeferredDrainPolicy.Source("cold-record", "test-source"), MeetingDeferredDrainPolicy.Route.LocalOnly,
            false, 10_000L, listOf(MeetingDeferredChunk("pending-00000000000000-1.wav", 76, "a".repeat(64))),
        ))
        val stale = withContext(Dispatchers.IO) { assertNotNull(registry().armConfirmed(offer, offer)) }
        onReserve = { fail("Cold retirement must not reserve a recorder") }
        assertFalse(start(Charging, stale))
        assertEquals(0, readers)
        assertEquals(Reconciliation.Retired, owner.reconcile())
        assertEquals(1, readers)
        assertEquals(0, chargingChecks)
        assertEquals(0, executions)
        assertEquals(0, finishes)
        assertNull(ticketNonce())
        assertTrue(scheduler.registered.isEmpty())
        assertEquals(2, scheduler.registrations)
        assertEquals(Reconciliation.NothingToRetire, owner.reconcile())
        onReserve = {}
        val replacement = arm(id = "replacement")
        assertFalse(start(Charging, stale))
        assertFalse(stop(DeviceIdle, stale))
        assertEquals(replacement.nonce, ticketNonce())
        assertEquals(MeetingDeferredTrigger.entries.associateWith { replacement.nonce }, scheduler.registered)
    }

    @Test fun `reconciliation leaves unexpired confirmation alone then retires expiry without source work`() = scenario {
        val armed = arm()
        val source = armed.pin.source
        val wav = files.dir(source.sessionId).resolve(armed.pin.offer.chunks.single().key)
        val before = wav.readBytes()
        val checks = scheduler.checks
        onReserve = { fail("Retirement must not reserve a recorder") }
        assertEquals(Reconciliation.Active, owner.reconcile())
        assertEquals(armed.nonce, ticketNonce())
        assertEquals(checks, scheduler.checks)
        assertTrue(scheduler.cancelled.isEmpty())
        now = armed.pin.offer.expiresAtElapsedMs
        assertEquals(Reconciliation.Retired, owner.reconcile())
        assertEquals(MeetingDeferredTrigger.entries.map { it to armed.nonce }, scheduler.cancelled)
        assertNull(ticketNonce())
        assertFalse(start(DeviceIdle, armed.nonce))
        assertTrue(owner.withdraw(source, armed.nonce)) // Already settled, no additional platform calls.
        assertEquals(2, scheduler.cancelled.size)
        assertFalse(source.isPinned())
        assertContentEquals(before, wav.readBytes())
        assertEquals(0, executions)
        assertEquals(0, chargingChecks)
        assertEquals(2, scheduler.registrations)
    }

    @Test fun `expired running delivery is fenced while its callback still owns unwind`() = scenario {
        val armed = arm()
        val entered = CompletableDeferred<MeetingDeferredTickets.Dispatch>()
        val unwinding = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        run = { dispatch, _ ->
            entered.complete(dispatch)
            try { awaitCancellation() } finally {
                withContext(NonCancellable) {
                    unwinding.complete(Unit)
                    resume.await()
                    assertFalse(dispatch.commitWhileClaimed { fail("No stale commit") })
                }
            }
        }
        assertTrue(start(DeviceIdle, armed.nonce))
        val job = assertNotNull(callbackJob())
        val dispatch = entered.await()
        try {
            assertEquals(Reconciliation.Active, owner.reconcile())
            assertTrue(withContext(Dispatchers.IO) { dispatch.isCurrent() })
            now = armed.pin.offer.expiresAtElapsedMs
            assertEquals(Reconciliation.Retired, owner.reconcile())
            unwinding.await()
            assertFalse(job.isCompleted)
            assertFalse(start(Charging, armed.nonce))
            assertNull(ticketNonce())
            assertTrue(scheduler.registered.isEmpty())
        } finally { resume.complete(Unit) }
        job.join()
        val replacement = arm(id = "replacement", expiresAt = now + 10_000L)
        assertFalse(start(DeviceIdle, armed.nonce))
        assertEquals(replacement.nonce, ticketNonce())
        assertEquals(MeetingDeferredTrigger.entries.map { it to armed.nonce }, scheduler.cancelled)
    }

    @Test fun `expired live partial retirement retains the exact receipt for explicit retry`() = scenario {
        val armed = arm()
        now = armed.pin.offer.expiresAtElapsedMs
        failMarker = true
        assertEquals(Reconciliation.DurableRetirementUnconfirmed, owner.reconcile())
        assertEquals(armed.nonce, ticketNonce())
        assertTrue(scheduler.cancelled.isEmpty())
        assertFalse(start(Charging, armed.nonce))
        failMarker = false
        scheduler.beforeCancel = { if (it == Charging) throw SecurityException("synthetic cancel failure") }
        assertEquals(Reconciliation.CancellationUnconfirmed, owner.reconcile())
        assertNull(ticketNonce())
        assertEquals(mapOf(Charging to armed.nonce), scheduler.registered)
        assertEquals(listOf(DeviceIdle to armed.nonce), scheduler.cancelled)
        scheduler.beforeCancel = {}
        assertEquals(Reconciliation.Retired, owner.reconcile())
        assertEquals(listOf(DeviceIdle to armed.nonce, Charging to armed.nonce), scheduler.cancelled)
        assertTrue(scheduler.registered.isEmpty())
        assertEquals(2, scheduler.registrations)
        assertEquals(0, executions)
    }

    @Test fun `failed callback cleanup hands exact retirement to the expired owner after release`() = scenario {
        val armed = arm()
        scheduler.beforeCancel = { if (it == Charging) throw SecurityException("synthetic cancel failure") }
        expectExecution(armed)
        assertTrue(start(DeviceIdle, armed.nonce))
        assertNotNull(callbackJob()).join()
        assertEquals(armed.nonce, scheduler.registered.remove(DeviceIdle)) // Android acknowledged the selected leg.
        assertEquals(1, finishes)
        assertEquals(mapOf(Charging to armed.nonce), scheduler.registered)
        assertEquals(Reconciliation.Active, owner.reconcile())
        assertFalse(start(Charging, armed.nonce))
        assertNull(ticketNonce())
        now = armed.pin.offer.expiresAtElapsedMs
        scheduler.beforeCancel = {}
        assertEquals(Reconciliation.Retired, owner.reconcile())
        assertEquals(listOf(Charging to armed.nonce), scheduler.cancelled)
        assertTrue(scheduler.registered.isEmpty())
        assertTrue(owner.withdraw(armed.pin.source, armed.nonce))
        assertEquals(2, scheduler.registrations)
        assertEquals(1, executions)
    }

    @Test fun `reconciliation waits through durable promotion and final confirmation publication`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("publishing") }
        val promoted = CompletableDeferred<Unit>()
        val publish = CountDownLatch(1)
        onReserve = { reservation ->
            if (reservation == 2) {
                promoted.complete(Unit)
                check(publish.await(8, TimeUnit.SECONDS))
            }
        }
        val confirm = scope.async { owner.confirmAndArm(pin.source) }
        val reconciliation = try {
            promoted.await()
            assertNotNull(ticketNonce()) // Durable, but the in-process owner hasn't yet published.
            scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { owner.reconcile() }.also {
                assertNull(withContext(Dispatchers.IO) { kotlinx.coroutines.withTimeoutOrNull(150) { it.await() } })
                assertTrue(scheduler.cancelled.isEmpty())
            }
        } finally { publish.countDown() }
        val armed = assertIs<MeetingDeferredTickets.ArmResult.Armed>(confirm.await())
        assertEquals(Reconciliation.Active, reconciliation.await())
        assertEquals(armed.nonce, ticketNonce())
        assertEquals(MeetingDeferredTrigger.entries.associateWith { armed.nonce }, scheduler.registered)
        assertTrue(scheduler.cancelled.isEmpty())
    }

    @Test fun `empty durable slot with unreadable scheduler is not reported clear`() = scenario {
        scheduler.beforeReadSlot = { throw SecurityException("synthetic lookup failure") }
        assertEquals(Reconciliation.UnknownRegistration, owner.reconcile())
        assertEquals(0, scheduler.registrations)
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(0, executions)
    }

    @Test fun `charged delivery passes the exact pin and offer and finishes after scoped terminal cleanup`() = scenario {
        val armed = arm()
        charging = true
        expectExecution(armed)
        assertTrue(start(Charging, armed.nonce))
        callbackJob()?.join()
        assertFinished(armed, Charging)
        assertEquals(1, chargingChecks)
    }

    @Test fun `idle delivery needs no screen or battery heuristic`() = scenario {
        val armed = arm()
        expectExecution(armed)
        assertTrue(start(DeviceIdle, armed.nonce))
        callbackJob()?.join()
        assertFinished(armed, DeviceIdle)
        assertEquals(0, chargingChecks)
    }

    @Test fun `charging without a positive observation completes without executing or rearming`() = scenario {
        val armed = arm()
        assertTrue(start(Charging, armed.nonce))
        callbackJob()?.join()
        assertEquals(1, chargingChecks)
        assertFinished(armed, Charging, calls = 0)
    }

    @Test fun `scheduler invisibility is terminal and cannot cancel the live leg`() = scenario {
        val armed = arm()
        scheduler.visible = { it != DeviceIdle }
        assertTrue(start(DeviceIdle, armed.nonce))
        callbackJob()?.join()
        assertFinished(armed, DeviceIdle, calls = 0)
    }

    @Test fun `same-value superseded pin cannot confirm the current offer`() = scenario {
        val stale = withContext(Dispatchers.IO) { pin("same", repin = true) }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(stale.source))
        assertEquals(0, readers)
        assertEquals(0, scheduler.registrations)
        assertNull(ticketNonce())
    }

    @Test fun `pre-confirmation and unrelated registration callbacks do not poison the exact offer`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("unconfirmed") }
        assertFalse(start(Charging, UNRELATED))
        assertCold()
        scheduler.afterRegister = { trigger, _ ->
            assertNull(owner.take(AndroidMeetingDeferredRegistration.Delivery(trigger, UNRELATED)))
            true
        }
        val result = assertIs<MeetingDeferredTickets.ArmResult.Armed>(owner.confirmAndArm(pin.source))
        assertEquals(mapOf(Charging to result.nonce, DeviceIdle to result.nonce), scheduler.registered)
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(2, scheduler.registrations)
    }

    @Test fun `early start on Main invalidates a provisional nonce before late registration completes`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("early") }
        val exposed = CompletableDeferred<UUID>()
        val finishRegister = CountDownLatch(1)
        scheduler.afterRegister = { trigger, nonce ->
            assertEquals(Charging, trigger)
            exposed.complete(nonce)
            check(finishRegister.await(5, TimeUnit.SECONDS))
            true
        }
        val attempt = scope.async { owner.confirmAndArm(pin.source) }
        val early = try {
            exposed.await().also {
                assertFalse(start(Charging, it))
                assertFalse(start(DeviceIdle, it, controller(owner)))
                assertEquals(0, scheduler.checks)
                assertEquals(0, executions)
                assertEquals(0, finishes)
            }
        } finally {
            finishRegister.countDown()
        }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, attempt.await())
        assertEquals(1, scheduler.registrations)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        scheduler.afterRegister = { _, _ -> true }
        val replacement = arm(id = "replacement")
        expectExecution(replacement)
        assertFalse(start(DeviceIdle, early))
        assertTrue(start(DeviceIdle, replacement.nonce))
        callbackJob()?.join()
        assertFinished(replacement, DeviceIdle)
    }

    @Test fun `early delivery after durable promotion still denies publication`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("promoting") }
        onReserve = { attempt ->
            if (attempt == 2) {
                val (leg, nonce) = scheduler.registered.entries.first()
                assertEquals(nonce, registry().currentTicket()?.nonce)
                assertNull(owner.take(AndroidMeetingDeferredRegistration.Delivery(leg, nonce)))
            }
        }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(2, scheduler.registrations)
        assertEquals(2, scheduler.cancelled.size)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertEquals(0, executions)
    }

    @Test fun `partial success followed by failure cleans all exposed exact jobs`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("partial") }
        scheduler.afterRegister = { trigger, _ -> trigger == Charging }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(2, scheduler.registrations)
        assertEquals(2, scheduler.cancelled.size) // Second leg exposed before reporting failure.
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        for ((trigger, nonce) in scheduler.cancelled) assertFalse(start(trigger, nonce))
    }

    @Test fun `cancellation during a late registrar response never exposes the second leg`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("cancelled") }
        val exposed = CompletableDeferred<UUID>()
        val finishRegister = CountDownLatch(1)
        scheduler.afterRegister = { _, nonce ->
            exposed.complete(nonce)
            check(finishRegister.await(5, TimeUnit.SECONDS))
            true
        }
        val attempt = scope.async { owner.confirmAndArm(pin.source) }
        val nonce = try { exposed.await().also { attempt.cancel() } } finally { finishRegister.countDown() }
        attempt.cancelAndJoin()
        assertEquals(1, scheduler.registrations)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertFalse(start(DeviceIdle, nonce))
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(0, executions)
    }

    @Test fun `managed revocation while registering prevents the second leg and does not touch cache`() = scenario {
        withContext(Dispatchers.IO) {
            createMeeting("warmup")
            files.append("warmup", "synthetic", "synthetic speech", speech = true)
        }
        val recorder = manualRecorder()
        // Let startup recovery finish before creating the live pin, as in a real stop.
        withContext(Dispatchers.IO) {
            withTimeout(5_000) {
                recorder.retry("warmup").join()
                recorder.state.first { it.sessionId == "warmup" && it.status == "stopped" }
            }
        }
        val pin = withContext(Dispatchers.IO) { pin("revoked") }
        val exposed = CompletableDeferred<Unit>()
        val finishRegister = CountDownLatch(1)
        scheduler.afterRegister = { _, _ ->
            exposed.complete(Unit)
            check(finishRegister.await(5, TimeUnit.SECONDS))
            true
        }
        val attempt = scope.async { owner.confirmAndArm(pin.source) }
        try {
            withContext(Dispatchers.IO) {
                withTimeout(4_000) {
                    exposed.await()
                    recorder.retry(pin.source.sessionId).join()
                }
                assertContains(recorder.state.value.message, "后台转写撤销尚未确认")
                assertEquals(0, manualAsr)
                assertTrue(files.dir(pin.source.sessionId).resolve(pin.offer.chunks.single().key).isFile)
            }
        } finally {
            finishRegister.countDown()
        }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, attempt.await())
        assertEquals(1, scheduler.registrations)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
    }

    @Test fun `changed WAV after scheduler validation rejects final publication and keeps manual bytes`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("changed") }
        val wav = files.dir(pin.source.sessionId).resolve(pin.offer.chunks.single().key)
        val manual = PcmWav.encode(ShortArray(80) { 456 })
        onReserve = { attempt -> if (attempt == 2) wav.writeBytes(manual) }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(2, scheduler.registrations)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertContentEquals(manual, wav.readBytes())
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
    }

    @Test fun `expiry during registration denies arming and retains the manual WAV`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("expired") }
        scheduler.afterRegister = { _, _ -> now = pin.offer.expiresAtElapsedMs; true }
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(1, scheduler.registrations)
        assertTrue(scheduler.registered.isEmpty())
        assertNull(ticketNonce())
        assertTrue(files.dir(pin.source.sessionId).resolve(pin.offer.chunks.single().key).isFile)
    }

    @Test fun `failed durable rollback and exact cancellation are reported separately and never grant authority`() = scenario {
        val pin = withContext(Dispatchers.IO) { pin("rollback") }
        onReserve = { attempt -> if (attempt == 2) {
            // The Armed write completed. The host becomes invalid and the terminal write fails
            // before it can create a durable denial marker.
            failMarker = true
            files.update(pin.source.sessionId, "local" to JsonPrimitive(false))
        } }
        scheduler.beforeCancel = { trigger -> if (trigger == Charging) throw SecurityException("synthetic denial") }
        assertEquals(MeetingDeferredTickets.ArmResult.CleanupFailed(true, true), owner.confirmAndArm(pin.source))
        val nonce = assertNotNull(scheduler.registered[Charging])
        assertEquals(nonce, ticketNonce()) // The old record is still visible; owner absent/blocked.
        assertEquals(listOf(DeviceIdle to nonce), scheduler.cancelled)
        assertFalse(start(Charging, nonce))
        assertFalse(start(Charging, nonce, controller(newOwner { fail("No cold work") })))
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertEquals(0, executions)
    }

    @Test fun `simultaneous legs across service instances cannot duplicate or stop the winner`() = scenario {
        val armed = arm()
        val entered = CompletableDeferred<MeetingDeferredTickets.Dispatch>()
        val resume = CompletableDeferred<Unit>()
        run = { dispatch, _ -> entered.complete(dispatch); resume.await() }
        val siblingService = controller(owner)
        assertTrue(start(DeviceIdle, armed.nonce))
        assertFalse(start(Charging, armed.nonce, siblingService))
        val dispatch = entered.await()
        assertFalse(stop(Charging, armed.nonce))
        assertFalse(stop(DeviceIdle, armed.nonce, siblingService))
        assertFalse(stop(DeviceIdle, UNRELATED)) // Same Android job ID, different confirmation.
        assertTrue(withContext(Dispatchers.IO) { dispatch.isCurrent() })
        assertTrue(scheduler.cancelled.isEmpty())
        resume.complete(Unit)
        callbackJob()?.join()
        assertFinished(armed, DeviceIdle)
    }

    @Test fun `stop fences a late result during noncancellable cleanup without acknowledging stopped job`() = scenario {
        val armed = arm()
        val entered = CompletableDeferred<MeetingDeferredTickets.Dispatch>()
        val releasing = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        run = { dispatch, _ ->
            try {
                entered.complete(dispatch)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    releasing.complete(Unit)
                    finishCleanup.await()
                    assertFalse(dispatch.isCurrent()) // Even a late runner cannot mutate with this dispatch.
                }
            }
        }
        assertTrue(start(DeviceIdle, armed.nonce))
        val job = assertNotNull(callbackJob())
        val dispatch = entered.await()
        assertFalse(stop(DeviceIdle, armed.nonce))
        try {
            releasing.await()
            assertFalse(withContext(Dispatchers.IO) { dispatch.isCurrent() })
            assertFalse(start(Charging, armed.nonce, controller(owner)))
            assertFalse(job.isCompleted)
            assertEquals(0, finishes)
            assertEquals(armed.nonce, ticketNonce()) // Owner remains reserved until runner cleanup returns.
        } finally {
            finishCleanup.complete(Unit)
        }
        job.join()
        assertEquals(0, finishes)
        assertTerminal(armed, DeviceIdle)

        val newer = arm(id = "newer") // New test-only confirmation, not a retry.
        expectExecution(newer)
        assertTrue(start(DeviceIdle, newer.nonce))
        assertFalse(stop(DeviceIdle, armed.nonce))
        callbackJob()?.join()
        assertFinished(newer, DeviceIdle, calls = 2)
    }

    @Test fun `destroy cancels only its delivery and never sends a late completion`() = scenario {
        val armed = arm()
        val entered = CompletableDeferred<Unit>()
        run = { _, _ -> entered.complete(Unit); awaitCancellation() }
        assertTrue(start(DeviceIdle, armed.nonce))
        val job = assertNotNull(callbackJob())
        entered.await()
        controller(owner).destroy() // An unrelated instance cannot stop actual work.
        assertTrue(job.isActive)
        callbacks.destroy()
        job.join()
        assertEquals(0, finishes)
        assertFalse(start(DeviceIdle, armed.nonce))
        assertTerminal(armed, DeviceIdle)
    }

    @Test fun `runner failure is terminal without retry or recovered replay`() = scenario {
        val armed = arm()
        run = { _, _ -> throw IOException("synthetic failure") }
        assertTrue(start(DeviceIdle, armed.nonce))
        callbackJob()?.join()
        assertFinished(armed, DeviceIdle)
        assertFalse(start(DeviceIdle, armed.nonce, controller(newOwner { fail("No reboot reader") })))
        assertEquals(2, scheduler.registrations)
    }

    @Test fun `exact withdrawal rejects a stale same session pin and a wrong nonce`() = scenario {
        val stale = withContext(Dispatchers.IO) { pin("same", repin = true) }
        val live = assertNotNull(files.deferredWithdrawalTarget(stale.source.sessionId))
        val nonce = assertIs<MeetingDeferredTickets.ArmResult.Armed>(owner.confirmAndArm(live)).nonce
        assertFalse(owner.withdraw(stale.source, nonce))
        assertFalse(owner.withdraw(live, UNRELATED))
        assertTrue(live.isPinned())
        assertEquals(nonce, ticketNonce())
        assertTrue(owner.withdraw(live, nonce))
        assertFalse(live.isPinned())
        assertNull(ticketNonce())
        assertEquals(MeetingDeferredTrigger.entries.map { it to nonce }.toSet(), scheduler.cancelled.toSet())
        val replacement = arm(id = "replacement")
        assertFalse(start(DeviceIdle, nonce))
        assertFalse(owner.withdraw(live, nonce))
        assertFalse(owner.withdraw(replacement.pin.source, nonce))
        assertEquals(replacement.nonce, ticketNonce())
        assertEquals(MeetingDeferredTrigger.entries.associateWith { replacement.nonce }, scheduler.registered)
    }

    @Test fun `manual retry discard and capture preserve originals if durable withdrawal fails`() = scenario {
        val armed = arm()
        val id = armed.pin.source.sessionId
        val recorder = manualRecorder()
        // Complete initialization before taking the fixture's byte snapshot.
        recorder.withIdleSession(id) { }
        val directory = files.dir(id)
        val before = directory.listFiles()!!.associate { it.name to it.readBytes().toList() }
        failMarker = true
        recorder.retry(id).join()
        assertContains(recorder.state.value.message, "后台转写撤销尚未确认")
        recorder.start(id, local = true, retain = false).join()
        assertContains(recorder.state.value.message, "后台转写撤销尚未确认")
        recorder.state.value = MeetingRecordingState()
        recorder.discard(id)
        withContext(Dispatchers.IO) { withTimeout(5_000) { recorder.state.first { it.message.isNotEmpty() } } }
        assertContains(recorder.state.value.message, "后台转写撤销尚未确认")
        assertEquals(before, directory.listFiles()!!.associate { it.name to it.readBytes().toList() })
        assertFalse(start(DeviceIdle, armed.nonce))
        assertEquals(armed.nonce, ticketNonce())
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(0, manualAsr)
        failMarker = false
        recorder.retry(id).join()
        withContext(Dispatchers.IO) {
            withTimeout(5_000) { recorder.state.first { it.sessionId == id && it.status == "stopped" && it.pending == 0 && manualAsr > 0 } }
        }
        assertEquals(1, manualAsr)
        assertNull(ticketNonce())
        assertTrue(scheduler.registered.isEmpty())
        assertFalse(start(DeviceIdle, armed.nonce))
    }

    @Test fun `managed delete and restore preserve originals on partial cleanup and never rearm`() = scenario {
        val armed = arm()
        val id = armed.pin.source.sessionId
        val directory = files.dir(id)
        val wav = directory.resolve(armed.pin.offer.chunks.single().key)
        val fingerprint = files.previewDeletion(id).fingerprint
        assertFailsWith<IllegalStateException> { files.trashSession(id, "not the fingerprint", true) }
        assertTrue(armed.pin.source.isPinned())
        assertTrue(scheduler.cancelled.isEmpty())
        scheduler.beforeCancel = { if (it == Charging) throw SecurityException("synthetic denial") }
        assertFailsWith<MeetingDeferredWithdrawalFailure> { files.trashSession(id, fingerprint, true) }
        assertNull(ticketNonce()) // Durable before trying the exact legs.
        assertEquals(mapOf(Charging to armed.nonce), scheduler.registered)
        assertTrue(wav.isFile)
        val snapshot = directory.resolve("deleted-session.json")
        assertFalse(snapshot.exists())
        // Simulate a generic file move already having restored a temporary snapshot.
        snapshot.writeText("{\"schema\":1,\"id\":\"$id\"}")
        assertFailsWith<MeetingDeferredWithdrawalFailure> { files.restoreRecoveredSessions() }
        assertTrue(snapshot.isFile)
        assertTrue(wav.isFile)
        scheduler.beforeCancel = {}
        files.restoreRecoveredSessions()
        assertFalse(snapshot.exists())
        assertTrue(wav.isFile)
        assertTrue(scheduler.registered.isEmpty())
        assertFalse(start(Charging, armed.nonce))
        assertEquals(2, scheduler.registrations)
    }

    @Test fun `withdrawal fences an exact delayed result before its noncancellable work unwinds`() = scenario {
        val armed = arm()
        val entered = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val chunk = armed.pin.offer.chunks.single()
        run = { dispatch, source ->
            val lease = AutoCloseable { entered.complete(Unit) }
            lease.use {
                val selected = assertIs<MeetingDeferredDrain.Selection.Pending>(source.select(dispatch, chunk))
                selected.openWav().use { it.readBytes() }
                entered.complete(Unit)
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) {
                        cancelling.complete(Unit)
                        late.await()
                        assertFalse(dispatch.isCurrent())
                        assertFalse(selected.commitIfCurrent(5, emptyList()))
                    }
                }
            }
        }
        assertTrue(start(DeviceIdle, armed.nonce))
        val job = assertNotNull(callbackJob())
        entered.await()
        try {
            assertTrue(owner.withdraw(armed.pin.source, armed.nonce))
            cancelling.await()
            assertFalse(job.isCompleted)
            assertFalse(start(Charging, armed.nonce, controller(owner)))
            assertTrue(scheduler.registered.isEmpty())
            assertNull(ticketNonce())
        } finally { late.complete(Unit) }
        job.join()
        assertFalse(files.committed(armed.pin.source.sessionId, chunk.key))
        assertTrue(files.dir(armed.pin.source.sessionId).resolve(chunk.key).isFile)
    }

    @Test fun `unconfirmed same session and ordinary other session mutations do not open tickets`() = scenario {
        val pin = withContext(Dispatchers.IO) {
            createMeeting("another")
            files.append("another", "synthetic", "synthetic speech", speech = true)
            pin("unconfirmed")
        }
        val recorder = manualRecorder()
        recorder.retry("another").join()
        withContext(Dispatchers.IO) {
            withTimeout(5_000) { recorder.state.first { it.sessionId == "another" && it.status == "stopped" } }
        }
        assertTrue(pin.source.isPinned())
        assertCold()
        recorder.retry(pin.source.sessionId).join()
        assertFalse(pin.source.isPinned())
        assertSame(MeetingDeferredTickets.ArmResult.NotArmed, owner.confirmAndArm(pin.source))
        assertCold()
    }

    private fun scenario(test: suspend Fixture.() -> Unit) = runTest {
        val f = Fixture(temp.newFolder(), temp.newFolder(), this)
        try { f.test() } finally { f.close() }
    }

    private class Fixture(privateDir: File, private val ticketDir: File, parent: CoroutineScope) {
        private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getFilesDir() = privateDir
            override fun getNoBackupFilesDir() = ticketDir
        }
        private val db = lazy { Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build() }
        val files by lazy { MeetingFiles(context, db.value, MeetingPlaybackMetadata({ ticketDir }, syncParent = {})) }
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
        val scheduler = FakeScheduler()
        var ownerLookups = 0
        var readers = 0
        var chargingChecks = 0
        var executions = 0
        var finishes = 0
        var charging = false
        var now = 1L
        var failMarker = false
        var onReserve: (Int) -> Unit = {}
        private var reservations = 0
        var run: suspend (MeetingDeferredTickets.Dispatch, MeetingFiles.DeferredSource) -> Unit = { _, _ -> fail("No runner") }
        @Volatile var manualAsr = 0
        fun manualRecorder() = MeetingRecorder(
            files, SpeechAssets(context), MeetingRecorder.Runtime(
                checkPermission = {}, available = { true }, unloadForMeeting = {},
                openMic = { fail("No microphone") },
                transcribe = { _, _, _ -> manualAsr++; emptyList() }, releaseSpeech = {},
            ), CoroutineScope(scope.coroutineContext + Dispatchers.IO),
        )
        val owner = newOwner { readers++ }
        val callbacks = controller(owner)

        fun newOwner(open: () -> Unit) = MeetingDeferredDelivery(
            registration = { scheduler },
            openTickets = { open(); registry(it) },
            tryReserveRecorder = { onReserve(++reservations); AutoCloseable {} },
            isCharging = { checkMeetingDeferredIoThread(); chargingChecks++; charging },
            execute = { dispatch, source -> executions++; run(dispatch, source) },
        )
        fun controller(owner: MeetingDeferredDelivery) = MeetingDeferredJobCallbacks({ ownerLookups++; owner }, scope)
        fun callbackJob(): Job? = scope.coroutineContext.job.children.singleOrNull()
        fun params(trigger: MeetingDeferredTrigger, nonce: UUID) = AndroidMeetingDeferredRegistration.jobInfo(
            ComponentName(context, MeetingDeferredJobService::class.java), trigger, nonce,
        )
        fun start(trigger: MeetingDeferredTrigger, nonce: UUID, receiver: MeetingDeferredJobCallbacks = callbacks): Boolean {
            val params = params(trigger, nonce)
            return receiver.start(params.id, params.extras) {
                check(android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
                finishes++
            }
        }
        fun stop(trigger: MeetingDeferredTrigger, nonce: UUID, receiver: MeetingDeferredJobCallbacks = callbacks): Boolean {
            val params = params(trigger, nonce) // Independent extras, as with a separate stop transaction.
            return receiver.stop(params.id, params.extras)
        }

        data class Pin(val offer: MeetingDeferredTickets.Offer, val source: MeetingFiles.DeferredSource)
        data class Armed(val nonce: UUID, val pin: Pin, val registrationCount: Int)
        fun registry(registrar: MeetingDeferredRegistration = scheduler) = MeetingDeferredTickets(
            ticketDir, registrar, { now }, {}, { path ->
                if (failMarker) throw IOException("synthetic denial marker failure")
                Files.createFile(path)
            },
        )

        suspend fun arm(id: String = "synthetic", publish: Boolean = true, expiresAt: Long = 10_000L) = withContext(Dispatchers.IO) {
            val pin = pin(id, expiresAt = expiresAt)
            val nonce = if (publish) assertIs<MeetingDeferredTickets.ArmResult.Armed>(owner.confirmAndArm(pin.source)).nonce
                else assertNotNull(registry().armConfirmed(pin.offer, pin.offer))
            Armed(nonce, pin, scheduler.registrations)
        }
        suspend fun createMeeting(id: String) {
            db.value.sessionDao().insert(SessionEntity(id, null, "Synthetic", null, createdAt = 1, updatedAt = 1))
            files.create(id)
        }
        suspend fun pin(id: String, repin: Boolean = false, expiresAt: Long = 10_000L): Pin {
            createMeeting(id)
            files.update(id, "segment" to JsonPrimitive(1), "local" to JsonPrimitive(true))
            val capture = MeetingPendingChunks(write = { file, wav -> file.writeBytes(wav); true })
            val run = capture.begin(id, trackDeferredTail = true)
            files.beginPlaybackRun(run)
            val directory = files.dir(id)
            capture.publish(run, directory.resolve("pending-00000000000000-1.wav"), 5, ShortArray(80), false)
            assertTrue(capture.fenceForDeferredStop(run))
            val offer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
                MeetingDeferredDrainPolicy.Source(id, "test-source"), MeetingDeferredDrainPolicy.Route.LocalOnly,
                false, expiresAt, assertNotNull(capture.verifiedDeferredTail(run, directory)),
            ))
            val source = assertNotNull(files.pinStoppedDeferredSource(capture, run, offer))
            if (repin) {
                val equalOffer = assertNotNull(MeetingDeferredTickets.Offer.fromStoppedRun(
                    offer.source, MeetingDeferredDrainPolicy.Route.LocalOnly, false, offer.expiresAtElapsedMs, offer.chunks,
                ))
                assertNotSame(offer, equalOffer)
                assertNotNull(files.pinStoppedDeferredSource(capture, run, equalOffer))
                assertFalse(source.isPinned())
            }
            files.playbackMetadata.end(run)
            capture.end(run)
            return Pin(offer, source)
        }
        fun expectExecution(armed: Armed) {
            run = { dispatch, source ->
                assertSame(armed.pin.source, source)
                assertSame(armed.pin.offer, dispatch.confirmedOffer)
                assertEquals(armed.nonce, dispatch.ticket.nonce)
                assertTrue(source.isCurrent(dispatch))
            }
        }
        suspend fun ticketNonce() = withContext(Dispatchers.IO) { registry().currentTicket()?.nonce }
        fun assertCold() {
            assertEquals(0, readers)
            assertEquals(0, scheduler.checks)
            assertEquals(0, chargingChecks)
            assertEquals(0, executions)
            assertEquals(0, finishes)
        }
        suspend fun assertTerminal(armed: Armed, winner: MeetingDeferredTrigger) {
            assertNull(ticketNonce())
            assertEquals(listOf(MeetingDeferredTrigger.entries.single { it != winner } to armed.nonce),
                scheduler.cancelled.filter { it.second == armed.nonce })
            assertEquals(armed.registrationCount, scheduler.registrations)
            assertFalse(start(winner, armed.nonce))
            // Fake Android removes the selected leg when it consumes finish/stop, not via our cancel.
            assertEquals(armed.nonce, scheduler.registered.remove(winner))
        }
        suspend fun assertFinished(armed: Armed, winner: MeetingDeferredTrigger, calls: Int = 1) {
            assertEquals(1, finishes)
            assertEquals(calls, executions)
            assertTerminal(armed, winner)
        }
        suspend fun close() {
            callbacks.destroy()
            scope.cancel()
            scope.coroutineContext.job.join()
            if (db.isInitialized()) withContext(Dispatchers.IO) { db.value.close() }
        }
    }

    private class FakeScheduler : MeetingDeferredRegistration {
        val registered = mutableMapOf<MeetingDeferredTrigger, UUID>()
        val cancelled = mutableListOf<Pair<MeetingDeferredTrigger, UUID>>()
        var registrations = 0
        var checks = 0
        var visible: (MeetingDeferredTrigger) -> Boolean = { true }
        var afterRegister: (MeetingDeferredTrigger, UUID) -> Boolean = { _, _ -> true }
        var beforeCancel: (MeetingDeferredTrigger) -> Unit = {}
        override fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
            checkMeetingDeferredIoThread()
            registrations++
            return registered.putIfAbsent(trigger, nonce) == null && afterRegister(trigger, nonce)
        }
        override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
            checkMeetingDeferredIoThread()
            checks++
            return registered[trigger] == nonce && visible(trigger)
        }
        var beforeReadSlot: () -> Unit = {}
        override fun isSlotOccupied(trigger: MeetingDeferredTrigger): Boolean {
            checkMeetingDeferredIoThread()
            beforeReadSlot()
            checks++
            return trigger in registered
        }
        override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) {
            checkMeetingDeferredIoThread()
            if (registered[trigger] != nonce) return
            beforeCancel(trigger)
            if (registered.remove(trigger, nonce)) cancelled += trigger to nonce
        }
    }

    private companion object {
        val UNRELATED: UUID = UUID.fromString("abcdef00-0000-4000-a000-000000000000")
    }
}
