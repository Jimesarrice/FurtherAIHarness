package dev.aiharness.core.engine

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import kotlin.test.assertFailsWith

class LocalInferenceGuardTest {
    private val guard = LocalInferenceGuard
    @After fun reset(){LocalInferenceGuard.endMeeting();LocalInferenceGuard.configure(0)}
    @Test fun smallDeviceBlocksBothDirections()=runBlocking {
        LocalInferenceGuard.configure(12)
        LocalInferenceGuard.acquireLocal()
        try { assertTrue(runCatching { LocalInferenceGuard.prepare(false) }.isFailure);assertTrue(runCatching { LocalInferenceGuard.beginMeeting() }.isFailure) }
        finally { LocalInferenceGuard.releaseLocal() }
        LocalInferenceGuard.beginMeeting()
        assertTrue(runCatching { LocalInferenceGuard.prepare(true) }.isFailure)
        assertTrue(runCatching { LocalInferenceGuard.acquireLocal() }.isFailure)
    }
    @Test fun measuredMemoryAllowsConcurrencyForOneMeetingWithoutPrompt()=runBlocking {
        for (ram in listOf(12, 16)) {
            LocalInferenceGuard.configure(ram)
            LocalInferenceGuard.beginMeeting(memoryChecked = true)
            assertTrue(LocalInferenceGuard.concurrentAllowed)
            withTimeout(1000) { LocalInferenceGuard.prepare(true) }
            LocalInferenceGuard.acquireLocal()
            assertNull(LocalInferenceGuard.confirmation.value)
            LocalInferenceGuard.releaseLocal()
            LocalInferenceGuard.endMeeting()
            LocalInferenceGuard.beginMeeting()
            assertFalse(LocalInferenceGuard.concurrentAllowed)
            LocalInferenceGuard.endMeeting()
        }
    }
    @Test fun largeDeviceAllowsBothDirectionsWithoutPrompt()=runBlocking {
        LocalInferenceGuard.configure(24)
        LocalInferenceGuard.acquireLocal();LocalInferenceGuard.prepare(false);LocalInferenceGuard.beginMeeting()
        LocalInferenceGuard.prepare(true);LocalInferenceGuard.acquireLocal()
        assertNull(LocalInferenceGuard.confirmation.value)
        LocalInferenceGuard.releaseLocal();LocalInferenceGuard.releaseLocal()
    }
    @Test fun sixteenGbRequiresConsentAndExpiresAtMeetingEnd()=runBlocking {
        LocalInferenceGuard.configure(16);LocalInferenceGuard.beginMeeting()
        val refused=async {runCatching{LocalInferenceGuard.prepare(true)}}
        val first=withTimeout(1000){LocalInferenceGuard.confirmation.filterNotNull().first()}
        assertFalse(refused.isCompleted);LocalInferenceGuard.respond(first,false);assertTrue(refused.await().isFailure)
        val accepted=async {LocalInferenceGuard.prepare(true);LocalInferenceGuard.acquireLocal()}
        val second=withTimeout(1000){LocalInferenceGuard.confirmation.filterNotNull().first()}
        LocalInferenceGuard.respond(second,true);accepted.await();LocalInferenceGuard.releaseLocal()
        LocalInferenceGuard.endMeeting();LocalInferenceGuard.beginMeeting()
        assertFalse(LocalInferenceGuard.concurrentAllowed)
        assertTrue(runCatching{LocalInferenceGuard.acquireLocal()}.isFailure)
    }
    @Test fun sixteenGbWarnsWhenMeetingStartsSecond()=runBlocking {
        LocalInferenceGuard.configure(16);LocalInferenceGuard.acquireLocal()
        try {
            val meeting=async{LocalInferenceGuard.prepare(false);LocalInferenceGuard.beginMeeting()}
            val id=withTimeout(1000){LocalInferenceGuard.confirmation.filterNotNull().first()}
            LocalInferenceGuard.respond(id,true);meeting.await();assertTrue(LocalInferenceGuard.meetingActive)
        }finally{LocalInferenceGuard.releaseLocal()}
    }
    @Test fun endingMeetingCancelsPendingConsent()=runBlocking {
        LocalInferenceGuard.configure(16);LocalInferenceGuard.beginMeeting()
        val request=async{runCatching{LocalInferenceGuard.prepare(true)}}
        val id=withTimeout(1000){LocalInferenceGuard.confirmation.filterNotNull().first()}
        LocalInferenceGuard.endMeeting();LocalInferenceGuard.respond(id,true)
        assertTrue(withTimeout(1000){request.await()}.isFailure)
        LocalInferenceGuard.beginMeeting();assertFalse(LocalInferenceGuard.concurrentAllowed)
    }
    @Test fun maintenanceBlocksLoadingAndReleasesAfterFailure()=runBlocking {
        LocalInferenceGuard.configure(24)
        LocalInferenceGuard.maintainModels{
            assertTrue(runCatching{LocalInferenceGuard.acquireLocal()}.isFailure)
            assertTrue(runCatching{LocalInferenceGuard.beginMeeting()}.isFailure)
        }
        LocalInferenceGuard.acquireLocal()
        try{assertTrue(runCatching{LocalInferenceGuard.maintainModels{}}.isFailure)}finally{LocalInferenceGuard.releaseLocal()}
        runCatching{LocalInferenceGuard.maintainModels{error("delete failed")}}
        LocalInferenceGuard.beginMeeting();LocalInferenceGuard.endMeeting()
    }
    @Test fun failedLocalJobReleasesLease()=runBlocking {
        LocalInferenceGuard.configure(8)
        runCatching { LocalInferenceGuard.withLocal<Unit> { error("failed") } }
        LocalInferenceGuard.beginMeeting();LocalInferenceGuard.endMeeting()
    }

    @Test fun deferredRunsWhenIdleAndLeavesOrdinaryPathsAvailable() = runBlocking {
        assertEquals("done", guard.tryWithDeferredExclusive {
            assertFalse(guard.meetingActive)
            assertNull(guard.confirmation.value)
            "done"
        })
        assertEquals("local", guard.withLocal { "local" })
        guard.prepare(local = false)
        guard.beginMeeting()
        guard.endMeeting()
        assertEquals("maintenance", guard.maintainModels { "maintenance" })
    }

    @Test fun deferredRejectsExistingLocalLeasesUntilLastRelease() = runBlocking {
        guard.configure(24)
        guard.withLocal {
            guard.withLocal { assertDeferredUnavailable() }
            assertDeferredUnavailable()
        }
        assertEquals(Unit, guard.tryWithDeferredExclusive { Unit })
    }

    @Test fun deferredRejectsExistingMeetingAndMaintenance() = runBlocking {
        guard.configure(24)
        guard.beginMeeting()
        try {
            assertDeferredUnavailable()
            assertTrue(guard.meetingActive)
        } finally {
            guard.endMeeting()
        }
        guard.maintainModels { assertDeferredUnavailable() }
        assertEquals(Unit, guard.tryWithDeferredExclusive { Unit })
    }

    @Test fun deferredRejectsPendingConsentWithoutChangingIt() = runBlocking {
        guard.configure(16)
        val request = guard.withLocal {
            async(start = CoroutineStart.UNDISPATCHED) { guard.prepare(local = false) }
        }
        try {
            val id = withTimeout(1_000) { guard.confirmation.filterNotNull().first() }
            // No ordinary local lease or meeting remains. The prompt alone blocks admission.
            assertFalse(guard.meetingActive)
            assertDeferredUnavailable()
            assertEquals(id, guard.confirmation.value)
            guard.respond(id, true)
            // Answering is not the same as the requesting coroutine finishing its prompt.
            assertDeferredUnavailable()
            withTimeout(1_000) { request.await() }
            assertTrue(guard.concurrentAllowed)
            assertEquals(Unit, guard.tryWithDeferredExclusive {
                // Already granted consent cannot override exclusivity either.
                assertGuardedWorkRejectedWithoutPrompt()
            })
            assertTrue(guard.concurrentAllowed)
        } finally {
            request.cancelAndJoin()
        }
    }

    @Test fun deferredDoesNotRunReentrantlyUnderConsentDeliveryLock() = runBlocking {
        guard.configure(16)
        val request = guard.withLocal {
            async(Dispatchers.Unconfined) {
                guard.prepare(local = false)
                assertNull(guard.confirmation.value)
                assertDeferredUnavailable()
            }
        }
        try {
            val id = withTimeout(1_000) { guard.confirmation.filterNotNull().first() }
            guard.respond(id, true)
            withTimeout(1_000) { request.await() }
            assertEquals(Unit, guard.tryWithDeferredExclusive { Unit })
        } finally {
            request.cancelAndJoin()
        }
    }

    @Test fun deferredRejectsGuardedWorkWithoutPromptAtEveryRamTier() = runBlocking {
        for (ramGb in listOf(12, 16, 24)) {
            guard.configure(ramGb)
            assertEquals(Unit, guard.tryWithDeferredExclusive {
                assertGuardedWorkRejectedWithoutPrompt()
            })
        }
    }

    @Test fun deferredReleasesOnThrow() = runBlocking {
        val failure = UnsupportedOperationException("synthetic failure")
        assertSame(failure, assertFailsWith<UnsupportedOperationException> {
            guard.tryWithDeferredExclusive<Unit> { throw failure }
        })
        assertEquals(Unit, guard.tryWithDeferredExclusive { Unit })
    }

    @Test fun deferredReleasesOnCooperativeCancellation() = runBlocking {
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            guard.tryWithDeferredExclusive { awaitCancellation() }
        }
        try {
            assertDeferredUnavailable()
        } finally {
            owner.cancelAndJoin()
        }
        assertEquals(Unit, guard.tryWithDeferredExclusive { Unit })
    }

    @Test fun cancelledDeferredOwnerKeepsLeaseUntilNoncancellableWorkExits() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            guard.tryWithDeferredExclusive {
                withContext(NonCancellable) { finish.await() }
            }
        }
        try {
            owner.cancel()
            assertFalse(owner.isCompleted)
            guard.endMeeting() // An ordinary meeting cleanup must not release this lease.
            withTimeout(5_000) {
                async(Dispatchers.Default) {
                    assertDeferredUnavailable()
                    assertGuardedWorkRejectedWithoutPrompt()
                }.await()
            }
        } finally {
            finish.complete(Unit)
            owner.cancelAndJoin()
        }
        assertEquals(Unit, guard.tryWithDeferredExclusive {
            guard.endMeeting()
            assertDeferredUnavailable()
        })
    }

    private suspend fun assertDeferredUnavailable() {
        assertNull(guard.tryWithDeferredExclusive { throw AssertionError("deferred work ran while busy") })
    }

    private suspend fun assertGuardedWorkRejectedWithoutPrompt() {
        withTimeout(1_000) {
            assertFailsWith<IllegalStateException> { guard.prepare(local = true) }
            assertFailsWith<IllegalStateException> { guard.prepare(local = false) }
            assertFailsWith<IllegalStateException> { guard.acquireLocal() }
            assertFailsWith<IllegalStateException> { guard.withLocal { throw AssertionError("local work ran") } }
            assertFailsWith<IllegalStateException> { guard.beginMeeting() }
            assertFailsWith<IllegalStateException> { guard.maintainModels { throw AssertionError("maintenance ran") } }
            assertFalse(guard.meetingActive)
            assertNull(guard.confirmation.value)
        }
    }
}
