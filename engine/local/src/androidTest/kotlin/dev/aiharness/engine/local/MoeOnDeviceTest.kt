package dev.aiharness.engine.local

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.engine.local.moe.MoeConfig
import dev.aiharness.engine.local.moe.MoeModelProfile
import dev.aiharness.engine.local.moe.PrewarmTables
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertTrue

/**
 * 35B-A3B（MiniCPM-V 4.7 LES，MoE-SSD）真机加载 + 流式生成冒烟测试。
 *
 * 目的：回答「35B-A3B 能否在本机跑起来」，不做质量评估。
 * 运行（模型与 experts 先 adb push）：
 *   adb shell am instrument -w -r \
 *     -e modelPath /data/local/tmp/aih/minicpm35b/<main>.gguf \
 *     -e expertsDir /data/local/tmp/aih/minicpm35b/experts \
 *     -e nCtx 512 -e maxTokens 16 \
 *     -e class dev.aiharness.engine.local.MoeOnDeviceTest \
 *     dev.aiharness.engine.local.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class MoeOnDeviceTest {

    companion object {
        const val TAG = "AIH-MOE-TEST"
        const val DEFAULT_MODEL = "/data/local/tmp/aih/minicpm35b/MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf"
        const val DEFAULT_EXPERTS = "/data/local/tmp/aih/minicpm35b/experts"
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun arg(key: String, default: String): String =
        InstrumentationRegistry.getArguments().getString(key) ?: default

    @Test
    fun loadAndStream35B() {
        val cmp = "${context.packageName}/${KeepAliveActivity::class.java.name}"
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("am start -n $cmp").close()
        val deadline = System.currentTimeMillis() + 20_000
        while (!KeepAliveActivity.launched && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
        }
        assertTrue(KeepAliveActivity.launched, "保活 Activity 未启动")

        val modelPath = arg("modelPath", DEFAULT_MODEL)
        val expertsDir = arg("expertsDir", DEFAULT_EXPERTS)
        val nCtx = arg("nCtx", "512").toInt()
        val nThreads = arg("nThreads", "4").toInt()
        val nBatch = arg("nBatch", "512").toInt()
        val maxTokens = arg("maxTokens", "16").toInt()
        val rounds = arg("rounds", "1").toInt().coerceAtLeast(1)
        val promptText = arg("prompt", "你好，请只回答一个字：好")
        val slotBank = arg("slotBank", "256").toInt()
        val prefetchDepth = arg("prefetchDepth", "8").toInt()
        val ioThreads = arg("ioThreads", "4").toInt()
        val prewarmLevel = arg("prewarmLevel", "0").toInt()
        val prewarmTableId = arg("prewarmTableId", "1").toInt()
        val cacheWindowArg = arg("cacheWindow", "0").toInt()
        val prewarmDir = File(context.filesDir, "prewarm")
        val prewarmSource = PrewarmTables.TableSource { tag ->
            runCatching {
                context.assets.open("prewarm/$tag.txt").bufferedReader().use { it.readText() }
            }.getOrNull()
        }

        val model = File(modelPath)
        assertTrue(model.isFile, "主模型不存在：$modelPath")
        // expertsDir 留空或 dense=1 = 稠密/整模型路径（大模型 mmap 全驻留测试）。
        val dense = InstrumentationRegistry.getArguments().getString("dense") == "1" || expertsDir.isBlank()
        val expertFiles = if (dense) {
            0
        } else {
            assertTrue(File(expertsDir, "manifest.json").isFile, "experts manifest 不存在：$expertsDir")
            File(expertsDir).listFiles()?.count { it.name.startsWith("layer_") } ?: 0
        }
        assertTrue(dense || expertFiles >= 1, "experts 分片缺失：$expertsDir")

        val report = JSONObject()
            .put("modelBytes", model.length())
            .put("expertsDir", expertsDir)
            .put("dense", dense)
            .put("expertFiles", expertFiles)
            .put("nCtx", nCtx)
            .put("nThreads", nThreads)
            .put("maxTokens", maxTokens)
            .put("prompt", promptText)
            .put("requested", JSONObject()
                .put("slotBank", slotBank)
                .put("prefetchDepth", prefetchDepth)
                .put("prewarmLevel", prewarmLevel)
                .put("prewarmTableId", prewarmTableId)
                .put("cacheWindow", cacheWindowArg)
                .put("ioThreads", ioThreads))
        report.put("memBeforeLoad", memSnapshot())

        val config = LocalEngineConfig(
            modelPath = modelPath,
            moe = if (dense) {
                MoeConfig(useMmap = true)
            } else {
                MoeConfig(
                    expertsDir = expertsDir,
                    slotBank = slotBank,
                    cacheWindowC = cacheWindowArg.takeIf { it > 0 },
                    prefetchDepth = prefetchDepth,
                    prewarmLevel = prewarmLevel,
                    prewarmTableId = prewarmTableId,
                    ioThreads = ioThreads,
                    useMmap = true,
                )
            },
            profile = if (dense) null else MoeModelProfile.MINICPM_V_4_7_35B_A3B,
            nCtx = nCtx,
            nThreads = nThreads,
            nBatch = nBatch,
            nGpuLayers = 0,
            npuPolicy = NpuPolicy.CPU_ONLY,
            nativeLibDir = context.applicationInfo.nativeLibraryDir,
            deviceSnapshot = { DeviceProfile.snapshot(context) },
            prewarmSource = prewarmSource.takeIf { prewarmLevel > 0 },
            prewarmDir = prewarmDir.takeIf { prewarmLevel > 0 },
        )
        val engine = LocalCompletionEngine(config)
        val t0 = System.currentTimeMillis()
        val info = runBlocking { engine.load() }
        val loadMs = System.currentTimeMillis() - t0
        assertTrue(engine.isLoaded, "load() 后 isLoaded 应为 true")
        report.put("loadMs", loadMs).put("modelInfo", JSONObject(info))
        report.put("memAfterLoad", memSnapshot())
        engine.lastMoePlan?.let { p ->
            report.put("plan", JSONObject()
                .put("slotBank", p.slotBank)
                .put("cacheWindowC", p.cacheWindowC)
                .put("prefetchDepth", p.prefetchDepth)
                .put("prewarmLevel", p.prewarmLevel)
                .put("prewarmTableId", p.prewarmTableId)
                .put("windowMiB", p.windowMiB)
                .put("reserveMiB", p.reserveMiB)
                .put("budgetMiB", p.budgetMiB)
                .put("notes", p.notes.joinToString("; ")))
        }
        report.put("prewarmDirFiles", prewarmDir.listFiles()?.joinToString(",") { it.name }.orEmpty())
        Log.i(TAG, "MOE LOAD OK ${loadMs}ms info=$info plan=${engine.lastMoePlan}")

        val request = GenerateRequest(
            model = "minicpm-v-4.7-35b-a3b",
            messages = listOf(ChatMessage(Role.USER, promptText)),
            sampling = SamplingParams(maxTokens = maxTokens, temperature = 0.7f, seed = 42),
            contextLimit = nCtx,
        )
        val roundReports = JSONArray()
        var lastErrors: List<StreamChunk.Error> = emptyList()
        var lastFinish: StreamChunk.Finish? = null
        var lastText = ""
        for (round in 1..rounds) {
            if (round > 1) {
                // 每轮 prompt 都是完整历史，复用上下文前必须清 KV/GDN。
                assertTrue(runBlocking { engine.resetContext() }, "第 $round 轮上下文复位失败")
            }
            val tokenTimes = mutableListOf<Long>()
            val genStart = System.currentTimeMillis()
            val chunks = runBlocking {
                engine.stream(request)
                    .onEach { chunk ->
                        if (chunk is StreamChunk.TextDelta) {
                            tokenTimes += System.currentTimeMillis() - genStart
                        }
                    }
                    .toList()
            }
            val wall = System.currentTimeMillis() - genStart
            val errors = chunks.filterIsInstance<StreamChunk.Error>()
            val finish = chunks.filterIsInstance<StreamChunk.Finish>().lastOrNull()
            val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            val usage = chunks.filterIsInstance<StreamChunk.Usage>().lastOrNull()
            val steady = if (tokenTimes.size > 1) {
                val span = tokenTimes.last() - tokenTimes.first()
                if (span > 0) (tokenTimes.size - 1) * 1000.0 / span else -1.0
            } else {
                -1.0
            }
            val json = JSONObject()
                .put("round", round)
                .put("wallMs", wall)
                .put("ttftMs", tokenTimes.firstOrNull() ?: -1)
                .put("steadyTokPerSec", steady)
                .put("tokenTimesMs", tokenTimes.joinToString(","))
                .put("finish", finish?.reason?.name)
                .put("chunks", chunks.size)
                .put("promptTokens", usage?.usage?.inputTokens ?: -1)
                .put("generatedTokens", usage?.usage?.outputTokens ?: -1)
                .put("text", text.take(120))
                .put("errors", errors.joinToString { it.failure.message })
            roundReports.put(json)
            lastErrors = errors
            lastFinish = finish
            lastText = text
            Log.i(TAG, "MOE ROUND $round finish=$finish ${wall}ms steady=$steady ttft=${tokenTimes.firstOrNull() ?: -1}")
        }
        report.put("roundsRequested", rounds)
        report.put("rounds", roundReports)
        report.put("stream", roundReports.getJSONObject(roundReports.length() - 1))

        Log.i(TAG, "MOE STREAM lastFinish=$lastFinish rounds=$rounds text=${lastText.take(120)}")
        Log.i(TAG, "MOE REPORT ${report}")

        assertTrue(lastErrors.isEmpty(), "流中不应有 Error：$lastErrors")
        assertTrue(
            lastFinish != null && lastFinish.reason != FinishReason.ERROR,
            "流应以非 ERROR 收尾：$lastFinish",
        )

        runBlocking { engine.unload() }
        val json = report.toString(1)
        File(context.filesDir, "moe-report.json").writeText(json)
        val status = Bundle().apply { putString("report", json) }
        InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
        KeepAliveActivity.instance?.finish()
    }

    private fun memSnapshot(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return JSONObject()
            .put("totalMemMb", mi.totalMem / 1048576)
            .put("availMemMb", mi.availMem / 1048576)
            .put("lowMemory", mi.lowMemory)
    }
}
