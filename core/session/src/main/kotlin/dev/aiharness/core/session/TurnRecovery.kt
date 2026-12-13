package dev.aiharness.core.session

import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.TodoToolNames

/**
 * 进程被杀恢复（计划书 §3.4，DSH interruptedTurnClosers 模式）。
 *
 * 扫描未闭合 turn（TurnStart 无对应 TurnEnd）→ 为悬空 tool call（AssistantStep.toolCalls 无对应
 * ToolResult）补合成错误结果 + turn/end，会话可继续。返回需追加的合成事件（调用方 append 到日志，
 * 保持 append-only；合成事件落库后投影即含错误结果，模型可据此自纠）。
 *
 * 纯函数（事件列表 → 合成事件列表），可离线单测。已闭合 turn 不动。
 */
object TurnRecovery {

    fun closeInterruptedTurns(
        events: List<LoggedEvent>, cancelled: Boolean = false, taskListOnly: Boolean = false,
        expectedTurnId: String? = null,
    ): List<SessionEvent> {
        val sessionId = events.firstOrNull()?.sessionId ?: return emptyList()
        val visible = ArrayList<LoggedEvent>()
        for (row in events) {
            if (row.sessionId != sessionId) continue
            val rewind = row.event as? SessionEvent.HistoryRewind
            if (rewind == null) visible += row else visible.removeAll { it.seq >= rewind.fromSeq }
        }
        val turns = mutableListOf<Turn>()
        var current: Turn? = null
        for (row in visible) {
            when (val event = row.event) {
                is SessionEvent.TurnStart -> current = Turn(event.turnId).also(turns::add)
                is SessionEvent.TurnEnd -> if (event.turnId == current?.id) current = null
                is SessionEvent.AssistantStep -> current?.step(event)
                is SessionEvent.UserMessage -> current?.batch = null
                is SessionEvent.ToolResult -> current?.batch?.takeIf { batch ->
                    event.callId in batch.calls && (event.taskList == null || event.taskList.turnId == current?.id)
                }?.answered?.add(event.callId)
                else -> Unit
            }
        }

        if (taskListOnly) {
            // Untagged receipts can only be appended to the current tail batch. Do not attach a
            // repair to a newer turn or feed a broken mixed batch to a provider.
            for (turn in turns.filter { it.hasTaskList }) {
                for (batch in turn.batches) {
                    if (turn === current && batch === turn.batch) continue
                    check(batch.calls.values.none { it.name != TASK_LIST_TOOL_NAME && it.id !in batch.answered }) {
                        "历史工具回执不完整，无法安全恢复"
                    }
                }
            }
        }
        val turn = current ?: return emptyList()
        if (expectedTurnId != null && turn.id != expectedTurnId) return emptyList()
        if (taskListOnly && !turn.hasTaskList) return emptyList()
        return buildList {
            turn.batch?.let { batch ->
                for (call in batch.calls.values) {
                    if (!batch.answered.add(call.id)) continue
                    val step = batch.step
                    val todoWrite = call.name in TodoToolNames.writes || call.id in step.nestedTodoWriteCallIds
                    val message = when {
                        todoWrite -> "结果未确认，请先到待办页核对。不要自动重试；如需执行请重新发起并确认。"
                        cancelled -> "工具调用已取消"
                        else -> "工具调用因进程中断未完成（恢复补合成）"
                    }
                    val sources = step.localSources + if (todoWrite || call.name == TodoToolNames.QUERY) setOf(LocalContentSource.TODO) else emptySet()
                    add(SessionEvent.ToolResult(call.id, message, isError = true, localSources = sources))
                }
            }
            add(SessionEvent.TurnEnd(turn.id, if (cancelled) "CANCELLED" else "interrupted_recovered"))
        }
    }

    private class Turn(val id: String) {
        val batches = mutableListOf<Batch>()
        var batch: Batch? = null
        val hasTaskList get() = batches.any { batch -> batch.calls.values.any { it.name == TASK_LIST_TOOL_NAME } }
        fun step(step: SessionEvent.AssistantStep) {
            batch = step.takeIf { it.toolCalls.isNotEmpty() }?.let { Batch(it).also(batches::add) }
        }
    }

    private class Batch(val step: SessionEvent.AssistantStep) {
        val calls = step.toolCalls.associateBy { it.id }
        val answered = hashSetOf<String>()
    }
}