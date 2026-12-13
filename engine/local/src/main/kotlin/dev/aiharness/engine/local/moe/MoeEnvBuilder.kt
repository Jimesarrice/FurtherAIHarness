package dev.aiharness.engine.local.moe

/**
 * LLAMA_MOE_* 环境变量装配（纯函数）。
 *
 * 语义逐条对过 llama.cpp-omni 源码（omni-moe-slot.cpp / llama-model.cpp）
 * 与 iOS 桥 MBMtmd.mm 的 apply_*_env：
 *
 * - DECODE_WINDOW：unset/空=关；"auto"=bank/层数；数值=每层缓存宽度 c
 *   （引擎夹到 [n_expert_used, 1024]）；"0"=关。必须在**模型加载前**设置：
 *   模型侧按它建张量布局。同进程重载时显式写 "0" 覆盖旧值（iOS 同做法）。
 * - LOOKAHEAD_PREFETCH / _DEPTH：开关 + 深度（0..16）。
 * - PREWARM：**表文件路径**（不是档位数字！）。引擎按行读：每行一层、
 *   逗号/空白分隔专家 id、# 注释。档位→文件的映射由 PrewarmTables 完成。
 *   关闭时必须 unset（空值约定）。
 * - IO_THREADS：1..64，引擎默认 4。
 * - PARK_WINDOW：unset=开（引擎默认）；"0"=禁用生成后窗口释放。
 * - WINDOW_MAX_ROWS：DSpark 验证批宽 = n_max+1；同样必须在加载前设置。
 *
 * 返回值约定：value 为空串 = 要求 JNI 侧 unsetenv 该键；
 * 非空 = setenv(key, value, overwrite=1)。
 * 稠密路径返回「全部清除」映射，保证同进程从 MoE 切回稠密时不残留旧 env。
 */
object MoeEnvBuilder {

    const val KEY_DECODE_WINDOW = "LLAMA_MOE_DECODE_WINDOW"
    const val KEY_LOOKAHEAD_PREFETCH = "LLAMA_MOE_LOOKAHEAD_PREFETCH"
    const val KEY_LOOKAHEAD_PREFETCH_DEPTH = "LLAMA_MOE_LOOKAHEAD_PREFETCH_DEPTH"
    const val KEY_PREWARM = "LLAMA_MOE_PREWARM"
    const val KEY_IO_THREADS = "LLAMA_MOE_IO_THREADS"
    const val KEY_PARK_WINDOW = "LLAMA_MOE_PARK_WINDOW"
    const val KEY_WINDOW_MAX_ROWS = "LLAMA_MOE_WINDOW_MAX_ROWS"

    /** 本装配器管理的全部键（JNI 按此清单 setenv/unsetenv）。 */
    val MANAGED_KEYS: List<String> = listOf(
        KEY_DECODE_WINDOW, KEY_LOOKAHEAD_PREFETCH, KEY_LOOKAHEAD_PREFETCH_DEPTH,
        KEY_PREWARM, KEY_IO_THREADS, KEY_PARK_WINDOW, KEY_WINDOW_MAX_ROWS,
    )

    /**
     * @param plan 规划器输出（生效值，已夹紧）。
     * @param config 原始配置（取 ioThreads/parkWindow 等未被规划器改写的项）。
     * @param prewarmTablePath 已写盘的预热表文件绝对路径；null = 不预热。
     *        仅当 plan.prewarmLevel > 0 且非空时生效。
     */
    fun build(
        plan: MoeMemoryPlanner.MoePlan,
        config: MoeConfig,
        prewarmTablePath: String? = null,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        if (!config.isMoeSsd) {
            // 稠密：全部清除，避免同进程残留。
            for (k in MANAGED_KEYS) env[k] = ""
            return env
        }

        env[KEY_DECODE_WINDOW] = if (plan.cacheWindowC > 0) plan.cacheWindowC.toString() else "0"
        env[KEY_LOOKAHEAD_PREFETCH] = if (plan.prefetchDepth > 0) "1" else "0"
        env[KEY_LOOKAHEAD_PREFETCH_DEPTH] = plan.prefetchDepth.toString()

        env[KEY_PREWARM] =
            if (plan.prewarmLevel > 0 && !prewarmTablePath.isNullOrEmpty()) prewarmTablePath else ""

        env[KEY_IO_THREADS] = config.ioThreads.coerceIn(1, 64).toString()
        env[KEY_PARK_WINDOW] = if (config.parkWindow) "" else "0"
        env[KEY_WINDOW_MAX_ROWS] =
            if (plan.specDraftNMax > 0) (plan.specDraftNMax + 1).toString() else ""

        return env
    }
}