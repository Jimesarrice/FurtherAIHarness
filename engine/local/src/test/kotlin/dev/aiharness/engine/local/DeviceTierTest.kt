package dev.aiharness.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备内存分档。阈值与 iOS MiniCPMModelConst.swift 逐条对应：
 * ceiling 13.5/9.5 → 11/6/5；默认 c 13.5/9.5/6.5 → 128/48/24/8；
 * 上限 13.5/9.5/6.5 → 144/80/32/16。
 *
 * 用「设备实际上报值」而不是标称整数：16GB iPad 报 15.14 GiB、8GB iPhone 报 7.45 GiB，
 * 安卓 ActivityManager.totalMem 同样偏低。
 */
class DeviceTierTest {

    @Test
    fun flagship_16gb() {
        val p = TestResources.gib(15.14)
        assertEquals(11, DeviceTier.ceilingGiB(p))
        assertEquals(128, DeviceTier.defaultCacheWindowC(p))
        assertEquals(144, DeviceTier.maxCacheWindowC(p))
        assertFalse(DeviceTier.isSmallMemoryDevice(p))
    }

    @Test
    fun mid_12gb() {
        val p = TestResources.gib(11.5)
        assertEquals(6, DeviceTier.ceilingGiB(p))
        assertEquals(48, DeviceTier.defaultCacheWindowC(p))
        assertEquals(80, DeviceTier.maxCacheWindowC(p))
        assertFalse(DeviceTier.isSmallMemoryDevice(p))
    }

    @Test
    fun small_8gb() {
        val p = TestResources.gib(7.45)
        assertEquals(5, DeviceTier.ceilingGiB(p))
        assertEquals(24, DeviceTier.defaultCacheWindowC(p))
        assertEquals(32, DeviceTier.maxCacheWindowC(p))
        assertTrue(DeviceTier.isSmallMemoryDevice(p))
    }

    @Test
    fun tiny_6gb() {
        val p = TestResources.gib(5.5)
        assertEquals(5, DeviceTier.ceilingGiB(p))
        assertEquals(8, DeviceTier.defaultCacheWindowC(p))
        assertEquals(16, DeviceTier.maxCacheWindowC(p))
        assertTrue(DeviceTier.isSmallMemoryDevice(p))
    }

    @Test
    fun thresholdBoundaries() {
        // 阈值是「≥」，边界值本身进高档。
        assertEquals(11, DeviceTier.ceilingGiB(TestResources.gib(13.5)))
        assertEquals(6, DeviceTier.ceilingGiB(TestResources.gib(9.5)))
        assertEquals(5, DeviceTier.ceilingGiB(TestResources.gib(9.4999)))
        assertEquals(128, DeviceTier.defaultCacheWindowC(TestResources.gib(13.5)))
        assertEquals(48, DeviceTier.defaultCacheWindowC(TestResources.gib(13.4999)))
        assertEquals(24, DeviceTier.defaultCacheWindowC(TestResources.gib(6.5)))
        assertEquals(8, DeviceTier.defaultCacheWindowC(TestResources.gib(6.4999)))
        assertEquals(144, DeviceTier.maxCacheWindowC(TestResources.gib(13.5)))
        assertEquals(80, DeviceTier.maxCacheWindowC(TestResources.gib(13.4999)))
        assertEquals(32, DeviceTier.maxCacheWindowC(TestResources.gib(6.5)))
        assertEquals(16, DeviceTier.maxCacheWindowC(TestResources.gib(6.4999)))
    }

    @Test
    fun zeroAndNegativeProbeFallsToLowestTier() {
        // 探针失败（0）不能崩，落最低档。
        assertEquals(5, DeviceTier.ceilingGiB(0L))
        assertEquals(8, DeviceTier.defaultCacheWindowC(0L))
        assertEquals(16, DeviceTier.maxCacheWindowC(0L))
        assertTrue(DeviceTier.isSmallMemoryDevice(0L))
    }

    @Test
    fun nominalIntegerRamWouldMisclassify() {
        // 反证：若用标称 8 GiB 当阈值，7.45 GiB 的真机会被误判到更低档。
        val real8gb = TestResources.gib(7.45)
        assertEquals(24, DeviceTier.defaultCacheWindowC(real8gb))
        assertTrue(real8gb < 8L * DeviceTier.BYTES_PER_GIB)
    }

    @Test
    fun defaultIsWellBelowDeviceMax() {
        // iOS 强调：默认档必须明显小于上限，否则崩溃回退永远逃不出崩溃值。
        for (g in listOf(15.14, 11.5, 7.45, 5.5)) {
            val p = TestResources.gib(g)
            assertTrue(
                "default < max @ $g GiB",
                DeviceTier.defaultCacheWindowC(p) < DeviceTier.maxCacheWindowC(p),
            )
        }
    }

    @Test
    fun unitConstants() {
        assertEquals(1_073_741_824L, DeviceTier.BYTES_PER_GIB)
        assertEquals(1_048_576L, DeviceTier.BYTES_PER_MIB)
        assertEquals(15.14, DeviceTier.physicalGiB(TestResources.gib(15.14)), 1e-9)
    }
}