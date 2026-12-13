package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolCallRef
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** listModels/countTokens 等非流式操作的归一化失败。 */
class AnthropicException(val failure: LlmFailure) : Exception(failure.message)

/**
 * Anthropic 兼容云端适配器 —— CompletionEngine 的云端实现之一（计划书 §3.3、R3 P0）。
 *
 * 本批范围（M1 最小真实适配器，与 OpenAI 批同口径）：
 * - GET {base}/models?limit=1000 模型发现（兼容网关常缺此端点 → 上层手工填模型 ID 降级）；
 * - POST {base}/messages/count_tokens 精确计量（免费端点，不支持则上层降级估算）；
 * - POST {base}/messages 流式（SSE）→ 统一 [StreamChunk]；
 * - 思考强度六档 → budget/adaptive 双形态（[AnthropicThinkingMapper]，05 分册 §2.2/§2.3）；
 * - system 顶层字段、max_tokens 必填 + budget 联动、思考开启剥离 temperature/top_p/top_k；
 * - HTTP/网络/流错误归一化（[LlmErrorCode]，含 529 过载）；取消 → Finish(CANCELLED)。
 *
 * 明确不做（缺口记录在交付报告）：多模态 image/document block、tools 请求注入、
 * 400 自动降级探测（unknown→adaptive→budget→none）、重试策略、历史 thinking/tool_use block 原样回传、
 * 上下文压缩（属 agent/core-context 层）。
 *
 * SSE 复用 [SseReader]：Anthropic 每个 data payload 自带 `type` 判别字段
 * （message_start/content_block_start/content_block_delta/content_block_stop/message_delta/
 * message_stop/ping/error），按 JSON type 派发即可，`event:` 行冗余可忽略。
 *
 * 线程模型：OkHttp enqueue 回调线程上阻塞读 SSE，经 unlimited buffer channel 喂给 collect 侧；
 * 同一实例单飞（busy 闸，与 OpenAI/端侧引擎同口径）。
 */
class AnthropicAdapter(
    private val config: AnthropicConfig,
    private val client: OkHttpClient = buildClient(config),
) : CompletionEngine {

    override val id: String = "anthropic:" + (runCatching { URI(config.normalizedBaseUrl).host }.getOrNull() ?: config.normalizedBaseUrl)
    private val officialAnthropic = id.equals("anthropic:api.anthropic.com", ignoreCase = true)

    private val busy = AtomicBoolean(false)
    private val toolReplay = ToolTurnReplay()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var stopRequested = false

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    // ── 模型发现 ────────────────────────────────────────────────────────────

    suspend fun listModels(): List<RemoteModel> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/models?limit=1000")
            .get()
            .withAuth()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw AnthropicException(classifyHttp(resp.code, errorMessage(bodyText), parseRetryAfterMs(resp.header("Retry-After"))))
                }
                val parsed = json.decodeFromString<AnthropicModelsResponse>(bodyText)
                parsed.data.map { RemoteModel(it.id, it.display_name) }
            }
        } catch (e: AnthropicException) {
            throw e
        } catch (e: IOException) {
            throw AnthropicException(LlmFailure(LlmErrorCode.NETWORK, e.message ?: "网络错误", retryable = true, cause = e))
        }
    }

    // ── token 计量（免费端点）──────────────────────────────────────────────

    suspend fun countTokens(request: GenerateRequest): Int = withContext(Dispatchers.IO) {
        val wire = buildWireRequest(request, stream = false)
        val serialized = json.encodeToJsonElement(AnthropicMessagesRequest.serializer(), wire).jsonObject
        val countBody = JsonObject(serialized.filterKeys { it in COUNT_TOKENS_FIELDS })
        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/messages/count_tokens")
            .post(countBody.toString().toRequestBody(JSON_MEDIA))
            .withAuth()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw AnthropicException(classifyHttp(resp.code, errorMessage(bodyText), parseRetryAfterMs(resp.header("Retry-After"))))
                }
                json.decodeFromString<AnthropicCountTokensResponse>(bodyText).input_tokens
            }
        } catch (e: AnthropicException) {
            throw e
        } catch (e: IOException) {
            throw AnthropicException(LlmFailure(LlmErrorCode.NETWORK, e.message ?: "网络错误", retryable = true, cause = e))
        }
    }

    // ── 流式生成 ────────────────────────────────────────────────────────────

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = callbackFlow {
        stopRequested = false
        if (!busy.compareAndSet(false, true)) {
            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, "已有活跃生成（单飞约束）")))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
            close()
            return@callbackFlow
        }

        val wire = try {
            buildWireRequest(request, stream = true)
        } catch (e: IllegalArgumentException) {
            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, e.message ?: "请求非法")))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
            busy.set(false)
            close()
            return@callbackFlow
        }

        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/messages")
            .post(json.encodeToString(AnthropicMessagesRequest.serializer(), wire).toRequestBody(JSON_MEDIA))
            .header("Accept", "text/event-stream")
            .withAuth()
            .build()

        val call = client.newCall(req)
        activeCall = call

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                try {
                    if (stopRequested || call.isCanceled()) {
                        trySend(StreamChunk.Finish(FinishReason.CANCELLED))
                    } else {
                        trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, e.message ?: "网络错误", retryable = true, cause = e)))
                        trySend(StreamChunk.Finish(FinishReason.ERROR))
                    }
                } finally {
                    busy.set(false)
                    close()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    try {
                        if (!resp.isSuccessful) {
                            val bodyText = resp.body?.string().orEmpty()
                            trySend(StreamChunk.Error(classifyHttp(resp.code, errorMessage(bodyText), parseRetryAfterMs(resp.header("Retry-After")))))
                            trySend(StreamChunk.Finish(FinishReason.ERROR))
                            return
                        }
                        val contentType = resp.body?.contentType()?.toString().orEmpty()
                        if (contentType.contains("text/event-stream")) {
                            readSse(resp, request.sessionId, wire)
                        } else {
                            readNonStream(resp, request.sessionId, wire)
                        }
                    } catch (e: Exception) {
                        if (stopRequested || call.isCanceled()) {
                            trySend(StreamChunk.Finish(FinishReason.CANCELLED))
                        } else {
                            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.UNKNOWN, redact(e.message ?: "流解析异常"), cause = e)))
                            trySend(StreamChunk.Finish(FinishReason.ERROR))
                        }
                    } finally {
                        busy.set(false)
                        close()
                    }
                }
            }
        })

        awaitClose {
            stopRequested = true
            call.cancel()
            activeCall = null
        }
    }.buffer(Channel.UNLIMITED)

    override suspend fun stop() {
        stopRequested = true
        activeCall?.cancel()
    }

    // ── SSE → StreamChunk ───────────────────────────────────────────────────

    private fun ProducerScope<StreamChunk>.readSse(resp: Response, sessionId: String?, wire: AnthropicMessagesRequest) {
        val blocks = AnthropicBlockState { trySend(it) }
        var stopReason: String? = null
        var sawMessageStop = false
        var inputTokens = 0
        var outputTokens = 0
        var cacheRead = 0
        var cacheWrite = 0
        var cacheMetricsAvailable = false
        var streamError: LlmFailure? = null

        SseReader.forEachData(resp.body!!.source()) { payload ->
            val obj = json.parseToJsonElement(payload).jsonObject
            when (obj.str("type")) {
                "message_start" -> {
                    obj["message"]?.jsonObject?.get("usage")?.jsonObject?.let { u ->
                        inputTokens = u.int("input_tokens")
                        cacheRead = u.int("cache_read_input_tokens")
                        cacheWrite = u.int("cache_creation_input_tokens")
                        cacheMetricsAvailable = u.containsKey("cache_read_input_tokens") || u.containsKey("cache_creation_input_tokens")
                    }
                }
                "content_block_start" -> blocks.start(obj.int("index"), obj["content_block"]?.jsonObject)
                "content_block_delta" -> blocks.delta(obj.int("index"), obj["delta"]?.jsonObject)
                "content_block_stop" -> blocks.stop(obj.int("index"))
                "message_delta" -> {
                    obj["delta"]?.jsonObject?.str("stop_reason")?.let { stopReason = it }
                    obj["usage"]?.jsonObject?.let { u -> outputTokens = u.int("output_tokens") }
                }
                "message_stop" -> {
                    sawMessageStop = true
                    return@forEachData false
                }
                "error" -> {
                    val e = obj["error"]?.jsonObject
                    streamError = classifyErrorType(e?.str("type"), e?.str("message") ?: "Anthropic 流错误")
                    return@forEachData false
                }
                else -> Unit // ping / 未知事件忽略
            }
            true
        }

        val finish = mapFinish(stopReason)
        blocks.closeAll(completeTools = sawMessageStop && streamError == null && finish == FinishReason.TOOL_CALLS && !stopRequested)
        if (sawMessageStop && streamError == null && finish == FinishReason.TOOL_CALLS && !stopRequested) {
            rememberToolTurn(sessionId, wire, blocks.replayContent())
        }
        if (streamError != null) {
            trySend(StreamChunk.Error(streamError))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
            return
        }
        trySend(StreamChunk.Usage(TokenUsage(inputTokens, outputTokens, 0, cacheRead, cacheWrite, cacheMetricsAvailable)))
        if (stopRequested) {
            trySend(StreamChunk.Finish(FinishReason.CANCELLED))
        } else if (!sawMessageStop) {
            // 无 message_stop 即 EOF：流被截断，不能谎报 STOP（与 OpenAI 适配器同口径）。
            trySend(StreamChunk.Error(LlmFailure(LlmErrorCode.INFERENCE, "SSE 流提前结束（无 message_stop）", retryable = true)))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
        } else {
            trySend(StreamChunk.Finish(finish))
        }
    }

    private fun ProducerScope<StreamChunk>.readNonStream(resp: Response, sessionId: String?, wire: AnthropicMessagesRequest) {
        val root = json.parseToJsonElement(resp.body!!.string()).jsonObject
        val stopReason = root.str("stop_reason")
        val finish = mapFinish(stopReason)
        val content = root["content"] as? JsonArray ?: JsonArray(emptyList())
        val blocks = AnthropicBlockState { trySend(it) }
        content.forEachIndexed { i, block ->
            blocks.start(i, block.jsonObject)
            blocks.stop(i)
        }
        blocks.closeAll(completeTools = finish == FinishReason.TOOL_CALLS && !stopRequested)
        if (finish == FinishReason.TOOL_CALLS && !stopRequested) rememberToolTurn(sessionId, wire, content)
        root["usage"]?.let { trySend(StreamChunk.Usage(toTokenUsage(json.decodeFromJsonElement(AnthropicUsage.serializer(), it)))) }
        trySend(StreamChunk.Finish(if (stopRequested) FinishReason.CANCELLED else finish))
    }

    private fun rememberToolTurn(sessionId: String?, wire: AnthropicMessagesRequest, content: JsonArray) {
        val blocks = content.map { it.jsonObject }
        if (blocks.none { it.str("signature") != null || it.str("type") == "redacted_thinking" }) return
        val ids = blocks.filter { it.str("type") == "tool_use" }.mapNotNull { it.str("id") }
        if (ids.isEmpty()) return
        toolReplay.put(toolReplayKey(wire.model, sessionId, wire.system, wire.tools, wire.messages, ids), content)
    }

    private fun toolReplayKey(
        model: String,
        sessionId: String?,
        system: String?,
        tools: List<AnthropicToolDto>?,
        prefix: List<AnthropicWireMessage>,
        ids: List<String>,
    ) = ToolTurnReplay.key(model, sessionId, "${JsonPrimitive(system)}\n$tools\n$prefix", ids)

    // ── 请求装配 ────────────────────────────────────────────────────────────

    private fun buildWireRequest(request: GenerateRequest, stream: Boolean): AnthropicMessagesRequest {
        val model = request.model.lowercase().replace('.', '-')
        val modelVersion = CLAUDE_VERSION.find(model)
        val modernClaude = model.startsWith("claude-mythos-preview") || modelVersion?.let {
            val major = it.groupValues[1].toInt()
            val minor = it.groupValues[2].toIntOrNull() ?: 0
            major > 4 || major == 4 && minor in 7..99
        } == true
        val form = if (modernClaude && config.thinkingForm == AnthropicThinkingForm.BUDGET) {
            AnthropicThinkingForm.ADAPTIVE
        } else config.thinkingForm
        val requestedPlan = AnthropicThinkingMapper.plan(request.thinkingLevel, form)
        val sampling = request.sampling
        val generation = config.generation
        val configuredLimit = generation?.outputLimit(sampling.maxTokens) ?: sampling.maxTokens.takeIf { it > 0 }
        val modelLimit = request.modelMaxOutput?.takeIf { it > 0 }
        val modelDefault = when {
            model.startsWith("claude-opus-4-6") || model.startsWith("claude-sonnet-4-6") || modernClaude -> 128_000
            model.startsWith("claude-opus-4-5") || model.startsWith("claude-sonnet-4") || model.startsWith("claude-haiku-4") -> 64_000
            model.startsWith("claude-opus-4") -> 32_000
            model.startsWith("claude-3-haiku") || model.startsWith("claude-3-opus") -> 4096
            model.startsWith("claude-3") -> 8192
            else -> request.contextLimit.coerceAtLeast(1)
        }
        val maxTokens = when {
            configuredLimit == null -> modelLimit ?: modelDefault
            modelLimit == null -> configuredLimit
            else -> minOf(configuredLimit, modelLimit)
        }
        val preserveLegacyBudget = generation == null && !officialAnthropic && modelLimit == null
        val plan = if (!preserveLegacyBudget && requestedPlan is AnthropicThinkingPlan.Budget) {
            if (maxTokens <= 1024) AnthropicThinkingPlan.Omitted
            else requestedPlan.copy(budgetTokens = requestedPlan.budgetTokens.coerceAtMost(maxTokens - 1))
        } else requestedPlan

        // system 是顶层字段（不是 messages 里的角色）；多条 system 合并。
        val system = request.messages
            .filter { it.role == Role.SYSTEM }
            .joinToString("\n\n") { it.content }
            .ifBlank { null }

        val tools = request.tools.ifEmpty { null }?.map {
            AnthropicToolDto(it.name, it.description, json.parseToJsonElement(it.parametersJson))
        }
        val nonSystem = request.messages.filter { it.role != Role.SYSTEM }
        val lastUserIdx = nonSystem.indexOfLast { it.role == Role.USER }
        val messages = buildWireMessages(nonSystem, lastUserIdx, request.imagePaths) { prefix, message ->
            toolReplay.get(toolReplayKey(request.model, request.sessionId, system, tools, prefix, message.toolCalls.map { it.id }))
        }

        val apiVersion = config.extraHeaders.entries.lastOrNull { it.key.equals("anthropic-version", ignoreCase = true) }
            ?.value ?: config.anthropicVersion
        val samplingAllowed = !plan.thinkingOn && !modernClaude && apiVersion < "2026-10-21"
        val temperature = (if (generation == null) sampling.temperature else generation.temperature).takeIf { samplingAllowed }
        val thinkingDto = when (plan) {
            is AnthropicThinkingPlan.Omitted -> null
            is AnthropicThinkingPlan.Disabled -> when {
                ALWAYS_THINKING.any { model == it || model.startsWith("$it-") } -> null
                model.startsWith("claude-sonnet-5-5") -> AnthropicThinkingDto("between_tools")
                else -> AnthropicThinkingDto("disabled")
            }
            is AnthropicThinkingPlan.Adaptive -> AnthropicThinkingDto("adaptive", display = "summarized".takeIf { modernClaude })
            is AnthropicThinkingPlan.Budget -> AnthropicThinkingDto("enabled", plan.budgetTokens)
        }
        val outputConfig = if (plan is AnthropicThinkingPlan.Adaptive) {
            val noXhigh = model.startsWith("claude-opus-4-6") || model.startsWith("claude-sonnet-4-6") || model == "claude-mythos-preview"
            AnthropicOutputConfig(if (noXhigh && plan.effort == "xhigh") "high" else plan.effort)
        } else null

        return AnthropicMessagesRequest(
            model = request.model,
            messages = messages,
            max_tokens = if (preserveLegacyBudget) AnthropicThinkingMapper.effectiveMaxTokens(maxTokens, plan) else maxTokens,
            stream = stream,
            system = system,
            temperature = temperature,
            top_p = (if (generation == null) sampling.topP else generation.topP)
                .takeIf { samplingAllowed && !(singleSamplingParameter(model) && temperature != null) },
            top_k = (if (generation == null) sampling.topK else generation.topK).takeIf { samplingAllowed },
            stop_sequences = sampling.stopSequences.ifEmpty { null },
            thinking = thinkingDto,
            output_config = outputConfig,
            tools = tools,
        )
    }

    /**
     * 历史 → Anthropic messages。协议要求 assistant 的每个 tool_use 在紧随其后的 user 消息里
     * 都有 tool_result；多工具调用的结果必须合并进同一条 user 消息。
     * 历史不完整（切换供应商/中断）时补一条 is_error 的 tool_result，避免整轮 400。
     */
    private fun buildWireMessages(
        nonSystem: List<ChatMessage>,
        lastUserIdx: Int,
        requestImages: List<String>,
        replay: (List<AnthropicWireMessage>, ChatMessage) -> JsonArray?,
    ): List<AnthropicWireMessage> {
        val out = ArrayList<AnthropicWireMessage>(nonSystem.size)
        var idx = 0
        while (idx < nonSystem.size) {
            val m = nonSystem[idx]
            when (m.role) {
                Role.USER -> {
                    val images = m.imagePaths + if (idx == lastUserIdx) requestImages else emptyList()
                    out += AnthropicWireMessage("user", anthropicContent(m.content, images))
                }

                Role.ASSISTANT -> {
                    out += AnthropicWireMessage(
                        "assistant",
                        if (m.toolCalls.isEmpty()) anthropicContent(m.content, m.imagePaths)
                        else replay(out, m) ?: anthropicAssistantContent(m.content, m.toolCalls, m.imagePaths),
                    )
                    val expected = m.toolCalls.map { it.id }
                    if (expected.isNotEmpty()) {
                        val results = ArrayList<JsonElement>()
                        val provided = HashSet<String>()
                        var probe = idx + 1
                        while (probe < nonSystem.size && nonSystem[probe].role == Role.TOOL) {
                            val tool = nonSystem[probe]
                            val id = tool.toolCallId
                            if (id != null && id in expected && provided.add(id)) {
                                results += buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", id)
                                    put("content", tool.content)
                                    if (tool.toolResultIsError) put("is_error", true)
                                }
                            }
                            probe++
                        }
                        for (id in expected) {
                            if (id in provided) continue
                            results += buildJsonObject {
                                put("type", "tool_result")
                                put("tool_use_id", id)
                                put("content", "工具结果缺失（会话历史不完整）")
                                put("is_error", true)
                            }
                        }
                        out += AnthropicWireMessage("user", JsonArray(results))
                        idx = probe
                        continue
                    }
                }

                Role.TOOL -> {
                    // 没有对应 tool_use 的孤立结果：降级为普通用户文本。
                    if (m.content.isNotBlank()) {
                        out += AnthropicWireMessage("user", JsonPrimitive("工具结果：${m.content}"))
                    }
                }

                Role.SYSTEM -> Unit
            }
            idx++
        }
        return out
    }

    /** 纯文本→JsonPrimitive(string)；含图片→content blocks 数组（text + image base64 source，04 分册 §3）。 */
    private fun anthropicContent(text: String, images: List<String>): JsonElement {
        if (images.isEmpty()) return JsonPrimitive(text)
        val blocks = ArrayList<JsonElement>()
        if (text.isNotBlank()) {
            blocks.add(buildJsonObject { put("type", "text"); put("text", text) })
        }
        for (path in images) {
            val img = ImageEncoder.fromFile(path) // 超 5MB/未知格式抛 IllegalArgumentException → INVALID_REQUEST
            blocks.add(
                buildJsonObject {
                    put("type", "image")
                    putJsonObject("source") {
                        put("type", "base64")
                        put("media_type", img.mediaType)
                        put("data", img.base64)
                    }
                }
            )
        }
        return JsonArray(blocks)
    }

    /** assistant 含工具调用 → content blocks（text + tool_use，input 为解析后的 JSON）；无工具走普通装配。 */
    private fun anthropicAssistantContent(text: String, toolCalls: List<ToolCallRef>, images: List<String>): JsonElement {
        if (toolCalls.isEmpty()) return anthropicContent(text, images)
        val blocks = ArrayList<JsonElement>()
        if (text.isNotBlank()) {
            blocks.add(buildJsonObject { put("type", "text"); put("text", text) })
        }
        for (call in toolCalls) {
            blocks.add(
                buildJsonObject {
                    put("type", "tool_use")
                    put("id", call.id)
                    put("name", call.name)
                    put("input", dev.aiharness.core.engine.ToolArguments.objectOrNull(call.argumentsJson) ?: buildJsonObject {})
                }
            )
        }
        return JsonArray(blocks)
    }

    private fun singleSamplingParameter(model: String): Boolean = CLAUDE_VERSION.find(model)?.let {
        it.groupValues[1] == "4" && it.groupValues[2] in setOf("5", "6")
    } == true

    private fun Request.Builder.withAuth(): Request.Builder {
        val key = config.apiKeyProvider()
        if (!key.isNullOrBlank()) {
            when (config.authMode) {
                AnthropicAuthMode.X_API_KEY -> header("x-api-key", key)
                AnthropicAuthMode.BEARER -> header("Authorization", "Bearer $key")
            }
        }
        header("anthropic-version", config.anthropicVersion)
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
            529 -> LlmFailure(LlmErrorCode.SERVER, msg, code, retryable = true, retryAfterMs = retryAfterMs) // overloaded_error，与 429 同应退避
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

    /** SSE error 事件按 error.type 归一（04 分册 §6）。 */
    private fun classifyErrorType(type: String?, message: String): LlmFailure {
        val msg = redact(message)
        return when (type) {
            "authentication_error", "permission_error" -> LlmFailure(LlmErrorCode.AUTH, msg)
            "rate_limit_error" -> LlmFailure(LlmErrorCode.RATE_LIMIT, msg, retryable = true)
            "overloaded_error" -> LlmFailure(LlmErrorCode.SERVER, msg, retryable = true)
            "invalid_request_error" -> LlmFailure(LlmErrorCode.INVALID_REQUEST, msg)
            "not_found_error" -> LlmFailure(LlmErrorCode.MODEL_NOT_FOUND, msg)
            "api_error" -> LlmFailure(LlmErrorCode.SERVER, msg, retryable = true)
            else -> LlmFailure(LlmErrorCode.UNKNOWN, msg)
        }
    }

    private fun errorMessage(bodyText: String): String = try {
        json.decodeFromString<AnthropicErrorEnvelope>(bodyText).error?.message ?: bodyText.take(512)
    } catch (_: Exception) {
        bodyText.take(512)
    }

    /** 错误消息回显前的密钥兜底替换：即使服务器把 x-api-key 回显也不泄露。 */
    private fun redact(message: String): String {
        val key = config.apiKeyProvider()
        return if (key.isNullOrBlank()) message else message.replace(key, "***")
    }

    private fun mapFinish(wire: String?): FinishReason = when (wire) {
        "max_tokens" -> FinishReason.LENGTH
        "tool_use" -> FinishReason.TOOL_CALLS
        else -> FinishReason.STOP // end_turn / stop_sequence / null
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val COUNT_TOKENS_FIELDS = setOf("model", "messages", "system", "thinking", "output_config", "tools")
        private val CLAUDE_VERSION = Regex("^claude-(?:opus|sonnet|haiku|fable|mythos)-(\\d+)(?:-(\\d+))?(?:-|$)")
        private val ALWAYS_THINKING = setOf("claude-fable-5", "claude-mythos-5", "claude-mythos-preview", "claude-opus-5-5")

        fun buildClient(config: AnthropicConfig): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()

        /**
         * 用量归一（五计数互斥，计划书 §3.3）。
         * Anthropic input_tokens 不含缓存（cache_read/creation 单列）；output_tokens 含思考，
         * usage 不细分 reasoning → reasoningTokens=0、outputTokens 含思考（口径差异记录在交付报告）。
         */
        fun toTokenUsage(u: AnthropicUsage): TokenUsage = TokenUsage(
            inputTokens = u.input_tokens.coerceAtLeast(0),
            outputTokens = u.output_tokens.coerceAtLeast(0),
            reasoningTokens = 0,
            cacheReadTokens = u.cache_read_input_tokens.coerceAtLeast(0),
            cacheWriteTokens = u.cache_creation_input_tokens.coerceAtLeast(0),
            cacheMetricsAvailable = u.cache_read_input_tokens > 0 || u.cache_creation_input_tokens > 0,
        )
    }
}

// ── JsonObject 导航助手 ─────────────────────────────────────────────────────

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0

/**
 * Anthropic 块装配状态机：按线上 content block index 各占一块，严格保证
 * BlockStart → Delta* → BlockEnd 的块内顺序。
 *
 * 与 OpenAI 的「当前块槽」不同：Anthropic 显式索引块（thinking=0/text=1/tool_use=2…），
 * content_block_start 开块、content_block_delta 增量、content_block_stop 收块。
 * 线上 index → 本侧 index 按出现顺序映射（通常一致，显式映射更稳）。
 */
private class AnthropicBlockState(private val send: (StreamChunk) -> Unit) {

    private class Block(val ourIndex: Int, val type: BlockType) {
        val text = StringBuilder()
        val signature = StringBuilder()
        var source: JsonObject? = null
        var toolId: String = ""
        var toolName: String = ""
        var nameSent = false
        var stopped = false

        fun toContentBlock(): ContentBlock = when (type) {
            BlockType.TEXT -> ContentBlock.Text(text.toString())
            BlockType.REASONING -> ContentBlock.Reasoning(text.toString())
            BlockType.TOOL_CALL -> ContentBlock.ToolCall(toolId, toolName, text.toString().ifEmpty { source?.get("input")?.toString() ?: "{}" })
        }

        fun toWireBlock(): JsonObject? = when (source?.str("type")) {
            "text" -> JsonObject(source.orEmpty() + ("text" to JsonPrimitive(text.toString())))
            "thinking" -> {
                if (signature.isEmpty()) null
                else JsonObject(source.orEmpty() + mapOf("thinking" to JsonPrimitive(text.toString()), "signature" to JsonPrimitive(signature.toString())))
            }
            "redacted_thinking" -> source
            "tool_use" -> {
                dev.aiharness.core.engine.ToolArguments.objectOrNull((toContentBlock() as ContentBlock.ToolCall).argumentsJson)
                    ?.let { JsonObject(source.orEmpty() + ("input" to it)) }
            }
            else -> null
        }
    }

    private var nextIndex = 0
    private val blocks = LinkedHashMap<Int, Block>()

    fun start(wireIndex: Int, contentBlock: JsonObject?) {
        val type = when (contentBlock?.str("type")) {
            "thinking", "redacted_thinking" -> BlockType.REASONING
            "tool_use" -> BlockType.TOOL_CALL
            else -> BlockType.TEXT
        }
        val b = Block(nextIndex++, type)
        b.source = contentBlock
        b.signature.append(contentBlock?.str("signature").orEmpty())
        if (type == BlockType.TOOL_CALL) {
            b.toolId = contentBlock?.str("id").orEmpty()
            b.toolName = contentBlock?.str("name").orEmpty()
        }
        blocks[wireIndex] = b
        send(StreamChunk.BlockStart(b.ourIndex, type))
        when (type) {
            BlockType.TEXT -> contentBlock?.str("text")?.takeIf { it.isNotEmpty() }?.let {
                b.text.append(it)
                send(StreamChunk.TextDelta(b.ourIndex, it))
            }
            BlockType.REASONING -> contentBlock?.str("thinking")?.takeIf { it.isNotEmpty() }?.let {
                b.text.append(it)
                send(StreamChunk.ReasoningDelta(b.ourIndex, it))
            }
            BlockType.TOOL_CALL -> Unit
        }
    }

    fun delta(wireIndex: Int, delta: JsonObject?) {
        val b = blocks[wireIndex] ?: return
        if (b.stopped) return
        when (delta?.str("type")) {
            "text_delta" -> {
                val t = delta.str("text").orEmpty()
                if (t.isNotEmpty()) {
                    b.text.append(t)
                    send(StreamChunk.TextDelta(b.ourIndex, t))
                }
            }
            "thinking_delta" -> {
                val t = delta.str("thinking").orEmpty()
                if (t.isNotEmpty()) {
                    b.text.append(t)
                    send(StreamChunk.ReasoningDelta(b.ourIndex, t))
                }
            }
            "input_json_delta" -> {
                val pj = delta.str("partial_json").orEmpty()
                b.text.append(pj)
                send(StreamChunk.ToolCallDelta(b.ourIndex, b.toolId, if (!b.nameSent) b.toolName else null, pj))
                b.nameSent = true
            }
            "signature_delta" -> b.signature.append(delta.str("signature").orEmpty())
            else -> Unit
        }
    }

    fun stop(wireIndex: Int) {
        val b = blocks[wireIndex] ?: return
        if (b.stopped) return
        b.stopped = true
        if (b.type != BlockType.TOOL_CALL) send(StreamChunk.BlockEnd(b.ourIndex, b.toContentBlock()))
    }

    fun closeAll(completeTools: Boolean) {
        for ((_, b) in blocks.toSortedMap()) {
            if (b.type == BlockType.TOOL_CALL) {
                if (!completeTools || !b.stopped || b.toolId.isBlank() || b.toolName.isBlank()) continue
                val call = b.toContentBlock() as ContentBlock.ToolCall
                if (!b.nameSent) send(StreamChunk.ToolCallDelta(b.ourIndex, b.toolId, b.toolName, call.argumentsJson))
                send(StreamChunk.BlockEnd(b.ourIndex, call))
            } else if (!b.stopped) {
                send(StreamChunk.BlockEnd(b.ourIndex, b.toContentBlock()))
            }
        }
    }

    fun replayContent(): JsonArray {
        val content = blocks.toSortedMap().values.map { block ->
            if (!block.stopped) return JsonArray(emptyList())
            block.toWireBlock() ?: return JsonArray(emptyList())
        }
        return JsonArray(content)
    }
}