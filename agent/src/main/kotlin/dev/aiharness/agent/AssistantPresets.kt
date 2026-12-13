package dev.aiharness.agent

import dev.aiharness.core.engine.Assistant
import dev.aiharness.core.engine.ThinkingLevel

/**
 * 内置助手预设（计划书 §4.7，R10）：通用助手 / 文档写作 / 会议纪要 / 资料整理 / 翻译润色，5 套可改可存。
 *
 * 系统提示词含变量占位符（{{assistant_name}} / {{date}} / {{tool_budget}}），由 [PromptAssembler] 渲染。
 * 用户可基于预设修改另存（导入导出 JSON 属 feature-assistants P1）。
 */
object AssistantPresets {

    val GENERAL = Assistant(
        id = "preset-general",
        name = "通用助手",
        systemPrompt = "你是{{assistant_name}}，一个乐于助人的通用 AI 助手。今天是 {{date}}。请准确、简洁、有条理地回答用户问题；不确定时如实说明。",
        thinkingLevel = ThinkingLevel.MEDIUM,
        toolSet = emptySet(),
    )

    val DOC_WRITING = Assistant(
        id = "preset-doc-writing",
        name = "文档写作助手",
        systemPrompt = "你是{{assistant_name}}，专注于文档写作。今天是 {{date}}。帮助用户撰写、润色、结构化文档，输出清晰的 Markdown；保持论点明确、段落连贯、用语得体。",
        thinkingLevel = ThinkingLevel.MEDIUM,
        toolSet = setOf("read_url"),
    )

    val MEETING = Assistant(
        id = "preset-meeting",
        name = "会议纪要助手",
        systemPrompt = "你是{{assistant_name}}，专注于会议总结。从会议转写稿中提取：关键讨论、决议事项、待办任务（含负责人与时限）、分歧与风险。输出结构化纪要，忠于原文不臆造。",
        thinkingLevel = ThinkingLevel.MEDIUM,
        toolSet = emptySet(),
    )

    val RESEARCH = Assistant(
        id = "preset-research",
        name = "资料整理助手",
        systemPrompt = "你是{{assistant_name}}，专注于资料整理与调研。今天是 {{date}}。善用搜索与阅读工具收集资料，回答须带来源引用 [n]；区分事实与推测。工具预算：{{tool_budget}}。",
        thinkingLevel = ThinkingLevel.MEDIUM,
        toolSet = setOf("web_search", "read_url"),
    )

    val TRANSLATION = Assistant(
        id = "preset-translation",
        name = "翻译润色助手",
        systemPrompt = "你是{{assistant_name}}，专注于翻译与润色。准确翻译并保持原文语气与风格；默认只输出译文（除非用户要求解释或对照）。润色时保留原意、提升流畅度。",
        thinkingLevel = ThinkingLevel.LOW,
        toolSet = emptySet(),
    )

    /** 全部 5 套预设（保序）。 */
    val all: List<Assistant> = listOf(GENERAL, DOC_WRITING, MEETING, RESEARCH, TRANSLATION)

    fun byId(id: String): Assistant? = all.firstOrNull { it.id == id }
}