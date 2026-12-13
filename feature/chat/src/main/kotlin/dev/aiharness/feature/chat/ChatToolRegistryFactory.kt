package dev.aiharness.feature.chat

import dev.aiharness.agent.AndroidFileTools
import dev.aiharness.agent.AuthoringTools
import dev.aiharness.agent.CustomSkill
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.agent.CalculateTool
import dev.aiharness.agent.DatetimeTool
import dev.aiharness.agent.ReadUrlTool
import dev.aiharness.agent.SearchBackend
import dev.aiharness.agent.SearchBudget
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.agent.WebSearchTool
import dev.aiharness.agent.workspace.DocEditTool
import dev.aiharness.agent.workspace.DocReadTool
import dev.aiharness.agent.workspace.DocWriteTool
import dev.aiharness.agent.workspace.LibrarySearchTool
import dev.aiharness.agent.workspace.MeetingReadTool
import dev.aiharness.core.workspace.WorkspaceStore

/** 每轮任务构造工具注册表；测试可注入带写类工具的 fake 以验证审批门。 */
fun interface ChatToolRegistryFactory {
    fun create(budget: SearchBudget): ToolRegistry

    fun create(budget: SearchBudget, mode: PromptMode): ToolRegistry = create(budget)
}

class CloudChatToolRegistryFactory(
    private val workspace: WorkspaceStore,
    private val fileRoot: java.io.File? = null,
    private val readOnlyFileRoots: List<java.io.File> = emptyList(),
    private val writableFileRoots: List<java.io.File> = emptyList(),
    private val searchBackend: SearchBackend? = null,
    private val hostTools: dev.aiharness.agent.HostTools? = null,
    private val minimalSearchBackend: SearchBackend? = null,
) : ChatToolRegistryFactory {
    override fun create(budget: SearchBudget): ToolRegistry = create(budget, PromptMode.STANDARD)

    override fun create(budget: SearchBudget, mode: PromptMode): ToolRegistry =
        ToolRegistry(requireChatToolDefinitions(candidates(budget, mode)))

    /** Production inputs, before registration can fold duplicate names. */
    fun candidates(budget: SearchBudget, mode: PromptMode = PromptMode.STANDARD): List<ToolDefinition> {
        val backend = if (mode == PromptMode.MINIMAL) minimalSearchBackend else searchBackend
        return listOfNotNull(
            CalculateTool.definition,
            DatetimeTool.definition,
            ReadUrlTool(budget).definition,
            DocReadTool(workspace).definition,
            DocWriteTool(workspace).definition,
            DocEditTool(workspace).definition,
            LibrarySearchTool(workspace).definition,
            MeetingReadTool(workspace).definition,
        ) + listOfNotNull(backend?.let { WebSearchTool(it, budget).definition }) + (fileRoot?.let {
            AndroidFileTools(it, readOnlyFileRoots, writableFileRoots).definitions
        }.orEmpty()) + hostTools?.definitions().orEmpty()
    }
}

// S8's public API explicitly calls this tool `translate`; no other S8 name may be a single word.
// Legacy host, script and MCP naming contracts are unchanged.
private val s8ToolName = Regex("^[a-z]+(_[a-z]+)+$")
internal fun isS8ToolName(name: String) = name == TRANSLATE || s8ToolName.matches(name)
internal fun s8ToolDefinition(tool: dev.aiharness.agent.ToolDefinition) = tool.also {
    check(isS8ToolName(it.name) && it.schema.description.isNotBlank()) { "Invalid S8 tool definition: ${it.name}" }
}

internal fun requireChatToolDefinitions(tools: List<dev.aiharness.agent.ToolDefinition>): List<dev.aiharness.agent.ToolDefinition> {
    val duplicates = tools.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    val blank = tools.filter { it.name.isBlank() || it.schema.description.isBlank() }.map { it.name }
    check(duplicates.isEmpty() && blank.isEmpty()) { "Invalid chat tool definitions: duplicates=$duplicates, blank=$blank" }
    return tools
}

internal fun combineChatToolDefinitions(
    builtIn: List<dev.aiharness.agent.ToolDefinition>,
    mcp: List<dev.aiharness.agent.ToolDefinition>,
): List<dev.aiharness.agent.ToolDefinition> {
    val ownedNames = requireChatToolDefinitions(builtIn).mapTo(hashSetOf()) { it.name }
    val mcpCounts = mcp.groupingBy { it.name }.eachCount()
    // Sanitized remote names can collide across servers. Hide all ambiguous remote entries.
    return requireChatToolDefinitions(builtIn + mcp.filter {
        mcpCounts[it.name] == 1 && it.name !in ownedNames && it.name.startsWith("mcp_") && it.schema.description.isNotBlank()
    })
}

/** Production builders also used for schema-only inventory, without executing any tool. */
internal object ChatTurnToolDefinitions {
    fun deepSeek(tools: List<ToolDefinition>) = tools.filterNot { it.name == "deepseek_search" }

    fun authoring(
        create: suspend (CustomSkill) -> Unit = { error("Schema only") },
        add: suspend (McpServerConfig) -> Unit = { error("Schema only") },
    ) = listOf(AuthoringTools.skillCreate(create), AuthoringTools.mcpAdd(add))

    fun base(
        host: List<ToolDefinition>,
        read: (suspend (String) -> MeetingView?)? = { error("Schema only") },
        local: Boolean = false,
        authorize: suspend (Set<LocalContentSource>) -> Boolean = { error("Schema only") },
        summarize: suspend (String) -> String? = { error("Schema only") },
        maxChars: Int = 120_000,
        translator: Translator = Translator { _, _ -> error("Schema only") },
        sources: Set<LocalContentSource> = emptySet(),
    ) = host + listOfNotNull(read?.let { MeetingSummaryTool(it, local, authorize, summarize, maxChars).definition },
        TranslateTool(translator, sources, currentOnDevice = local).definition)

    fun actions(
        read: suspend (String) -> MeetingView? = { error("Schema only") },
        local: Boolean = true,
        todo: Boolean = true,
        authorize: suspend () -> Boolean = { error("Schema only") },
        extract: suspend (MeetingTranscriptSnapshot) -> MeetingActionCandidates = { error("Schema only") },
        review: suspend (ToolExecutionContext) -> MeetingActionsTool.Review? = { error("Schema only") },
        maxChars: Int = 60_000,
    ) = MeetingActionsTool(read, local, todo, authorize, extract, review, maxChars).definition

    fun combine(base: List<ToolDefinition>, actions: ToolDefinition?, deepSeek: List<ToolDefinition>,
        authoring: List<ToolDefinition>, mcp: List<ToolDefinition> = emptyList(),
    ) = combineChatToolDefinitions(base + listOfNotNull(actions) + deepSeek + authoring, mcp)
}

/** All built-ins eligible for chat, before model/settings filters or dynamic registrations. */
fun chatBuiltInToolCandidates(host: List<ToolDefinition>, deepSeek: List<ToolDefinition>): List<ToolDefinition> =
    with(ChatTurnToolDefinitions) { combine(base(host), actions(), deepSeek(deepSeek), authoring()) }
