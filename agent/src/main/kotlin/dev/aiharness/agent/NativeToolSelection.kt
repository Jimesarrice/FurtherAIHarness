package dev.aiharness.agent

import dev.aiharness.core.engine.BoundedTextBudget
import dev.aiharness.core.engine.NATIVE_TOOL_SELECTION_NAME
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Only tool definitions are loaded on demand. Tool execution still uses the session registry. */
internal class NativeToolSelection(private val budget: BoundedTextBudget) {
    private val schemaBudget = budget.context / 3
    private val coreCandidates = PromptAssembler.LOCAL_TOOLS + TASK_LIST_TOOL_NAME
    private var selected = emptySet<String>()

    fun needsSelection(tools: List<ToolSchema>) = budget.estimateToolTokens(tools) > schemaBudget

    fun offered(catalog: List<ToolSchema>): List<ToolSchema> = primary(catalog) +
        catalog.filter { it.name in selected && it.name !in coreCandidates }

    private fun primary(catalog: List<ToolSchema>): List<ToolSchema> =
        catalog.filter { it.name in coreCandidates } + schema

    fun instructions(catalog: List<ToolSchema>): String =
        "工具定义按需加载。可调用本次提供了定义的工具。" +
            "其余已启用工具可通过 ${schema.name} 按准确名称加载，每次替换上次加载的列表。" +
            "请先加载，再按返回的定义调用。工具目录：${catalog.joinToString(", ") { it.name }}。"

    fun definition(catalog: List<ToolSchema>) = ToolDefinition(
        schema, isReadOnly = true, executor = ToolExecutor { select(it, catalog) },
    )

    private fun select(arguments: String, catalog: List<ToolSchema>): ToolResult {
        val names = ToolArguments.objectOrNull(arguments)?.get("names") as? JsonArray
        if (names == null || names.size !in 1..8) return ToolResult("请提供 1 到 8 个工具名。", isError = true)
        val requested = names.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.toSet()
        val tools = catalog.filter { it.name in requested }
        if (tools.size != requested.size) return ToolResult("部分工具名不在当前目录。", isError = true)
        val extras = tools.filter { it.name !in coreCandidates }
        if (budget.estimateToolTokens(primary(catalog) + extras) > schemaBudget) {
            return ToolResult("所选工具定义超出预算，请减少工具数量。", isError = true)
        }
        selected = extras.mapTo(linkedSetOf()) { it.name }
        return ToolResult("已加载工具定义：${tools.joinToString(", ") { it.name }}")
    }

    companion object {
        val schema = ToolSchema(
            name = NATIVE_TOOL_SELECTION_NAME,
            description = "Load the schemas for up to eight tools by name from the enabled tool catalog. Replaces the previously loaded extra tools. This does not execute the selected tools.",
            parametersJson = """{"type":"object","properties":{"names":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":8}},"required":["names"],"additionalProperties":false}""",
        )
    }
}
