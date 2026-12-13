package dev.aiharness.engine.local

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 端侧 ChatML 提示词构造（纯函数）。
 *
 * MiniCPM-V 家族用 ChatML（官方 demo llama_jni.cpp 的 assistant_turn_prefix
 * 与 common_chat_format_single 输出一致）。4.7 根目录 GGUF 的嵌入模板硬禁
 * 思考（cookbook-llamacpp.md），因此 v0 直接拼 plain ChatML，不走 jinja；
 * thinking/ 变体的思考前缀由 [thinkingSuffix] 显式控制。
 *
 * 多模态用 MTMD 占位符标记当前用户消息中的图像位置。
 */
object LocalPromptBuilder {

    private const val IM_START = "<|im_start|>"
    private const val IM_END = "<|im_end|>"
    private const val MEDIA_MARKER = "<__media__>"

    internal fun buildVision(
        messages: List<ChatMessage>,
        imageCount: Int,
        gemma3n: Boolean,
        thinkingSuffix: String,
        tools: List<ToolSchema>,
    ): String {
        require(imageCount > 0)
        val user = messages.indexOfLast(::isUserQuery)
        require(user >= 0) { "图片请求需要一条用户消息" }
        val withImages = messages.toMutableList()
        val message = withImages[user]
        val content = if (gemma3n) message.content.trim() else message.content
        withImages[user] = message.copy(content = MEDIA_MARKER.repeat(imageCount) + content)
        val prompt = if (gemma3n) buildGemma3n(withImages) else {
            build(withImages, thinkingSuffix = thinkingSuffix, tools = tools)
        }
        require(prompt.split(MEDIA_MARKER, limit = imageCount + 2).size == imageCount + 1) {
            "提示词包含保留的图像占位符"
        }
        return prompt
    }

    private fun isUserQuery(message: ChatMessage): Boolean =
        message.role == Role.USER && message.content.trim().let {
            !(it.startsWith("<tool_response>") && it.endsWith("</tool_response>"))
        }

    /**
     * @param messages 投影后的历史（system 可选、至多一条，放在最前）。
     * @param addGenerationPrompt true = 追加 assistant 开头（生成模式）。
     * @param thinkingSuffix thinking 变体用：null = 不加；
     *        空思考 = "<|im_start|>assistant\n<think>\n\n</think>\n\n"（模型卡口径）。
     *        提供时替代默认 assistant 前缀。
     */
    fun build(
        messages: List<ChatMessage>,
        addGenerationPrompt: Boolean = true,
        thinkingSuffix: String? = null,
        tools: List<ToolSchema> = emptyList(),
    ): String {
        val effective = if (tools.isEmpty()) messages else withToolGuide(messages, toolGuide(tools))
        val lastQueryIndex = effective.indexOfLast(::isUserQuery).takeIf { it >= 0 } ?: effective.lastIndex
        val sb = StringBuilder()
        // Tool-history framing follows the official Qwen3.5 template in docs/evidence/v2.0/S3/F1b.
        for ((index, m) in effective.withIndex()) {
            when {
                m.role == Role.TOOL -> {
                    if (effective.getOrNull(index - 1)?.role != Role.TOOL) sb.append(IM_START).append("user")
                    sb.append("\n<tool_response>\n").append(m.content.trim()).append("\n</tool_response>")
                    if (effective.getOrNull(index + 1)?.role == Role.TOOL) continue
                }
                m.role == Role.ASSISTANT && m.toolCalls.isNotEmpty() -> {
                    sb.append(ASSISTANT_PLAIN)
                    sb.appendToolCallHistory(m, afterLastQuery = index > lastQueryIndex)
                }
                else -> sb.append(IM_START).append(m.role.name.lowercase()).append('\n').append(m.content)
            }
            sb.append(IM_END).append('\n')
        }
        if (addGenerationPrompt) {
            sb.append(thinkingSuffix ?: ASSISTANT_PLAIN)
        }
        return sb.toString()
    }

    /** Gemma 3n folds system instructions into its first user turn. JNI supplies BOS. */
    fun buildGemma3n(messages: List<ChatMessage>): String {
        val system = messages.takeWhile { it.role == Role.SYSTEM }.joinToString("\n\n") { it.content }
        return buildString {
            var activeRole: String? = null
            for (message in messages.dropWhile { it.role == Role.SYSTEM }) {
                if (message.role == Role.TOOL || message.content.isBlank()) continue
                val role = if (message.role == Role.ASSISTANT) "model" else "user"
                when {
                    activeRole == null -> {
                        append("<start_of_turn>user\n")
                        if (system.isNotEmpty()) append(system).append("\n\n")
                        if (role == "model") append("<end_of_turn>\n<start_of_turn>model\n")
                    }
                    activeRole == role -> append("\n\n")
                    else -> append("<end_of_turn>\n<start_of_turn>").append(role).append('\n')
                }
                append(message.content.trim())
                activeRole = role
            }
            if (activeRole == null) append("<start_of_turn>user\n").append(system)
            append("<end_of_turn>\n<start_of_turn>model\n")
        }
    }

    private fun StringBuilder.appendToolCallHistory(message: ChatMessage, afterLastQuery: Boolean) {
        val content = message.content.trim()
        if (afterLastQuery) {
            append("<think>\n").append(message.reasoning.trim()).append("\n</think>\n\n")
        }
        append(content)
        message.toolCalls.forEachIndexed { index, call ->
            if (index > 0) append('\n') else if (content.isNotEmpty()) append("\n\n")
            append("<tool_call>\n<function=").append(call.name).append(">\n")
            ToolArguments.objectOrNull(call.argumentsJson)?.forEach { (name, value) ->
                append("<parameter=").append(name).append(">\n")
                when (value) {
                    JsonNull -> append("None")
                    is JsonPrimitive -> append(
                        if (value.isString) value.content else when (value.booleanOrNull) {
                            true -> "True"
                            false -> "False"
                            null -> value.content
                        }
                    )
                    else -> append(value.toQwenJson())
                }
                append("\n</parameter>\n")
            }
            append("</function>\n</tool_call>")
        }
    }

    // Match the template's tojson separators for structured parameter values.
    private fun JsonElement.toQwenJson(): String = when (this) {
        is JsonObject -> entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
            "${JsonPrimitive(key)}: ${value.toQwenJson()}"
        }
        is JsonArray -> joinToString(prefix = "[", postfix = "]") { it.toQwenJson() }
        is JsonPrimitive -> toString()
    }

    /**
     * 思考档位 → assistant 前缀：
     * OFF 显式塞空 think 块（Qwen3.5/MiniCPM 4.7 均实测直接出正文）；
     * 其它档位保持模型默认（plain ChatML，由模型自身决定思考行为）。
     */
    fun thinkingSuffix(level: ThinkingLevel): String? =
        if (level == ThinkingLevel.OFF) ASSISTANT_NO_THINKING else null

    /** 默认 assistant 前缀（plain ChatML，4.7 根目录 GGUF 口径）。 */
    const val ASSISTANT_PLAIN: String = "<|im_start|>assistant\n"

    /** 4.7 thinking 变体：关闭思考时的 assistant 前缀（空 think 块）。 */
    const val ASSISTANT_NO_THINKING: String = "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /** 4.7 thinking 变体：开启思考时的 assistant 前缀。 */
    const val ASSISTANT_THINKING: String = "<|im_start|>assistant\n<think>\n"

    /**
     * 端侧工具协议：把 Skill 列表写进 system，模型需要时输出一个或多个 `<tool_call>`。
     * 不调用工具时正常作答；工具结果由 AgentLoop 以 tool 角色回喂。
     */
    fun toolGuide(tools: List<ToolSchema>): String = buildString {
        append("You may use the following tools. Decide yourself whether a tool is needed.\n\n")
        tools.forEachIndexed { i, tool ->
            append("Tool ").append(i + 1).append(": ").append(tool.name).append('\n')
            append("Description: ").append(tool.description).append('\n')
            append("Parameters JSON Schema: ").append(tool.parametersJson).append("\n\n")
        }
        append("If you need tools, output one or more lines, each exactly in this form:\n")
        append("<tool_call>{\"name\":\"tool_name\",\"arguments\":{...}}</tool_call>\n")
        if (tools.any { it.name == "doc_write" }) {
            append("For doc_write, put title and content as separate string fields directly in arguments. ")
            append("Copy the requested title and content exactly when supplied; do not add a heading or instructions.\n")
        }
        append("You may emit several tool calls in one reply; they will all be executed. ")
        append("Do not write tool results yourself. After the tool calls, stop and wait for the results. ")
        append("If no tool is needed, answer the user directly.")
    }

    /** 合并到首个 system 消息；没有 system 时补一条，避免出现两条 system 提示。 */
    private fun withToolGuide(messages: List<ChatMessage>, guide: String): List<ChatMessage> {
        val firstSystem = messages.indexOfFirst { it.role == Role.SYSTEM }
        return if (firstSystem >= 0) {
            messages.mapIndexed { index, message ->
                if (index == firstSystem) {
                    message.copy(content = message.content + "\n\n" + guide)
                } else {
                    message
                }
            }
        } else {
            listOf(ChatMessage(Role.SYSTEM, guide)) + messages
        }
    }
}