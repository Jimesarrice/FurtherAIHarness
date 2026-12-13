package dev.aiharness.engine.bmoe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BmoePlannerTest {

    @Test
    fun `isMoeOnEdgeCandidate identifies retired 35b a3b files`() {
        assertTrue(BmoePlanner.isMoeOnEdgeCandidate("Qwen3.5-35B-A3B-UD-IQ4_NL.gguf"))
        assertTrue(BmoePlanner.isMoeOnEdgeCandidate("qwen36-35b-a3b-iq4nl.gguf"))
        assertFalse(BmoePlanner.isMoeOnEdgeCandidate("Qwen3.5-4B-Q4_K_M.gguf"))
        assertFalse(BmoePlanner.isMoeOnEdgeCandidate("Qwen3.5-9B-Q4_K_M.gguf"))
        assertFalse(BmoePlanner.isMoeOnEdgeCandidate("35b-a3b.txt"))
    }

    @Test
    fun `lan url only exists with an address and shares the fixed port`() {
        assertEquals("http://127.0.0.1:8766/v1", BmoePlanner.apiBaseUrl())
        assertEquals("http://192.168.1.2:8766/v1", BmoePlanner.lanBaseUrl("192.168.1.2"))
        assertNull(BmoePlanner.lanBaseUrl(null))
        assertNull(BmoePlanner.lanBaseUrl("  "))
        assertTrue(BmoePlanner.connectionHint("192.168.1.2").contains("192.168.1.2:8766"))
    }
}
