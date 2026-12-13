package dev.aiharness.core.engine

import kotlinx.coroutines.flow.Flow

/**
 * 统一补全引擎接口（开发计划书 §3.3）。
 *
 * 三个实现：OpenAiAdapter、AnthropicAdapter（批次3+）、
 * LocalLlamaEngine（本批预置，engine/local 模块）。
 * Agent 循环只消费 Flow<StreamChunk>。
 */
interface CompletionEngine {

    /** 引擎实例标识，如 "local-llama" / "openai:{providerId}"。 */
    val id: String

    /** Whether this model can be offered structured tool schemas. */
    val acceptsTools: Boolean get() = true

    /** The model's own chat template defines the tool-call wire syntax. */
    val usesNativeToolTemplate: Boolean get() = false

    /** Use the short built-in chat instructions instead of the assistant and skill workflow prompts. */
    val usesCompactSystemPrompt: Boolean get() = false

    /**
     * 发起流式生成。返回冷流：collect 时才开始推理；
     * 取消 collect 即请求取消（实现方须停止解码并释放临时资源）。
     * 同一引擎实例同一时刻只允许一个活跃生成（端侧单会话约束）。
     */
    fun stream(request: GenerateRequest): Flow<StreamChunk>

    /** 主动停止当前生成（幂等；无活跃生成时为空操作）。 */
    suspend fun stop()
}

/**
 * 纯文本引擎：服务端只渲染聊天提示，不执行结构化工具调用。
 * 调用方不得附带工具 schema，否则只会增加 prefill 且无法被响应。
 */
interface TextOnlyEngine

/** An engine with an explicit tool allowlist; an empty list means text only. */
interface ToolLimitedEngine {
    val supportedToolNames: Set<String>
}

val CompletionEngine.isTextOnly: Boolean
    get() = !acceptsTools || this is TextOnlyEngine || (this is ToolLimitedEngine && supportedToolNames.isEmpty())