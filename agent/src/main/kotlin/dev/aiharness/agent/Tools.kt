package dev.aiharness.agent

import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.session.ChangePreview

/**
 * 工具注册表与执行契约（计划书 §4.6，R9）。
 *
 * 工具错误一律包装为 [ToolResult]（isError=true）回喂模型自纠，**不抛出中断循环**
 * （07 分册 §3 PocketPal TalentResult 模式）。
 */

/** 工具执行结果。错误也是结果（回喂自纠），不是异常。 */
data class ToolResult(val content: String, val isError: Boolean = false,
    /** Host-produced, non-retryable environment rejection. Finish locally without another inference. */
    val terminalMessage: String? = null,
    val media: List<dev.aiharness.core.engine.ChatMedia> = emptyList(),
    /** Let the model explain the tool result, with tools disabled until new user input. */
    val awaitUser: Boolean = false,
    val localSources: Set<dev.aiharness.core.engine.LocalContentSource> = emptySet(),
    /** UI-only Office edit preview. Never include this in the model-facing content. */
    val changes: ChangePreview = ChangePreview.Empty,
    val taskList: dev.aiharness.core.session.TaskListSnapshot? = null,
    /** Unlike awaitUser, finish independent calls already proposed, but do not solicit another batch. */
    val authorizationDenied: Boolean = false,
)

/** Original UI input before history compaction, independent of model-visible summaries. */
data class UserTurnContext(val userMessage:dev.aiharness.core.engine.ChatMessage,val previousAssistantText:String="",val sessionTitle:String=""){
    init{require(userMessage.role==dev.aiharness.core.engine.Role.USER)}
}

/** Host-created user input; never populated from model tool arguments or synthetic nudges. */
data class ToolExecutionContext(val sessionId:String="",val turnId:String="",val userText:String="",val previousAssistantText:String="",val sessionTitle:String="")

/** 工具执行器：给定 argumentsJson 返回结果。suspend 以支持并发执行。 */
fun interface ToolExecutor {
    suspend fun execute(argumentsJson: String): ToolResult
    /** Scoped nested calls always re-enter this turn's registry and approval gate. */
    suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker): ToolResult = execute(argumentsJson)
    suspend fun executeWithContext(argumentsJson:String,invoker:ToolInvoker,context:ToolExecutionContext):ToolResult = executeWithTools(argumentsJson,invoker)
}

fun interface ToolInvoker {
    suspend fun invoke(name: String, argumentsJson: String): ToolResult

    /** Host-only predicate evaluated after nested approval and immediately before execution. */
    suspend fun invokeGuarded(name: String, argumentsJson: String, isCurrent: suspend () -> Boolean): ToolResult =
        ToolResult("该执行器不支持复核来源，未执行操作。", isError = true)
}

/**
 * 工具定义。
 * @property isReadOnly 只读工具（search/read/calculator/datetime/library_search）审批门自动放行。
 * @property isConcurrencySafe 显式声明才并行（DSH 保守策略，默认 false 独占）。
 */
data class ToolDefinition(
    val schema: ToolSchema,
    val isReadOnly: Boolean,
    val isConcurrencySafe: Boolean = false,
    val executor: ToolExecutor,
    /** Host may classify targets at call time (e.g. existing-file overwrite). */
    val approvalLevel: ((String) -> Int)? = null,
    val approvalSummary: ((String) -> String)? = null,
    val onDenied: ((String, String) -> Unit)? = null,
    /** Read-only host check before approval or execution; never sourced from model arguments. */
    val preflight: (() -> ToolResult?)? = null,
    val requiresBiometric: Boolean = false,
    val requiresConfirmation: Boolean = false,
    /** Only built-in host definitions may occupy a reserved TODO name. */
    val hostTodo: Boolean = false,
    /** TODO bridge targets declared by a built-in, sandboxed script definition. */
    val nestedTodoTools: Set<String> = emptySet(),
    /** Host-only snapshot; ApprovalGate exposes its preview and executes this exact snapshot on success. */
    val prepareApproval: (suspend (String) -> PreparedToolCall)? = null,
    /** Host-created script whose only effects are calls through [ToolInvoker]. */
    val sandboxedScript: Boolean = false,
    /** Host wrapper performs its own recipient-specific egress authorization. */
    val handlesResolvedEgress: Boolean = false,
) {
    val name: String get() = schema.name
}

class PreparedToolCall(
    val summary: String,
    val execute: suspend () -> ToolResult,
    val declined: suspend () -> Unit = {},
)

/** 工具注册表（保序）。 */
class ToolRegistry(tools: List<ToolDefinition> = emptyList()) {
    private val map = LinkedHashMap<String, ToolDefinition>()

    init {
        tools.forEach { register(it) }
    }

    fun register(tool: ToolDefinition) {
        if (tool.name == dev.aiharness.core.engine.NATIVE_TOOL_SELECTION_NAME) return
        if (tool.name == dev.aiharness.core.session.TASK_LIST_TOOL_NAME) {
            if (tool === TaskListTool.definition) map.putIfAbsent(tool.name, tool)
            return
        }
        if (tool.name in TodoToolNames.all && (!tool.hostTodo || map.containsKey(tool.name))) return
        val executor = tool.executor
        val guarded = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String) =
                withObjectArguments(argumentsJson) { executor.execute(it) }

            override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker) =
                withObjectArguments(argumentsJson) { executor.executeWithTools(it, invoker) }

            override suspend fun executeWithContext(argumentsJson: String, invoker: ToolInvoker, context: ToolExecutionContext) =
                withObjectArguments(argumentsJson) { executor.executeWithContext(it, invoker, context) }
        }
        map[tool.name] = tool.copy(executor = guarded)
    }

    private suspend fun withObjectArguments(raw: String, execute: suspend (String) -> ToolResult): ToolResult {
        val arguments = dev.aiharness.core.engine.ToolArguments.normalize(raw)
        if (dev.aiharness.core.engine.ToolArguments.objectOrNull(arguments) == null) {
            return ToolResult("工具参数必须是有效的 JSON 对象。无参数时使用 {}。", isError = true)
        }
        return execute(arguments)
    }

    fun remove(name:String){map.remove(name)}

    fun get(name: String): ToolDefinition? = map[name]

    fun all(): List<ToolDefinition> = map.values.toList()

    /** 注入请求的工具定义列表。 */
    fun schemas(): List<ToolSchema> = map.values.map { it.schema }
}