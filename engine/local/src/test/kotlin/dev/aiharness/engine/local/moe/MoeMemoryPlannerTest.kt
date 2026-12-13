package dev.aiharness.engine.local.moe

import dev.aiharness.engine.local.DeviceTier
import dev.aiharness.engine.local.TestResources
import dev.aiharness.engine.local.moe.MoeMemoryPlanner.DeviceMemorySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MoE 内存预算规划器 —— iOS MiniCPMModelConst.swift 预算算法的等价性验证。
 *
 * 期望值全部由**独立算式**先算出（scripts 之外的 node 复算，见交付报告），
 * 再写死在这里；bytesPerSlot 用实物 manifest 的 1,351,680 B。
 *
 * 关键口径：
 * - reserve = 2400 + max(0, round(nCtx×20KiB/MiB) − 40) + 600(DSpark) + 1600(no-mmap)
 * - headroom = available>0 ? min(available, ceiling−footprint) : max(0, ceiling−footprint)
 * - totalSlots = (headroom−reserve) / (bytesPerSlot×40)；c = totalSlots − K
 * - 预算闸不可用（≤0）时**退设备默认档**，不是原样放行
 * - windowMiB 覆盖 (c+K)，因为预读区也占内存
 */
class MoeMemoryPlannerTest {

    private val profile = MoeModelProfile.MINICPM_V_4_7_35B_A3B
    private val bytesPerSlot = 1_351_680L

    private fun snap(gib: Double, availGiB: Double = 0.0, footGiB: Double = 0.0) =
        DeviceMemorySnapshot(
            physicalBytes = TestResources.gib(gib),
            availableBytes = TestResources.gib(availGiB),
            footprintBytes = TestResources.gib(footGiB),
        )

    private fun moe(
        c: Int? = null,
        depth: Int = 8,
        prewarm: Int = 32,
        bank: Int = 256,
        mmap: Boolean = true,
        dspark: Boolean = false,
        nMax: Int = 4,
        ioThreads: Int = 4,
    ) = MoeConfig(
        expertsDir = "/data/models/MiniCPMV47/experts",
        slotBank = bank,
        cacheWindowC = c,
        prefetchDepth = depth,
        prewarmLevel = prewarm,
        useMmap = mmap,
        dsparkDraftPath = if (dspark) "/data/models/MiniCPMV47/MiniCPMV47-DSpark-Q8_0.gguf" else null,
        specDraftNMax = nMax,
        ioThreads = ioThreads,
    )

    private fun plan(
        s: DeviceMemorySnapshot,
        cfg: MoeConfig = moe(),
        nCtx: Int = 4096,
        bpe: Long = bytesPerSlot,
    ) = MoeMemoryPlanner.plan(s, profile, bpe, nCtx, cfg)

    // ── reserve ────────────────────────────────────────────────────────────

    @Test
    fun reserve_baseline() {
        // 4096 × 20KiB = 80 MiB，基线已含 40 → 额外 40。
        assertEquals(2440, MoeMemoryPlanner.reserveMiB(profile, 4096, dspark = false, useMmap = true))
        assertEquals(2400, MoeMemoryPlanner.reserveMiB(profile, 2048, dspark = false, useMmap = true))
        // 小于基线不产生负数
        assertEquals(2400, MoeMemoryPlanner.reserveMiB(profile, 1024, dspark = false, useMmap = true))
        assertEquals(2520, MoeMemoryPlanner.reserveMiB(profile, 8192, dspark = false, useMmap = true))
        assertEquals(2680, MoeMemoryPlanner.reserveMiB(profile, 16384, dspark = false, useMmap = true))
    }

    @Test
    fun reserve_dsparkAndNoMmap() {
        assertEquals(3040, MoeMemoryPlanner.reserveMiB(profile, 4096, dspark = true, useMmap = true))
        assertEquals(4040, MoeMemoryPlanner.reserveMiB(profile, 4096, dspark = false, useMmap = false))
        assertEquals(4640, MoeMemoryPlanner.reserveMiB(profile, 4096, dspark = true, useMmap = false))
        assertEquals(3000, MoeMemoryPlanner.reserveMiB(profile, 2048, dspark = true, useMmap = true))
        assertEquals(4600, MoeMemoryPlanner.reserveMiB(profile, 1024, dspark = true, useMmap = false))
    }

    // ── clamp ──────────────────────────────────────────────────────────────

    @Test
    fun clampSlotBank_stepAndRange() {
        assertEquals(256, MoeMemoryPlanner.clampSlotBank(256, profile))
        assertEquals(248, MoeMemoryPlanner.clampSlotBank(250, profile))
        assertEquals(8, MoeMemoryPlanner.clampSlotBank(8, profile))
        assertEquals(8, MoeMemoryPlanner.clampSlotBank(4, profile))
        assertEquals(8, MoeMemoryPlanner.clampSlotBank(0, profile))
        assertEquals(8, MoeMemoryPlanner.clampSlotBank(-5, profile))
        assertEquals(256, MoeMemoryPlanner.clampSlotBank(1000, profile))
    }

    @Test
    fun clampCacheWindowC_flagship() {
        val p = TestResources.gib(15.14)
        assertEquals(0, MoeMemoryPlanner.clampCacheWindowC(0, p, profile))
        assertEquals(0, MoeMemoryPlanner.clampCacheWindowC(1, p, profile))
        assertEquals(0, MoeMemoryPlanner.clampCacheWindowC(3, p, profile))
        assertEquals(0, MoeMemoryPlanner.clampCacheWindowC(-5, p, profile))
        assertEquals(8, MoeMemoryPlanner.clampCacheWindowC(4, p, profile))
        assertEquals(8, MoeMemoryPlanner.clampCacheWindowC(7, p, profile))
        assertEquals(8, MoeMemoryPlanner.clampCacheWindowC(9, p, profile))
        assertEquals(16, MoeMemoryPlanner.clampCacheWindowC(16, p, profile))
        assertEquals(128, MoeMemoryPlanner.clampCacheWindowC(128, p, profile))
        assertEquals(144, MoeMemoryPlanner.clampCacheWindowC(144, p, profile))
        assertEquals(144, MoeMemoryPlanner.clampCacheWindowC(145, p, profile))
        assertEquals(144, MoeMemoryPlanner.clampCacheWindowC(1000, p, profile))
    }

    @Test
    fun clampCacheWindowC_smallDevice() {
        val p = TestResources.gib(7.45)
        assertEquals(0, MoeMemoryPlanner.clampCacheWindowC(0, p, profile))
        assertEquals(8, MoeMemoryPlanner.clampCacheWindowC(4, p, profile))
        assertEquals(24, MoeMemoryPlanner.clampCacheWindowC(24, p, profile))
        assertEquals(32, MoeMemoryPlanner.clampCacheWindowC(32, p, profile))
        assertEquals(32, MoeMemoryPlanner.clampCacheWindowC(40, p, profile))
        assertEquals(32, MoeMemoryPlanner.clampCacheWindowC(48, p, profile))
        assertEquals(32, MoeMemoryPlanner.clampCacheWindowC(100, p, profile))
    }

    @Test
    fun clampPrewarmLevel_ladder() {
        assertEquals(32, MoeMemoryPlanner.clampPrewarmLevel(32, 48, profile))
        assertEquals(48, MoeMemoryPlanner.clampPrewarmLevel(96, 48, profile))
        assertEquals(16, MoeMemoryPlanner.clampPrewarmLevel(32, 24, profile))
        assertEquals(8, MoeMemoryPlanner.clampPrewarmLevel(8, 8, profile))
        assertEquals(64, MoeMemoryPlanner.clampPrewarmLevel(60, 64, profile))
        assertEquals(0, MoeMemoryPlanner.clampPrewarmLevel(0, 48, profile))
        assertEquals(0, MoeMemoryPlanner.clampPrewarmLevel(32, 0, profile))
        assertEquals(0, MoeMemoryPlanner.clampPrewarmLevel(32, 4, profile))
        assertEquals(0, MoeMemoryPlanner.clampPrewarmLevel(-1, 48, profile))
    }

    // ── 预算闸 ─────────────────────────────────────────────────────────────

    @Test
    fun budget_16gb() {
        // ceiling 11GiB − reserve 2440MiB = 8824MiB → 171 slot → 减 K=8 → 163
        assertEquals(163, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe()))
    }

    @Test
    fun budget_12gb_and_8gb() {
        // 6GiB − 2440MiB = 3704MiB → 71 → 63
        assertEquals(63, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(11.5), profile, bytesPerSlot, 4096, moe()))
        // 5GiB − 2440MiB = 2680MiB → 51 → 43
        assertEquals(43, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(7.45), profile, bytesPerSlot, 4096, moe()))
        assertEquals(43, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(5.5), profile, bytesPerSlot, 4096, moe()))
    }

    @Test
    fun budget_unavailableWhenFootprintEatsCeiling() {
        assertEquals(
            0,
            MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14, footGiB = 11.0), profile, bytesPerSlot, 4096, moe()),
        )
    }

    @Test
    fun budget_unavailableWhenProbeSaysTooLittleFree() {
        // available=2GiB < reserve 2440MiB → 闸不可用
        assertEquals(
            0,
            MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14, availGiB = 2.0), profile, bytesPerSlot, 4096, moe()),
        )
    }

    @Test
    fun budget_probeCapsHeadroom() {
        // available=6GiB 比 ceiling−footprint(11GiB) 小 → 用 6GiB → 71 slot → 63
        assertEquals(
            63,
            MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14, availGiB = 6.0), profile, bytesPerSlot, 4096, moe()),
        )
    }

    @Test
    fun budget_dsparkAndNoMmapShrinkSlots() {
        assertEquals(151, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe(dspark = true)))
        assertEquals(132, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe(mmap = false)))
        assertEquals(158, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 16384, moe()))
    }

    @Test
    fun budget_zeroBytesPerSlotIsUnavailable() {
        assertEquals(0, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, 0L, 4096, moe()))
        assertEquals(0, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, -1L, 4096, moe()))
    }

    @Test
    fun budget_prefetchDepthIsSubtracted() {
        assertEquals(171, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe(depth = 0)))
        assertEquals(155, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe(depth = 16)))
        // 越界深度先夹到 [0,16]
        assertEquals(155, MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe(depth = 99)))
    }

    // ── 完整规划 ───────────────────────────────────────────────────────────

    @Test
    fun plan_16gb_auto() {
        val p = plan(snap(15.14))
        assertEquals(256, p.slotBank)
        assertEquals(128, p.cacheWindowC)
        assertEquals(8, p.prefetchDepth)
        assertEquals(136, p.windowSlots)
        assertEquals(32, p.prewarmLevel)
        assertEquals(1, p.prewarmTableId)
        assertEquals(0, p.specDraftNMax)
        assertEquals(1024, p.nUbatch)
        assertEquals(2440, p.reserveMiB)
        assertEquals(8824L, p.budgetMiB)
        assertEquals(7012L, p.windowMiB) // (128+8)×40×1351680 = 7012.5 MiB
        assertTrue(p.windowEnabled)
        assertTrue(p.notes.isEmpty())
    }

    @Test
    fun plan_12gb_auto() {
        val p = plan(snap(11.5))
        assertEquals(48, p.cacheWindowC)
        assertEquals(56, p.windowSlots)
        assertEquals(2887L, p.windowMiB)
        assertEquals(3704L, p.budgetMiB)
        assertEquals(32, p.prewarmLevel)
    }

    @Test
    fun plan_8gb_auto() {
        val p = plan(snap(7.45))
        assertEquals(24, p.cacheWindowC)
        assertEquals(32, p.windowSlots)
        assertEquals(1650L, p.windowMiB)
        assertEquals(2680L, p.budgetMiB)
        // 预热 32 > c=24 → 夹到 16，并留下说明
        assertEquals(16, p.prewarmLevel)
        assertTrue(p.notes.any { it.contains("预热档") })
    }

    @Test
    fun plan_6gb_auto() {
        val p = plan(snap(5.5))
        assertEquals(8, p.cacheWindowC)
        assertEquals(16, p.windowSlots)
        assertEquals(825L, p.windowMiB)
        assertEquals(8, p.prewarmLevel)
    }

    @Test
    fun plan_explicitOff() {
        val p = plan(snap(15.14), moe(c = 0))
        assertEquals(0, p.cacheWindowC)
        assertFalse(p.windowEnabled)
        assertEquals(0, p.windowSlots)
        assertEquals(0L, p.windowMiB)
        assertEquals(0, p.prewarmLevel)
        assertEquals(0, p.specDraftNMax)
        assertTrue(p.notes.any { it.contains("显式关闭") })
    }

    @Test
    fun plan_explicitSmallValueRoundsToZero() {
        assertEquals(0, plan(snap(15.14), moe(c = 3)).cacheWindowC)
        assertEquals(8, plan(snap(15.14), moe(c = 4)).cacheWindowC)
    }

    @Test
    fun plan_requestAboveDeviceMaxIsClamped() {
        val p = plan(snap(7.45), moe(c = 200))
        assertEquals(32, p.cacheWindowC)
        assertEquals(2062L, p.windowMiB)
    }

    @Test
    fun plan_budgetClampsRequest() {
        // available=6GiB → 预算只允许 63 slot → min(128,63)=63 → 按 8 取整 = 56
        val p = plan(snap(15.14, availGiB = 6.0))
        assertEquals(56, p.cacheWindowC)
        assertEquals(3300L, p.windowMiB)
        assertEquals(3704L, p.budgetMiB)
        assertTrue(p.notes.any { it.contains("超出预算") })
        // 预热 32 ≤ 56 → 保持
        assertEquals(32, p.prewarmLevel)
    }

    @Test
    fun plan_gateUnavailableFallsBackToDeviceDefault() {
        // 足迹吃满 ceiling：闸不可用 → 请求 144 退到设备默认 128（不是原样放行）
        val p = plan(snap(15.14, footGiB = 11.0), moe(c = 144))
        assertEquals(128, p.cacheWindowC)
        assertEquals(-2440L, p.budgetMiB)
        assertTrue(p.notes.any { it.contains("预算闸不可用") })
    }

    @Test
    fun plan_gateUnavailableWithLowProbeStillUsesDeviceDefault() {
        // 已知保守行为（与 iOS 一致）：探针说只剩 2GiB 时闸失效，
        // 退设备默认档而不是压到探针值。真机 OOM 风险由上层「小内存降级」提示兜。
        val p = plan(snap(15.14, availGiB = 2.0))
        assertEquals(128, p.cacheWindowC)
        assertTrue(p.notes.any { it.contains("预算闸不可用") })
    }

    @Test
    fun plan_windowMiB_matchesHandComputed() {
        // 纯缓存区（K=0）口径：c=48 → 2475 MiB；c=128 → 6600 MiB
        assertEquals(2475L, plan(snap(15.14), moe(c = 48, depth = 0)).windowMiB)
        assertEquals(6600L, plan(snap(15.14), moe(c = 128, depth = 0)).windowMiB)
        // 含预读区：+8 slot → +412.5 MiB
        assertEquals(2887L, plan(snap(15.14), moe(c = 48, depth = 8)).windowMiB)
        assertEquals(7012L, plan(snap(15.14), moe(c = 128, depth = 8)).windowMiB)
    }

    @Test
    fun plan_smallBankShrinksUbatch() {
        val p = plan(snap(15.14), moe(bank = 64))
        assertEquals(64, p.slotBank)
        assertEquals(8, p.nUbatch)
    }

    @Test
    fun plan_prefetchDepthClamped() {
        assertEquals(16, plan(snap(15.14), moe(depth = 99)).prefetchDepth)
        assertEquals(0, plan(snap(15.14), moe(depth = -3)).prefetchDepth)
        val off = plan(snap(15.14), moe(c = 48, depth = 0))
        assertEquals(48, off.windowSlots)
        assertEquals(2475L, off.windowMiB)
    }

    @Test
    fun plan_dsparkEffectiveNMax() {
        val big = plan(snap(15.14), moe(dspark = true))
        assertEquals(4, big.specDraftNMax)
        assertEquals(3040, big.reserveMiB)
        assertEquals(8224L, big.budgetMiB)

        // 8GB：c=24,K=8 → 32 slot → maxRows=4 → n_max=3
        val small = plan(snap(7.45), moe(dspark = true))
        assertEquals(3, small.specDraftNMax)
        assertTrue(small.notes.any { it.contains("DSpark") })

        // 窗口关 → 投机也关
        assertEquals(0, plan(snap(15.14), moe(c = 0, dspark = true)).specDraftNMax)
        // 请求 16 但窗口只够 6
        assertEquals(6, plan(snap(15.14), moe(c = 48, dspark = true, nMax = 16)).specDraftNMax)
    }

    @Test
    fun plan_densePathIsAllOff() {
        val cfg = MoeConfig(expertsDir = null, cacheWindowC = 128, prewarmLevel = 32, dsparkDraftPath = "/x.gguf")
        val p = plan(snap(15.14), cfg)
        assertEquals(0, p.cacheWindowC)
        assertEquals(0, p.prewarmLevel)
        assertEquals(0, p.specDraftNMax)
        assertEquals(0L, p.windowMiB)
        assertEquals(256, p.slotBank)
        assertEquals(1024, p.nUbatch)
        assertTrue(p.notes.isEmpty())
    }

    @Test
    fun plan_missingBytesPerSlotDisablesWindow() {
        val p = plan(snap(15.14), bpe = 0L)
        assertEquals(0, p.cacheWindowC)
        assertEquals(0L, p.windowMiB)
        assertTrue(p.notes.any { it.contains("bytesPerSlot") })
    }

    @Test
    fun plan_usesManifestBytesPerSlotNotHardcoded() {
        // 同一档位下，slot 字节数翻倍 → 预算允许的 slot 数减半。
        val normal = MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot, 4096, moe())
        val doubled = MoeMemoryPlanner.maxCacheSlotsFromBudget(snap(15.14), profile, bytesPerSlot * 2, 4096, moe())
        assertEquals(163, normal)
        assertEquals(77, doubled) // floor(171/2)=85 → 85-8=77
    }

    @Test
    fun plan_realManifestDrivesBudget() {
        // 端到端：实物 manifest → bytesPerSlot → 规划，不经过任何硬编码常量。
        val manifest = ExpertsManifest.parse(TestResources.readFixture("experts-manifest.json"))
        assertEquals(emptyList<String>(), manifest.validate())
        val p = MoeMemoryPlanner.plan(
            snap(15.14), profile, manifest.bytesPerSlot(), 4096,
            moe(c = null, prewarm = 32),
        )
        assertEquals(128, p.cacheWindowC)
        assertEquals(7012L, p.windowMiB)
        assertEquals(profile.moeLayers, manifest.moeLayerCount())
    }

    @Test
    fun plan_reserveIsReportedEvenWhenDense() {
        val p = plan(snap(15.14), MoeConfig(expertsDir = null), nCtx = 8192)
        assertEquals(2520, p.reserveMiB)
    }

    @Test
    fun plan_windowFitsInsideHeadroom() {
        // 不变量：任何生效计划的窗口占用都不得超过 headroom−reserve（闸可用时）。
        for (g in listOf(15.14, 11.5, 7.45, 5.5)) {
            for (req in listOf<Int?>(null, 8, 24, 48, 96, 144, 200)) {
                val s = snap(g)
                val p = plan(s, moe(c = req))
                if (p.budgetMiB > 0 && p.windowEnabled) {
                    assertTrue(
                        "window ${p.windowMiB}MiB <= budget ${p.budgetMiB}MiB @ $g GiB req=$req",
                        p.windowMiB <= p.budgetMiB,
                    )
                }
                assertTrue(p.cacheWindowC <= DeviceTier.maxCacheWindowC(s.physicalBytes))
                assertTrue(p.prewarmLevel <= p.cacheWindowC || p.prewarmLevel == 0)
            }
        }
    }
}