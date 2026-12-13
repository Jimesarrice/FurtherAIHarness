package dev.aiharness.core.engine

/**
 * 助手（计划书 §4.7，R10）。
 *
 * 助手 = 名称 + 系统提示词 + 默认模型 + 思考档位 + 工具集 + 上下文上限。可建多个，会话绑定助手。
 * 领域契约层（core/engine-api），供 agent 装配 / feature-assistants UI / session 消费。
 *
 * 系统提示词支持变量占位符（{{date}} / {{tool_budget}} / {{assistant_name}}），由 PromptAssembler 渲染；
 * 装配时与启用工具 fragment + 反注入条款折叠为唯一一条 index 0 system 消息（PocketPal 同款）。
 *
 * @property toolSet 启用的工具名集合（决定注入哪些工具 fragment 与请求 tools）。
 * @property contextLimit 助手级上下文上限（与模型窗口取 min，见 core-context）。
 */
data class Assistant(
    val id: String,
    val name: String,
    val systemPrompt: String,
    val defaultModel: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
    val toolSet: Set<String> = emptySet(),
    val contextLimit: Int = 4096,
)