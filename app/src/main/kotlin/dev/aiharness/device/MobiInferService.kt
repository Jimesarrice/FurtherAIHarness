package dev.aiharness.device

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import dalvik.system.PathClassLoader
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors

/** The app process can stop this worker even while native prefill is blocking. */
class MobiInferService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private var generating = false
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { command ->
        if (command.what != START) return@Handler false
        val reply = command.replyTo ?: return@Handler true
        if (generating) {
            send(reply, ERROR, Bundle().apply { putString("error", "Qwen4 正在生成，请稍后重试。") })
        } else {
            generating = true
            val args = command.data
            worker.execute { runRequest(args, reply) }
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }

    private fun runRequest(args: Bundle, reply: Messenger) {
        try {
            Qwen4MobiModel.runtimeError(this)?.let { error(it) }
            val model = Qwen4MobiModel(this)
            check(model.ready()) { Qwen4MobiModel.IMPORT_REQUIRED }
            val context = args.getInt("context")
            val maxTokens = args.getInt("limit")
            require(context in 1024..Qwen4MobiModel.contextLimit && maxTokens in 1..MAX_OUTPUT_TOKENS) {
                "Qwen4 上下文或输出长度参数无效。"
            }
            val input = requireNotNull(args.getByteArray("input")) { "缺少 Qwen4 请求正文。" }
            require(input.size in 1..MAX_REQUEST_BYTES) { "Qwen4 请求正文长度无效。" }

            val libDir = File(codeCacheDir, "mobiinfer").apply { mkdirs() }
            val assetDir = "mobiinfer/lib/arm64-v8a"
            for (name in assets.list(assetDir).orEmpty()) {
                require(name.matches(Regex("lib[+a-zA-Z0-9._-]+\\.so")))
                val target = File(libDir, name)
                assets.open("$assetDir/$name").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            Os.setenv("MOBIINFER_OMP_BLOCKTIME_MS", "200", true)
            Os.setenv("MOBIINFER_HTP_SESSIONS", "1", true)
            Os.setenv("LLAMA_MOE_O_DIRECT", "0", true)
            val keyOnly = context > Qwen4MobiModel.STANDARD_CONTEXT
            if (keyOnly) Os.setenv("MOBIINFER_QWEN4_KV", "k-only", true)
            Log.i(TAG, "start ctx=$context index_k_only=$keyOnly request_bytes=${input.size} max_output=$maxTokens")
            val loader = PathClassLoader(applicationInfo.sourceDir, libDir.path, classLoader.parent)
            val engine = MobiInferNative(loader)
            engine.call<Unit>("init", libDir.path)
            // Let the native loader decide whether it can run these weights on the active backend.
            val loadStart = SystemClock.elapsedRealtime()
            engine.check("load", model.dense.path, File(model.root, Qwen4MobiModel.EXPERTS).path, MEMORY_BUDGET_MB, context)
            engine.check("prepare")
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            engine.call<Unit>("setEnableThinkingNative", false)
            engine.call<Unit>("resetPerformanceStatsNative")
            val start = SystemClock.elapsedRealtime()
            engine.check("processChatRequestUtf8", input, maxTokens)
            var first = -1L
            while (true) {
                val event = engine.call<ByteArray?>("generateNextChatEventUtf8") ?: break
                if (first < 0) first = SystemClock.elapsedRealtime() - start
                send(reply, EVENT, Bundle().apply { putByteArray("event", event) })
            }
            val timing = engine.call<DoubleArray>("readPerformanceStatsNative")
            check(timing.size >= 4 && timing[1] > 0 && first >= 0) { "Qwen4 未生成可用的回复或工具调用。" }
            check(!engine.call<Boolean>("wasContextTruncatedNative")) { "Qwen4 上下文已截断，请缩短输入。" }
            Log.i(TAG, "ctx=$context load_ms=$loadMs prompt_tokens=${timing[1].toInt()} " +
                "prefill_ms=${timing[0]} decode_tokens=${timing[3].toInt()} decode_ms=${timing[2]} " +
                "ttft_ms=$first request_ms=${SystemClock.elapsedRealtime() - start}")
            send(reply, DONE, Bundle().apply {
                putInt("input", timing[1].toInt())
                putInt("output", timing[3].toInt())
                putBoolean("limited", timing[3] >= maxTokens)
            })
        } catch (e: Exception) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            val detail = cause.message.orEmpty()
            val budget = CONTEXT_LIMIT_ERROR.matchEntire(detail)?.destructured
            val message = if (budget != null) {
                val (prompt, output, window) = budget
                Log.w(TAG, "context_limit prompt_tokens=$prompt output_tokens=$output ctx=$window")
                "Qwen4 输入 $prompt token 与输出预算 $output token 超出 $window token 上下文，请缩短消息或减少工具。"
            } else if (cause is IllegalStateException || cause is IllegalArgumentException) {
                detail.take(256)
            } else "Qwen4 推理失败（${cause.javaClass.simpleName}）。"
            runCatching { send(reply, ERROR, Bundle().apply { putString("error", message) }) }
        } catch (e: LinkageError) {
            Log.e(TAG, "MobiInfer link failed", e)
            runCatching { send(reply, ERROR, Bundle().apply { putString("error", "MobiInfer 原生库加载失败。") }) }
        }
    }

    private fun send(reply: Messenger, what: Int, payload: Bundle) {
        reply.send(Message.obtain(null, what).apply { data = payload })
    }

    companion object {
        const val PROCESS_SUFFIX = ":mobiinfer"
        const val MAX_REQUEST_BYTES = 384 * 1024
        const val MAX_OUTPUT_TOKENS = 2048
        const val START = 1
        const val EVENT = 2
        const val DONE = 3
        const val ERROR = 4
        private const val TAG = "AIH-MOBIINFER"
        private val CONTEXT_LIMIT_ERROR = Regex(
            """Qwen4 context limit exceeded: prompt (\d+) \+ output (\d+) \+ 1 reserved token exceeds (\d+)""",
        )
        // Leave memory for Android and the host app while long prompts are in flight.
        private const val MEMORY_BUDGET_MB = 8000
    }
}

private class MobiInferNative(loader: ClassLoader) {
    private val type = loader.loadClass("com.mobiinfer.demo.LlamaEngine")
    private val engine = type.getDeclaredConstructor().newInstance()
    private val methods = type.declaredMethods.associateBy { it.name }

    @Suppress("UNCHECKED_CAST")
    fun <T> call(name: String, vararg args: Any?): T = methods.getValue(name).invoke(engine, *args) as T

    fun check(name: String, vararg args: Any?) {
        val status = call<Int>(name, *args)
        check(status == 0) { "Qwen4 $name 失败（$status）。" }
    }
}
