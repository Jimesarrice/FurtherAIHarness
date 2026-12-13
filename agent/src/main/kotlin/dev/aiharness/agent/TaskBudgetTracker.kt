package dev.aiharness.agent

import dev.aiharness.core.session.TaskBudgetState
import dev.aiharness.core.session.TaskLimit

internal class TaskBudgetTracker(
    private val config: AgentConfig,
    private val searchBudget: SearchBudget,
    previous: TaskBudgetState?,
) {
    private var state = previous ?: TaskBudgetState(toolLimit = config.maxIterations)
    private var notified = emptySet<TaskLimit>()

    init { previous?.let(searchBudget::useState) }

    fun snapshot() = searchBudget.snapshot(state)

    fun consumedTools(videoSucceeded: Boolean) {
        state = state.copy(
            toolRounds = state.toolRounds + 1,
            videoWorkflow = state.videoWorkflow || videoSucceeded,
            toolLimit = if (videoSucceeded && !state.videoWorkflow) maxOf(state.toolLimit, config.videoMaxIterations) else state.toolLimit,
        )
    }

    fun raise(command: TaskBudgetCommand): String {
        val before = snapshot()
        val kind = command.target(before)
        val current = when (kind) {
            TaskLimit.TOOLS -> before.toolLimit
            TaskLimit.SEARCH -> before.searchLimit
            TaskLimit.READ -> before.readLimit
            TaskLimit.CONTENT -> before.contentLimit
        }
        val limit = command.raisedLimit(kind, current)
        if (limit <= current) return "${kind.displayName()}限额未改变（当前 $current；不降低限额，也不能超过应用硬上限）。"
        state = when (kind) {
            TaskLimit.TOOLS -> before.copy(toolLimit = limit)
            TaskLimit.SEARCH -> before.copy(searchLimit = limit)
            TaskLimit.READ -> before.copy(readLimit = limit)
            TaskLimit.CONTENT -> before.copy(contentLimit = limit, contentBlocked = false)
        }
        searchBudget.useState(state)
        notified -= kind
        return "用户已将${kind.displayName()}限额从 $current 提高到 $limit。保留已用额度和已完成步骤，继续任务，不重复已经成功的操作。"
    }

    fun newNotice(): String? {
        val exhausted = snapshot().exhausted()
        val added = exhausted - notified
        notified = exhausted
        if (added.isEmpty()) return null
        val titles = added.joinToString("、") { it.displayName() }
        val next = if(TaskLimit.TOOLS in exhausted) "本次先汇报已有进展与剩余工作，不调用工具。" else "不要反复调用已达到限额的工具。"
        return "${titles}已达到任务限额。$next 如需继续，请提示用户在聊天中发送‘增加限额，继续’，或指定类别及数量。只有真实用户消息能提高限额。"
    }
}
