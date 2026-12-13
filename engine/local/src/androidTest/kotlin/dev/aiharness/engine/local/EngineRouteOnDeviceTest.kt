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
import dev.aiharness.engine.local.moe.MoeMemoryPlanner
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 生产后端选择路径的真机验证（B18c-2）：LocalCompletionEngine + NpuPolicy.AUTO。
 *
 * 该路径与 App 将要使用的是同一段代码：设备探测 → BackendSelector（含层预算）
 * → NPU 加载，失败自动降级 CPU → 流式生成 → lastBackendChoice 上报。
 *
 * 用法：
 *   NPU APK（含 Hexagon）：-e expectRoute NPU -e modelPath .../qwen36-35b-a3b-iq4nl.gguf
 *   CPU APK（无 Hexagon）：-e expectRoute CPU -e modelPath .../qwen3-5-4b-q4_k_m.gguf
 */
@RunWith(AndroidJUnit4::class)
class EngineRouteOnDeviceTest {

    companion object {
        const val TAG = "AIH-ROUTE-TEST"
        const val DEFAULT_MODEL = "/data/local/tmp/aih/qwen36-35b-a3b-iq4nl.gguf"
        const val DEFAULT_PROMPT = "中国的首都是哪里？只回答城市名。"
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

    private fun keepAlive() {
        val cmp = "${context.packageName}/${KeepAliveActivity::class.java.name}"
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("am start -n $cmp").close()
        val deadline = System.currentTimeMillis() + 20_000
        while (!KeepAliveActivity.launched && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertTrue(KeepAliveActivity.launched, "保活 Activity 未能启动（查 logcat MIUI 拦截）")
    }

    @Test
    fun autoRouteChoosesAndStreams() {
        keepAlive()
        val modelPath = arg("modelPath", DEFAULT_MODEL)
        val expectRoute = arg("expectRoute", "NPU")
        val nCtx = arg("nCtx", "256").toInt()
        val nBatch = arg("nBatch", "128").toInt()
        val maxTokens = arg("maxTokens", "4").toInt()
        val promptText = arg("prompt", DEFAULT_PROMPT)
        // 测试侧模拟低内存设备（>0 时覆盖可用内存），用于验证「NPU 存在但预算不足 → CPU」。
        val fakeAvailableMb = arg("fakeAvailableMb", "0").toLong()

        val model = File(modelPath)
        assertTrue(model.isFile, "模型不存在：$modelPath")

        val report = JSONObject()
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("abi", Build.SUPPORTED_ABIS.first())
                .put("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL))
            .put("modelPath", modelPath)
            .put("modelBytes", model.length())
            .put("nCtx", nCtx)
            .put("nBatch", nBatch)
            .put("expectRoute", expectRoute)
            .put("fakeAvailableMb", fakeAvailableMb)
            .put("memBeforeLoad", memSnapshot())

        LlamaBridge.ensureLoaded(context.applicationInfo.nativeLibraryDir)
        val devicesJson = LlamaBridge.nativeDevices()
        report.put("devices", JSONArray(devicesJson))

        val engine = LocalCompletionEngine(
            LocalEngineConfig(
                modelPath = modelPath,
                nCtx = nCtx,
                nThreads = 4,
                nBatch = nBatch,
                npuPolicy = NpuPolicy.AUTO,
                nativeLibDir = context.applicationInfo.nativeLibraryDir,
                deviceSnapshot = {
                    if (fakeAvailableMb > 0) {
                        MoeMemoryPlanner.DeviceMemorySnapshot(
                            physicalBytes = 15L * 1024 * 1024 * 1024,
                            availableBytes = fakeAvailableMb * 1024 * 1024,
                            footprintBytes = 0L,
                        )
                    } else {
                        DeviceProfile.snapshot(context)
                    }
                },
            )
        )
        try {
            val tLoad = System.currentTimeMillis()
            val info = runBlocking { engine.load() }
            val loadMs = System.currentTimeMillis() - tLoad
            val choice = engine.lastBackendChoice
            assertTrue(choice != null, "load 后 lastBackendChoice 不应为 null")

            report.put("loadMs", loadMs)
            report.put("modelInfo", JSONObject(info))
            report.put("route", JSONObject()
                .put("kind", choice!!.kind.name)
                .put("nGpuLayers", choice.nGpuLayers)
                .put("deviceName", choice.deviceName ?: "")
                .put("reason", choice.reason)
                .put("env", JSONObject(choice.env)))
            report.put("memAfterLoad", memSnapshot())
            Log.i(TAG, "ROUTE kind=${choice.kind} layers=${choice.nGpuLayers} load=${loadMs}ms reason=${choice.reason}")

            assertEquals(expectRoute, choice.kind.name, "后端路线与预期不符：${choice.reason}")
            if (expectRoute == "NPU") {
                assertTrue(choice.nGpuLayers > 0 && choice.nGpuLayers < BackendSelector.NPU_GPU_LAYERS,
                    "35B 应被层预算裁到 <99 层：${choice.nGpuLayers}")
            } else {
                assertEquals(0, choice.nGpuLayers, "CPU 路线 nGpuLayers 应为 0")
            }

            val request = GenerateRequest(
                model = "route-test",
                messages = listOf(ChatMessage(Role.USER, promptText)),
                sampling = SamplingParams(maxTokens = maxTokens, temperature = 0f, topK = 1, topP = 1f, repeatPenalty = 1f, seed = 42),
                contextLimit = nCtx,
            )
            val tokenTimes = JSONArray()
            val ttft = AtomicLong(-1)
            val t0 = System.currentTimeMillis()
            val chunks = runBlocking {
                engine.stream(request)
                    .onEach { c ->
                        if (c is StreamChunk.TextDelta) {
                            tokenTimes.put(System.currentTimeMillis() - t0)
                            if (ttft.get() < 0) ttft.set(System.currentTimeMillis() - t0)
                        }
                    }
                    .toList()
            }
            val wall = System.currentTimeMillis() - t0
            val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            val usage = chunks.filterIsInstance<StreamChunk.Usage>().lastOrNull()
            val finish = chunks.filterIsInstance<StreamChunk.Finish>().lastOrNull()
            val errors = chunks.filterIsInstance<StreamChunk.Error>()
            val gen = usage?.usage?.outputTokens ?: tokenTimes.length()
            val steady = if (tokenTimes.length() > 1) {
                val span = tokenTimes.getLong(tokenTimes.length() - 1) - tokenTimes.getLong(0)
                if (span > 0) (tokenTimes.length() - 1) * 1000.0 / span else -1.0
            } else {
                -1.0
            }
            report.put("stream", JSONObject()
                .put("wallMs", wall)
                .put("ttftMs", ttft.get())
                .put("steadyTokPerSec", steady)
                .put("tokenTimesMs", tokenTimes)
                .put("generatedTokens", gen)
                .put("finish", finish?.reason?.name ?: "")
                .put("text", text)
                .put("errors", errors.joinToString { it.failure.message }))
            Log.i(TAG, "STREAM finish=${finish?.reason} tokens=$gen steady=$steady text=$text")
            assertTrue(errors.isEmpty(), "流中不应有 Error：$errors")
            assertTrue(text.isNotBlank(), "应产出文本")
        } finally {
            runBlocking { engine.unload() }
            val json = report.toString(1)
            File(context.filesDir, "engine-route-report.json").writeText(json)
            val status = Bundle().apply { putString("report", json) }
            InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
            Log.i(TAG, "REPORT ${context.filesDir}/engine-route-report.json")
            KeepAliveActivity.instance?.finish()
        }
    }
}
