package dev.aiharness.core.engine

import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test

class RealtimeDictationFixtureDiagnosticTest {
    @Test
    fun `fixed script passes typed events and closes its original port exactly once`() = runBlocking {
        assertTrue(runRealtimeDictationFixtureDiagnostic())
    }

    @Test
    fun `cancellation does not become a diagnostic failure`() = runBlocking {
        var observed = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            assertFailsWith<CancellationException> { runRealtimeDictationFixtureDiagnostic() }
            observed = true
        }.join()
        assertTrue(observed)
    }
}
