package dev.aiharness.engine.local.moe

/**
 * 单个 MoE 模型的架构常量与预算参数。
 *
 * 数值全部来自一手来源（09 分册 §4.3 / §5.2）：
 * - iOS MiniCPMModelConst.swift（reserve 分解、默认档、夹紧规则）；
 * - llama.cpp-omni 头文件与 llama-moe-slot.cpp（env 语义、引擎上限）。
 *
 * 换模型/换量化时新建 profile，而不是改这里的默认值。
 */
data class MoeModelProfile(
    /** MoE 层数（manifest 实测为准，这里是预算兜底值）。 */
    val moeLayers: Int,
    /** 每 token KV 字节数。V4.7 只有 10 层带 KV，实测 20 KiB/token。 */
    val kvBytesPerToken: Long,
    /** 基线 reserve 已含的 KV（MiB）：2k ctx × 20KiB = 40。 */
    val baselineKvMiB: Int,
    /** 窗口之外的常驻预留（MiB）：baseline+mmproj+compute+recurrent+KV/其它。 */
    val baseReserveMiB: Int,
    /** DSpark 开启时的额外预留（MiB）：草稿权重+KV+compute，实测 ~556 取 600。 */
    val dsparkReserveMiB: Int,
    /** no-mmap 时非专家权重驻留的额外预留（MiB）。 */
    val noMmapReserveMiB: Int,
    /** 每 token 每层激活专家数（top-k）。V4.7 = 8；p8d8 与训练一致，不开放降 K。 */
    val expertUsed: Int,
    /** 每层常驻槽位 bank 的默认/范围/步进（= expert_count）。 */
    val slotBankDefault: Int,
    val slotBankMin: Int,
    val slotBankMax: Int,
    val slotBankStep: Int,
    /** 缓存窗口 c 的步进与启用下限（一步至少要装下 top-k 个专家）。 */
    val cacheWindowStep: Int,
    val cacheWindowMinEnabled: Int,
    /** LES 预读深度默认与范围（0 = 关）。 */
    val prefetchDepthDefault: Int,
    val prefetchDepthMax: Int,
    /** 预热档位（每层条数）与默认；表不得超过当前 c。 */
    val prewarmLevels: List<Int>,
    val prewarmLevelDefault: Int,
    /** 预热表 id：0=加权表；1..4=K4-total；5..8=K4-bottleneck。iOS 现固定 1。 */
    val prewarmTableId: Int,
    /** 默认上下文。V4.7 带图多轮 2048 会顶穿，官方 demo 用 4096。 */
    val defaultNCtx: Int,
    /** bank 满配时的 n_ubatch；小 bank 按 bank/8 夹（iOS maxUbatch）。 */
    val defaultNUbatch: Int,
    /** DSpark 每轮草稿数请求值与上限（块宽 16）。 */
    val specDraftNMaxDefault: Int,
    val specDraftNMaxLimit: Int,
) {
    /** 小 bank 时的 ubatch 夹紧（iOS maxUbatch(forSlotBank:)）。 */
    fun maxUbatch(slotBank: Int): Int =
        if (slotBank >= slotBankMax) defaultNUbatch else maxOf(1, slotBank / 8)

    /**
     * DSpark 实际可用的 n_max（iOS effectiveSpecDraftNMax）：
     * 窗口每层可用 slot = c + K；window_max_rows = slots / expertUsed，
     * 验证批占 n_max + 1 行，装不下就降档，窗口 < 2×expertUsed 直接关。
     */
    fun effectiveSpecDraftNMax(windowSlots: Int, requested: Int = specDraftNMaxDefault): Int {
        if (requested <= 0) return 0
        val maxRows = maxOf(1, windowSlots / expertUsed)
        val maxNMax = maxOf(0, maxRows - 1)
        return minOf(requested, maxNMax)
    }

    companion object {
        /**
         * MiniCPM-V 4.7 35B-A3B（qwen35moe，256 专家 top-8，40 MoE 层）。
         * 常量与 iOS MiniCPMModelConst 的 V47 段逐条对应。
         */
        val MINICPM_V_4_7_35B_A3B = MoeModelProfile(
            moeLayers = 40,
            kvBytesPerToken = 20_480,
            baselineKvMiB = 40,
            baseReserveMiB = 2400,
            dsparkReserveMiB = 600,
            noMmapReserveMiB = 1600,
            expertUsed = 8,
            slotBankDefault = 256,
            slotBankMin = 8,
            slotBankMax = 256,
            slotBankStep = 8,
            cacheWindowStep = 8,
            cacheWindowMinEnabled = 8,
            prefetchDepthDefault = 8,
            prefetchDepthMax = 16,
            prewarmLevels = listOf(8, 16, 32, 48, 64, 96),
            prewarmLevelDefault = 32,
            prewarmTableId = 1,
            defaultNCtx = 4096,
            defaultNUbatch = 1024,
            specDraftNMaxDefault = 4,
            specDraftNMaxLimit = 16,
        )
    }
}