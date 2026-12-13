package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Native Gemini Developer API adapter. Each collection sends at most one generation POST. */
class GeminiAdapter(
    private val config: GeminiConfig,
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build(),
) : CompletionEngine {
    private val endpoint = config.endpoint
    private val client = endpoint.transport.client(client)
    private val active = AtomicReference<Generation?>()
    private val instanceScope = java.util.UUID.randomUUID().toString()

    override val id: String = "gemini:${endpoint.url.host}"

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = callbackFlow {
        val generation = Generation()
        if (!active.compareAndSet(null, generation)) {
            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, "已有活跃生成（单飞约束）")))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
            close()
            return@callbackFlow
        }

        fun complete(result: GeminiStream.Result, save: (() -> Unit)? = null) = generation.complete {
            try {
                val finish = if (generation.cancelled || !isActive) FinishReason.CANCELLED else result.finish
                if (finish != FinishReason.CANCELLED) {
                    save?.invoke()
                    result.trailingChunks.forEach { trySend(it) }
                    result.failure?.let { trySend(StreamChunk.Error(it)) }
                }
                active.compareAndSet(generation, null)
                trySend(StreamChunk.Finish(finish))
            } finally {
                active.compareAndSet(generation, null)
                close()
            }
        }

        val model = request.model.removePrefix("models/")
        val prepared = try {
            require(MODEL_ID.matches(model))
            val key = config.apiKeyProvider()?.takeUnless { it.isBlank() }
            val session = request.sessionId?.takeIf { it.isNotBlank() }
            val history = GeminiHistory(endpoint.baseUrl, model, session?.let { "session:$it" } ?: "instance:$instanceScope", key)
            val wire = GeminiRequest(request, config.generation, history)
            val call = client.newCall(wireRequest(model, key, wire.body))
            Triple(call, wire, history)
        } catch (_: Exception) {
            complete(GeminiStream.Result(FinishReason.ERROR, LlmFailure(LlmErrorCode.INVALID_REQUEST,
                "无法构建 Gemini 请求，请检查模型、凭据、参数和本地媒体")))
            return@callbackFlow
        }
        val (call, wire, history) = prepared
        val started = generation.enqueue(call, object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                complete(if (call.isCanceled()) GeminiStream.Result(FinishReason.CANCELLED) else networkError())
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { resp -> readResponse(resp, generation) { trySend(it) } }
                } catch (_: IOException) {
                    networkError()
                } catch (_: IllegalArgumentException) {
                    GeminiStream.Result(FinishReason.ERROR, LlmFailure(LlmErrorCode.INFERENCE, "Gemini SSE 数据格式无效"))
                }
                complete(result) {
                    result.assistant?.let { history.remember(wire.messages, it, result.parts) }
                }
            }
        })
        if (!started) complete(GeminiStream.Result(FinishReason.CANCELLED))
        awaitClose { generation.cancel() }
    }.buffer(Channel.UNLIMITED)

    override suspend fun stop() {
        active.get()?.cancel()
    }

    private fun wireRequest(model: String, key: String?, body: JsonObject): Request {
        val url = endpoint.url.newBuilder()
            .addPathSegment("models")
            .addPathSegment("$model:streamGenerateContent")
            .addQueryParameter("alt", "sse")
            .build()
        val delegate = body.toString().toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .post(object : RequestBody() {
                // Forbid OkHttp follow-up POSTs, including 503 with Retry-After: 0.
                override fun isOneShot(): Boolean = true
                override fun contentType() = delegate.contentType()
                override fun contentLength() = delegate.contentLength()
                override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
            })
            .apply { key?.let { header("x-goog-api-key", it) } }
            .build()
        return endpoint.transport.route(request)
    }

    private fun readResponse(response: Response, generation: Generation, emit: (StreamChunk) -> Unit): GeminiStream.Result {
        if (!response.isSuccessful) {
            val error = runCatching {
                val envelope = Json.parseToJsonElement(response.peekBody(64 * 1024L).string()) as? JsonObject
                envelope?.get("error") as? JsonObject
            }.getOrNull()
            return GeminiStream.Result(FinishReason.ERROR, geminiFailure(response.code, error))
        }
        val body = response.body
        val type = body?.contentType()
        if (body == null || type?.type != "text" || type.subtype != "event-stream") {
            return GeminiStream.Result(FinishReason.ERROR, LlmFailure(LlmErrorCode.INFERENCE, "Gemini 端点未返回 SSE"))
        }
        return GeminiStream(emit).read(body.source()) { generation.cancelled }
    }

    private fun networkError() = GeminiStream.Result(FinishReason.ERROR,
        LlmFailure(LlmErrorCode.NETWORK, "Gemini 网络读取失败"))

    private class Generation {
        @Volatile var cancelled = false
            private set
        private var call: Call? = null
        private var completed = false

        @Synchronized
        fun enqueue(call: Call, callback: Callback): Boolean {
            if (cancelled) return false
            this.call = call
            call.enqueue(callback)
            return true
        }

        @Synchronized
        fun cancel() {
            if (completed) return
            cancelled = true
            call?.cancel()
        }

        @Synchronized
        fun complete(block: () -> Unit) {
            if (completed) return
            completed = true
            call = null
            block()
        }
    }

    private companion object {
        val MODEL_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
