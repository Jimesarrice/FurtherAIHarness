package dev.aiharness.device

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoarseLocationTest {
    @Test fun disabledDoesNotQueryProviders() = runTest {
        assertEquals(CoarseLocation.Unavailable.DISABLED,
            coarseLocation({ false }, { error("Provider must not be queried") }) { error("Must not request a fix") })
    }

    @Test fun missingProviderDoesNotRequestFix() = runTest {
        assertEquals(CoarseLocation.Unavailable.NO_PROVIDER,
            coarseLocation({ true }, { null }) { error("Must not request a fix") })
    }

    @Test fun nullFixIsNotATimeout() = runTest {
        assertEquals(CoarseLocation.Unavailable.NO_FIX, coarseLocation({ true }, { "network" }) { null })
    }

    @Test fun timeoutCancelsOutstandingRequest() = runTest {
        var cancelled = false
        val result = coarseLocation({ true }, { "network" }, timeoutMs = 100) {
            try { awaitCancellation() } finally { cancelled = true }
        }
        assertEquals(CoarseLocation.Unavailable.TIMEOUT, result)
        assertTrue(cancelled)
    }
}
