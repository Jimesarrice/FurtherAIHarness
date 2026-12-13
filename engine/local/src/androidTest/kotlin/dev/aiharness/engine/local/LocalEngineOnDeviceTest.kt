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
import org.json.JSONObject
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 批次四：真机本地部署运行测试（Qwen3.5-4B Q4_K_M GGUF）。
 *
 * 通道说明：:app 在 M0 不依赖 :engine:local；本 androidTest APK 自带引擎全部
 * .so（含 libc++_shared），是 M4 集成前验证端侧全链的正式通道。
 *
 * 运行：scripts/run-device-local-test.sh（push 模型 → 装测试 APK → am instrument）。
 *
 * 覆盖：
 *   test1 加载（LocalCompletionEngine.load 全链：env 装配 → nativeLoadModel）
 *   test2 引擎流式生成（默认 ChatML，思考开；Flow<StreamChunk> 全事件 + TTFT/tok/s）
 *   test3 桥级第二会话 + 空 think 前缀（思考关，验证 GGUF 模板 off 分支）
 *   test4 生成中取消（nativeCancel → DONE_CANCELLED）
 *   test5 卸载 + 汇总报告落盘（filesDir/local-engine-report.json）
 *
 * test3/test4 用 nativeLoadModel 另开会话而非复用引擎句柄：引擎不暴露 handle
 * （产线代码不为测试开洞）；mmap 开启时两份会话共享权重页缓存，额外内存只有
 * KV/计算缓冲。报告同时经 Logcat(TAG=AIH-LOCAL-TEST) 与 instrumentation status 输出。
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LocalEngineOnDeviceTest {

    companion object {
        const val TAG = "AIH-LOCAL-TEST"
        const val DEFAULT_MODEL_PATH = "/data/local/tmp/aih/qwen3-5-4b-q4_k_m.gguf"
        const val DEFAULT_MODEL_SIZE = 2707514144L

        // think 开标签用字符码构造：工具链写入/显示层会吞掉标签样字面量（台账 §6.12）。
        val THINK_OPEN: String = "${60.toChar()}think${62.toChar()}"

        private var engine: LocalCompletionEngine? = null
        private var bridgeHandle: Long = 0L
        private val report = JSONObject()
        private var modelPath = DEFAULT_MODEL_PATH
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

    @Test
    fun test1_loadModel() {
        // 先使本进程前台化（HyperOS 冻结无可见 Activity 的 instrument 进程，
        // 台账 §6.10/§6.11）；test5 收尾 finish。MIUI 连应用进程的后台
        // startActivity 都拦（MIUILOG- Permission Denied Activity / Abort
        // background activity starts，startActivitySync 45s 超时实测），
        // 故经 UiAutomation 以 shell 身份 am start 拉起（KeepAliveActivity
        // 为此 exported=true；shell 通道已用 AndroidX EmptyActivity 实证）。
        val cmp = "${context.packageName}/${KeepAliveActivity::class.java.name}"
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("am start -n $cmp").close()
        val keepAliveDeadline = System.currentTimeMillis() + 20_000
        while (!KeepAliveActivity.launched && System.currentTimeMillis() < keepAliveDeadline) {
            Thread.sleep(200)
        }
        assertTrue(KeepAliveActivity.launched, "保活 Activity 未能启动（查 logcat 是否仍被 MIUI 拦截）")
        Log.i(TAG, "KEEPALIVE started via shell am start")

        modelPath = arg("modelPath", DEFAULT_MODEL_PATH)
        val nCtx = arg("nCtx", "4096").toInt()
        val nThreads = arg("nThreads", "4").toInt()
        val expectedSize = arg("expectedSize", DEFAULT_MODEL_SIZE.toString()).toLong()

        val file = File(modelPath)
        assertTrue(file.exists(), "模型文件不存在：$modelPath（先 adb push）")
        assertTrue(file.canRead(), "应用无法读取 $modelPath（SELinux/DAC？改用 /sdcard 通道）")
        assertTrue(file.length() == expectedSize, "模型尺寸不符：${file.length()} != $expectedSize")

        report.put("device", JSONObject()
            .put("model", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_ABIS.first())
            .put("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL))
        report.put("memBeforeLoad", memSnapshot())
        report.put("modelPath", modelPath)
        report.put("modelBytes", file.length())
        report.put("nCtx", nCtx)
        report.put("nThreads", nThreads)

        val config = LocalEngineConfig(
            modelPath = modelPath,
            nCtx = nCtx,
            nThreads = nThreads,
            nBatch = 2048,
            nGpuLayers = 0,
            useMlock = false,
            nativeLibDir = context.applicationInfo.nativeLibraryDir,
        )
        val eng = LocalCompletionEngine(config)
        val t0 = System.currentTimeMillis()
        val info = runBlocking { eng.load() }
        val loadMs = System.currentTimeMillis() - t0

        assertTrue(eng.isLoaded, "load() 后 isLoaded 应为 true")
        engine = eng
        report.put("loadMs", loadMs)
        report.put("modelInfo", JSONObject(info))
        report.put("memAfterLoad", memSnapshot())
        Log.i(TAG, "LOAD OK ${loadMs}ms info=$info")
    }

    @Test
    fun test2_streamDefaultThinking() {
        val eng = engine ?: error("test1 未成功加载")
        val maxTokens = arg("maxTokens", "768").toInt()
        val request = GenerateRequest(
            model = "qwen35-4b-q4_k_m",
            messages = listOf(ChatMessage(Role.USER, "用一句话介绍你自己。")),
            sampling = SamplingParams(maxTokens = maxTokens, temperature = 0.7f, topK = 100, topP = 0.95f, repeatPenalty = 1.03f, seed = 42),
            contextLimit = 4096,
        )

        val t0 = System.currentTimeMillis()
        val ttftMs = AtomicLong(-1)
        val chunks = runBlocking {
            eng.stream(request)
                .onEach { c ->
                    if (ttftMs.get() < 0 && (c is StreamChunk.TextDelta)) {
                        ttftMs.set(System.currentTimeMillis() - t0)
                    }
                }
                .toList()
        }
        val wall = System.currentTimeMillis() - t0

        val errors = chunks.filterIsInstance<StreamChunk.Error>()
        assertTrue(errors.isEmpty(), "流中不应有 Error：$errors")
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().singleOrNull()
        assertTrue(text.isNotBlank(), "应产出文本")

        val genTokens = usage?.usage?.outputTokens ?: -1
        val tokPerSec = if (genTokens > 0 && wall > 0) genTokens * 1000.0 / wall else -1.0

        report.put("streamDefault", JSONObject()
            .put("maxTokens", maxTokens)
            .put("wallMs", wall)
            .put("ttftMs", ttftMs.get())
            .put("finishReason", finish.reason.name)
            .put("promptTokens", usage?.usage?.inputTokens ?: -1)
            .put("generatedTokens", genTokens)
            .put("tokPerSec", tokPerSec)
            .put("chunkCount", chunks.size)
            .put("thinkingTagsPresent", text.contains(THINK_OPEN))
            .put("text", text))
        Log.i(TAG, "STREAM OK ${wall}ms ttft=${ttftMs.get()}ms finish=${finish.reason} tokens=$genTokens tok/s=$tokPerSec")
        logLong(TAG, "STREAM TEXT: $text")
    }

    @Test
    fun test3_noThinkSecondSession() {
        val nCtx = arg("bridgeCtx", "2048").toInt()
        val nThreads = arg("nThreads", "4").toInt()
        val nPredict = arg("noThinkTokens", "256").toInt()

        val tLoad = System.currentTimeMillis()
        val h = LlamaBridge.nativeLoadModel(
            modelPath, null, 256, nCtx, nThreads, 512, 512,
            true, false, 0, emptyArray(), emptyArray(),
        )
        assertTrue(h != 0L, "桥级第二会话加载失败（见 logcat）")
        bridgeHandle = h
        report.put("bridgeSession", JSONObject()
            .put("loadMs", System.currentTimeMillis() - tLoad)
            .put("nCtx", nCtx)
            .put("memAfter", memSnapshot()))

        val prompt = LocalPromptBuilder.build(
            listOf(ChatMessage(Role.USER, "中国的首都是哪里？只回答城市名。")),
            thinkingSuffix = LocalPromptBuilder.ASSISTANT_NO_THINKING,
        )
        val sb = StringBuilder()
        val doneReason = AtomicInteger(-1)
        val genTokens = AtomicInteger(-1)
        val promptTokens = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        val t0 = System.currentTimeMillis()
        val rc = LlamaBridge.nativeGenerate(
            h, prompt, nPredict, 0.7f, 100, 0.95f, 1.03f, 42,
            object : LlamaBridge.TokenCallback {
                override fun onToken(text: String) { sb.append(text) }
                override fun onDone(reason: Int, pt: Int, gt: Int) {
                    doneReason.set(reason); promptTokens.set(pt); genTokens.set(gt); latch.countDown()
                }
                override fun onError(message: String) {
                    Log.e(TAG, "noThink error: $message"); latch.countDown()
                }
            },
        )
        assertTrue(latch.await(180, TimeUnit.SECONDS), "noThink 生成超时")
        val wall = System.currentTimeMillis() - t0
        val text = sb.toString()
        Log.i(TAG, "NOTHINK rc=$rc reason=${doneReason.get()} ${wall}ms text=$text")

        assertEquals(LlamaBridge.GEN_OK, rc, "nativeGenerate 返回码")
        assertTrue(text.isNotBlank(), "思考关应直接产出正文")
        assertTrue(!text.contains(THINK_OPEN), "off 分支不应出现 think 标签：$text")
        val tokPerSec = if (genTokens.get() > 0) genTokens.get() * 1000.0 / wall else -1.0
        report.put("noThink", JSONObject()
            .put("rc", rc)
            .put("doneReason", doneReason.get())
            .put("wallMs", wall)
            .put("promptTokens", promptTokens.get())
            .put("generatedTokens", genTokens.get())
            .put("tokPerSec", tokPerSec)
            .put("text", text))
    }

    @Test
    fun test4_cancelMidGeneration() {
        val h = bridgeHandle
        assertTrue(h != 0L, "test3 未建立桥级会话")
        val prompt = LocalPromptBuilder.build(
            listOf(ChatMessage(Role.USER, "请从1数到2000，每个数字占一行，不要停。")),
        )
        val firstToken = CountDownLatch(1)
        val done = CountDownLatch(1)
        val reason = AtomicInteger(-1)
        val rc = AtomicInteger(-1)
        val tokens = AtomicInteger(0)
        val worker = Thread {
            rc.set(
                LlamaBridge.nativeGenerate(
                    h, prompt, 8192, 0.7f, 100, 0.95f, 1.03f, 7,
                    object : LlamaBridge.TokenCallback {
                        override fun onToken(text: String) {
                            tokens.incrementAndGet()
                            firstToken.countDown()
                        }
                        override fun onDone(r: Int, pt: Int, gt: Int) { reason.set(r); done.countDown() }
                        override fun onError(message: String) { Log.e(TAG, "cancel error: $message"); done.countDown() }
                    },
                )
            )
        }
        val t0 = System.currentTimeMillis()
        worker.start()
        assertTrue(firstToken.await(180, TimeUnit.SECONDS), "应产出首 token")
        LlamaBridge.nativeCancel(h)
        assertTrue(done.await(60, TimeUnit.SECONDS), "取消后应在 token 边界退出")
        worker.join(15_000)
        val wall = System.currentTimeMillis() - t0

        assertEquals(LlamaBridge.GEN_OK, rc.get(), "取消路径 nativeGenerate 应返回 GEN_OK")
        assertEquals(LlamaBridge.DONE_CANCELLED, reason.get(), "onDone 原因应为 DONE_CANCELLED")
        report.put("cancel", JSONObject()
            .put("rc", rc.get())
            .put("doneReason", reason.get())
            .put("tokensBeforeCancel", tokens.get())
            .put("wallMs", wall))
        Log.i(TAG, "CANCEL OK tokens=${tokens.get()} ${wall}ms")

        LlamaBridge.nativeUnload(h)
        bridgeHandle = 0L
    }

    @Test
    fun test5_unloadAndReport() {
        val eng = engine
        if (eng != null) {
            runBlocking { eng.unload() }
            assertTrue(!eng.isLoaded, "unload 后 isLoaded 应为 false")
        }
        if (bridgeHandle != 0L) {
            LlamaBridge.nativeUnload(bridgeHandle)
            bridgeHandle = 0L
        }
        report.put("memAfterUnload", memSnapshot())
        val json = report.toString(1)
        File(context.filesDir, "local-engine-report.json").writeText(json)
        logLong(TAG, "REPORT-BEGIN\n$json\nREPORT-END")
        val status = Bundle()
        status.putString("report", json)
        InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
        Log.i(TAG, "REPORT WRITTEN ${context.filesDir}/local-engine-report.json")
        KeepAliveActivity.instance?.finish()
    }
}