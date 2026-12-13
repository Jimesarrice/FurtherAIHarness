package dev.aiharness.engine.local

/**
 * NPU offload 层预算（纯函数）。
 *
 * 背景（B18c-1 真机实测）：35B-A3B 整模型 19.78GB，单 Hexagon session 放不下，
 * 只能把「输出层 + 最高 N-1 个重复层」搬进 NPU。N=14 稳定（HTP0 缓冲 6,338MiB，
 * 加载后系统可用 2.1-2.2GB），N=15/16 因宿主内存不足吞吐崩塌。
 *
 * 因此不能沿用「Hexagon freeMb=0 就放行 99 层」：真机驱动不上报 freeMb，
 * 99 层会直接尝试全量 offload。这里按宿主可用内存算安全层数：
 *
 *   usable = availableBytes - HOST_RESERVE_BYTES
 *   perLayer ≈ modelBytes / ASSUMED_MODEL_LAYERS
 *   layers = usable / perLayer
 *
 * 40 层是本项目主目标 qwen35moe / V4.7 的层数；对层数更少的模型只会偏保守
 * （单层实际开销更小，预算仍在全量 offload 之上）；对层数更多的模型也偏保守。
 * 保留 2GiB 宿主内存给系统与 mmap 页缓存——真机 N=14 时正好剩 ~2.1GB。
 */
object NpuLayerBudget {

    /** 加载后留给系统/页缓存的可用内存下限。 */
    const val HOST_RESERVE_BYTES: Long = 2L * 1024 * 1024 * 1024

    /** 单层开销估算用的层数（qwen35moe = 40 个重复层）。 */
    const val ASSUMED_MODEL_LAYERS: Int = 40

    /** 每层 NPU 缓冲的估算字节数；modelBytes 未知返回 0。 */
    fun perLayerBytes(modelBytes: Long): Long {
        if (modelBytes <= 0L) return 0L
        return (modelBytes + ASSUMED_MODEL_LAYERS - 1) / ASSUMED_MODEL_LAYERS
    }

    /**
     * 安全 offload 层数；0 = 不应走 NPU（含未知内存/未知模型）。
     * 上限为 [BackendSelector.NPU_GPU_LAYERS]（99 = 全 offload）。
     */
    fun compute(availableBytes: Long, modelBytes: Long): Int {
        if (availableBytes <= 0L || modelBytes <= 0L) return 0
        val usable = availableBytes - HOST_RESERVE_BYTES
        if (usable <= 0L) return 0
        val perLayer = perLayerBytes(modelBytes)
        if (perLayer <= 0L) return 0
        return (usable / perLayer)
            .coerceIn(0L, BackendSelector.NPU_GPU_LAYERS.toLong())
            .toInt()
    }
}
