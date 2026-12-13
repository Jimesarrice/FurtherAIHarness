package dev.aiharness.engine.local

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceInferenceThreadPolicyTest {
    @Test
    fun `prime and performance cores can use different caps for decode and prefill`() {
        val capacities = List(6) { 762 } + List(2) { 1024 }
        assertEquals(DeviceInferenceThreads(4, 8), inferenceThreadsForTopology(8, capacities, 4, 8))
    }

    @Test
    fun `measured phone topology resolves to the benchmarked 6 threads for both phases`() {
        // Measured 8-core topology: six efficiency cores and two prime cores; six threads won pp512, pp2048 and tg128.
        val capacities = List(6) { 762 } + List(2) { 1024 }
        assertEquals(
            DeviceInferenceThreads(6, 6),
            inferenceThreadsForTopology(8, capacities, DECODE_THREAD_LIMIT, PREFILL_THREAD_LIMIT),
        )
    }

    @Test
    fun `efficiency cores do not count toward either phase`() {
        val capacities = List(4) { 500 } + List(3) { 800 } + 1024
        assertEquals(DeviceInferenceThreads(4, 4), inferenceThreadsForTopology(8, capacities, 6, 8))
    }

    @Test
    fun `threads do not exceed the processors available to the process`() {
        assertEquals(DeviceInferenceThreads(2, 2), inferenceThreadsForTopology(2, List(8) { 1024 }, 4, 8))
    }

    @Test
    fun `missing or incomplete topology uses the conservative fallback`() {
        assertEquals(DeviceInferenceThreads(4, 4), inferenceThreadsForTopology(8, emptyList(), 4, 8))
        assertEquals(DeviceInferenceThreads(3, 3), inferenceThreadsForTopology(3, listOf(1024), 4, 8))
        assertEquals(DeviceInferenceThreads(1, 1), inferenceThreadsForTopology(0, emptyList(), 4, 8))
    }
}
