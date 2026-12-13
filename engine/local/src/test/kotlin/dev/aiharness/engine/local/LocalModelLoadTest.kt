package dev.aiharness.engine.local

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalModelLoadTest {
    private val devices = BackendSelector.parseDevices(
        """[{"name":"HTP0","description":"Hexagon","type":"gpu","freeMb":0}]""",
    )
    private fun select(policy: NpuPolicy) = BackendSelector.select(devices, 1_200_000_000, policy)
    private val cpu = select(NpuPolicy.CPU_ONLY)
    private val npu = select(NpuPolicy.AUTO)

    @Test
    fun cpuOnlyAttemptsOnlyCpuAndKeepsStage() {
        val calls = mutableListOf<Pair<Int, Map<String, String>>>()
        val routed = loadOnSelectedBackend(cpu, mapOf("LLAMA_MOE_DECODE_WINDOW" to "0")) { selected, env ->
            val layers = selected.nGpuLayers
            calls += layers to env
            NativeModelLoad.Failed(ModelLoadStage.MODEL)
        }

        assertEquals(listOf(0 to mapOf("LLAMA_MOE_DECODE_WINDOW" to "0")), calls)
        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertEquals(
            "CPU 加载失败：GGUF 模型加载；检查模型文件是否完整、可读，以及当前后端是否支持该架构和量化；后端选择：策略 CPU_ONLY，只用 CPU",
            routed.error,
        )
    }

    @Test
    fun autoSelectsCpuWhenNpuBudgetIsInsufficientAndKeepsSelectionReason() {
        val choice = BackendSelector.select(
            devices,
            modelBytes = 1_200_000_000,
            policy = NpuPolicy.AUTO,
            availableBytes = NpuLayerBudget.HOST_RESERVE_BYTES,
        )
        val syntheticPrivateEnv = mapOf(
            "LLAMA_MOE_PREWARM_PATH" to "C:/synthetic-private/model.gguf",
            "TEST_TOKEN" to "fixture-secret",
        )
        val calls = mutableListOf<Pair<Int, Map<String, String>>>()
        val routed = loadOnSelectedBackend(choice, syntheticPrivateEnv) { selected, env ->
            val layers = selected.nGpuLayers
            calls += layers to env
            NativeModelLoad.Failed(ModelLoadStage.CONTEXT)
        }

        assertEquals(listOf(0 to syntheticPrivateEnv), calls)
        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertEquals(
            "CPU 加载失败：推理上下文初始化（含默认 KV 重试）；可尝试缩短上下文并释放设备内存；" +
                "后端选择：NPU 预算不足：可用 2048MB，模型 1144MB（预留 2048MB），降级 CPU",
            routed.error,
        )
    }

    @Test
    fun autoSelectsCpuWithoutHexagonAndKeepsSelectionReason() {
        val choice = BackendSelector.select(emptyList(), modelBytes = 1_200_000_000)
        val routed = loadOnSelectedBackend(choice, emptyMap()) { selected, _ ->
            assertEquals(0, selected.nGpuLayers)
            NativeModelLoad.Failed(ModelLoadStage.CPU_BACKEND)
        }

        assertEquals(
            "CPU 加载失败：CPU 后端未注册；检查安装包是否包含与设备匹配的 CPU 后端；后端选择：无 Hexagon 设备，用 CPU",
            routed.error,
        )
    }

    @Test
    fun successfulFirstAttemptPreservesBackendWithoutRetryOrError() {
        for (choice in listOf(cpu, npu)) {
            val calls = mutableListOf<Int>()
            val routed = loadOnSelectedBackend(choice, emptyMap()) { selected, _ ->
                calls += selected.nGpuLayers
                NativeModelLoad.Loaded(42L)
            }

            assertEquals(listOf(choice.nGpuLayers), calls)
            assertEquals(choice, routed.choice)
            assertEquals(NativeModelLoad.Loaded(42L), routed.result)
            assertNull(routed.error)
        }
    }

    @Test
    fun npuFailureRetriesCpuWithoutNpuEnvironment() {
        val alternative = BackendSelector.select(devices.map { it.copy(name = "HTP0:1") }, 1_200_000_000)
        val calls = mutableListOf<Pair<Int, Map<String, String>>>()
        val routed = loadOnSelectedBackend(alternative, emptyMap()) { selected, env ->
            val layers = selected.nGpuLayers
            calls += layers to env
            if (layers == 99) NativeModelLoad.Failed(ModelLoadStage.UNKNOWN)
            else NativeModelLoad.Loaded(42L)
        }

        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertEquals(listOf(99 to mapOf("GGML_HEXAGON_DEVICES" to "HTP0:1"), 0 to emptyMap()), calls)
        assertEquals(42L, (routed.result as NativeModelLoad.Loaded).handle)
        assertNull(routed.error)
        assertTrue(routed.choice.reason.contains("降级 CPU"))
    }

    @Test
    fun bothRoutesFailWithSeparateStageAndActionableAdvice() {
        val calls = mutableListOf<Int>()
        val routed = loadOnSelectedBackend(npu, emptyMap()) { selected, _ ->
            calls += selected.nGpuLayers
            NativeModelLoad.Failed(if (selected.kind == BackendKind.NPU) ModelLoadStage.CONTEXT else ModelLoadStage.MODEL)
        }

        assertEquals(listOf(99, 0), calls)
        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertTrue(routed.error!!.contains("NPU 加载失败：推理上下文初始化"))
        assertTrue(routed.error.contains("已尝试 CPU 回退，CPU 加载失败：GGUF 模型加载"))
        assertTrue(routed.error.contains("缩短上下文"))
        assertTrue(routed.error.contains("模型文件是否完整"))
        assertFalse(routed.error.contains("free=0MB"))
    }

    @Test
    fun unknownNativeCodeAndMissingDiagnosticSymbolAreConservative() {
        assertEquals(ModelLoadStage.CPU_BACKEND, ModelLoadStage.fromNative(1))
        assertEquals(ModelLoadStage.MODEL, ModelLoadStage.fromNative(2))
        assertEquals(ModelLoadStage.CONTEXT, ModelLoadStage.fromNative(3))
        assertEquals(ModelLoadStage.UNKNOWN, ModelLoadStage.fromNative(99))
        val routed = loadOnSelectedBackend(cpu, emptyMap()) { _, _ -> LlamaBridge.modelLoadResult(0L) }
        assertEquals(NativeModelLoad.Failed(ModelLoadStage.UNKNOWN), routed.result)
        assertEquals(
            "CPU 加载失败：nativeLoadModel 返回 0，未提供失败阶段；请核对原生库版本并查看去敏诊断；" +
                "后端选择：策略 CPU_ONLY，只用 CPU",
            routed.error,
        )
    }

    // ── NPU → GPU → CPU 链 ──────────────────────────────────────────────────

    private val chainDevices = BackendSelector.parseDevices(
        """[{"name":"HTP0","description":"Hexagon","type":"gpu","freeMb":0},
            {"name":"Vulkan0","description":"Vulkan","type":"gpu","freeMb":0},
            {"name":"CPU","description":"CPU","type":"cpu"}]""",
    )
    private val chainFirst = BackendSelector.select(chainDevices, 1_200_000_000)
    private val chainNext: (BackendChoice, NativeModelLoad.Failed) -> BackendChoice? =
        { current, failure -> BackendSelector.nextAfterFailure(current, chainDevices, 1_200_000_000, failure.stage.detail) }

    @Test
    fun chainNpuFailureThenGpuSucceeds() {
        var attempt = 0
        val routed = loadOnSelectedBackend(chainFirst, emptyMap(), chainNext) { _, _ ->
            attempt++
            if (attempt == 1) NativeModelLoad.Failed(ModelLoadStage.UNKNOWN) else NativeModelLoad.Loaded(7L)
        }
        assertEquals(BackendKind.GPU, routed.choice.kind)
        assertEquals("Vulkan0", routed.choice.deviceName)
        assertEquals(2, attempt)
        assertTrue(routed.error!!.contains("NPU 加载失败"))
    }

    @Test
    fun chainNpuAndGpuFailThenCpuSucceeds() {
        val available = chainDevices + BackendDevice("GPUOpenCL", "Adreno 840", "gpu", 4096, 4096)
        val selected = mutableListOf<String?>()
        val routed = loadOnSelectedBackend(chainFirst, emptyMap(), next = { current, failure ->
            BackendSelector.nextAfterFailure(current, available, 1_200_000_000, failure.stage.detail)
        }) { choice, _ ->
            selected += choice.deviceName
            if (choice.kind == BackendKind.CPU) NativeModelLoad.Loaded(9L)
            else NativeModelLoad.Failed(ModelLoadStage.DEVICE)
        }
        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertEquals(listOf("HTP0", "GPUOpenCL", null), selected)
        assertTrue(routed.error!!.contains("NPU 加载失败"))
        assertTrue(routed.error!!.contains("GPU 加载失败"))
    }

    @Test
    fun chainAllFailReportsEveryStage() {
        val routed = loadOnSelectedBackend(chainFirst, emptyMap(), chainNext) { _, _ ->
            NativeModelLoad.Failed(ModelLoadStage.CONTEXT)
        }
        assertEquals(BackendKind.CPU, routed.choice.kind)
        assertTrue(routed.error!!.contains("NPU 加载失败：推理上下文初始化"))
        assertTrue(routed.error.contains("GPU 加载失败：推理上下文初始化"))
        assertTrue(routed.error.contains("CPU 加载失败：推理上下文初始化"))
        assertTrue(routed.error.contains("后端选择"))
    }
}
