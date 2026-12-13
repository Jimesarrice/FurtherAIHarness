package dev.aiharness.feature.chat

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.workspace.MEETING_SUMMARY_TEMPLATE
import dev.aiharness.core.workspace.MeetingView
import kotlinx.serialization.json.JsonPrimitive

internal const val MEETING_SUMMARIZE = "meeting_summarize"
internal const val MEETING_SELECTION_SCHEMA = """{"type":"object","properties":{"meeting_id":{"type":"string","minLength":1,"maxLength":256}},"required":["meeting_id"],"additionalProperties":false}"""
internal val recordingSource = setOf(LocalContentSource.RECORDING)

internal fun selectedMeetingId(raw: String): String? {
    val args = ToolArguments.objectOrNull(raw) ?: return null
    if (args.keys != setOf("meeting_id")) return null
    val id = args["meeting_id"] as? JsonPrimitive ?: return null
    return id.content.takeIf { id.isString && it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
}

/** Scoped to the turn's exact reader, model/endpoint and existing recording egress gate. */
internal class MeetingSummaryTool(
    private val read: suspend (String) -> MeetingView?,
    private val local: Boolean,
    private val authorize: suspend (Set<LocalContentSource>) -> Boolean,
    private val generate: suspend (String) -> String?,
    private val maxChars: Int,
) {
    val definition = ToolDefinition(
        schema = ToolSchema(MEETING_SUMMARIZE,
            "按结构化模板为精确 ID 指定的会议生成纪要。仅使用原转写，未记录的字段不得推测。工具操作需要确认，在线模型发送遵循隐私设置。不写回会议。",
            MEETING_SELECTION_SCHEMA),
        isReadOnly = true,
        approvalLevel = { 1 },
        requiresConfirmation = true,
        approvalSummary = { raw -> "读取此会议的原转写以生成纪要：${requireNotNull(selectedMeetingId(raw))}" },
        executor = ToolExecutor(::summarize),
    )

    private suspend fun summarize(raw: String): ToolResult {
        val id = selectedMeetingId(raw) ?: return error("会议参数无效")
        val meeting = read(id)?.takeIf { it.id == id } ?: return error("找不到此会议")
        if (meeting.transcript.length > maxChars) return error("原转写超出本轮模型处理上限，未截断或发送")
        if (meeting.transcript.isBlank() || meeting.transcript.trim() == "[]") {
            return ToolResult(render(""), awaitUser = true)
        }
        if (!local && !authorize(recordingSource)) return error("录音来源未经出云授权")
        if (!isCurrent(meeting)) return error("会议转写已变化，请重新确认")
        val output = generate("$MEETING_SUMMARY_TEMPLATE\n\n${meeting.transcript}")
            ?: return error("纪要生成失败")
        if (!isCurrent(meeting)) return error("会议转写已变化，请重新确认")
        return ToolResult(render(output), localSources = recordingSource, awaitUser = true)
    }

    private suspend fun isCurrent(original: MeetingView): Boolean =
        read(original.id)?.let { it.id == original.id && it.transcript == original.transcript } == true

    private fun error(message: String) = ToolResult(message, isError = true)

    private fun render(text: String): String {
        val headings = listOf("议题", "结论", "待办", "分歧与风险")
        val sections = mutableMapOf<String, MutableList<String>>()
        var section: MutableList<String>? = null
        for (line in text.lineSequence()) {
            if (line.trimStart().startsWith("#")) {
                val heading = line.trimStart().dropWhile { it == '#' }.trim()
                section = if (heading in headings) sections.getOrPut(heading) { mutableListOf() } else null
            } else if (line.isNotBlank() && !line.trimStart().startsWith("```")) {
                section?.add(line)
            }
        }
        return buildString {
            appendLine("# 会议纪要")
            for (heading in headings) {
                appendLine("## $heading")
                appendLine(sections[heading]?.takeUnless { it.isEmpty() }?.joinToString("\n") ?: "- 未记录")
            }
        }.trimEnd()
    }
}
