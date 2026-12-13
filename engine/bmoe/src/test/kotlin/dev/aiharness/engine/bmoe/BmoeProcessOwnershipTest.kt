package dev.aiharness.engine.bmoe

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import org.junit.Test

class BmoeProcessOwnershipTest {
    @Test fun `deferred lease excludes both manager lifecycle operations until released`() = runBlocking {
        val ownership = BmoeProcessOwnership()
        val first = assertNotNull(ownership.tryReserveAbsence())
        val child = FakeProcess()
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            ownership.withLifecycle { ownership.startChild { child } }
        }
        val stop = async(start = CoroutineStart.UNDISPATCHED) {
            ownership.withLifecycle { ownership.stopChild { assertSame(child, it); child.exited = true } }
        }
        try {
            assertNull(ownership.tryReserveAbsence())
            assertFalse(start.isCompleted)
            assertFalse(stop.isCompleted)
        } finally {
            withContext(Dispatchers.Default) { first.close() }
        }
        withTimeout(5_000) { assertSame(child, start.await()); stop.await() }
        assertNotNull(ownership.tryReserveAbsence()).use {
            first.close() // A duplicate stale close cannot unlock a different owner.
            assertNull(ownership.tryReserveAbsence())
        }
        assertNotNull(ownership.tryReserveAbsence()).close()
    }

    @Test fun `startup before publishing a process and idle loaded child both decline`() = runBlocking {
        val ownership = BmoeProcessOwnership()
        val resumeStart = CompletableDeferred<Unit>()
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            ownership.withLifecycle {
                resumeStart.await()
                ownership.startChild { FakeProcess() }
            }
        }
        try { assertNull(ownership.tryReserveAbsence()) }
        finally { resumeStart.complete(Unit) }
        withTimeout(5_000) { start.await() }
        assertNull(ownership.tryReserveAbsence())
    }

    @Test fun `replacement is blocked until detached child exit can be proven`() = runBlocking {
        val ownership = BmoeProcessOwnership()
        val first = FakeProcess()
        val second = FakeProcess()
        ownership.withLifecycle { ownership.startChild { first } }
        ownership.withLifecycle {
            ownership.stopChild {
                assertNull(ownership.current)
                assertNull(ownership.tryReserveAbsence()) // Detached, but still in stop cleanup.
            }
            assertFailsWith<IllegalStateException> { ownership.startChild { fail("Old child has not exited") } }
        }
        assertNull(ownership.tryReserveAbsence())
        first.exited = true
        first.proofUnavailable = true
        ownership.withLifecycle {
            assertFailsWith<IllegalStateException> { ownership.startChild { fail("No exit proof") } }
        }
        assertNull(ownership.tryReserveAbsence())
        first.proofUnavailable = false
        ownership.withLifecycle {
            assertSame(second, ownership.startChild { second })
            assertFailsWith<IOException> { ownership.stopChild { throw IOException("synthetic stop failure") } }
        }
        assertNull(ownership.tryReserveAbsence())
        second.exited = true
        assertNotNull(ownership.tryReserveAbsence()).close()
    }

    @Test fun `failed spawn without a usable process handle fails closed`() = runBlocking {
        val ownership = BmoeProcessOwnership()
        ownership.withLifecycle {
            assertFailsWith<IOException> { ownership.startChild { throw IOException("synthetic launch failure") } }
        }
        assertNull(ownership.tryReserveAbsence())
        ownership.withLifecycle {
            ownership.stopChild { fail("No process handle") }
            assertFailsWith<IllegalStateException> { ownership.startChild { fail("Unknown prior launch") } }
        }
        assertNull(ownership.tryReserveAbsence())
    }

    private class FakeProcess : Process() {
        var exited = false
        var proofUnavailable = false
        override fun exitValue(): Int {
            if (proofUnavailable) throw SecurityException("synthetic exit proof unavailable")
            if (!exited) throw IllegalThreadStateException("synthetic child still running")
            return 0
        }
        override fun waitFor(): Int = fail("Must not wait for exit")
        override fun destroy(): Unit = fail("Must not destroy a process on admission")
        override fun getOutputStream(): java.io.OutputStream = fail("No real streams")
        override fun getInputStream(): java.io.InputStream = fail("No real streams")
        override fun getErrorStream(): java.io.InputStream = fail("No real streams")
    }
}
