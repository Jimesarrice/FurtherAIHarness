package dev.aiharness.agent

import dev.aiharness.core.engine.Assistant
import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.SessionEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AgentLoop 缺口补全集成：重试（retryable 先写 LlmRetry 再退避）+ 助手装配（runAssistant）。
 * fake engine 驱动，离线可复跑；delay 在 runTest 虚拟时间下跳过。
 */
class AgentLoopIntegrationTest {

    /** 按请求次序返回脚本化响应并记录请求的假引擎。 */
    private class FakeEngine(private val responses: List<List<StreamChunk>>) : CompletionEngine {
        override val id = "fake"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest): Flow<StreamChunk> {
            val idx = requests.size.coerceAtMost(responses.size - 1)
            requests.add(request)
            return responses[idx].asFlow()
        }
        override suspend fun stop() {}
    }

    private fun error(code: LlmErrorCode, retryable: Boolean): List<StreamChunk> = listOf(
        StreamChunk.Error(LlmFailure(code, "err", retryable = retryable)),
        StreamChunk.Finish(FinishReason.ERROR),
    )

    private fun text(t: String): List<StreamChunk> = listOf(
        StreamChunk.BlockStart(0, BlockType.TEXT),
        StreamChunk.TextDelta(0, t),
        StreamChunk.BlockEnd(0, ContentBlock.Text(t)),
        StreamChunk.Finish(FinishReason.STOP),
    )

    private fun req() = GenerateRequest(model = "m", messages = listOf(ChatMessage(Role.USER, "hi")))
    private fun fastRetry(max: Int) = RetryPolicy(maxRetries = max, initialDelayMs = 1, maxDelayMs = 2)

    @Test
    fun retryableErrorThenSuccess() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(error(LlmErrorCode.RATE_LIMIT, true), text("ok")))
        val events = AgentLoop(engine, ToolRegistry(), eventStore = store, sessionId = "s", retryPolicy = fastRetry(2)).run(req()).toList()
        assertTrue(events.any { it is AgentEvent.Completed && it.finishReason == FinishReason.STOP }, "重试后应成功")
        assertEquals(2, engine.requests.size, "应请求两次（首次失败+重试成功）")
        assertTrue(store.events("s").any { it.event is SessionEvent.LlmRetry }, "重试意图应先落库")
    }

    @Test
    fun retryExhaustedCompletesWithError() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(error(LlmErrorCode.RATE_LIMIT, true)))
        val events = AgentLoop(engine, ToolRegistry(), eventStore = store, sessionId = "s", retryPolicy = fastRetry(2)).run(req()).toList()
        assertTrue(events.any { it is AgentEvent.Completed && it.finishReason == FinishReason.ERROR }, "超限应以错误收尾")
        assertEquals(3, engine.requests.size, "首次 + 2 次重试")
        val retries = store.events("s").count { it.event is SessionEvent.LlmRetry }
        assertEquals(2, retries, "应落库 2 次重试意图")
    }

    @Test
    fun nonRetryableNoRetry() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(error(LlmErrorCode.INVALID_REQUEST, false)))
        AgentLoop(engine, ToolRegistry(), eventStore = store, sessionId = "s", retryPolicy = fastRetry(3)).run(req()).toList()
        assertEquals(1, engine.requests.size, "不可重试错误不应重试")
        assertTrue(store.events("s").none { it.event is SessionEvent.LlmRetry })
    }

    @Test
    fun runAssistantAssemblesSystemAndInjectsTools() = runTest {
        val engine = FakeEngine(listOf(text("ok")))
        val registry = ToolRegistry(listOf(CalculateTool.definition, DatetimeTool.definition))
        val assistant = Assistant("a", "调研助手", "你是助手。今天是 {{date}}。", toolSet = setOf("calculate"))
        AgentLoop(engine, registry).runAssistant(assistant, "你好", fallbackModel = "m").toList()

        val r = engine.requests.single()
        assertEquals(Role.SYSTEM, r.messages[0].role, "首条应为装配的 system")
        assertTrue(r.messages[0].content.contains("你是助手"))
        assertTrue(!r.messages[0].content.contains("{{date}}"), "变量应已渲染")
        assertEquals(listOf("calculate"), r.tools.map { it.name }, "应只注入助手 toolSet 的工具")
        assertEquals(Role.USER, r.messages[1].role)
        assertEquals("m", r.model, "缺省 defaultModel 用 fallbackModel")
    }

    @Test
    fun runAssistantUsesDefaultModel() = runTest {
        val engine = FakeEngine(listOf(text("ok")))
        val assistant = Assistant("a", "助手", "提示词", defaultModel = "claude-x")
        AgentLoop(engine, ToolRegistry()).runAssistant(assistant, "hi", fallbackModel = "m").toList()
        assertEquals("claude-x", engine.requests.single().model)
    }
    @Test
    fun retryDoesNotConsumeToolIterationBudget() = runTest {
        val engine = FakeEngine(listOf(error(LlmErrorCode.RATE_LIMIT, true), text("ok")))
        val events = AgentLoop(engine, ToolRegistry(listOf(CalculateTool.definition)),
            config = AgentConfig(maxIterations = 1), retryPolicy = fastRetry(2)).run(req()).toList()
        assertEquals(2, events.count { it is AgentEvent.AttemptStarted })
        assertEquals(1, events.count { it is AgentEvent.StepCommitted })
        assertTrue(engine.requests.last().tools.isNotEmpty())
        assertEquals(1, events.filterIsInstance<AgentEvent.Completed>().single().iterations)
    }

}