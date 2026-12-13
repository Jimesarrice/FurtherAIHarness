package dev.aiharness.engine.local.moe

/**
 * 用户/上层可配置的 MoE 运行参数（规划器的输入）。
 *
 * 与引擎的对应关系：
 * - [expertsDir] + [slotBank] → llama_model_params.moe_experts_path / moe_slot_bank
 *   （fork 独有，两字段必须同时设置；expertsDir=null 即稠密/全驻留路径）；
 * - [cacheWindowC] → LLAMA_MOE_DECODE_WINDOW（null=按设备默认+预算闸自动决定）；
 * - [prefetchDepth] → LLAMA_MOE_LOOKAHEAD_PREFETCH[=1] + _DEPTH，
 *   运行时也可 llama_set_moe_lookahead_prefetch_depth()；
 * - [prewarmLevel]/[prewarmTableId] → LLAMA_MOE_PREWARM（+表文件），
 *   空闲时 llama_moe_prewarm_experts()；
 * - [parkWindow] → LLAMA_MOE_PARK_WINDOW（false 时设 0 禁用生成后释放）；
 * - [ioThreads] → LLAMA_MOE_IO_THREADS；
 * - [dsparkDraftPath] → 草稿 GGUF（v0 仅预留：DSpark 装载走后续批次的
 *   llama-cli 同款 spec 接口，本框架先保证预算与 env 正确）。
 */
data class MoeConfig(
    /** experts/ 目录绝对路径（含 manifest.json + layer_*.bin）；null = 非 MoE-SSD。 */
    val expertsDir: String? = null,
    /** 每层常驻槽位；须为步进整数倍且 ∈ [min, max]。 */
    val slotBank: Int = 256,
    /** 每层 decode 缓存窗口 c；null = 自动（设备默认 + 预算闸），0 = 显式关窗口。 */
    val cacheWindowC: Int? = null,
    /** LES 预读深度 0..16；0 = 关预读（窗口只有缓存区）。 */
    val prefetchDepth: Int = 8,
    /** 预热档位（每层条数）；0 = 关。会被夹到 ≤ 生效 c 的最大合法档。 */
    val prewarmLevel: Int = 32,
    /** 预热表 id（见 MoeModelProfile.prewarmTableId 注释）。 */
    val prewarmTableId: Int = 1,
    /** 专家 I/O 线程数（引擎默认 4，范围 1..64）。 */
    val ioThreads: Int = 4,
    /** 生成结束后释放窗口缓冲（引擎默认开；设 false → LLAMA_MOE_PARK_WINDOW=0）。 */
    val parkWindow: Boolean = true,
    /** 主文件 mmap（官方 demo 默认开；no-mmap 预算要多扣 1600 MiB）。 */
    val useMmap: Boolean = true,
    /** 运行时 top-k；0 = 用模型元数据（V4.7 = 8）。本项目不开放降 K（非无损）。 */
    val nExpertUsed: Int = 0,
    /** DSpark 草稿 GGUF 绝对路径；null = 不启用投机。 */
    val dsparkDraftPath: String? = null,
    /** DSpark 每轮草稿数请求值（会被窗口容量夹紧）。 */
    val specDraftNMax: Int = 4,
) {
    val isMoeSsd: Boolean get() = expertsDir != null
    val dsparkRequested: Boolean get() = dsparkDraftPath != null && specDraftNMax > 0
}