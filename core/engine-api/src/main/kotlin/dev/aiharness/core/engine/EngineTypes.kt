package dev.aiharness.core.engine

/**
 * 引擎层公共类型。
 *
 * 设计来源：开发计划书 §3.3（直译 DeepseekHarness 的 StreamChunk 语义，
 * 见 references/02-DeepseekHarness源码分析.md §1）。云端两个适配器
 * （OpenAI / Anthropic）与端侧 LocalLlamaEngine 都归一到这套类型，
 * Agent 循环只消费 Flow<StreamChunk>，不感知后端差异。
 */

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

/** 内容块类型。端侧 v0 只产出 TEXT；REASONING/TOOL_CALL 为云端与后续版本预留。 */
enum class BlockType { TEXT, REASONING, TOOL_CALL }

enum class FinishReason {
    /** 模型自然结束（EOS / stop 序列）。 */
    STOP,

    /** 达到 maxTokens 或上下文预算上限。 */
    LENGTH,

    /** 以工具调用收尾（云端 function call / 端侧后续解析）。 */
    TOOL_CALLS,

    /** 用户或上层主动取消。 */
    CANCELLED,

    /** 出错终止，细节见伴随的 StreamChunk.Error。 */
    ERROR,
}

/**
 * token 用量。五个计数互斥（计划书 §3.3）：
 * input = 普通输入；output = 普通输出；reasoning = 思考输出；
 * cacheRead / cacheWrite = 供应商侧缓存命中/写入（端侧恒 0）。
 */
data class TokenUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val cacheMetricsAvailable: Boolean = false,
) {
    val totalTokens: Int
        get() = inputTokens + outputTokens + reasoningTokens + cacheReadTokens + cacheWriteTokens
}

/** 一个已完成的内容块（BlockEnd 携带）。 */
sealed interface ContentBlock {
    val type: BlockType

    data class Text(val text: String) : ContentBlock {
        override val type: BlockType get() = BlockType.TEXT
    }

    data class Reasoning(val text: String) : ContentBlock {
        override val type: BlockType get() = BlockType.REASONING
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
    ) : ContentBlock {
        override val type: BlockType get() = BlockType.TOOL_CALL
    }
}

/** 归一化错误码（计划书 §3.3：Error 块携带）。 */
enum class LlmErrorCode {
    /** 网络不可达 / DNS / TLS。 */
    NETWORK,

    /** 401/403，apikey 无效或权限不足。 */
    AUTH,

    /** 429 或供应商限流。 */
    RATE_LIMIT,

    /** 请求体不合法（上下文超长、参数越界等）。 */
    INVALID_REQUEST,

    /** 模型不存在 / 已下线。 */
    MODEL_NOT_FOUND,

    /** 端侧模型文件缺失、损坏或加载失败。 */
    MODEL_LOAD,

    /** 端侧内存不足（含 MoE 专家预算放不下）。 */
    OUT_OF_MEMORY,

    /** 推理运行期错误（decode 失败等）。 */
    INFERENCE,

    /** 供应商 5xx / 未知服务端错误。 */
    SERVER,

    /** 未分类。 */
    UNKNOWN,
}

data class LlmFailure(
    val code: LlmErrorCode,
    val message: String,
    /** 供应商原始 HTTP 状态码或端侧 native 返回码；无则 null。 */
    val rawStatus: Int? = null,
    /** 是否建议上层重试（限流/瞬时网络）。 */
    val retryable: Boolean = false,
    val cause: Throwable? = null,
    /** 供应商 Retry-After 头换算的毫秒数（限流退避尊重之）；无则 null。 */
    val retryAfterMs: Long? = null,
)

/** 会话消息（投影后的请求历史，计划书 §3.4）。 */
enum class AssistantPartKind { TEXT, REASONING, TOOL }
/** Ordered lengths into the existing text/reasoning fields; no duplicate text is stored. */
data class AssistantDisplayPart(val kind:AssistantPartKind,val length:Int=0,val callId:String="")

/** Local file presentation metadata; not additional model input. */
data class ChatMedia(val path: String, val mimeType: String, val sessionOwned: Boolean = false) {
    companion object {
        fun mimeForName(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"
            "gif" -> "image/gif"; "bmp" -> "image/bmp"; "svg" -> "image/svg+xml"
            "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"; "mkv" -> "video/x-matroska"; "avi" -> "video/x-msvideo"
            else -> null
        }
    }
}

data class ChatMessage(
    val role: Role,
    val content: String,
    /** 多模态：图片本地路径或 data URL；端侧由 LocalCompletionEngine 另行 prefill。 */
    val imagePaths: List<String> = emptyList(),
    /** role == TOOL 时的关联调用 id。 */
    val toolCallId: String? = null,
    /** role == ASSISTANT 时结构化携带的工具调用（KV 友好回填：content 只放干净前言，R9）。 */
    val toolCalls: List<ToolCallRef> = emptyList(),
    /** 助手思考过程：用于落库/回放；仅在明确要求保留思考的供应商协议中原样回传。 */
    val reasoning: String = "",
    /** UI status for persisted tool results; never sent as model content. */
    val toolResultIsError: Boolean = false,
    val displayParts: List<AssistantDisplayPart> = emptyList(),
    val media: List<ChatMedia> = emptyList(),
    /** Host-provided provenance; never trusted from model text or tool arguments. */
    val localSources: Set<LocalContentSource> = emptySet(),
)

/**
 * 采样参数。默认值 = MiniCPM-V 4.7 模型卡推荐
 * （temperature=0.7, top_p=0.95, top_k=100, repetition_penalty=1.03，
 * 见 references/_moe/minicpm-v47-guide.md「Recommended Sampling Parameters」）。
 *
 * 注意：官方 MiniCPM-V-Apps demo 用的是纯 temp=0.7（top_k/top_p 关闭），
 * 与模型卡不一致；本项目以模型卡为准，差异记录在 09 分册 §1。
 */
data class SamplingParams(
    val temperature: Float = 0.7f,
    val topK: Int = 100,
    val topP: Float = 0.95f,
    val minP: Float = 0.0f,
    val repeatPenalty: Float = 1.03f,
    val presencePenalty: Float = 0.0f,
    val frequencyPenalty: Float = 0.0f,
    /** <0 表示每次随机。 */
    val seed: Int = -1,
    /** 0 = no app-imposed output cap; protocol/model/context bounds still apply. */
    val maxTokens: Int = 0,
    val stopSequences: List<String> = emptyList(),
)