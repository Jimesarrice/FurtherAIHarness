package dev.aiharness.engine.bmoe

import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.BoundedTextBudget
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.ToolLimitedEngine
import dev.aiharness.core.engine.UnloadableEngine
import dev.aiharness.engine.cloud.OpenAiCompatAdapter
import dev.aiharness.engine.cloud.OpenAiCompatConfig
import dev.aiharness.engine.cloud.ThinkingProfile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okio.BufferedSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * 以 BigMoeOnEdge 的本地 OpenAI 服务为后端的 CompletionEngine。
 *
 * 首次请求等待 bmoe-server 加载 Qwen4-35B，后续请求复用就绪进程。
 */
class BmoeCompletionEngine(
    private val manager: BmoeServerManager,
    private val model: File,
    private val profile: BmoeProfile = BmoeProfile.QWEN4_35B,
) : CompletionEngine, ToolLimitedEngine, UnloadableEngine {

    override val id: String = "bmoe:${model.name}"
    override val supportedToolNames: Set<String> = emptySet()

    private val activeAdapter = java.util.concurrent.atomic.AtomicReference<OpenAiCompatAdapter?>()
    private val loopbackClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(600_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
    }

    private fun adapterFor(session: BmoeReadySession): OpenAiCompatAdapter {
        val config = OpenAiCompatConfig(
            baseUrl = BmoePlanner.apiBaseUrl(),
            apiKeyProvider = { session.key },
            thinkingProfile = ThinkingProfile.STRIP,
            useChatTemplateThinking = true,
            readTimeoutMs = 600_000,
        )
        return OpenAiCompatAdapter(config, singleBmoeExchange(loopbackClient) { call ->
            manager.trySubmit(session, call::cancel)
        })
    }

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
        val bounded = try {
            require(request.tools.isEmpty() && request.imagePaths.isEmpty() && request.messages.all {
                it.imagePaths.isEmpty() && it.media.isEmpty() && it.toolCalls.isEmpty() && it.role != Role.TOOL
            }) { "Qwen4 仅支持本机纯文本，不支持工具或媒体。" }
            val budget = BoundedTextBudget(minOf(Qwen4Model.CONTEXT, request.contextLimit).coerceAtLeast(1))
            request.copy(sampling = request.sampling.copy(maxTokens = budget.outputLimit(request.messages, request.sampling.maxTokens)))
        } catch (e: IllegalArgumentException) {
            emit(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, e.message.orEmpty(), cause = e)))
            emit(StreamChunk.Finish(FinishReason.ERROR))
            return@flow
        }
        val session = try {
            withContext(Dispatchers.IO) { manager.ensureSession(model, share = false, expectedProfile = profile) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            emit(
                StreamChunk.Error(
                    LlmFailure(
                        LlmErrorCode.MODEL_LOAD,
                        "BigMoeOnEdge 启动失败：${t.message ?: t.javaClass.simpleName}",
                        cause = t,
                    )
                )
            )
            emit(StreamChunk.Finish(FinishReason.ERROR))
            return@flow
        }
        val guard = dev.aiharness.core.engine.LocalRepetitionFilter()
        val toolCalls = BmoeToolCalls(emptySet())
        val adapter = adapterFor(session)
        activeAdapter.set(adapter)
        try {
            adapter.stream(bounded.copy(model = model.name, thinkingLevel = ThinkingLevel.OFF))
                .collect { chunk ->
                    val safeChunk = if (chunk is StreamChunk.Error) {
                        // AgentLoop must not replay a guarded exchange.
                        chunk.copy(failure = chunk.failure.copy(retryable = false))
                    } else chunk
                    guard.accept(safeChunk).forEach { safe -> toolCalls.accept(safe).forEach { emit(it) } }
                    if (guard.stopped) { adapter.stop(); throw RepetitionStopped() }
                }
        } catch (_: RepetitionStopped) { /* Filter already closed blocks and emitted STOP. */ }
        finally { activeAdapter.compareAndSet(adapter, null) }
    }

    private class RepetitionStopped : RuntimeException()

    override suspend fun unload() {
        // 不立刻杀进程：下一次发送可复用已加载模型；空闲 5 分钟后自动卸载。
        manager.scheduleIdleStop()
    }

    override suspend fun stop() {
        activeAdapter.get()?.stop()
    }
}

/** A write is dispatchable only from a complete structured call with a tool_calls finish. */
internal class BmoeToolCalls(private val offered: Set<String>) {
    private val complete = mutableListOf<StreamChunk.BlockEnd>()

    fun accept(chunk: StreamChunk): List<StreamChunk> = when {
        chunk is StreamChunk.ToolCallDelta -> emptyList()
        chunk is StreamChunk.BlockStart && chunk.type == BlockType.TOOL_CALL -> emptyList()
        chunk is StreamChunk.BlockEnd && chunk.block is ContentBlock.ToolCall -> {
            if ((chunk.block as ContentBlock.ToolCall).name in offered) complete += chunk
            emptyList()
        }
        chunk is StreamChunk.Finish -> buildList {
            if (chunk.reason == FinishReason.TOOL_CALLS) for (end in complete) {
                val call = end.block as ContentBlock.ToolCall
                add(StreamChunk.BlockStart(end.index, BlockType.TOOL_CALL))
                add(StreamChunk.ToolCallDelta(end.index, call.id, call.name, call.argumentsJson))
                add(end)
            }
            complete.clear()
            add(chunk)
        }
        else -> listOf(chunk)
    }
}

/** One exchange on the connected socket; hold its submission lease only through the write. */
internal fun singleBmoeExchange(
    client: OkHttpClient,
    submit: (Call) -> BmoeProcessOwnership.Submission?,
): OkHttpClient {
    val used = AtomicBoolean()
    return client.newBuilder()
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val body = request.body
            val length = body?.contentLength() ?: -1
            if (chain.connection()?.protocol() != Protocol.HTTP_1_1 || body == null || length < 0 ||
                body.isDuplex() || request.method != "POST" || request.header("Expect") != null ||
                request.header("Content-Length") != length.toString() || !used.compareAndSet(false, true)
            ) throw IOException("Qwen4 请求不是可提交的单次 POST。")
            val lease = submit(chain.call()) ?: throw IOException("Qwen4 会话已失效或正提交请求，请手动重试。")
            lease.use {
                chain.proceed(request.newBuilder().post(object : RequestBody() {
                    override fun contentLength() = length
                    override fun contentType() = body.contentType()
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) {
                        body.writeTo(sink)
                        // Fixed-length HTTP/1 has no trailer. Flush headers and body to the
                        // connected socket before allowing retirement (not after the reply).
                        sink.flush()
                        lease.close()
                    }
                }).build())
            }
        }
        .build()
}
