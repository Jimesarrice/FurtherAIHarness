package dev.aiharness.agent

import dev.aiharness.core.engine.BoundedTextBudget
import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.AssistantDisplayPart
import dev.aiharness.core.engine.AssistantPartKind
import dev.aiharness.core.engine.Assistant
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.NATIVE_TOOL_SELECTION_NAME
import dev.aiharness.core.engine.ToolPrivacy
import dev.aiharness.core.engine.ToolLimitedEngine
import dev.aiharness.core.engine.isTextOnly
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.session.LoggedEvent
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.TurnRecovery
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Agent 工具循环（计划书 §4.6，PocketPal AgentRunner + DSH ReactLoop 合体，07 分册 §3 / 02 分册 §3）。
 *
 * 纯 Flow、零 UI 依赖、可单测。标准 function-calling 循环：
 * 请求 → 模型返回 tool_calls → 执行 → 结果回喂 → 再请求，直到无工具调用或触顶。
 *
 * - 迭代上限：云端默认 25、端侧 8（[AgentConfig.maxIterations]）；触顶追加 nudge + 下一轮禁 tools 强制收尾。
 * - 工具错误一律转结果回喂自纠，不中断循环；tool_call id 缺失合成确定性 id。
 * - KV 友好回填：assistant.content 只放干净前言，tool_calls 结构化携带。
 * - 重复调用提醒（同工具同参 [AgentConfig.repeatThresholds] 3/5/8）。
 * - 并行：仅 isConcurrencySafe 显式声明才并行（上限 [AgentConfig.maxParallel]），其余串行（DSH 保守）。
 * - 审批门 fail-closed（[ApprovalGate]）。
 *
 * 事件落库（core-session）：可选 [eventStore] 非 null 时每轮 append-only 落库（TurnStart/UserMessage/
 * AssistantStep/ToolResult/TurnEnd），供 deriveMessages 投影与中断恢复；null=不落库（向后兼容）。
 * 本循环同时产出 [AgentEvent] 流供上层 UI。
 */
sealed interface AgentEvent {
    /** A fresh request/retry replaces the previous streaming preview. */
    data object AttemptStarted : AgentEvent

    /** The attempt is durably accepted; retries must retain preceding steps. */
    data object StepCommitted : AgentEvent
    data class UserInjected(val message:ChatMessage):AgentEvent
    data object BoundedInboxCommitted : AgentEvent

    /** 模型流原始块（透传，供 UI/事件日志）。 */
    data class ModelChunk(val chunk: StreamChunk, val localSources: Set<LocalContentSource> = emptySet()) : AgentEvent

    /** 一次工具执行完成（含错误结果）。 */
    data class ToolExecuted(val call: ToolCallRef, val result: ToolResult) : AgentEvent

    /** 触顶提示（预算用尽，强制收尾）。 */
    data class Nudge(val message: String) : AgentEvent
    data class BudgetUpdated(val state: dev.aiharness.core.session.TaskBudgetState) : AgentEvent

    /** 重复调用提醒。 */
    data class RepeatReminder(val toolName: String, val count: Int) : AgentEvent

    data class RequestPrepared(val contextLimit:Int,val estimatedInputTokens:Int,val historyTrimmed:Boolean = false):AgentEvent
    data class RequestMeasured(val metrics:dev.aiharness.core.session.InferenceMetrics):AgentEvent

    /** 循环结束。 */
    data class Completed(val iterations: Int, val finishReason: FinishReason?) : AgentEvent
}

data class AgentConfig(
    /** 迭代上限（云端 25 / 端侧 8）。 */
    val maxIterations: Int = 25,
    /** 并行工具上限（仅 isConcurrencySafe）。 */
    val maxParallel: Int = 4,
    /** Bounded extra room after a real video tool succeeds; ordinary turns keep their budget. */
    val videoMaxIterations:Int=0,
    /** 重复调用提醒阈值。 */
    val repeatThresholds: List<Int> = listOf(3, 5, 8),
)

fun restrictedToolGuidance(name: String): String =
    "工具 $name 涉及受限的外部操作或数据交接，尚未获得本次用户授权；未执行。"

/** The host reserves steering without writing UserMessage; the loop consumes it on model output. */
class BoundedTextTurn(
    val budget: BoundedTextBudget,
    val meetingReference: String = "",
    val allowTools: Boolean = false,
    val reserveSteering: suspend () -> List<SessionEvent.UserMessage> = { emptyList() },
)

class AgentLoop(
    private val engine: CompletionEngine,
    private val registry: ToolRegistry,
    private val approval: ApprovalGate = ApprovalGate(),
    private val config: AgentConfig = AgentConfig(),
    /** 可选事件落库（core-session）；null=不落库（向后兼容）。非 null 时每轮事件 append-only 落库。 */
    private val eventStore: EventStore? = null,
    private val sessionId: String = "session",
    /** 重试策略（重试归循环层，适配器 0 重试）；retryable 错误先写 LlmRetry 日志再退避重试。 */
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val refreshDynamicTools:(() -> List<ToolDefinition>)?=null,
    private val claimSteering:(suspend () -> List<ChatMessage>)?=null,
    private val searchBudget: SearchBudget = SearchBudget(),
    /** Null means no authorization channel; a cloud loop must not forward new sensitive results. */
    private val authorizeLocalContent: (suspend (Set<dev.aiharness.core.engine.LocalContentSource>) -> Boolean)? = null,
    private val onDevice: Boolean = false,
    /** Host enables this only for a qualified tool-capable turn. */
    private val taskListEnabled: Boolean = false,
    private val authorizeToolEgress: (suspend (String, String, Set<LocalContentSource>) -> Boolean)? = null,
    private val authorizeResolvedEgress: (suspend (OutboundRecipient, String, Set<LocalContentSource>) -> Boolean)? = null,
    private val privacyBlockedMessage: String = "本次外发未获授权，未执行。",
    private val restrictedToolMessage: (String) -> String = ::restrictedToolGuidance,
) {
    /**
     * 以助手驱动循环（批 12 助手集成）：PromptAssembler 装配唯一 system 消息 + 注入助手 toolSet 对应工具，
     * 用户消息追加在后。model 取助手 defaultModel（缺省用 [fallbackModel]）。
     */
    fun runAssistant(
        assistant: Assistant,
        userMessage: String,
        fallbackModel: String,
        maxTokens: Int = 0,
    ): Flow<AgentEvent> {
        val tools = registry.all().filter { it.name in assistant.toolSet && engineAllowsTool(it.name) }.map { it.schema }
        val assembler = PromptAssembler()
        val system = if (engine.usesCompactSystemPrompt) assembler.assembleCompact(tools.mapTo(linkedSetOf()) { it.name })
            else assembler.assemble(assistant, localDevice = todoOnDevice)
        val request = GenerateRequest(
            model = assistant.defaultModel ?: fallbackModel,
            messages = listOf(system, ChatMessage(Role.USER, userMessage)),
            sampling = dev.aiharness.core.engine.SamplingParams(maxTokens = maxTokens),
            thinkingLevel = assistant.thinkingLevel,
            contextLimit = assistant.contextLimit,
            tools = tools,
        )
        return run(request, useDefaultTools = false)
    }

    private val engineToolNames = (engine as? ToolLimitedEngine)?.supportedToolNames
    private fun engineAllowsTool(name: String) = engineToolNames?.contains(name) != false

    private val todoOnDevice get() = onDevice && !engine.isTextOnly && engine !is ToolLimitedEngine

    fun run(
        request: GenerateRequest,
        inboxId: String = "",
        userInput: UserTurnContext? = null,
        previousBudget: dev.aiharness.core.session.TaskBudgetState? = null,
        useDefaultTools: Boolean = true,
        persistReplacement: ((SessionEvent.TurnStart, SessionEvent.UserMessage) -> LoggedEvent)? = null,
        boundedText: BoundedTextTurn? = null,
        // After persistence and tool filtering, before the first outbound authorization/measurement.
        beforeFirstRequest: (suspend (GenerateRequest) -> Unit)? = null,
    ): Flow<AgentEvent> = flow {
        val historicalCalls = mutableMapOf<String, ToolCallRef>()
        val messages = dev.aiharness.core.session.MessageProjection.redactTaskListHistory(request.messages, pairMissing = true).map { message ->
            message.toolCalls.forEach { historicalCalls[it.id] = it }
            val tagged = withAttachmentSources(message)
            if (tagged.role == Role.TOOL && tagged.localSources.isEmpty() && !tagged.toolResultIsError) {
                val call = historicalCalls[tagged.toolCallId]
                if (call != null) tagged.copy(localSources = LocalContentSource.forTool(call.name, call.argumentsJson)) else tagged
            } else tagged
        }.toMutableList()
        val repeatCount = HashMap<String, Int>()
        var iteration = 0
        val userCommand = userInput?.userMessage?.takeIf{it.imagePaths.isEmpty() && it.media.isEmpty()}?.let{TaskBudgetCommand.parse(it.content)}
        val budget = TaskBudgetTracker(config, searchBudget, previousBudget.takeIf { userCommand != null })
        var retryCount = 0
        var lastFinish: FinishReason? = null
        var awaitUser = false
        fun allowedSchema(schema: dev.aiharness.core.engine.ToolSchema) =
            engineAllowsTool(schema.name) && when (schema.name) {
                NATIVE_TOOL_SELECTION_NAME -> false
                TASK_LIST_TOOL_NAME -> taskListEnabled && (!onDevice || engine.usesNativeToolTemplate) && !engine.isTextOnly &&
                    eventStore != null && registry.get(schema.name) === TaskListTool.definition &&
                    schema == TaskListTool.definition.schema
                else -> schema.name !in TodoToolNames.all || (todoOnDevice && registry.get(schema.name)?.hostTodo == true)
            }
        val explicitTools = request.tools.isNotEmpty() || !useDefaultTools
        var requestTools = (if (explicitTools) request.tools else registry.schemas()).filter(::allowedSchema)
            .map { if (it.name in TodoToolNames.all) checkNotNull(registry.get(it.name)).schema else it }

        // 事件落库：turn 开始 + 本轮用户消息（模型可见⟺已落库）
        val turnId = "turn-${System.nanoTime()}"
        val taskListController = requestTools.takeIf { explicitTools && TaskListTool.definition.schema in it }
            ?.let { TaskListController(turnId) }
        if (taskListController == null) requestTools = requestTools.filterNot { it.name == TASK_LIST_TOOL_NAME }
        val nativeToolSelection = boundedText?.takeIf { it.allowTools && engine.usesNativeToolTemplate }
            ?.let { NativeToolSelection(it.budget) }?.takeIf { it.needsSelection(requestTools) }
        var hasSavedTaskList = false
        var hasTaskListStep = false
        val originalUser=userInput?.userMessage?:request.messages.lastOrNull{it.role==Role.USER}
        var trustedUserText=originalUser?.content.orEmpty()
        var previousAssistantText=userInput?.previousAssistantText?:request.messages.take(request.messages.indexOfLast{it.role==Role.USER}.coerceAtLeast(0)).lastOrNull{it.role==Role.ASSISTANT}?.content.orEmpty()
        val turnStartEvent = SessionEvent.TurnStart(turnId)
        val inputEvent = originalUser?.let { SessionEvent.UserMessage(it.content, it.imagePaths, inboxId, it.media, it.localSources) }
        val deferredInitial = inputEvent.takeIf { boundedText != null && inboxId.isNotEmpty() }
        val reserved = mutableListOf<SessionEvent.UserMessage>()
        val injected = mutableListOf<ChatMessage>()
        if (deferredInitial != null) {
            check(persistReplacement == null && eventStore != null)
            reserved.add(deferredInitial)
        }
        var requiredStart = messages.lastIndex
        val baseSystem = boundedText?.let {
            check(messages.firstOrNull()?.role == Role.SYSTEM && messages.lastOrNull()?.role == Role.USER)
            it.budget.outputLimit(listOf(messages.first(), messages.last()), 0)
            messages.first()
        }
        val turnStart = if (persistReplacement != null) {
            persistReplacement(turnStartEvent, checkNotNull(inputEvent))
        } else {
            val saved = eventStore?.append(sessionId, turnStartEvent)
            if (deferredInitial == null) inputEvent?.let { eventStore?.append(sessionId, it) }
            saved
        }
        fun closeFailedTaskListTurn(reason: String = "ERROR") {
            if (eventStore == null || turnStart == null) return
            val events = eventStore.events(sessionId).filter { it.seq >= turnStart.seq }
            // Without every tool reply, closing the turn would prevent the normal recovery repair.
            for (repair in TurnRecovery.closeInterruptedTurns(events, expectedTurnId = turnId)) {
                eventStore.append(sessionId, if (repair is SessionEvent.TurnEnd) repair.copy(reason = reason) else repair)
            }
        }
        var lastBudget: dev.aiharness.core.session.TaskBudgetState? = null
        suspend fun publishBudget() {
            val current = budget.snapshot()
            if (lastBudget == current) return
            lastBudget = current
            eventStore?.append(sessionId, SessionEvent.TaskBudget(current))
            emit(AgentEvent.BudgetUpdated(current))
        }
        suspend fun notifyBudget() {
            budget.newNotice()?.let { notice ->
                emit(AgentEvent.Nudge(notice))
                messages.add(ChatMessage(Role.USER, "【宿主通知】$notice"))
            }
        }
        suspend fun inject(message: ChatMessage) {
            if (message.role == Role.USER) {
                trustedUserText = message.content
                previousAssistantText = messages.lastOrNull{it.role==Role.ASSISTANT}?.content.orEmpty()
            }
            val tagged = withAttachmentSources(message)
            messages.add(tagged)
            if (boundedText == null) emit(AgentEvent.UserInjected(message)) else injected.add(tagged)
            if (message.role == Role.USER && message.imagePaths.isEmpty() && message.media.isEmpty()) {
                TaskBudgetCommand.parse(message.content)?.let { command -> messages.add(ChatMessage(Role.USER, "【宿主通知】${budget.raise(command)}")) }
                publishBudget()
            }
        }

        suspend fun takeSteering(): List<ChatMessage> {
            if (boundedText == null) return claimSteering?.invoke().orEmpty()
            val inputs = boundedText.reserveSteering()
            if (inputs.isNotEmpty()) check(eventStore != null)
            reserved.addAll(inputs)
            return inputs.map { ChatMessage(Role.USER, it.content, imagePaths = it.imagePaths, media = it.media, localSources = it.localSources) }
        }

        userCommand?.let { messages.add(ChatMessage(Role.USER, "【宿主通知】${budget.raise(it)}")) }
        publishBudget()
        try {
        while (true) {
            // A retry keeps the exact unanswered batch, including any already consumed inputs.
            if (!awaitUser && (boundedText == null || retryCount == 0)) takeSteering().forEach { inject(it) }
            iteration++
            emit(AgentEvent.AttemptStarted)
            val currentBudget=budget.snapshot()
            val disableTools = boundedText?.allowTools == false || awaitUser || currentBudget.toolRounds >= currentBudget.toolLimit
            // 工具集：请求自带 tools 优先（runAssistant 已按助手 toolSet 过滤），否则用注册表全集
            val eligibleTools = if (disableTools) emptyList() else requestTools.filter(::allowedSchema)
            val selection = nativeToolSelection.takeUnless { disableTools }
            val catalog = if (selection == null) emptyList() else eligibleTools
            val candidateTools = selection?.offered(catalog) ?: eligibleTools
            val allowedTodos = candidateTools.mapTo(mutableSetOf()) { it.name } intersect TodoToolNames.all
            fun declaredTodos(name: String) = registry.get(name)?.nestedTodoTools.orEmpty()
            val tools = candidateTools.filter { schema ->
                val targets = declaredTodos(schema.name)
                targets.isEmpty() || targets.any { it in allowedTodos }
            }
            val selectedTodoBridges = tools.filter { declaredTodos(it.name).isNotEmpty() }.mapTo(mutableSetOf()) { it.name }
            fun identifiesTodo(name: String) = name in TodoToolNames.all || declaredTodos(name).isNotEmpty()
            val req = if (boundedText == null) request.copy(messages = messages.toList(), tools = tools) else {
                val base = checkNotNull(baseSystem)
                val system = if (selection == null) base else base.copy(content = base.content + "\n\n" + selection.instructions(catalog))
                val fitted = boundedText.budget.fitRequired(system,
                    messages.subList(1, requiredStart), messages.subList(requiredStart, messages.size),
                    boundedText.meetingReference, tools, boundedText.allowTools)
                request.copy(messages = fitted, tools = tools,
                    contextLimit = boundedText.budget.context,
                    sampling = request.sampling.copy(maxTokens = boundedText.budget.outputLimit(fitted, request.sampling.maxTokens, tools)))
            }
            if (iteration == 1 && retryCount == 0) beforeFirstRequest?.invoke(req)
            val requestSources = req.messages.flatMapTo(linkedSetOf()) { it.localSources }
            val toolCalls = ArrayList<ToolCallRef>()
            var streamedTodo = false
            val assistantText = StringBuilder()
            val reasoningText = StringBuilder()
            val displayParts=ArrayList<AssistantDisplayPart>()
            fun appendDisplay(kind:AssistantPartKind,text:String){
                if(text.isEmpty())return
                val last=displayParts.lastOrNull()
                if(last?.kind==kind)displayParts[displayParts.lastIndex]=last.copy(length=last.length+text.length)
                else displayParts+=AssistantDisplayPart(kind,text.length)
            }
            var failure: LlmFailure? = null
            var attemptFinish: FinishReason? = null
            var startedAt=System.nanoTime();var firstAt:Long?=null;var lastDeltaAt:Long?=null
            var requestUsage:dev.aiharness.core.engine.TokenUsage?=null
            val requestId=java.util.UUID.randomUUID().toString()
            val meter=dev.aiharness.core.context.TokenMeter()
            val estimatedInput=meter.estimateMessages(req.messages)+req.messages.sumOf{m->m.toolCalls.sumOf{meter.estimate(it.name+it.argumentsJson)}}+req.tools.sumOf{meter.estimate(it.name+it.description+it.parametersJson)}
            fun measurement(cancelled:Boolean=false)=dev.aiharness.core.session.InferenceMetrics(
                turnId,requestId,req.model,firstAt?.let{(it-startedAt)/1_000_000},(System.nanoTime()-startedAt)/1_000_000,
                firstAt?.let{first->lastDeltaAt?.let{last->(last-first)/1_000_000}},requestUsage,req.contextLimit,estimatedInput,failure!=null || cancelled,
            )
            emit(AgentEvent.RequestPrepared(req.contextLimit,estimatedInput, boundedText != null && req.messages.size < messages.size))
            val modelBlock = if (onDevice || requestSources.isEmpty()) null else try {
                if (authorizeLocalContent?.invoke(requestSources) == true) null else privacyBlockedMessage
            } catch (denied: OutboundPrivacyDenied) {
                denied.guidance
            }
            if (modelBlock != null) {
                val failure = LlmFailure(dev.aiharness.core.engine.LlmErrorCode.INVALID_REQUEST, modelBlock)
                emit(AgentEvent.ModelChunk(StreamChunk.Error(failure)))
                eventStore?.append(sessionId, SessionEvent.TurnEnd(turnId, "local_content_blocked"))
                emit(AgentEvent.Completed(iteration, FinishReason.ERROR))
                return@flow
            }
            var hasOutput = false
            startedAt=System.nanoTime()
            collectModelStream(req, onCancelled = {
                // Keep the visible partial answer when the user stops a stream.
                eventStore?.append(sessionId, SessionEvent.InferenceMeasured(measurement(true)))
                if ((boundedText == null || hasOutput) && (assistantText.isNotEmpty() || reasoningText.isNotEmpty())) {
                    eventStore?.append(sessionId, SessionEvent.AssistantStep(
                        assistantText.toString(), reasoning = reasoningText.toString(),
                        displayParts = displayParts.filter { it.kind != AssistantPartKind.TOOL },
                        localSources = if (streamedTodo) requestSources + LocalContentSource.TODO else requestSources,
                    ))
                }
            }) { incoming ->
                if(disableTools && (incoming is StreamChunk.ToolCallDelta || incoming is StreamChunk.BlockEnd && incoming.block is ContentBlock.ToolCall))return@collectModelStream
                val chunk=if(incoming is StreamChunk.BlockEnd && incoming.block is ContentBlock.ToolCall){
                    val call=incoming.block as ContentBlock.ToolCall
                    incoming.copy(block = call.copy(
                        id = call.id.ifBlank { "call_${iteration}_${toolCalls.size}" },
                        argumentsJson = dev.aiharness.core.engine.ToolArguments.normalize(call.argumentsJson),
                    ))
                }else incoming
                val hasDelta=when(chunk){is StreamChunk.TextDelta->chunk.text.isNotEmpty();is StreamChunk.ReasoningDelta->chunk.text.isNotEmpty();is StreamChunk.ToolCallDelta->chunk.argsDelta.isNotEmpty() || !chunk.name.isNullOrEmpty();else->false}
                if(hasDelta){val now=System.nanoTime();if(firstAt==null)firstAt=now;lastDeltaAt=now}
                if(chunk is StreamChunk.Usage)requestUsage=chunk.usage
                val name = when (chunk) {
                    is StreamChunk.ToolCallDelta -> chunk.name
                    is StreamChunk.BlockEnd -> (chunk.block as? ContentBlock.ToolCall)?.name
                    else -> null
                }
                if (name != null && identifiesTodo(name)) streamedTodo = true
                if (boundedText != null && !hasOutput && when (chunk) {
                    is StreamChunk.TextDelta -> chunk.text.isNotBlank()
                    is StreamChunk.ReasoningDelta -> chunk.text.isNotBlank()
                    is StreamChunk.BlockEnd -> when (val block = chunk.block) {
                        is ContentBlock.Text -> block.text.isNotBlank()
                        is ContentBlock.Reasoning -> block.text.isNotBlank()
                        is ContentBlock.ToolCall -> boundedText.allowTools
                    }
                    else -> false
                }) {
                    hasOutput = true
                    if (reserved.isNotEmpty()) {
                        for (input in reserved) checkNotNull(eventStore).append(sessionId, input)
                        reserved.clear()
                        emit(AgentEvent.BoundedInboxCommitted)
                    }
                    for (message in injected) emit(AgentEvent.UserInjected(message))
                    injected.clear()
                }
                val liveSources = if (boundedText != null) requestSources else if (streamedTodo) setOf(LocalContentSource.TODO) else emptySet()
                emit(AgentEvent.ModelChunk(chunk, liveSources))
                when (chunk) {
                    is StreamChunk.BlockEnd -> {
                        val b = chunk.block
                        if (b is ContentBlock.ToolCall) {
                            val id = b.id.ifBlank { "call_${iteration}_${toolCalls.size}" }
                            toolCalls.add(ToolCallRef(id, b.name, b.argumentsJson))
                            displayParts+=AssistantDisplayPart(AssistantPartKind.TOOL,callId=id)
                        }
                    }
                    is StreamChunk.TextDelta -> {assistantText.append(chunk.text);appendDisplay(AssistantPartKind.TEXT,chunk.text)}
                    is StreamChunk.ReasoningDelta -> {reasoningText.append(chunk.text);appendDisplay(AssistantPartKind.REASONING,chunk.text)}
                    is StreamChunk.Finish -> {
                        attemptFinish = chunk.reason
                        lastFinish = chunk.reason
                    }
                    is StreamChunk.Error -> failure = chunk.failure
                    else -> Unit
                }
            }

            val metrics=measurement()
            eventStore?.append(sessionId,SessionEvent.InferenceMeasured(metrics))
            emit(AgentEvent.RequestMeasured(metrics))

            // 重试（重试归循环层）：retryable 错误且未超限 → 先写 LlmRetry 意图日志再退避重试
            val f = failure
            if (f != null && retryPolicy.isRetryable(f) && retryCount < retryPolicy.maxRetries) {
                val backoff = retryPolicy.backoffMs(retryCount, f.retryAfterMs)
                eventStore?.append(sessionId, SessionEvent.LlmRetry(retryCount + 1, backoff, f.code.name))
                retryCount++
                iteration-- // A network retry must not consume a tool iteration.
                reasoningText.clear()
                delay(backoff)
                continue // 重发同一请求（messages 未变）
            }

            if (boundedText != null && !hasOutput) {
                val finish = if (attemptFinish == FinishReason.CANCELLED) FinishReason.CANCELLED else FinishReason.ERROR
                if (f == null && finish == FinishReason.ERROR) {
                    emit(AgentEvent.ModelChunk(StreamChunk.Error(LlmFailure(
                        dev.aiharness.core.engine.LlmErrorCode.UNKNOWN, "本机模型未返回有效内容。"))))
                }
                eventStore?.append(sessionId, SessionEvent.TurnEnd(turnId, finish.name))
                emit(AgentEvent.Completed(iteration, finish))
                return@flow
            }
            val batchHasTodo = toolCalls.any { identifiesTodo(it.name) }
            val assistantSources = if (streamedTodo || batchHasTodo) requestSources + LocalContentSource.TODO else requestSources
            val nestedTodoWriteIds = toolCalls.filter { call ->
                call.name in selectedTodoBridges && declaredTodos(call.name).any { it in allowedTodos && it in TodoToolNames.writes }
            }
                .mapTo(mutableSetOf()) { it.id }
            // Include the first attempted snapshot even when its receipt never made it to storage.
            hasTaskListStep = hasTaskListStep || toolCalls.any { it.name == TASK_LIST_TOOL_NAME }
            // 事件落库：助手步（干净前言 + 思考过程 + 结构化 toolCalls）
            eventStore?.append(
                sessionId,
                SessionEvent.AssistantStep(
                    assistantText.toString(),
                    reasoning = reasoningText.toString(),
                    toolCalls = toolCalls,
                    displayParts = displayParts.toList(),
                    localSources = assistantSources,
                    nestedTodoWriteCallIds = nestedTodoWriteIds,
                ),
            )

            emit(AgentEvent.StepCommitted)

            // 无工具调用 / 引擎错误（不可重试或超限）/ 触顶禁 tools → 收尾
            if (f == null && toolCalls.isEmpty() && !awaitUser) {
                val steering=takeSteering()
                if(steering.isNotEmpty()){
                    messages.add(ChatMessage(Role.ASSISTANT,assistantText.toString(),reasoning=reasoningText.toString(),localSources=assistantSources))
                    if (boundedText != null) {
                        requiredStart = messages.size
                        retryCount = 0
                    }
                    steering.forEach { inject(it) }
                    continue
                }
            }
            val taskListCanUpdate = attemptFinish == FinishReason.TOOL_CALLS || attemptFinish == FinishReason.STOP
            if (f != null || toolCalls.isEmpty() || disableTools) {
                val reason = if (hasSavedTaskList) when {
                    f != null -> "ERROR"
                    currentBudget.toolRounds >= currentBudget.toolLimit -> "task_list_budget"
                    awaitUser -> "task_list_await_user"
                    else -> attemptFinish?.name ?: "complete"
                } else lastFinish?.name ?: "complete"
                if (hasTaskListStep && (toolCalls.isNotEmpty() || f != null)) closeFailedTaskListTurn(reason)
                else eventStore?.append(sessionId, SessionEvent.TurnEnd(turnId, reason))
                emit(AgentEvent.Completed(iteration, lastFinish))
                return@flow
            }
            retryCount = 0 // 成功请求重置重试计数

            // KV 友好回填：assistant 干净前言 + 结构化 tool_calls
            messages.add(ChatMessage(Role.ASSISTANT, assistantText.toString(), toolCalls = toolCalls, reasoning = reasoningText.toString(), localSources=assistantSources))

            // 执行工具：全 concurrencySafe 才并行（≤maxParallel 分批），否则串行
            val results = executeBatch(toolCalls,ToolExecutionContext(sessionId,turnId,trustedUserText,previousAssistantText,userInput?.sessionTitle.orEmpty()), assistantSources, allowedTodos, selectedTodoBridges,
                taskListController.takeIf { taskListCanUpdate && TaskListTool.definition.schema in req.tools },
                selection?.definition(catalog),
            ) { call, executed ->
                val snapshot = executed.taskList?.takeIf { call.name == TASK_LIST_TOOL_NAME && !executed.isError }
                val result = executed.copy(
                    localSources = if (identifiesTodo(call.name)) executed.localSources + LocalContentSource.TODO else executed.localSources,
                    taskList = snapshot,
                )
                eventStore?.append(sessionId, SessionEvent.ToolResult(call.id, result.content, result.isError, result.media, result.localSources, changes = result.changes, taskList = snapshot))
                if (snapshot != null) {
                    checkNotNull(taskListController).commit(call.id, snapshot)
                    hasSavedTaskList = true
                }
                messages.add(ChatMessage(Role.TOOL, result.content, toolCallId = call.id, toolResultIsError = result.isError, localSources = result.localSources))
                emit(AgentEvent.ToolExecuted(call, result))
            }
            budget.consumedTools(results.any { (call,result) -> call.name.startsWith("video_") && !result.isError })
            publishBudget()
            if(refreshDynamicTools!=null && results.any{(call,result)->!result.isError && call.name in setOf("script_register","script_remove")}){
                val candidates = refreshDynamicTools.invoke().filter { it.name.startsWith("script_") && it.name !in TodoToolNames.all }
                val counts = candidates.groupingBy { it.name }.eachCount()
                val refreshed = candidates.filter { counts[it.name] == 1 && it.schema.description.isNotBlank() }
                registry.all().filter{it.name.startsWith("script_")}.forEach{registry.remove(it.name)}
                refreshed.forEach{registry.register(it)}
                requestTools=requestTools.filterNot{it.name.startsWith("script_")}+refreshed.map{it.schema}
            }
            for ((call, result) in results) {
                val key = call.name + "|" + call.argumentsJson
                val c = (repeatCount[key] ?: 0) + 1
                repeatCount[key] = c
                if (c in config.repeatThresholds) emit(AgentEvent.RepeatReminder(call.name, c))
            }

            results.firstNotNullOfOrNull { it.second.terminalMessage }?.let { message ->
                eventStore?.append(sessionId, SessionEvent.AssistantStep(message))
                emit(AgentEvent.ModelChunk(StreamChunk.BlockStart(0, BlockType.TEXT)))
                emit(AgentEvent.ModelChunk(StreamChunk.TextDelta(0, message)))
                emit(AgentEvent.ModelChunk(StreamChunk.BlockEnd(0, ContentBlock.Text(message))))
                emit(AgentEvent.ModelChunk(StreamChunk.Finish(FinishReason.STOP)))
                emit(AgentEvent.StepCommitted)
                eventStore?.append(sessionId, SessionEvent.TurnEnd(turnId, "incompatible_environment"))
                emit(AgentEvent.Completed(iteration, FinishReason.STOP))
                return@flow
            }

            awaitUser = results.any { it.second.awaitUser || it.second.authorizationDenied }
            if (!awaitUser) notifyBudget()
        }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                // Repair only current-turn calls that were durable but lack a durable result.
                if (eventStore != null && turnStart != null) {
                    runCatching {
                        val events = eventStore.events(sessionId).filter { it.seq >= turnStart.seq }
                        TurnRecovery.closeInterruptedTurns(events, cancelled = true, expectedTurnId = turnId)
                            .forEach { eventStore.append(sessionId, it) }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            if (hasTaskListStep || boundedText != null) runCatching { closeFailedTaskListTurn() }
            throw e
        }
    }

    // Keep collection and its exception handler outside the turn coroutine's large state machine.
    private suspend fun collectModelStream(
        request: GenerateRequest,
        onCancelled: () -> Unit,
        onChunk: suspend (StreamChunk) -> Unit,
    ) {
        try {
            engine.stream(request).collect { onChunk(it) }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { onCancelled() }
            throw cancelled
        }
    }

    private fun withAttachmentSources(message: ChatMessage): ChatMessage = if (message.role != Role.USER) message else
        message.copy(localSources = message.localSources + LocalContentSource.attachments(message.imagePaths, message.media))

    private suspend fun executeBatch(
        calls: List<ToolCallRef>,
        context: ToolExecutionContext,
        inputSources: Set<LocalContentSource>,
        allowedTodos: Set<String>,
        selectedTodoBridges: Set<String>,
        taskList: TaskListController?,
        toolSelection: ToolDefinition?,
        completed: suspend (ToolCallRef, ToolResult) -> Unit,
    ): List<Pair<ToolCallRef, ToolResult>> {
        val sensitive = inputSources.toMutableSet()
        // Local-only tools remain eligible even when the turn carries local provenance.
        // Tools with an external effect stay serial so each egress decision sees the full source set.
        val allSafe = calls.size > 1 && calls.all {
            it.name != TASK_LIST_TOOL_NAME && it.name != toolSelection?.name &&
                registry.get(it.name)?.let { tool ->
                    tool.isConcurrencySafe && !tool.requiresBiometric && !tool.handlesResolvedEgress &&
                        !tool.sandboxedScript && tool.nestedTodoTools.isEmpty()
                } == true &&
                ToolPrivacy.classify(it.name, it.argumentsJson).egress == ToolPrivacy.Egress.NONE &&
                LocalContentSource.forTool(it.name, it.argumentsJson).isEmpty()
        }
        return if (allSafe) {
            val out = ArrayList<Pair<ToolCallRef, ToolResult>>()
            for (batch in calls.chunked(config.maxParallel)) {
                coroutineScope {
                    val channel=kotlinx.coroutines.channels.Channel<Pair<ToolCallRef,ToolResult>>(batch.size)
                    batch.forEach{call->launch { channel.send(call to executeTool(call,context,sensitive.toMutableSet(),allowedTodos,selectedTodoBridges)) }}
                    repeat(batch.size){val pair=channel.receive();out+=pair;completed(pair.first,pair.second)}
                    channel.close()
                }
            }
            out
        } else {
            val out = ArrayList<Pair<ToolCallRef, ToolResult>>()
            var terminal: String? = null
            var awaitInput = false
            for (call in calls) {
                val result = when {
                    terminal != null -> ToolResult("SKIPPED_INCOMPATIBLE_ENVIRONMENT: $terminal", isError = true, terminalMessage = terminal)
                    awaitInput -> ToolResult("需要用户补充信息，当前批次余下工具调用已暂停。", isError = true)
                    else -> executeTool(call, context, sensitive, allowedTodos, selectedTodoBridges,
                        taskList = taskList, toolSelection = toolSelection)
                }
                out += call to result
                completed(call,result)
                terminal = terminal ?: result.terminalMessage
                awaitInput = awaitInput || result.awaitUser
            }
            out
        }
    }

    private suspend fun executeTool(call: ToolCallRef, context: ToolExecutionContext, sensitive: MutableSet<LocalContentSource>,
        allowedTodos: Set<String>, selectedTodoBridges: Set<String>, parentTodoTools: Set<String>? = null,
        recheckCurrent: suspend () -> Boolean = { true },
        taskList: TaskListController? = null,
        toolSelection: ToolDefinition? = null,
    ): ToolResult {
        if (call.name != toolSelection?.name && !engineAllowsTool(call.name)) {
            return ToolResult("当前模型未启用工具：${call.name}", isError = true)
        }
        val tool = toolSelection?.takeIf { it.name == call.name } ?: registry.get(call.name)
        if (call.name == TASK_LIST_TOOL_NAME &&
            (taskList == null || parentTodoTools != null || tool !== TaskListTool.definition)) {
            return ToolResult("TASK_LIST_UNAVAILABLE", isError = true)
        }
        val declaredTodos = tool?.nestedTodoTools.orEmpty()
        val rule = ToolPrivacy.classify(call.name, call.argumentsJson)
        val sources = LocalContentSource.forTool(call.name, call.argumentsJson) +
            if (declaredTodos.isNotEmpty()) setOf(LocalContentSource.TODO) else emptySet()
        if (LocalContentSource.TODO in sources) sensitive += LocalContentSource.TODO
        if (call.name in TodoToolNames.all && (!todoOnDevice || call.name !in allowedTodos || tool?.hostTodo != true ||
                (parentTodoTools != null && call.name !in parentTodoTools))) {
            return ToolResult("待办工具仅在获准使用该工具的设备内会话中可用。", isError = true, localSources = sources)
        }
        if (declaredTodos.isNotEmpty() && (call.name !in selectedTodoBridges || parentTodoTools != null)) {
            return ToolResult("当前会话未开放此脚本的待办桥接。", isError = true, localSources = sources)
        }
        val nestedTodos = declaredTodos intersect allowedTodos
        if (tool == null) return ToolResult("未知工具：${call.name}", isError = true)
        // An automatic parse of a recording must be local, not an unconditionally rejected upload.
        val recording = rule.blocksRecordingReference && LocalContentSource.isRecordingReference(call.argumentsJson)
        if (recording && call.name == "doc_parse") {
            val args = dev.aiharness.core.engine.ToolArguments.objectOrNull(call.argumentsJson)
            if (args != null && ("engine" !in args || args["engine"] == kotlinx.serialization.json.JsonPrimitive("auto"))) {
                val local = kotlinx.serialization.json.JsonObject(args + ("engine" to kotlinx.serialization.json.JsonPrimitive("local")))
                return executeTool(call.copy(argumentsJson = local.toString()), context, sensitive, allowedTodos,
                    selectedTodoBridges, parentTodoTools, recheckCurrent, taskList, toolSelection)
            }
        }
        if (recording) {
            return ToolResult("此操作不能直接传递原始会议录音引用，请使用本机会议工具。", isError = true, authorizationDenied = true)
        }
        tool.preflight?.invoke()?.let { return it }
        val arguments = dev.aiharness.core.engine.ToolArguments.normalize(call.argumentsJson)
        // Sandboxed scripts only have effects through child calls, which re-enter this gate.
        val handoffSources = sensitive + rule.inputSources
        val restricted = rule.egress == ToolPrivacy.Egress.RESTRICTED && handoffSources.isNotEmpty() &&
            !tool.sandboxedScript && !tool.handlesResolvedEgress
        if (restricted && (!ToolPrivacy.hasExplicitRule(call.name) || authorizeToolEgress == null)) {
            return ToolResult(restrictedToolMessage(call.name), isError = true, authorizationDenied = true)
        }
        val egressSources = when {
            tool.handlesResolvedEgress -> sensitive.toSet() + rule.outboundSources + rule.inputSources
            rule.egress == ToolPrivacy.Egress.UPLOAD -> sources + sensitive + rule.outboundSources + rule.inputSources
            rule.egress == ToolPrivacy.Egress.CONTEXT -> sensitive + rule.outboundSources + rule.inputSources
            else -> emptySet()
        }
        var nestedTerminal: ToolResult? = null
        var nestedDenied = false
        val nestedSources = linkedSetOf<LocalContentSource>()
        val nestedCalls = Mutex()
        var prepared: PreparedToolCall? = null
        val decision = try {
            prepared = tool.prepareApproval?.invoke(arguments)
            val effective = prepared?.let { snapshot ->
                tool.copy(approvalSummary = { snapshot.summary }, requiresConfirmation = true)
            } ?: tool
            approval.decide(effective, arguments, call.id)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { PreToolDecision.Deny("参数或审批失败：${e.message}") }
        return when (val d = decision) {
            is PreToolDecision.Allow ->
                try {
                    currentCoroutineContext().ensureActive()
                    if (restricted && authorizeToolEgress?.invoke(call.name, arguments, handoffSources) != true) {
                        return ToolResult(restrictedToolMessage(call.name), isError = true, authorizationDenied = true)
                    }
                    if (egressSources.isNotEmpty() && !rule.resolvedEgress && !tool.handlesResolvedEgress &&
                        authorizeToolEgress?.invoke(call.name, arguments, egressSources) != true) {
                        return ToolResult(privacyBlockedMessage, isError = true, authorizationDenied = true)
                    }
                    if (!recheckCurrent()) return ToolResult("会议来源或确认已失效，未执行操作。", isError = true)
                    currentCoroutineContext().ensureActive()
                    val outbound = OutboundPrivacy(egressSources, privacyBlockedMessage) { recipient, request, data ->
                        authorizeResolvedEgress?.invoke(recipient, request, data) == true
                    }
                    val executed = withContext(outbound) {
                        if (call.name == TASK_LIST_TOOL_NAME) checkNotNull(taskList).propose(call.id, arguments)
                        else prepared?.execute?.invoke() ?: tool.executor.executeWithContext(arguments, object : ToolInvoker {
                            override suspend fun invoke(name: String, argumentsJson: String): ToolResult =
                                invokeGuarded(name, argumentsJson) { true }

                            override suspend fun invokeGuarded(name: String, argumentsJson: String, isCurrent: suspend () -> Boolean): ToolResult =
                                nestedCalls.withLock {
                                    nestedTerminal ?: executeTool(
                                        ToolCallRef(id = "${call.id}/" + java.util.UUID.randomUUID(), name = name, argumentsJson = argumentsJson),
                                        context, sensitive, allowedTodos, selectedTodoBridges, nestedTodos,
                                        recheckCurrent = { recheckCurrent() && isCurrent() },
                                    ).also {
                                        nestedSources += it.localSources
                                        nestedDenied = nestedDenied || it.authorizationDenied
                                        if (it.terminalMessage != null || it.awaitUser) nestedTerminal = it
                                    }
                                }
                        }, context)
                    }
                    val result = nestedTerminal ?: executed
                    val provenance = nestedSources + result.localSources + sources +
                        if (result.media.isEmpty()) emptySet() else setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH)
                    sensitive += provenance
                    // A multi-step backend may keep an earlier receipt when a subsequent send was denied.
                    result.copy(localSources = provenance, taskList = result.taskList.takeIf { call.name == TASK_LIST_TOOL_NAME },
                        authorizationDenied = result.authorizationDenied || nestedDenied || outbound.denied)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val result = if (e is OutboundPrivacyDenied) ToolResult(e.guidance, isError = true, authorizationDenied = true)
                        else nestedTerminal ?: ToolResult("工具执行失败：${e.message ?: e.toString()}", isError = true, localSources = sources)
                    val provenance = result.localSources + nestedSources
                    sensitive += provenance
                    result.copy(localSources = provenance, authorizationDenied = result.authorizationDenied || nestedDenied)
                }
            is PreToolDecision.Deny -> {
                prepared?.declined?.invoke()
                tool.onDenied?.invoke(arguments, d.reason)
                if (tool.name == "request_approval") ToolResult(if (d.timedOut) "timeout" else "denied")
                else ToolResult("工具调用被拒绝：${d.reason}", isError = true, authorizationDenied = rule.egress != ToolPrivacy.Egress.NONE && d.authorizationDenied)
            }
            is PreToolDecision.Ask -> ToolResult("工具调用被拒绝：无答复通道", isError = true)
        }
    }

}
