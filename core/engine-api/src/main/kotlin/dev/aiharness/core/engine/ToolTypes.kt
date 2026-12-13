package dev.aiharness.core.engine

/**
 * 工具契约类型（计划书 §4.6，R9）。领域契约层，供 agent 循环与双适配器共用。
 *
 * @property ToolSchema 工具定义（注入请求 tools 字段）：name + description + parameters 的 JSON Schema 字符串。
 *   适配器按协议封装：OpenAI `tools[].function.parameters`、Anthropic `tools[].input_schema`。
 * @property ToolCallRef 一次工具调用引用（assistant 消息结构化携带 / 工具结果关联）：
 *   id + name + argumentsJson。KV 友好回填——assistant.content 只放干净前言，tool_calls 结构化携带。
 */
data class ToolSchema(
    val name: String,
    val description: String,
    /** JSON Schema（object）字符串，如 {"type":"object","properties":{...},"required":[...]}。 */
    val parametersJson: String,
)

data class ToolCallRef(
    val id: String,
    val name: String,
    val argumentsJson: String,
)