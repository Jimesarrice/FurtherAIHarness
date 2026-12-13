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
import dev.aiharness.core.engine.Role
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue

/**
 * 35B-A3B（整模型）Hexagon NPU 部分 offload 实测。
 *
 * 用途：回答「NPU 解码在 35B-A3B 上有没有收益」。模型 19.78GB 远超单 Hexagon
 * session（~3.5GB VA），不能全 offload；本测试按 nGpuLayers 逐层 offload，
 * 用同一 no-think prompt 测墙钟与 tok/s。nGpuLayers=0 即同构建 CPU 基线。
 *
 * 前提：androidTest APK 用 NPU 预编译库构建
 *   gradle :engine:local:assembleDebugAndroidTest -Paih.npu.prebuilt=<root>/npu-out/jniLibs
 * 该构建为官方 llama.cpp 后端（不含 MoE-SSD），故只能测整模型，不能测 LES。
 */
@RunWith(AndroidJUnit4::class)
class Npu35bOnDeviceTest {

    companion object {
        const val TAG = "AIH-NPU35B-TEST"
        const val DEFAULT_MODEL = "/data/local/tmp/aih/qwen36-35b-a3b-iq4nl.gguf"
        const val PROMPT = "中国的首都是哪里？只回答城市名。"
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
    fun npuPartialOffloadDecode() {
        keepAlive()
        val modelPath = arg("modelPath", DEFAULT_MODEL)
        val nGpuLayers = arg("nGpuLayers", "1").toInt()
        val nCtx = arg("nCtx", "256").toInt()
        val nBatch = arg("nBatch", "128").toInt()
        val nThreads = arg("nThreads", "4").toInt()
        val maxTokens = arg("maxTokens", "4").toInt()
        val expectLoad = arg("expectLoad", "1") == "1"
        val promptText = arg("prompt", PROMPT)

        val report = JSONObject()
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("abi", Build.SUPPORTED_ABIS.first())
                .put("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL))
            .put("modelPath", modelPath)
            .put("nGpuLayers", nGpuLayers)
            .put("nCtx", nCtx)
            .put("nBatch", nBatch)
            .put("maxTokens", maxTokens)
            .put("memBeforeLoad", memSnapshot())

        val modelFile = File(modelPath)
        assertTrue(modelFile.isFile, "模型不存在：$modelPath")
        report.put("modelBytes", modelFile.length())

        LlamaBridge.ensureLoaded(context.applicationInfo.nativeLibraryDir)
        val devicesJson = LlamaBridge.nativeDevices()
        report.put("devices", JSONArray(devicesJson))
        val devices = BackendSelector.parseDevices(devicesJson)
        val hex = devices.firstOrNull { it.isHexagon }
        report.put("hexagonPresent", hex != null)
        Log.i(TAG, "PROBE devices=$devicesJson")

        var handle = 0L
        try {
            val tLoad = System.currentTimeMillis()
            handle = LlamaBridge.nativeLoadModel(
                modelPath, null, 256, nCtx, nThreads, nBatch, nBatch,
                true, false, nGpuLayers, emptyArray(), emptyArray(),
            )
            val loadMs = System.currentTimeMillis() - tLoad
            report.put("loadMs", loadMs)
            report.put("loadOk", handle != 0L)
            report.put("memAfterLoad", memSnapshot())
            Log.i(TAG, "LOAD nGpuLayers=$nGpuLayers ok=${handle != 0L} ${loadMs}ms")

            if (handle != 0L) {
                report.put("modelInfo", JSONObject(LlamaBridge.nativeModelInfo(handle)))

                val prompt = LocalPromptBuilder.build(
                    listOf(ChatMessage(Role.USER, promptText)),
                    thinkingSuffix = LocalPromptBuilder.ASSISTANT_NO_THINKING,
                )
                val sb = StringBuilder()
                val doneReason = AtomicInteger(-1)
                val genTokens = AtomicInteger(-1)
                val promptTokens = AtomicInteger(-1)
                val error = StringBuilder()
                val latch = CountDownLatch(1)
                val t0 = System.currentTimeMillis()
                val tokenTimes = JSONArray()
                val rc = LlamaBridge.nativeGenerate(
                    handle, prompt, maxTokens, 0f, 1, 1f, 1f, 42,
                    object : LlamaBridge.TokenCallback {
                        override fun onToken(text: String) {
                            sb.append(text)
                            tokenTimes.put(System.currentTimeMillis() - t0)
                        }
                        override fun onDone(reason: Int, pt: Int, gt: Int) {
                            doneReason.set(reason); promptTokens.set(pt); genTokens.set(gt); latch.countDown()
                        }
                        override fun onError(message: String) {
                            error.append(message); latch.countDown()
                        }
                    },
                )
                assertTrue(latch.await(900, TimeUnit.SECONDS), "生成超时（900s）")
                val wall = System.currentTimeMillis() - t0
                val text = sb.toString()
                val tps = if (genTokens.get() > 0 && wall > 0) genTokens.get() * 1000.0 / wall else -1.0
                val ttft = if (tokenTimes.length() > 0) tokenTimes.getLong(0) else -1L
                val steady = if (tokenTimes.length() > 1) {
                    val span = tokenTimes.getLong(tokenTimes.length() - 1) - tokenTimes.getLong(0)
                    if (span > 0) (tokenTimes.length() - 1) * 1000.0 / span else -1.0
                } else {
                    -1.0
                }
                report.put("stream", JSONObject()
                    .put("rc", rc)
                    .put("doneReason", doneReason.get())
                    .put("wallMs", wall)
                    .put("ttftMs", ttft)
                    .put("steadyTokPerSec", steady)
                    .put("tokenTimesMs", tokenTimes)
                    .put("promptTokens", promptTokens.get())
                    .put("generatedTokens", genTokens.get())
                    .put("tokPerSec", tps)
                    .put("text", text)
                    .put("error", error.toString()))
                Log.i(TAG, "STREAM nGpuLayers=$nGpuLayers rc=$rc reason=${doneReason.get()} " +
                    "tokens=${genTokens.get()} wall=${wall}ms tok/s=$tps text=$text")
                assertTrue(rc == LlamaBridge.GEN_OK, "nativeGenerate rc=$rc error=$error")
                assertTrue(text.isNotBlank(), "应产出文本")
            } else {
                report.put("loadError", "nativeLoadModel 返回 0（细节见 logcat）")
            }
        } finally {
            if (handle != 0L) LlamaBridge.nativeUnload(handle)
            val json = report.toString(1)
            File(context.filesDir, "npu35b-report.json").writeText(json)
            val status = Bundle().apply { putString("report", json) }
            InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
            Log.i(TAG, "NPU35B REPORT ${context.filesDir}/npu35b-report.json")
            KeepAliveActivity.instance?.finish()
        }

        if (expectLoad) {
            assertTrue(report.optBoolean("loadOk"), "NPU 加载失败：${report.optString("loadError")}")
        }
    }
}
