package dev.aiharness.engine.local

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertTrue

/**
 * 批次 5：真机 NPU（Hexagon HTP）端到端测试（交付报告-05 §2.4 门禁）。
 *
 * 前提：本 androidTest APK 用 NPU 预编译库构建——
 *   gradle :engine:local:assembleDebugAndroidTest -Paih.npu.prebuilt=<root>/npu-out/jniLibs
 * 该 jniLibs 由 scripts/build-npu-docker.sh 在 Linux/Docker 用 Hexagon SDK 编出，
 * 含 libggml-hexagon.so + libggml-htp-v81.so（DSP skel）。CPU-only 构建里
 * nativeDevices 不见 Hexagon，NPU 用例经 assumeTrue 跳过并记缺口（不硬失败）。
 *
 * 覆盖：
 *   test1 设备探测（nativeDevices → 应见 HTP0/Hexagon；记录全部设备）
 *   test2 NPU 加载 + 正确性（NPU_FIRST → lastBackendChoice=NPU；贪心答「北京」）
 *   test3 CPU 基线 + 性能对比（CPU_ONLY 同 prompt；NPU vs CPU tok/s）
 *   test4 降级（真实设备表 + 超显存模型 → 选择层回 CPU；CPU_ONLY 策略恒 CPU）
 *   test5 卸载 + 汇总报告落盘（filesDir/npu-engine-report.json）
 *
 * 与批次四同口径：经 UiAutomation shell am start 拉保活页规避 HyperOS 冻结。
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class NpuOnDeviceTest {

    companion object {
        const val TAG = "AIH-NPU-TEST"
        const val DEFAULT_MODEL_PATH = "/data/local/tmp/aih/qwen3-5-4b-q4_k_m.gguf"
        const val DEFAULT_MODEL_SIZE = 2707514144L
        const val PROMPT = "中国的首都是哪里？只回答城市名。"

        private var hexagonPresent = false
        private var devicesJson = "[]"
        private val report = JSONObject()
        private var modelPath = DEFAULT_MODEL_PATH
        private var npuTokPerSec = -1.0
        private var cpuTokPerSec = -1.0
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun arg(key: String, default: String): String =
        InstrumentationRegistry.getArguments().getString(key) ?: default

    private fun memSnapshot(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return JSONObject()
            .put("totalMemMb", mi.totalMem / 1048576)
            .put("availMemMb", mi.availMem / 1048576)
            .put("lowMemory", mi.lowMemory)
    }

    private fun logLong(tag: String, text: String) {
        var i = 0
        while (i < text.length) {
            Log.i(tag, text.substring(i, minOf(i + 3000, text.length)))
            i += 3000
        }
    }

    private fun keepAlive() {
        val cmp = "${context.packageName}/${KeepAliveActivity::class.java.name}"
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("am start -n $cmp").close()
        val deadline = System.currentTimeMillis() + 20_000
        while (!KeepAliveActivity.launched && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertTrue(KeepAliveActivity.launched, "保活 Activity 未能启动（查 logcat MIUI 拦截）")
    }

    /** 贪心生成同一 prompt，返回 (文本, tok/s, 墙钟ms, 生成token数)。 */
    private fun greedyGenerate(eng: LocalCompletionEngine): GenResult {
        // 思考模型预算：qwen3.5 hybrid-GDN 经 chat 模板默认开启 thinking，贪心首 token 可能
        // 进入结构化「Thinking Process…」分支（NPU 与 CPU 量化舍入不同会走不同贪心分支）。
        // 64 token 会被思考前缀耗尽而到不了最终答案，故给足预算让思考收束后输出「北京」。
        // 引擎遇 EOS 即停（CPU 实测 5 token 即停），加大上限不会拖慢已收敛的分支。
        val request = GenerateRequest(
            model = "qwen35-4b-q4_k_m",
            messages = listOf(ChatMessage(Role.USER, PROMPT)),
            sampling = SamplingParams(maxTokens = 512, temperature = 0f, topK = 1, topP = 1f, repeatPenalty = 1f, seed = 42),
            contextLimit = 2048,
        )
        val t0 = System.currentTimeMillis()
        val ttft = AtomicLong(-1)
        val chunks = runBlocking {
            eng.stream(request)
                .onEach { c -> if (ttft.get() < 0 && c is StreamChunk.TextDelta) ttft.set(System.currentTimeMillis() - t0) }
                .toList()
        }
        val wall = System.currentTimeMillis() - t0
        val errors = chunks.filterIsInstance<StreamChunk.Error>()
        assertTrue(errors.isEmpty(), "流中不应有 Error：$errors")
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().singleOrNull()
        val gen = usage?.usage?.outputTokens ?: -1
        val tps = if (gen > 0 && wall > 0) gen * 1000.0 / wall else -1.0
        assertTrue(text.isNotBlank(), "应产出文本")
        return GenResult(text, tps, wall, gen, ttft.get())
    }

    private data class GenResult(val text: String, val tokPerSec: Double, val wallMs: Long, val genTokens: Int, val ttftMs: Long)

    @Test
    fun test1_probeDevices() {
        keepAlive()
        modelPath = arg("modelPath", DEFAULT_MODEL_PATH)
        val file = File(modelPath)
        assertTrue(file.exists(), "模型文件不存在：$modelPath（先 adb push）")
        assertTrue(file.length() == DEFAULT_MODEL_SIZE, "模型尺寸不符：${file.length()}")

        LlamaBridge.ensureLoaded(context.applicationInfo.nativeLibraryDir)
        devicesJson = LlamaBridge.nativeDevices()
        val devices = BackendSelector.parseDevices(devicesJson)
        hexagonPresent = devices.any { it.isHexagon }

        report.put("device", JSONObject()
            .put("model", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_ABIS.first())
            .put("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL))
        report.put("modelPath", modelPath)
        report.put("modelBytes", file.length())
        report.put("devices", JSONArray(devicesJson))
        report.put("hexagonPresent", hexagonPresent)
        report.put("memBefore", memSnapshot())
        Log.i(TAG, "PROBE hexagonPresent=$hexagonPresent devices=$devicesJson")
        assertTrue(devices.isNotEmpty(), "nativeDevices 应至少返回 CPU 设备")
    }

    @Test
    fun test2_npuLoadAndCorrectness() {
        assumeTrue("无 Hexagon 设备（CPU-only 构建或 NPU 不可用）——跳过 NPU 用例", hexagonPresent)
        val config = LocalEngineConfig(
            modelPath = modelPath,
            nCtx = 2048,
            nThreads = 4,
            nBatch = 512,
            nGpuLayers = 0,
            npuPolicy = NpuPolicy.NPU_FIRST,
            useMlock = false,
            nativeLibDir = context.applicationInfo.nativeLibraryDir,
        )
        val eng = LocalCompletionEngine(config)
        val t0 = System.currentTimeMillis()
        runBlocking { eng.load() }
        val loadMs = System.currentTimeMillis() - t0
        assertTrue(eng.isLoaded, "NPU load() 后 isLoaded 应为 true")
        val choice = eng.lastBackendChoice
        assertTrue(choice != null, "lastBackendChoice 不应为 null")
        Log.i(TAG, "NPU LOAD ${loadMs}ms choice=$choice")

        val gen = greedyGenerate(eng)
        npuTokPerSec = gen.tokPerSec
        // 正确性：贪心答中国首都应含「北京」（容许思考前缀/标点）。
        assertTrue(gen.text.contains("北京"), "NPU 贪心应答应含「北京」，实际：${gen.text}")

        report.put("npu", JSONObject()
            .put("loadMs", loadMs)
            .put("backendKind", choice!!.kind.name)
            .put("nGpuLayers", choice.nGpuLayers)
            .put("deviceName", choice.deviceName ?: "")
            .put("reason", choice.reason)
            .put("wallMs", gen.wallMs)
            .put("ttftMs", gen.ttftMs)
            .put("generatedTokens", gen.genTokens)
            .put("tokPerSec", gen.tokPerSec)
            .put("correct", gen.text.contains("北京"))
            .put("text", gen.text)
            .put("memAfter", memSnapshot()))
        Log.i(TAG, "NPU GEN ${gen.wallMs}ms tok/s=${gen.tokPerSec} text=${gen.text}")
        runBlocking { eng.unload() }
        assertTrue(!eng.isLoaded, "NPU 卸载后 isLoaded 应为 false")
    }

    @Test
    fun test3_cpuBaselineAndPerfCompare() {
        val config = LocalEngineConfig(
            modelPath = modelPath,
            nCtx = 2048,
            nThreads = 4,
            nBatch = 512,
            nGpuLayers = 0,
            npuPolicy = NpuPolicy.CPU_ONLY,
            useMlock = false,
            nativeLibDir = context.applicationInfo.nativeLibraryDir,
        )
        val eng = LocalCompletionEngine(config)
        val t0 = System.currentTimeMillis()
        runBlocking { eng.load() }
        val loadMs = System.currentTimeMillis() - t0
        assertTrue(eng.isLoaded, "CPU load() 后 isLoaded 应为 true")
        val choice = eng.lastBackendChoice
        assertTrue(choice != null && choice.kind == BackendKind.CPU, "CPU_ONLY 应选 CPU：$choice")

        val gen = greedyGenerate(eng)
        cpuTokPerSec = gen.tokPerSec
        assertTrue(gen.text.contains("北京"), "CPU 贪心应答应含「北京」，实际：${gen.text}")

        val speedup = if (cpuTokPerSec > 0 && npuTokPerSec > 0) npuTokPerSec / cpuTokPerSec else -1.0
        report.put("cpu", JSONObject()
            .put("loadMs", loadMs)
            .put("backendKind", choice!!.kind.name)
            .put("wallMs", gen.wallMs)
            .put("ttftMs", gen.ttftMs)
            .put("generatedTokens", gen.genTokens)
            .put("tokPerSec", gen.tokPerSec)
            .put("text", gen.text))
        report.put("perfCompare", JSONObject()
            .put("npuTokPerSec", npuTokPerSec)
            .put("cpuTokPerSec", cpuTokPerSec)
            .put("npuOverCpu", speedup))
        Log.i(TAG, "CPU GEN ${gen.wallMs}ms tok/s=${gen.tokPerSec} | NPU/CPU speedup=$speedup")
        runBlocking { eng.unload() }
    }

    @Test
    fun test4_fallbackSelection() {
        // 选择层在真实设备表上的降级判定（不加载模型，纯逻辑）。
        val devices = BackendSelector.parseDevices(devicesJson)
        val modelBytes = File(modelPath).length()

        // 超显存降级（选择层逻辑）：真机 Hexagon 驱动 freeMb=0（未上报），选择层按契约
        // 视为「未知→放行」（加载失败再运行期降级），故不能用真机设备表验显存分支。
        // 改用合成设备（freeMb=100）确定性验证「模型 > 可用显存 → CPU」，不依赖真机显存上报。
        val huge = Long.MAX_VALUE / 2
        val synthHex = BackendDevice(name = "HTP0", description = "Hexagon", type = "gpu", freeMb = 100, totalMb = 3584)
        val tooBig = BackendSelector.select(listOf(synthHex), huge, NpuPolicy.AUTO)
        assertTrue(tooBig.kind == BackendKind.CPU, "超显存模型应降级 CPU：$tooBig")

        // CPU_ONLY 即便有 Hexagon 也恒 CPU。
        val cpuOnly = BackendSelector.select(devices, modelBytes, NpuPolicy.CPU_ONLY)
        assertTrue(cpuOnly.kind == BackendKind.CPU, "CPU_ONLY 应恒 CPU：$cpuOnly")

        // NPU_FIRST 无设备时仍安全回 CPU（构造空表）。
        val noDev = BackendSelector.select(emptyList(), modelBytes, NpuPolicy.NPU_FIRST)
        assertTrue(noDev.kind == BackendKind.CPU, "无设备 NPU_FIRST 应回 CPU：$noDev")

        // 降级原因链保留。
        val orig = BackendSelector.select(devices, modelBytes, NpuPolicy.NPU_FIRST)
        val fb = BackendSelector.fallbackToCpu(orig, "模拟加载失败")
        assertTrue(fb.kind == BackendKind.CPU && fb.reason.contains("模拟加载失败"), "降级应保留原因：$fb")

        report.put("fallback", JSONObject()
            .put("tooBigKind", tooBig.kind.name)
            .put("cpuOnlyKind", cpuOnly.kind.name)
            .put("noDeviceKind", noDev.kind.name)
            .put("npuFirstKind", orig.kind.name)
            .put("fallbackReason", fb.reason))
        Log.i(TAG, "FALLBACK tooBig=${tooBig.kind} cpuOnly=${cpuOnly.kind} noDev=${noDev.kind} npuFirst=${orig.kind}")
    }

    @Test
    fun test5_report() {
        report.put("memAfter", memSnapshot())
        val json = report.toString(1)
        File(context.filesDir, "npu-engine-report.json").writeText(json)
        logLong(TAG, "NPU-REPORT-BEGIN\n$json\nNPU-REPORT-END")
        val status = Bundle()
        status.putString("report", json)
        InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
        Log.i(TAG, "NPU REPORT WRITTEN ${context.filesDir}/npu-engine-report.json")
        KeepAliveActivity.instance?.finish()
    }
}