package dev.aiharness.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后端选择层（批次 5）。覆盖：设备解析、NPU 优先、无设备/显存不足/策略降级、
 * 加载失败降级、非法 JSON 保守降级。纯 JVM，由 scripts/verify-jvm.sh 跑。
 */
class BackendSelectorTest {

    private val hexagonJson = """
        [{"name":"HTP0","description":"Hexagon","type":"gpu","freeMb":3584,"totalMb":3584},
         {"name":"CPU","description":"CPU","type":"cpu","freeMb":0,"totalMb":0}]
    """.trimIndent()

    private val modelBytes = 2500L * 1024 * 1024 // ~2.5GB（4B Q4_K_M 量级）

    @Test
    fun parseDevices_extractsHexagon() {
        val devices = BackendSelector.parseDevices(hexagonJson)
        assertEquals(2, devices.size)
        assertTrue(devices[0].isHexagon)
        assertEquals("HTP0", devices[0].name)
        assertEquals(3584, devices[0].freeMb)
        assertTrue(!devices[1].isHexagon)
    }

    @Test
    fun parseDevices_malformedOrEmpty_returnsEmpty() {
        assertTrue(BackendSelector.parseDevices(null).isEmpty())
        assertTrue(BackendSelector.parseDevices("").isEmpty())
        assertTrue(BackendSelector.parseDevices("not json").isEmpty())
        assertTrue(BackendSelector.parseDevices("{broken").isEmpty())
    }

    @Test
    fun auto_withHexagonAndFits_choosesNpu() {
        val choice = BackendSelector.select(BackendSelector.parseDevices(hexagonJson), modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.NPU, choice.kind)
        assertEquals(BackendSelector.NPU_GPU_LAYERS, choice.nGpuLayers)
        assertEquals("HTP0", choice.deviceName)
        // 默认单 session 无需 env。
        assertTrue(choice.env.isEmpty())
    }

    @Test
    fun auto_noHexagon_choosesCpu() {
        val cpuOnly = listOf(BackendDevice(name = "CPU", description = "CPU", type = "cpu"))
        val choice = BackendSelector.select(cpuOnly, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.CPU, choice.kind)
        assertEquals(0, choice.nGpuLayers)
    }

    @Test
    fun auto_modelTooBigForVram_fallsBackCpu() {
        val small = listOf(BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 1024))
        val choice = BackendSelector.select(small, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.CPU, choice.kind)
        assertTrue(choice.reason.contains("显存"))
    }

    @Test
    fun auto_unknownVram_passesThrough() {
        // freeMb=0（驱动未报）且无内存快照 → 放行 NPU，由运行期加载失败再降级。
        val unknown = listOf(BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 0))
        val choice = BackendSelector.select(unknown, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.NPU, choice.kind)
    }

    @Test
    fun auto_withMemorySnapshot_capsLayersByBudget() {
        val gib = 1024L * 1024 * 1024
        val hex = listOf(BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 0))
        val model35b = 19_779_278_976L
        val choice = BackendSelector.select(hex, model35b, NpuPolicy.AUTO, availableBytes = 8 * gib)
        assertEquals(BackendKind.NPU, choice.kind)
        assertEquals(13, choice.nGpuLayers)
        assertTrue(choice.reason.contains("offload 13 层"))
    }

    @Test
    fun auto_withMemorySnapshot_lowMemory_fallsBackCpu() {
        val gib = 1024L * 1024 * 1024
        val hex = listOf(BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 0))
        val choice = BackendSelector.select(hex, modelBytes, NpuPolicy.AUTO, availableBytes = 1 * gib)
        assertEquals(BackendKind.CPU, choice.kind)
        assertEquals(0, choice.nGpuLayers)
        assertTrue(choice.reason.contains("预算不足"))
    }

    @Test
    fun auto_withMemorySnapshot_smallModel_keepsFullOffload() {
        val gib = 1024L * 1024 * 1024
        val hex = listOf(BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 0))
        val choice = BackendSelector.select(hex, modelBytes, NpuPolicy.AUTO, availableBytes = 6 * gib)
        assertEquals(BackendKind.NPU, choice.kind)
        assertTrue(choice.nGpuLayers >= 33)
    }

    @Test
    fun cpuOnly_ignoresHexagon() {
        val choice = BackendSelector.select(BackendSelector.parseDevices(hexagonJson), modelBytes, NpuPolicy.CPU_ONLY)
        assertEquals(BackendKind.CPU, choice.kind)
        assertEquals(0, choice.nGpuLayers)
    }

    @Test
    fun npuFirst_noDevice_stillFallsBackCpu() {
        val choice = BackendSelector.select(emptyList(), modelBytes, NpuPolicy.NPU_FIRST)
        assertEquals(BackendKind.CPU, choice.kind)
        assertTrue(choice.reason.contains("NPU_FIRST"))
    }

    @Test
    fun nonDefaultDevice_suggestsEnv() {
        val multi = listOf(BackendDevice(name = "HTP0:1", description = "Hexagon", type = "gpu", freeMb = 3584))
        val choice = BackendSelector.select(multi, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.NPU, choice.kind)
        assertEquals("HTP0:1", choice.env["GGML_HEXAGON_DEVICES"])
    }

    @Test
    fun fallbackToCpu_preservesReasonChain() {
        val npu = BackendSelector.select(BackendSelector.parseDevices(hexagonJson), modelBytes, NpuPolicy.AUTO)
        val cpu = BackendSelector.fallbackToCpu(npu, "nativeLoadModel 返回 0")
        assertEquals(BackendKind.CPU, cpu.kind)
        assertEquals(0, cpu.nGpuLayers)
        assertTrue(cpu.env.isEmpty())
        assertTrue(cpu.reason.contains("降级 CPU"))
        assertTrue(cpu.reason.contains("nativeLoadModel 返回 0"))
    }

    @Test
    fun hexagonDetection_byNamePrefix() {
        // description 缺失时仍可由 name 前缀判定。
        val dev = BackendDevice(name = "HTP0:0", description = "", type = "gpu")
        assertTrue(dev.isHexagon)
    }

    // ── GPU 与 NPU → GPU → CPU 链 ───────────────────────────────────────────

    private val gpuJson = """
        [{"name":"Vulkan0","description":"Vulkan","type":"gpu","freeMb":6000,"totalMb":8000},
         {"name":"CPU","description":"CPU","type":"cpu","freeMb":0,"totalMb":0}]
    """

    @Test
    fun auto_noHexagon_usesGpu() {
        val choice = BackendSelector.select(BackendSelector.parseDevices(gpuJson), modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.GPU, choice.kind)
        assertEquals(BackendSelector.GPU_LAYERS, choice.nGpuLayers)
        assertEquals("Vulkan0", choice.deviceName)
        assertTrue(choice.reason.contains("使用 GPU"))
    }

    @Test
    fun auto_hexagonAndGpu_prefersNpu() {
        val devices = BackendSelector.parseDevices(hexagonJson) + BackendDevice("Vulkan0", "Vulkan", "gpu", 6000, 8000)
        val choice = BackendSelector.select(devices, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.NPU, choice.kind)
    }

    @Test
    fun auto_hexagonTooSmall_usesGpu() {
        val devices = listOf(
            BackendDevice("HTP0", "Hexagon", "gpu", 1024, 3584),
            BackendDevice("Vulkan0", "Vulkan", "gpu", 6000, 8000),
        )
        val choice = BackendSelector.select(devices, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.GPU, choice.kind)
        assertTrue(choice.reason.contains("显存"))
    }

    @Test
    fun gpuTooSmall_fallsBackCpu() {
        val devices = listOf(BackendDevice("Vulkan0", "Vulkan", "gpu", 512, 1024))
        val choice = BackendSelector.select(devices, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.CPU, choice.kind)
    }

    @Test
    fun cpuOnly_ignoresGpu() {
        val choice = BackendSelector.select(BackendSelector.parseDevices(gpuJson), modelBytes, NpuPolicy.CPU_ONLY)
        assertEquals(BackendKind.CPU, choice.kind)
    }

    @Test
    fun hexagonDevice_isNotGpu() {
        val devices = BackendSelector.parseDevices(hexagonJson)
        assertTrue(devices.none { it.isGpu })
    }

    @Test
    fun chain_npuFailureGoesToGpuThenCpu() {
        val devices = BackendSelector.parseDevices(hexagonJson) + BackendDevice("Vulkan0", "Vulkan", "gpu", 6000, 8000)
        val npu = BackendSelector.select(devices, modelBytes, NpuPolicy.AUTO)
        assertEquals(BackendKind.NPU, npu.kind)
        val gpu = BackendSelector.nextAfterFailure(npu, devices, modelBytes, "synthetic")
        assertEquals(BackendKind.GPU, gpu?.kind)
        assertEquals("Vulkan0", gpu?.deviceName)
        val cpu = BackendSelector.nextAfterFailure(gpu!!, devices, modelBytes, "synthetic")
        assertEquals(BackendKind.CPU, cpu?.kind)
        assertTrue(cpu!!.reason.contains("GPU 加载失败"))
        assertEquals(null, BackendSelector.nextAfterFailure(cpu, devices, modelBytes, "synthetic"))
    }

    @Test
    fun chain_npuFailureWithoutGpu_goesStraightToCpu() {
        val devices = BackendSelector.parseDevices(hexagonJson)
        val npu = BackendSelector.select(devices, modelBytes, NpuPolicy.AUTO)
        val cpu = BackendSelector.nextAfterFailure(npu, devices, modelBytes, "synthetic")
        assertEquals(BackendKind.CPU, cpu?.kind)
        assertTrue(cpu!!.reason.contains("无可用 GPU"))
    }
}