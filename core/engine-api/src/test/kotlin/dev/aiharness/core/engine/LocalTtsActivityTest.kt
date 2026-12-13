package dev.aiharness.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTtsActivityTest {
    @Test
    fun `cancelling one request leaves the other active`() = runBlocking {
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        assertFalse(LocalTtsActivity.active.value)
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalTtsActivity.duringSynthesis { firstGate.await() }
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalTtsActivity.duringSynthesis { secondGate.await() }
        }
        try {
            assertTrue(LocalTtsActivity.active.value)
            first.cancelAndJoin()
            assertTrue(LocalTtsActivity.active.value)
            secondGate.complete(Unit)
            second.join()
            assertFalse(LocalTtsActivity.active.value)
        } finally {
            first.cancelAndJoin()
            second.cancelAndJoin()
        }
    }
}
