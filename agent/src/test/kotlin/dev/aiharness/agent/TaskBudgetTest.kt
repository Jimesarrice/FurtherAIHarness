package dev.aiharness.agent

import dev.aiharness.core.engine.*
import dev.aiharness.core.session.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.*

class TaskBudgetTest {
    private class Scripted : CompletionEngine {
        override val id = "offline-budget-test"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest) = flow {
            requests += request
            if (request.tools.isNotEmpty()) {
                emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("call-${requests.size}", "calculate", "{}")))
                emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
            } else {
                emit(StreamChunk.TextDelta(0, "进展已汇报"))
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
        }
        override suspend fun stop() = Unit
    }

    @Test fun newTurnContinuesSameTaskOnlyWithExplicitUserCommand() = runTest {
        val events = InMemoryEventStore()
        val engine = Scripted()
        val search = SearchBudget(maxSearches = 1)
        var calls = 0
        val registry = ToolRegistry(listOf(ToolDefinition(ToolSchema("calculate", "budget fixture", "{}"), true, executor = ToolExecutor {
            calls++
            search.tryConsumeSearch()
            ToolResult("result")
        })))
        val config = AgentConfig(maxIterations = 1)
        val user = ChatMessage(Role.USER, "检查")
        val first = AgentLoop(engine,registry,config=config,eventStore=events,searchBudget=search,onDevice=true).run(GenerateRequest("mock",listOf(user)),userInput=UserTurnContext(user)).toList()
        val reached = first.filterIsInstance<AgentEvent.BudgetUpdated>().last().state
        assertEquals(setOf(TaskLimit.TOOLS,TaskLimit.SEARCH),reached.exhausted())
        assertTrue(engine.requests[1].messages.last().content.contains("宿主通知"))
        val text = ChatMessage(Role.USER, "工具轮次增加 2 轮，继续")
        val continued = AgentLoop(engine,registry,config=config,eventStore=events,searchBudget=search,onDevice=true).run(GenerateRequest("mock",MessageProjection.deriveMessages(events.events("session"))+text),userInput=UserTurnContext(text),previousBudget=reached).toList()
        val final = continued.filterIsInstance<AgentEvent.BudgetUpdated>().last().state
        assertEquals(3, calls)
        assertEquals(3, final.toolRounds)
        assertEquals(3, final.toolLimit)
        assertEquals(1, final.searches)
        assertTrue(engine.requests[2].messages.any { it.content.contains("从 1 提高到 3") })
        assertTrue(engine.requests[2].messages.any { it.role==Role.TOOL && it.content=="result" })
        assertFalse(events.events("session").any{ (it.event as? SessionEvent.UserMessage)?.content?.startsWith("【宿主通知】")==true })
    }

    @Test fun recognizesExplicitCommandsButNotQuotesQuestionsOrNegations() {
        assertNotNull(TaskBudgetCommand.parse("增加限额，继续"))
        assertNotNull(TaskBudgetCommand.parse("请把搜索限额提高到 12 次"))
        assertNotNull(TaskBudgetCommand.parse("/budget read +5"))
        assertNull(TaskBudgetCommand.parse("不要增加工具限额10轮"))
        assertNull(TaskBudgetCommand.parse("用户说‘增加限额’"))
        assertNull(TaskBudgetCommand.parse("增加限额？"))
        assertNull(TaskBudgetCommand.parse("增加限额 0 次"))
        val tracker=TaskBudgetTracker(AgentConfig(),SearchBudget(),null)
        tracker.raise(checkNotNull(TaskBudgetCommand.parse("/budget tools +99999999")))
        assertEquals(96,tracker.snapshot().toolLimit)
        tracker.raise(checkNotNull(TaskBudgetCommand.parse("/budget tools =2")))
        assertEquals(96,tracker.snapshot().toolLimit)
    }
}
