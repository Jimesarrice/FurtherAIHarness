package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.TokenUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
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

/** 模型发现结果（/models 归一化）。 */
data class RemoteModel(val id: String, val ownedBy: String? = null)

/** listModels 等非流式操作的归一化失败。 */
class OpenAiCompatException(val failure: LlmFailure) : Exception(failure.message)

/**
 * OpenAI 兼容云端适配器 —— CompletionEngine 的云端实现之一（计划书 §3.3）。
 *
 * Uses Responses SSE by default; Chat Completions remains available for explicit vendor
 * integrations and as a single fallback on a confirmed Responses endpoint rejection.
 * OkHttp callbacks read SSE off the collector thread; one generation per adapter.
 */
class OpenAiCompatAdapter(
    private val config: OpenAiCompatConfig,
    client: OkHttpClient = buildClient(config),
) : CompletionEngine {

    private val endpoint = config.endpoint
    private val client = endpoint.client(client)
    private val officialOpenAi = endpoint.url.host == "api.openai.com"
    override val id: String = "openai:${endpoint.url.host}"

    private val active = AtomicReference<Generation?>(null)
    private val responsesReplay = ToolTurnReplay()

    private class Generation {
        @Volatile var cancelled = false
            private set
        private var call: Call? = null

        @Synchronized fun enqueue(call: Call, callback: Callback): Boolean {
            if (cancelled) return false
            this.call = call
            call.enqueue(callback)
            return true
        }

        @Synchronized fun cancel() {
            cancelled = true
            call?.cancel()
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    // ── 模型发现 ────────────────────────────────────────────────────────────

    suspend fun listModels(): List<RemoteModel> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/models")
            .get()
            .withAuth()
            .build()
        try {
            client.newCall(endpoint.route(req)).execute().use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw OpenAiCompatException(classifyHttp(resp.code, errorMessage(bodyText), parseRetryAfterMs(resp.header("Retry-After"))))
                }
                val parsed = json.decodeFromString<ModelsResponse>(bodyText)
                parsed.data.map { RemoteModel(it.id, it.owned_by) }
            }
        } catch (e: OpenAiCompatException) {
            throw e
        } catch (e: IOException) {
            throw OpenAiCompatException(LlmFailure(LlmErrorCode.NETWORK, e.message ?: "网络错误", retryable = true, cause = e))
        }
    }

    // ── 流式生成 ────────────────────────────────────────────────────────────

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = callbackFlow {
        val generation = Generation()
        if (!active.compareAndSet(null, generation)) {
            sendError(LlmFailure(LlmErrorCode.INVALID_REQUEST, "已有活跃生成（单飞约束）"))
            close()
            return@callbackFlow
        }

        fun complete(finish: FinishReason? = null, failure: LlmFailure? = null) {
            if (generation.cancelled || finish == FinishReason.CANCELLED) {
                trySend(StreamChunk.Finish(FinishReason.CANCELLED))
            } else if (failure != null) {
                // AgentLoop honors retryable by sending another generation. Never replay here.
                sendError(failure.copy(retryable = false))
            } else if (finish != null) {
                trySend(StreamChunk.Finish(finish))
            }
            active.compareAndSet(generation, null)
            close()
        }

        val wire = try {
            buildWireRequest(request)
        } catch (e: IllegalArgumentException) {
            complete(failure = LlmFailure(LlmErrorCode.INVALID_REQUEST, redact(e.message ?: "请求非法")))
            return@callbackFlow
        }

        fun enqueue(responses: Boolean) {
            var responsesBody: JsonObject? = null
            val call = try {
                if (responses) {
                    responsesBody = wire.toResponsesJson(
                        includeSampling = config.generation != null,
                        includeReasoning = officialOpenAi && isOfficialReasoningModel(request.model.lowercase()),
                    ) { input, message ->
                        responsesReplay.get(responsesReplayKey(request, wire, JsonArray(input), message.tool_calls.orEmpty().map { it.id }))
                    }
                }
                client.newCall(generationRequest(wire, responsesBody))
            } catch (e: IllegalArgumentException) {
                complete(failure = LlmFailure(LlmErrorCode.INVALID_REQUEST, redact(e.message ?: "请求非法")))
                return
            }
            val started = generation.enqueue(call, object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled()) complete(FinishReason.CANCELLED)
                    else complete(failure = networkFailure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    var fallback = false
                    var finish: FinishReason? = null
                    var failure: LlmFailure? = null
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                val body = resp.peekBody(64 * 1024L).string()
                                fallback = responses && !config.responsesOnly && ResponsesCompatibility.allowsFallback(resp.code, body, json)
                                if (!fallback) failure = classifyHttp(resp.code, errorMessage(body), parseRetryAfterMs(resp.header("Retry-After")))
                            } else {
                                val type = resp.body?.contentType()
                                val sse = type?.type == "text" && type.subtype == "event-stream"
                                if (responses) {
                                    if (!sse) {
                                        failure = LlmFailure(LlmErrorCode.INFERENCE, "Responses 端点未返回 SSE")
                                    } else when (val outcome = ResponsesStream(json) { trySend(it) }.read(resp.body!!.source())) {
                                        is ResponsesOutcome.Unsupported -> {
                                            fallback = !config.responsesOnly
                                            if (!fallback) failure = LlmFailure(LlmErrorCode.INFERENCE, redact(outcome.message))
                                        }
                                        is ResponsesOutcome.Failed -> failure = LlmFailure(LlmErrorCode.INFERENCE, redact(outcome.message))
                                        is ResponsesOutcome.Finished -> {
                                            finish = outcome.reason
                                            val input = responsesBody?.get("input") as? JsonArray
                                            val output = outcome.output
                                            if (!generation.cancelled && input != null && output != null && output.any {
                                                    (it as? JsonObject)?.get("encrypted_content") is JsonPrimitive
                                                }) {
                                                responsesReplay.put(responsesReplayKey(request, wire, input, outcome.callIds), output)
                                            }
                                        }
                                    }
                                } else if (sse) {
                                    finish = readSse(resp)
                                } else {
                                    finish = readNonStream(resp)
                                }
                            }
                        }
                    } catch (e: IOException) {
                        complete(failure = networkFailure(e))
                        return
                    } catch (e: Exception) {
                        complete(failure = LlmFailure(LlmErrorCode.UNKNOWN, redact(e.message ?: "流解析异常"), cause = e))
                        return
                    }
                    if (fallback) enqueue(responses = false) // Response is closed; enqueue checks cancellation again.
                    else complete(finish, failure)
                }
            })
            if (!started) complete(FinishReason.CANCELLED)
        }

        enqueue(responses = config.responsesOnly || !usesDedicatedChatRoute())
        awaitClose { generation.cancel() }
    }.buffer(Channel.UNLIMITED)

    override suspend fun stop() {
        active.get()?.cancel()
    }

    private fun ProducerScope<StreamChunk>.sendError(failure: LlmFailure) {
        trySend(StreamChunk.Error(failure))
        trySend(StreamChunk.Finish(FinishReason.ERROR))
    }

    private fun networkFailure(e: IOException) =
        LlmFailure(LlmErrorCode.NETWORK, redact(e.message ?: "网络错误"), retryable = true, cause = e)

    private fun usesDedicatedChatRoute(): Boolean = config.chatCompletionsOnly || config.useChatTemplateThinking ||
        DeepSeekSupport.isDeepSeek(config.normalizedBaseUrl) || endpoint.url.host in VENDOR_CHAT_HOSTS

    private fun responsesReplayKey(
        request: GenerateRequest,
        wire: ChatCompletionRequest,
        input: JsonArray,
        callIds: List<String>,
    ) = ToolTurnReplay.key(request.model, request.sessionId, "${wire.tools}\n$input", callIds)

    private fun generationRequest(wire: ChatCompletionRequest, responsesBody: JsonObject?): Request {
        val path = if (responsesBody != null) "/responses" else "/chat/completions"
        val body = if (responsesBody != null) {
            responsesBody.toString()
        } else {
            val chat = if (officialOpenAi) wire.copy(max_tokens = null, max_completion_tokens = wire.max_tokens) else wire
            json.encodeToString(ChatCompletionRequest.serializer(), chat)
        }
        val delegate = body.toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(config.normalizedBaseUrl + path)
            .post(object : RequestBody() {
                // Prevent OkHttp follow-ups such as HTTP 503 + Retry-After: 0 from replaying a POST.
                override fun isOneShot() = true
                override fun contentType() = delegate.contentType()
                override fun contentLength() = delegate.contentLength()
                override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
            })
            .header("Accept", "text/event-stream")
            .withAuth()
            .build()
        return endpoint.route(request)
    }

    // ── SSE → StreamChunk ───────────────────────────────────────────────────

    private fun ProducerScope<StreamChunk>.readSse(resp: Response): FinishReason {
        val blocks = BlockState { trySend(it) }
        var finishReason: String? = null
        var usage: UsageDto? = null

        SseReader.forEachData(resp.body!!.source()) { payload ->
            if (payload == "[DONE]") return@forEachData false
            val dto = json.decodeFromString<StreamChunkDto>(payload)
            dto.usage?.let { usage = it }
            for (choice in dto.choices) {
                choice.finish_reason?.let { finishReason = it }
                val d = choice.delta ?: continue
                val reasoningText = d.reasoning ?: d.reasoning_content
                if (!reasoningText.isNullOrEmpty()) {
                    val idx = blocks.ensure(BlockType.REASONING)
                    blocks.append(reasoningText)
                    trySend(StreamChunk.ReasoningDelta(idx, reasoningText))
                }
                if (!d.content.isNullOrEmpty()) {
                    val idx = blocks.ensure(BlockType.TEXT)
                    blocks.append(d.content)
                    trySend(StreamChunk.TextDelta(idx, d.content))
                }
                d.tool_calls?.forEach { tc ->
                    val idx = blocks.tool(tc.index)
                    val first = blocks.toolFirstSeen(tc.index)
                    trySend(
                        StreamChunk.ToolCallDelta(
                            index = idx,
                            id = tc.id ?: blocks.toolId(tc.index),
                            name = if (first) tc.function?.name else null,
                            argsDelta = tc.function?.arguments.orEmpty(),
                        )
                    )
                    blocks.appendTool(tc.index, tc.id, tc.function?.name, tc.function?.arguments.orEmpty())
                }
            }
            true
        }

        val finish = mapFinish(finishReason)
        blocks.closeAll(completeTools = finishReason != null && (finish == FinishReason.TOOL_CALLS || finish == FinishReason.STOP))
        usage?.let { trySend(StreamChunk.Usage(toTokenUsage(it))) }
        return if (finishReason == null) {
            // 无 finish_reason 即 EOF：流被截断，不能谎报 STOP。
            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.INFERENCE, "SSE 流提前结束（无 finish_reason）")))
            FinishReason.ERROR
        } else {
            finish
        }
    }

    private fun ProducerScope<StreamChunk>.readNonStream(resp: Response): FinishReason {
        val dto = json.decodeFromString<NonStreamResponse>(resp.body!!.string())
        val blocks = BlockState { trySend(it) }
        var finishReason: String? = null
        for (choice in dto.choices) {
            choice.finish_reason?.let { finishReason = it }
            val m = choice.message ?: continue
            val reasoningText = m.reasoning ?: m.reasoning_content
            if (!reasoningText.isNullOrEmpty()) {
                val idx = blocks.ensure(BlockType.REASONING)
                blocks.append(reasoningText)
                trySend(StreamChunk.ReasoningDelta(idx, reasoningText))
            }
            if (!m.content.isNullOrEmpty()) {
                val idx = blocks.ensure(BlockType.TEXT)
                blocks.append(m.content)
                trySend(StreamChunk.TextDelta(idx, m.content))
            }
            m.tool_calls?.forEachIndexed { index, tc ->
                val idx = blocks.tool(index)
                trySend(StreamChunk.ToolCallDelta(idx, tc.id.orEmpty(), tc.function?.name, tc.function?.arguments.orEmpty()))
                blocks.appendTool(index, tc.id, tc.function?.name, tc.function?.arguments.orEmpty())
            }
        }
        val finish = mapFinish(finishReason)
        blocks.closeAll(completeTools = finish == FinishReason.TOOL_CALLS || finish == FinishReason.STOP)
        dto.usage?.let { trySend(StreamChunk.Usage(toTokenUsage(it))) }
        return finish
    }

    // ── 请求装配 ────────────────────────────────────────────────────────────

    private fun buildWireRequest(request: GenerateRequest): ChatCompletionRequest {
        // 本轮新增图片（request.imagePaths）挂到最后一条 user 消息；历史图片在各消息 imagePaths。
        val lastUserIdx = request.messages.indexOfLast { it.role == Role.USER }
        val host = endpoint.url.host
        val model = request.model.lowercase()
        val kimiK3 = host == "api.moonshot.cn" && model.startsWith("kimi-k3")
        val glm53 = host in setOf("open.bigmodel.cn", "api.modelarts-maas.com") && model.startsWith("glm-5.3")
        val preserveReasoning = host in setOf("api.moonshot.cn", "api.deepseek.com", "maas.qianwenaiapi.com",
            "ark.cn-beijing.volces.com", "open.bigmodel.cn", "api.modelarts-maas.com")
        val messages = request.messages.mapIndexed { idx, m ->
            val role = when (m.role) {
                Role.SYSTEM -> "system"
                Role.USER -> "user"
                Role.ASSISTANT -> "assistant"
                Role.TOOL -> "tool"
            }
            if (m.role == Role.TOOL) {
                requireNotNull(m.toolCallId) { "TOOL 消息必须携带 toolCallId" }
            }
            val images = m.imagePaths + if (idx == lastUserIdx) request.imagePaths else emptyList()
            val toolCalls = m.toolCalls.ifEmpty { null }?.map {
                WireToolCall(id = it.id, function = FunctionCallDto(it.name, dev.aiharness.core.engine.ToolArguments.forHistory(it.argumentsJson)))
            }
            WireMessage(role = role, content = openAiContent(m.content, images), tool_call_id = m.toolCallId,
                tool_calls = toolCalls,
                reasoning_content = m.reasoning.takeIf { preserveReasoning && m.role == Role.ASSISTANT })
        }
        val s = request.sampling
        val generation = config.generation
        val maxTokens = generation?.outputLimit(s.maxTokens) ?: s.maxTokens.takeIf { it > 0 }
        val effort = if (kimiK3 || glm53) when (request.thinkingLevel) {
            ThinkingLevel.DEFAULT -> null
            ThinkingLevel.OFF, ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM, ThinkingLevel.HIGH -> "high"
            ThinkingLevel.VERY_HIGH, ThinkingLevel.MAX -> "max"
        } else if (officialOpenAi && config.thinkingProfile == ThinkingProfile.OPENAI_STANDARD) {
            officialReasoningEffort(model, request.thinkingLevel)
        } else ThinkingMapper.map(request.thinkingLevel, config.thinkingProfile)?.primary
        val acceptsSampling = !kimiK3 && (!officialOpenAi || acceptsOfficialSampling(model, effort))
        val tools = request.tools.ifEmpty { null }?.map {
            OpenAiToolDto(function = FunctionDefDto(it.name, it.description, json.parseToJsonElement(it.parametersJson)))
        }
        return ChatCompletionRequest(
            model = request.model,
            messages = messages,
            stream = true,
            max_tokens = maxTokens,
            // Kimi K3 and OpenAI reasoning models can reject custom sampling.
            temperature = (if (generation == null) s.temperature else generation.temperature).takeIf { acceptsSampling },
            top_p = (if (generation == null) s.topP else generation.topP).takeIf { acceptsSampling },
            presence_penalty = (if (generation == null) s.presencePenalty else generation.presencePenalty).takeIf { acceptsSampling },
            frequency_penalty = (if (generation == null) s.frequencyPenalty else generation.frequencyPenalty).takeIf { acceptsSampling },
            stop = s.stopSequences.ifEmpty { null }.takeUnless { officialOpenAi && isOfficialReasoningModel(model) },
            seed = (if (generation == null) s.seed.takeIf { it >= 0 } else generation.seed)
                .takeUnless { officialOpenAi && !acceptsSampling },
            reasoning_effort = effort,
            stream_options = StreamOptions(include_usage = true),
            tools = tools,
            chat_template_kwargs = if (config.useChatTemplateThinking) {
                buildJsonObject { put("enable_thinking", request.thinkingLevel != ThinkingLevel.OFF) }
            } else {
                null
            },
        )
    }

    private fun officialReasoningEffort(model: String, level: ThinkingLevel): String? {
        if (level == ThinkingLevel.DEFAULT || !isOfficialReasoningModel(model)) return null
        val supported = when {
            model.startsWith("o1-pro") -> listOf("high")
            model.startsWith("o") -> listOf("low", "medium", "high")
            model.contains("-pro") -> if (model.startsWith("gpt-5-pro")) listOf("high") else listOf("medium", "high", "xhigh")
            model.contains("codex") -> listOf("low", "medium", "high", "xhigh")
            model.startsWith("gpt-5.1") -> listOf("none", "low", "medium", "high")
            model.startsWith("gpt-5.2") || model.startsWith("gpt-5.4") || model.startsWith("gpt-5.5") ->
                listOf("none", "low", "medium", "high", "xhigh")
            model.startsWith("gpt-6") || model.startsWith("gpt-5.6") -> listOf("low", "medium", "high", "xhigh", "max")
            else -> listOf("minimal", "low", "medium", "high")
        }
        val preferred = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
        val requested = ThinkingMapper.map(level, ThinkingProfile.OPENAI_STANDARD)!!.primary
        val index = preferred.indexOf(requested)
        return supported.lastOrNull { preferred.indexOf(it) <= index } ?: supported.first()
    }

    private fun isOfficialReasoningModel(model: String): Boolean = "-chat" !in model &&
        (model.startsWith("gpt-5") || model.startsWith("gpt-6") || OPENAI_O_SERIES.containsMatchIn(model))

    private fun acceptsOfficialSampling(model: String, effort: String?): Boolean {
        if (!isOfficialReasoningModel(model)) return true
        if ("-pro" in model || "codex" in model) return false
        val defaultsToNone = model.startsWith("gpt-5.1") || model.startsWith("gpt-5.2") || model.startsWith("gpt-5.4")
        return effort == "none" || (effort == null && defaultsToNone)
    }

    /** 纯文本→JsonPrimitive(string)；含图片→content parts 数组（text + image_url，03 分册 §3）。 */
    private fun openAiContent(text: String, images: List<String>): JsonElement {
        if (images.isEmpty()) return JsonPrimitive(text)
        val parts = ArrayList<JsonElement>()
        if (text.isNotBlank()) {
            parts.add(buildJsonObject { put("type", "text"); put("text", text) })
        }
        for (path in images) {
            val img = ImageEncoder.fromFile(path) // 超 5MB/未知格式抛 IllegalArgumentException → INVALID_REQUEST
            parts.add(
                buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", img.dataUrl); put("detail", "auto") }
                }
            )
        }
        return JsonArray(parts)
    }

    private fun Request.Builder.withAuth(): Request.Builder {
        val key = config.apiKeyProvider()
        if (!key.isNullOrBlank()) header("Authorization", "Bearer $key")
        for ((k, v) in config.extraHeaders) header(k, v)
        return this
    }

    // ── 错误归一化 ──────────────────────────────────────────────────────────

    private fun classifyHttp(code: Int, message: String, retryAfterMs: Long? = null): LlmFailure {
        val msg = redact(message.ifEmpty { "HTTP $code" })
        return when (code) {
            401, 403 -> LlmFailure(LlmErrorCode.AUTH, msg, code)
            404 -> LlmFailure(LlmErrorCode.MODEL_NOT_FOUND, msg, code)
            429 -> LlmFailure(LlmErrorCode.RATE_LIMIT, msg, code, retryable = true, retryAfterMs = retryAfterMs)
            400, 422 -> LlmFailure(LlmErrorCode.INVALID_REQUEST, msg, code)
            in 500..599 -> LlmFailure(LlmErrorCode.SERVER, msg, code, retryable = true, retryAfterMs = retryAfterMs)
            else -> LlmFailure(LlmErrorCode.UNKNOWN, msg, code)
        }
    }

    /** Retry-After 头 → 毫秒（数字秒或 HTTP-date）；无/非法 → null。 */
    private fun parseRetryAfterMs(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        header.trim().toLongOrNull()?.let { return it * 1000 }
        return try {
            val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.parse(header.trim())
            val target = java.time.Instant.from(date)
            val delta = java.time.Duration.between(java.time.Instant.now(), target).toMillis()
            if (delta > 0) delta else null
        } catch (_: Exception) {
            null
        }
    }

    private fun errorMessage(bodyText: String): String = try {
        json.decodeFromString<ErrorEnvelope>(bodyText).error?.message ?: bodyText.take(512)
    } catch (_: Exception) {
        bodyText.take(512)
    }

    /** 错误消息回显前的密钥兜底替换：即使服务器把 Authorization 回显也不泄露。 */
    private fun redact(message: String): String {
        val key = config.apiKeyProvider()
        return if (key.isNullOrBlank()) message else message.replace(key, "***")
    }

    private fun mapFinish(wire: String?): FinishReason = when (wire) {
        "length" -> FinishReason.LENGTH
        "tool_calls", "function_call" -> FinishReason.TOOL_CALLS
        else -> FinishReason.STOP
    }

    companion object {
        // Existing preset routes with provider-specific Chat request/history contracts.
        private val VENDOR_CHAT_HOSTS = setOf(
            "api.moonshot.cn", "open.bigmodel.cn", "api.modelarts-maas.com",
            "maas.qianwenaiapi.com", "ark.cn-beijing.volces.com",
        )
        private val OPENAI_O_SERIES = Regex("^o[1-9](?:-|$)")
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun buildClient(config: OpenAiCompatConfig): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()

        /**
         * 用量归一（五计数互斥，计划书 §3.3）。
         * OpenAI 口径 prompt_tokens 含 cached、completion_tokens 含 reasoning，
         * 此处拆开。Ollama 无 reasoning 细分（实证）→ reasoning=0、output 含思考，
         * 该口径差异记录在交付报告。
         */
        fun toTokenUsage(u: UsageDto): TokenUsage {
            val cached = (u.prompt_cache_hit_tokens ?: u.prompt_tokens_details?.cached_tokens ?: 0).coerceIn(0,u.prompt_tokens.coerceAtLeast(0))
            val reasoning = u.completion_tokens_details?.reasoning_tokens ?: 0
            return TokenUsage(
                inputTokens = (u.prompt_tokens - cached).coerceAtLeast(0),
                outputTokens = (u.completion_tokens - reasoning).coerceAtLeast(0),
                reasoningTokens = reasoning,
                cacheReadTokens = cached,
                cacheWriteTokens = 0,
                cacheMetricsAvailable = u.prompt_cache_hit_tokens != null || u.prompt_tokens_details != null,
            )
        }
    }
}

/**
 * 块装配状态机：事件经 [send] 即时派发，严格保证
 * BlockStart → Delta* → BlockEnd 的块内顺序。
 *
 * - TEXT/REASONING 共用「当前块」槽：类型切换即 closeCurrent（发 BlockEnd）再开新块；
 * - 工具调用按线上 index 各占一块，首次出现发 BlockStart，BlockEnd 统一在 closeAll
 *   （真实流里工具分片连续到达且以 finish_reason=tool_calls 收尾，不与正文交错）。
 */
private class BlockState(private val send: (StreamChunk) -> Unit) {
    private var nextIndex = 0
    private var currentType: BlockType? = null
    private var currentIndex = -1
    private val text = StringBuilder()

    private val toolBlocks = LinkedHashMap<Int, Int>()
    private val toolIds = HashMap<Int, String>()
    private val toolNames = HashMap<Int, String>()
    private val toolArgs = HashMap<Int, StringBuilder>()
    private val toolSeen = HashSet<Int>()

    fun ensure(type: BlockType): Int {
        if (currentType == type) return currentIndex
        closeCurrent()
        currentType = type
        currentIndex = nextIndex++
        text.setLength(0)
        send(StreamChunk.BlockStart(currentIndex, type))
        return currentIndex
    }

    fun append(s: String) {
        text.append(s)
    }

    fun tool(wireIndex: Int): Int = toolBlocks.getOrPut(wireIndex) {
        val idx = nextIndex++
        toolArgs[wireIndex] = StringBuilder()
        send(StreamChunk.BlockStart(idx, BlockType.TOOL_CALL))
        idx
    }

    fun toolFirstSeen(wireIndex: Int): Boolean = toolSeen.add(wireIndex)

    fun toolId(wireIndex: Int): String = toolIds[wireIndex].orEmpty()

    fun appendTool(wireIndex: Int, id: String?, name: String?, args: String) {
        if (id != null) toolIds.putIfAbsent(wireIndex, id)
        if (name != null) toolNames.putIfAbsent(wireIndex, name)
        toolArgs.getValue(wireIndex).append(args)
    }

    private fun closeCurrent() {
        val type = currentType ?: return
        val block = when (type) {
            BlockType.TEXT -> ContentBlock.Text(text.toString())
            BlockType.REASONING -> ContentBlock.Reasoning(text.toString())
            BlockType.TOOL_CALL -> ContentBlock.Text(text.toString())
        }
        send(StreamChunk.BlockEnd(currentIndex, block))
        currentType = null
        currentIndex = -1
        text.setLength(0)
    }

    fun closeAll(completeTools: Boolean) {
        closeCurrent()
        if (!completeTools) return
        for ((wireIdx, blockIdx) in toolBlocks.toSortedMap()) {
            send(
                StreamChunk.BlockEnd(
                    blockIdx,
                    ContentBlock.ToolCall(
                        id = toolIds[wireIdx].orEmpty(),
                        name = toolNames[wireIdx].orEmpty(),
                        argumentsJson = toolArgs[wireIdx]?.toString().orEmpty(),
                    )
                )
            )
        }
    }
}