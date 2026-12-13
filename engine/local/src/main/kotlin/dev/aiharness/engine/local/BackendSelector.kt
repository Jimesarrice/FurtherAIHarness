package dev.aiharness.engine.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * NPU → GPU → CPU 的后端选择层（批次 5，交付报告-05 §2.3）。
 *
 * 决策输入 = nativeDevices 枚举出的 ggml 后端设备 + 模型体积 + 策略；
 * 决策输出 = BackendChoice（NPU/GPU/CPU、nGpuLayers、env 建议、设备名、原因）。
 * 加载失败时由 [nextAfterFailure] 依次降级，CPU 为最后一档。
 *
 * 设计要点：
 * - Hexagon NPU 在 ggml 里当 GPU 设备（ggml-hexagon.cpp:3015 type=GPU），
 *   description="Hexagon"、name=HTP0[:N]。offload 由 nGpuLayers 控制（99=全 offload）。
 * - 单 Hexagon session 约 3.5GB 虚拟地址空间（snapdragon README）；模型超可用显存则降级 CPU。
 * - **env 时序约束**：GGML_HEXAGON_DEVICES / POWER_MODE 等须在 backend registry 初始化
 *   （nativeInit）之前设置才生效（README 明确）。默认单 session HTP0 无需任何 env，
 *   故本层对默认情形返回空 env；多 session/功耗模式需上层在 nativeInit 前注入（后续细化）。
 *   本层返回的 env 仅作建议，nGpuLayers 才是加载期生效的 offload 开关。
 * - 纯 Kotlin、无 Android 依赖，由 scripts/verify-jvm.sh 在桌面 JVM 编译 + 单测。
 */
enum class NpuPolicy {
    /** 有 Hexagon 且模型可驻留 → NPU，否则 CPU（默认）。 */
    AUTO,

    /** 强制尝试 NPU；无设备/不满足时仍降级 CPU（不会硬失败）。 */
    NPU_FIRST,

    /** 只用 CPU，忽略 NPU。 */
    CPU_ONLY,
}

/** nativeDevices 返回的单个设备记录（与 aiharness_jni.cpp nativeDevices 字段对齐）。 */
@Serializable
data class BackendDevice(
    val name: String = "",
    val description: String = "",
    val type: String = "",
    val freeMb: Long = 0,
    val totalMb: Long = 0,
) {
    /** Hexagon NPU 判定：description="Hexagon" 或 name 以 HTP 开头（双保险）。 */
    val isHexagon: Boolean
        get() = description.equals("Hexagon", ignoreCase = true) || name.startsWith("HTP")

    /** 真正的 GPU 后端（Vulkan/OpenCL）。Hexagon 在 ggml 里也报 gpu，必须排除。 */
    val isGpu: Boolean
        get() = (type == "gpu" || type == "igpu") && !isHexagon
}

enum class BackendKind { NPU, GPU, CPU }

/** 一次后端选择的结果。reason 用于日志/界面降级上报。 */
data class BackendChoice(
    val kind: BackendKind,
    val nGpuLayers: Int,
    val env: Map<String, String>,
    val deviceName: String?,
    val reason: String,
)

object BackendSelector {

    private val json = Json { ignoreUnknownKeys = true }

    /** 单 Hexagon session 虚拟地址空间上限（MB），snapdragon README ~3.5GB。 */
    const val HEXAGON_SESSION_VA_MB: Long = 3584

    /** 全 offload 到 NPU（Hexagon 当 GPU 设备，99 = 所有层）。 */
    const val NPU_GPU_LAYERS: Int = 99

    /** 全 offload 到 GPU（Vulkan/OpenCL）。 */
    const val GPU_LAYERS: Int = 99

    /** 解析 nativeDevices 的 JSON 数组；非法/空 → 空列表（保守降级 CPU）。 */
    fun parseDevices(raw: String?): List<BackendDevice> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<BackendDevice>>(raw) }
            .getOrElse { emptyList() }
    }

    /**
     * 选择后端：NPU → GPU → CPU。
     * @param modelBytes 模型文件字节数（用于显存/层预算判定；<=0 视为未知，放行由运行期降级）。
     * @param availableBytes 加载前的系统可用内存；>0 时按 [NpuLayerBudget] 计算安全层数，
     *        <=0（探针不可用）时保留旧的「全 offload，失败再降级」行为。
     */
    fun select(
        devices: List<BackendDevice>,
        modelBytes: Long,
        policy: NpuPolicy = NpuPolicy.AUTO,
        availableBytes: Long = 0L,
    ): BackendChoice {
        if (policy == NpuPolicy.CPU_ONLY) return cpu("策略 CPU_ONLY，只用 CPU")

        val modelMb = modelBytes / (1024 * 1024)
        val npuReject: String
        val hex = devices.firstOrNull { it.isHexagon }
        if (hex == null) {
            npuReject = if (policy == NpuPolicy.NPU_FIRST) "NPU_FIRST 但无 Hexagon 设备，降级 CPU" else "无 Hexagon 设备，用 CPU"
        } else if (modelBytes > 0 && hex.freeMb > 0 && modelMb > hex.freeMb) {
            npuReject = "Hexagon 可用显存 ${hex.freeMb}MB < 模型 ${modelMb}MB，降级 CPU"
        } else {
            // 有内存快照时按层预算裁 nGpuLayers：真机 Hexagon freeMb=0，31B+ 模型若直接
            // 99 层会尝试全量 offload → 宿主内存不足（B18c-1：n=15 起崩塌）。
            val npuLayers = if (modelBytes > 0 && availableBytes > 0) {
                NpuLayerBudget.compute(availableBytes, modelBytes)
            } else {
                NPU_GPU_LAYERS
            }
            if (npuLayers > 0) {
                // 默认单 session（HTP0/HTP0:0）无需 env；非默认设备名才建议 GGML_HEXAGON_DEVICES
                // （须 nativeInit 前注入方生效，见类注释时序约束）。
                val env = if (hex.name.isNotBlank() && hex.name != "HTP0" && hex.name != "HTP0:0") {
                    mapOf("GGML_HEXAGON_DEVICES" to hex.name)
                } else {
                    emptyMap()
                }
                return BackendChoice(
                    kind = BackendKind.NPU,
                    nGpuLayers = npuLayers,
                    env = env,
                    deviceName = hex.name.ifBlank { "HTP0" },
                    reason = "NPU 优先：${hex.name.ifBlank { "HTP0" }}（${hex.description}，free=${hex.freeMb}MB，" +
                        "offload ${npuLayers} 层，可用 ${availableBytes / (1024 * 1024)}MB）",
                )
            }
            npuReject = "NPU 预算不足：可用 ${availableBytes / (1024 * 1024)}MB，模型 ${modelMb}MB" +
                "（预留 ${NpuLayerBudget.HOST_RESERVE_BYTES / (1024 * 1024)}MB），降级 CPU"
        }

        usableGpu(devices, modelBytes)?.let { gpu ->
            return BackendChoice(
                kind = BackendKind.GPU,
                nGpuLayers = GPU_LAYERS,
                env = emptyMap(),
                deviceName = gpu.name.ifBlank { "GPU" },
                reason = "NPU 不可用（$npuReject），使用 GPU：${gpu.name.ifBlank { "GPU" }}" +
                    "（${gpu.description}，free=${gpu.freeMb}MB，offload $GPU_LAYERS 层）",
            )
        }
        return cpu(npuReject)
    }

    /** 可驻留的 GPU 中优先采用已实测的 Adreno OpenCL，其余按显存排序。 */
    private fun usableGpu(devices: List<BackendDevice>, modelBytes: Long): BackendDevice? {
        val modelMb = modelBytes / (1024 * 1024)
        return devices.asSequence()
            .filter { it.isGpu }
            .filter { modelBytes <= 0 || it.freeMb <= 0 || modelMb <= it.freeMb }
            .maxWithOrNull(compareBy<BackendDevice> {
                it.name == "GPUOpenCL" && it.description.contains("Adreno", ignoreCase = true)
            }.thenBy { it.totalMb })
    }

    /** 加速后端加载失败后的下一步：NPU → GPU → CPU；CPU 失败后无路可退。 */
    fun nextAfterFailure(
        original: BackendChoice,
        devices: List<BackendDevice>,
        modelBytes: Long,
        cause: String,
    ): BackendChoice? = when (original.kind) {
        BackendKind.NPU -> {
            val gpu = usableGpu(devices, modelBytes)
            if (gpu != null) {
                BackendChoice(
                    kind = BackendKind.GPU,
                    nGpuLayers = GPU_LAYERS,
                    env = emptyMap(),
                    deviceName = gpu.name.ifBlank { "GPU" },
                    reason = "NPU 加载失败（$cause），降级 GPU：${gpu.name.ifBlank { "GPU" }}" +
                        "（${gpu.description}）；原选择：${original.reason}",
                )
            } else {
                cpu("NPU 加载失败（$cause），无可用 GPU，降级 CPU；原选择：${original.reason}")
            }
        }
        BackendKind.GPU -> cpu("GPU 加载失败（$cause），降级 CPU；原选择：${original.reason}")
        BackendKind.CPU -> null
    }

    /** NPU 加载失败后的降级选择（保留原因链，供上报）。 */
    fun fallbackToCpu(original: BackendChoice, cause: String): BackendChoice =
        cpu("NPU 加载失败（$cause），降级 CPU；原选择：${original.reason}")

    private fun cpu(reason: String): BackendChoice =
        BackendChoice(BackendKind.CPU, nGpuLayers = 0, env = emptyMap(), deviceName = null, reason = reason)
}