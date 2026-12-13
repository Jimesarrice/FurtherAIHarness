package dev.aiharness.engine.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * OpenAI 兼容线上 DTO（请求/响应）。
 *
 * 字段名照线上形态（snake_case），不做 camelCase 转换——减少一层映射心智负担。
 * 解析一律 ignoreUnknownKeys：Ollama 的 `timings`、`system_fingerprint` 等
 * 扩展字段直接忽略（实证 2026-11-12）。
 *
 * 思考字段双兼容：Ollama 用 `reasoning`（实证），DeepSeek/部分供应商用
 * `reasoning_content`；两者都收，见 [DeltaDto]。
 */

// ── /models ─────────────────────────────────────────────────────────────────

@Serializable
data class ModelsResponse(val data: List<ModelDto> = emptyList())

@Serializable
data class ModelDto(
    val id: String,
    val owned_by: String? = null,
    val created: Long? = null,
)

// ── /chat/completions 请求 ──────────────────────────────────────────────────

@Serializable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<WireMessage>,
    val stream: Boolean,
    val max_tokens: Int? = null,
    val temperature: Float? = null,
    val top_p: Float? = null,
    val presence_penalty: Float? = null,
    val frequency_penalty: Float? = null,
    val stop: List<String>? = null,
    val seed: Int? = null,
    val reasoning_effort: String? = null,
    val stream_options: StreamOptions? = null,
    /** 工具定义（R9）；null=不启用。OpenAI tools[].function.parameters。 */
    val tools: List<OpenAiToolDto>? = null,
    /** llama.cpp 系服务端的聊天模板参数；BMOE 用它关闭思考。 */
    val chat_template_kwargs: JsonObject? = null,
    val max_completion_tokens: Int? = null,
)

@Serializable
data class WireMessage(
    val role: String,
    /** 纯文本为 JsonPrimitive(string)；多模态为 JsonArray（text/image_url parts，03 分册 §3）。 */
    val content: JsonElement,
    val tool_call_id: String? = null,
    /** assistant 结构化携带的工具调用（KV 友好回填，R9）；null=无。 */
    val tool_calls: List<WireToolCall>? = null,
    /** Returned unchanged only for official APIs requiring preserved thinking. */
    val reasoning_content: String? = null,
)

// ── 工具（R9）──────────────────────────────────────────────────────────────

@Serializable
data class OpenAiToolDto(val type: String = "function", val function: FunctionDefDto)

@Serializable
data class FunctionDefDto(val name: String, val description: String, val parameters: JsonElement)

@Serializable
data class WireToolCall(val id: String, val type: String = "function", val function: FunctionCallDto)

@Serializable
data class FunctionCallDto(val name: String, val arguments: String)

@Serializable
data class StreamOptions(val include_usage: Boolean = true)

// ── /chat/completions 流式响应 ──────────────────────────────────────────────

@Serializable
data class StreamChunkDto(
    val id: String? = null,
    val choices: List<ChoiceDto> = emptyList(),
    val usage: UsageDto? = null,
)

@Serializable
data class ChoiceDto(
    val index: Int = 0,
    val delta: DeltaDto? = null,
    val finish_reason: String? = null,
)

@Serializable
data class DeltaDto(
    val role: String? = null,
    val content: String? = null,
    /** Ollama 思考增量字段（实证 2026-11-12）。 */
    val reasoning: String? = null,
    /** DeepSeek 系思考增量字段。 */
    val reasoning_content: String? = null,
    val tool_calls: List<ToolCallDto>? = null,
)

@Serializable
data class ToolCallDto(
    val index: Int = 0,
    val id: String? = null,
    val function: FunctionDto? = null,
)

@Serializable
data class FunctionDto(
    val name: String? = null,
    val arguments: String? = null,
)

// ── 非流式响应（个别服务器无视 stream=true 时的兜底）────────────────────────

@Serializable
data class NonStreamResponse(
    val choices: List<NonStreamChoice> = emptyList(),
    val usage: UsageDto? = null,
)

@Serializable
data class NonStreamChoice(
    val index: Int = 0,
    val message: DeltaDto? = null,
    val finish_reason: String? = null,
)

// ── 用量 ────────────────────────────────────────────────────────────────────

@Serializable
data class UsageDto(
    val prompt_tokens: Int = 0,
    val completion_tokens: Int = 0,
    val total_tokens: Int = 0,
    val prompt_cache_hit_tokens: Int? = null,
    val prompt_cache_miss_tokens: Int? = null,
    val prompt_tokens_details: PromptTokensDetails? = null,
    val completion_tokens_details: CompletionTokensDetails? = null,
)

@Serializable
data class PromptTokensDetails(val cached_tokens: Int = 0)

@Serializable
data class CompletionTokensDetails(val reasoning_tokens: Int = 0)

// ── 错误体 ──────────────────────────────────────────────────────────────────

@Serializable
data class ErrorEnvelope(val error: ErrorBody? = null)

@Serializable
data class ErrorBody(
    val message: String? = null,
    val type: String? = null,
    val code: String? = null,
)