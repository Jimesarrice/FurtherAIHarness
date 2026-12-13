package dev.aiharness.engine.local.moe

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 模型架构常量的两个派生函数：n_ubatch 夹紧与 DSpark 有效草稿数。
 * 依据 iOS maxUbatch(forSlotBank:) 与 effectiveSpecDraftNMax(windowSlots:)。
 */
class MoeModelProfileTest {

    private val p = MoeModelProfile.MINICPM_V_4_7_35B_A3B

    @Test
    fun constantsMatchFirstHandSources() {
        assertEquals(40, p.moeLayers)
        assertEquals(20_480L, p.kvBytesPerToken)
        assertEquals(40, p.baselineKvMiB)
        assertEquals(2400, p.baseReserveMiB)
        assertEquals(600, p.dsparkReserveMiB)
        assertEquals(1600, p.noMmapReserveMiB)
        assertEquals(8, p.expertUsed)
        assertEquals(256, p.slotBankDefault)
        assertEquals(256, p.slotBankMax)
        assertEquals(8, p.slotBankStep)
        assertEquals(8, p.cacheWindowStep)
        assertEquals(8, p.cacheWindowMinEnabled)
        assertEquals(8, p.prefetchDepthDefault)
        assertEquals(16, p.prefetchDepthMax)
        assertEquals(listOf(8, 16, 32, 48, 64, 96), p.prewarmLevels)
        assertEquals(32, p.prewarmLevelDefault)
        assertEquals(1, p.prewarmTableId)
        assertEquals(4096, p.defaultNCtx)
        assertEquals(1024, p.defaultNUbatch)
        assertEquals(4, p.specDraftNMaxDefault)
        assertEquals(16, p.specDraftNMaxLimit)
    }

    @Test
    fun maxUbatch_fullBank() {
        assertEquals(1024, p.maxUbatch(256))
        assertEquals(1024, p.maxUbatch(512))
    }

    @Test
    fun maxUbatch_smallBank() {
        // bank < slotBankMax(256) 时按 bank/8 夹，下限 1。
        assertEquals(31, p.maxUbatch(255))
        assertEquals(16, p.maxUbatch(128))
        assertEquals(8, p.maxUbatch(64))
        assertEquals(1, p.maxUbatch(8))
        assertEquals(1, p.maxUbatch(4))
        assertEquals(1, p.maxUbatch(0))
    }

    @Test
    fun specDraft_windowTooSmall() {
        // 每层 slot < 2×expertUsed(16) → 装不下「草稿 + 验证」两行 → 关。
        assertEquals(0, p.effectiveSpecDraftNMax(0))
        assertEquals(0, p.effectiveSpecDraftNMax(8))
        assertEquals(0, p.effectiveSpecDraftNMax(15))
    }

    @Test
    fun specDraft_ladder() {
        // maxRows = slots/8，验证批占 n_max+1 行 → n_max ≤ maxRows-1
        assertEquals(1, p.effectiveSpecDraftNMax(16))
        assertEquals(2, p.effectiveSpecDraftNMax(24))
        assertEquals(3, p.effectiveSpecDraftNMax(32))
        assertEquals(4, p.effectiveSpecDraftNMax(40))
        assertEquals(4, p.effectiveSpecDraftNMax(48))
        assertEquals(4, p.effectiveSpecDraftNMax(56))  // c=48,K=8
        assertEquals(4, p.effectiveSpecDraftNMax(136)) // c=128,K=8
    }

    @Test
    fun specDraft_requestedIsClamped() {
        assertEquals(6, p.effectiveSpecDraftNMax(56, requested = 16))
        assertEquals(2, p.effectiveSpecDraftNMax(56, requested = 2))
        assertEquals(0, p.effectiveSpecDraftNMax(56, requested = 0))
        assertEquals(0, p.effectiveSpecDraftNMax(56, requested = -3))
    }

    @Test
    fun specDraft_c24_k8_isOff() {
        // 8GB 机默认 c=24、K=8 → 32 slot → maxRows=4 → n_max=3（不是请求的 4）
        assertEquals(3, p.effectiveSpecDraftNMax(24 + 8, requested = 4))
    }
}