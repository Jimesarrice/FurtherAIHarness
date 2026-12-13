package dev.aiharness.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.NATIVE_TOOL_SELECTION_NAME
import dev.aiharness.core.engine.ToolLimitedEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class MobiInferRuntime @Inject constructor(@ApplicationContext private val context: Context) {
    private val inference = Mutex()
    private var retiringWorker: CompletableDeferred<Unit>? = null

    fun engine(contextTokens: Int, beforeRun: suspend () -> Unit): CompletionEngine =
        Qwen4Engine(contextTokens, beforeRun)

    private inner class Qwen4Engine(
        private val contextTokens: Int,
        private val beforeRun: suspend () -> Unit,
    ) : CompletionEngine, ToolLimitedEngine {
        override val id = "mobiinfer:${Qwen4MobiModel.NAME}"
        override val usesNativeToolTemplate = true
        override val usesCompactSystemPrompt = true
        override val supportedToolNames = Qwen4MobiModel.CHAT_TOOLS
        private val current = java.util.concurrent.atomic.AtomicReference<Job?>(null)

        override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
            val job = checkNotNull(currentCoroutineContext()[Job])
            if (!inference.tryLock()) {
                emit(StreamChunk.Error(LlmFailure(LlmErrorCode.INFERENCE, "Qwen4 正在生成，请稍后重试。")))
                emit(StreamChunk.Finish(FinishReason.ERROR))
                return@flow
            }
            current.set(job)
            try {
                retiringWorker?.let { worker ->
                    check(withTimeoutOrNull(5_000) { worker.await() } != null) { "上一轮 Qwen4 推理进程仍在退出，请稍后重试。" }
                    retiringWorker = null
                }
                require(request.tools.all { it.name in supportedToolNames || it.name == NATIVE_TOOL_SELECTION_NAME }) {
                    "此 Qwen4 设备配置只能使用已启用的文档、搜索及基础工具。"
                }
                val encoded = MobiInferChatProtocol.encode(request)
                require(encoded.size <= MobiInferService.MAX_REQUEST_BYTES) { "Qwen4 输入过大，请缩短消息。" }
                beforeRun()
                val effective = minOf(contextTokens, request.contextLimit).coerceIn(1024, Qwen4MobiModel.contextLimit)
                val cap = if (request.tools.isEmpty()) 512 else MobiInferService.MAX_OUTPUT_TOKENS
                val limit = request.sampling.maxTokens.takeIf { it > 0 }?.coerceAtMost(cap) ?: cap
                val offeredTools = request.tools.mapTo(hashSetOf()) { it.name }
                runWorker(encoded, effective, limit, offeredTools).collect { emit(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = if (e is IllegalArgumentException) LlmErrorCode.INVALID_REQUEST else LlmErrorCode.INFERENCE
                emit(StreamChunk.Error(LlmFailure(code, e.message ?: "Qwen4 推理失败。")))
                emit(StreamChunk.Finish(FinishReason.ERROR))
            } finally {
                current.compareAndSet(job, null)
                inference.unlock()
            }
        }.flowOn(Dispatchers.IO)

        override suspend fun stop() { current.get()?.cancel() }
    }

    private fun runWorker(input: ByteArray, window: Int, maxTokens: Int, offeredTools: Set<String>): Flow<StreamChunk> = callbackFlow {
        val stream = MobiInferChatStream(offeredTools)
        val terminated = CompletableDeferred<Unit>()
        val death = IBinder.DeathRecipient { terminated.complete(Unit) }
        var requestSent = false
        trySend(StreamChunk.BlockStart(0, BlockType.TEXT))
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            try {
                when (message.what) {
                    MobiInferService.EVENT -> {
                        stream.onEvent(checkNotNull(message.data.getByteArray("event"))).forEach { trySend(it) }
                    }
                    MobiInferService.DONE -> {
                        val data = message.data
                        stream.finish(data.getBoolean("limited"), data.getInt("input"), data.getInt("output"))
                            .forEach { trySend(it) }
                        close()
                    }
                    MobiInferService.ERROR -> close(IllegalStateException(message.data.getString("error")))
                    else -> return@Handler false
                }
            } catch (e: IllegalArgumentException) {
                close(IllegalStateException("Qwen4 返回了无效的推理事件。"))
            } catch (e: IllegalStateException) {
                close(e)
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    if (requestSent) return
                    service.linkToDeath(death, 0)
                    Messenger(service).send(Message.obtain(null, MobiInferService.START).apply {
                        replyTo = reply
                        data = Bundle().apply {
                            putByteArray("input", input)
                            putInt("context", window)
                            putInt("limit", maxTokens)
                        }
                    })
                    requestSent = true
                } catch (e: Exception) {
                    runCatching { service.unlinkToDeath(death, 0) }
                    close(e)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                close(IllegalStateException("Qwen4 推理进程退出，可能是可用内存不足。"))
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        val bound = context.bindService(Intent(context, MobiInferService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            close(IllegalStateException("无法启动 Qwen4 推理进程。"))
            return@callbackFlow
        }
        try {
            awaitClose()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                // The service kills its own process on unbind. Wait for binder death before the next round.
                if (requestSent) retiringWorker = terminated
                context.unbindService(connection)
            }
        }
    }.buffer(Channel.UNLIMITED)
}
