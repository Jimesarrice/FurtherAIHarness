package dev.aiharness.engine.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Anthropic 兼容线上 DTO（请求/响应），04 分册为实现依据。
 *
 * 字段名照线上形态（snake_case），解析一律 ignoreUnknownKeys。
 * 与 OpenAI 的关键差异：system 顶层、max_tokens 必填、content 为 block 数组、
 * usage 用 input/output_tokens + cache_*、思考 thinking + output_config.effort。
 *
 * 本批文本为主：user/assistant 消息 content 用字符串（Anthropic 接受）；
 * TOOL 结果用 user 消息内 tool_result block（content 为 JsonElement 以容纳 block 数组）。
 * 多模态 image/document block 与 tools 请求注入属 M1 后续/M2，缺口记录在交付报告。
 */

// ── /v1/models ──────────────────────────────────────────────────────────────

@Serializable
data class AnthropicModelsResponse(
    val data: List<AnthropicModelDto> = emptyList(),
    val has_more: Boolean = false,
)

@Serializable
data class AnthropicModelDto(
    val id: String,
    val display_name: String? = null,
    val created_at: String? = null,
)

// ── /v1/messages 请求 ───────────────────────────────────────────────────────

@Serializable
data class AnthropicMessagesRequest(
    val model: String,
    val messages: List<AnthropicWireMessage>,
    val max_tokens: Int,
    val stream: Boolean,
    val system: String? = null,
    val temperature: Float? = null,
    val top_p: Float? = null,
    val top_k: Int? = null,
    val stop_sequences: List<String>? = null,
    val thinking: AnthropicThinkingDto? = null,
    val output_config: AnthropicOutputConfig? = null,
    /** 工具定义（R9）；null=不启用。Anthropic tools[].input_schema。 */
    val tools: List<AnthropicToolDto>? = null,
)

@Serializable
data class AnthropicToolDto(
    val name: String,
    val description: String,
    val input_schema: JsonElement,
)

/** content 为 JsonElement：字符串（文本）或 block 数组（tool_result 等）。 */
@Serializable
data class AnthropicWireMessage(
    val role: String,
    val content: JsonElement,
)

@Serializable
data class AnthropicThinkingDto(
    val type: String,
    val budget_tokens: Int? = null,
    val display: String? = null,
)

@Serializable
data class AnthropicOutputConfig(
    val effort: String? = null,
)

// ── /v1/messages 非流式响应 ─────────────────────────────────────────────────

@Serializable
data class AnthropicMessagesResponse(
    val id: String? = null,
    val role: String? = null,
    val content: List<AnthropicContentBlock> = emptyList(),
    val model: String? = null,
    val stop_reason: String? = null,
    val usage: AnthropicUsage? = null,
)

/** 响应 content block：thinking / redacted_thinking / text / tool_use。 */
@Serializable
data class AnthropicContentBlock(
    val type: String,
    val text: String? = null,
    val thinking: String? = null,
    val id: String? = null,
    val name: String? = null,
    val input: JsonObject? = null,
)

// ── /v1/messages/count_tokens 响应 ──────────────────────────────────────────

@Serializable
data class AnthropicCountTokensResponse(
    val input_tokens: Int = 0,
)

// ── 用量 ────────────────────────────────────────────────────────────────────

/**
 * Anthropic 用量：input_tokens 不含缓存（cache_read/creation 单列）；
 * output_tokens 含思考（Anthropic 不在 usage 里细分 reasoning tokens）→
 * 归一时 reasoningTokens=0、outputTokens 含思考，口径差异记录在交付报告。
 */
@Serializable
data class AnthropicUsage(
    val input_tokens: Int = 0,
    val output_tokens: Int = 0,
    val cache_creation_input_tokens: Int = 0,
    val cache_read_input_tokens: Int = 0,
)

// ── 错误体 ──────────────────────────────────────────────────────────────────

@Serializable
data class AnthropicErrorEnvelope(
    val type: String? = null,
    val error: AnthropicErrorBody? = null,
)

@Serializable
data class AnthropicErrorBody(
    val type: String? = null,
    val message: String? = null,
)