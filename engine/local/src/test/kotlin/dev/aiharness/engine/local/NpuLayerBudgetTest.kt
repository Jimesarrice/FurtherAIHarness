package dev.aiharness.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** NPU 层预算（B18c-2）：真机 35B n=14 稳定、n=15 崩塌，预留 2GiB 后应给出 ≤14。 */
class NpuLayerBudgetTest {

    private val gib = 1024L * 1024 * 1024
    private val model35b = 19_779_278_976L
    private val model4b = 2_707_514_144L

    @Test
    fun thirtyFiveB_on8GiB_available_capsAtThirteen() {
        val layers = NpuLayerBudget.compute(availableBytes = 8 * gib, modelBytes = model35b)
        assertEquals(13, layers)
        assertTrue(layers in 1..14)
    }

    @Test
    fun thirtyFiveB_budget_neverReturnsFullOffloadWhenMemoryKnown() {
        // 有内存快照时不允许回到 99 层（99 = 尝试全量 offload，19.78GB 必然放不下）。
        val layers = NpuLayerBudget.compute(availableBytes = 14 * gib, modelBytes = model35b)
        assertTrue(layers in 1 until BackendSelector.NPU_GPU_LAYERS)
    }

    @Test
    fun smallModel_on6GiB_allowsFullOffload() {
        val layers = NpuLayerBudget.compute(availableBytes = 6 * gib, modelBytes = model4b)
        // 4B 只有 ~33 层；预算高于层数即等价于全 offload。
        assertTrue(layers >= 33)
    }

    @Test
    fun lowMemory_orUnknown_returnsZero() {
        assertEquals(0, NpuLayerBudget.compute(1 * gib, model35b))
        assertEquals(0, NpuLayerBudget.compute(0, model35b))
        assertEquals(0, NpuLayerBudget.compute(8 * gib, 0))
        assertEquals(0, NpuLayerBudget.compute(NpuLayerBudget.HOST_RESERVE_BYTES, model35b))
    }

    @Test
    fun perLayerBytes_roundsUp() {
        assertEquals(1L, NpuLayerBudget.perLayerBytes(1L))
        assertEquals(2L, NpuLayerBudget.perLayerBytes(41L))
        assertEquals(0L, NpuLayerBudget.perLayerBytes(0L))
    }
}
