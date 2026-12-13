package dev.aiharness.core.data.session

import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.AssistantDisplayPart
import dev.aiharness.core.engine.AssistantPartKind
import dev.aiharness.core.session.SessionEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionEventCodecTest {

    private val allEvents = listOf(
        SessionEvent.UserMessage("你好"),
        SessionEvent.InboxPut(dev.aiharness.core.session.PendingInput("queued", "合成听写", nextStep = true,
            localSources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING))),
        SessionEvent.DraftSources("draft-revision", setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)),
        SessionEvent.DraftSources("cleared"),
        SessionEvent.UserMessage("看图", imagePaths = listOf("/data/cache/a.png", "/data/cache/b.svg")),
        SessionEvent.HistoryRewind(fromSeq = 2L),
        SessionEvent.AssistantStep(
            text = "前言",
            reasoning = "思考内容",
            displayParts=listOf(AssistantDisplayPart(AssistantPartKind.REASONING,4),AssistantDisplayPart(AssistantPartKind.TEXT,2),AssistantDisplayPart(AssistantPartKind.TOOL,callId="call-1")),
            toolCalls = listOf(ToolCallRef("call-1", "calculate", """{"expression":"1+1"}""")),
        ),
        SessionEvent.ToolResult("call-1", "2", isError = false),
        SessionEvent.ToolApproval("call-2", "doc_write", approved = true),
        SessionEvent.ModelSelection("qwen3.5-9b"),
        SessionEvent.CompactionSummary("摘要", maskThroughSeq = 42L),
        SessionEvent.UserMessage("标记", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)),
        SessionEvent.AssistantStep("回复", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.MAIL)),
        SessionEvent.ToolResult("call-3", "合成结果", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.SMS)),
        SessionEvent.CompactionSummary("摘要", 42L, setOf(dev.aiharness.core.engine.LocalContentSource.NOTIFICATION)),
        SessionEvent.AssistantStep("待办调用", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.TODO), nestedTodoWriteCallIds = setOf("todo-script")),
        SessionEvent.ToolResult("translate-1", "synthetic translation", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.SENSITIVE_TEXT)),
        SessionEvent.ToolResult("todo-script", "synthetic", localSources = setOf(dev.aiharness.core.engine.LocalContentSource.TODO)),
        SessionEvent.LlmRetry(attempt = 2, delayMs = 1_000L, reason = "RATE_LIMIT"),
        SessionEvent.InferenceMeasured(dev.aiharness.core.session.InferenceMetrics("t","r","m",123,900,777,dev.aiharness.core.engine.TokenUsage(70,30,10,20,0,true),4096,111,false)),
        SessionEvent.InferenceMeasured(dev.aiharness.core.session.InferenceMetrics("t","r2","m",contextLimit=8192,estimatedInputTokens=150)),
        SessionEvent.TurnStart("turn-1"),
        SessionEvent.TurnEnd("turn-1", "complete"),
    )

    @Test
    fun `all ten event types roundtrip losslessly`() {
        for (event in allEvents) {
            val encoded = SessionEventCodec.encode(event)
            val decoded = SessionEventCodec.decode(encoded.type, encoded.payloadJson)
            assertEquals(event, decoded, "事件 ${event::class.simpleName} 往返后不等")
        }
    }

    @Test
    fun `pdf media survives a roundtrip while other mime types are still rejected`() {
        val path = java.io.File(System.getProperty("java.io.tmpdir"), "scan.pdf").path
        val event = SessionEvent.ToolResult("call-pdf", "已生成PDF", media = listOf(dev.aiharness.core.engine.ChatMedia(path, "application/pdf")))
        val encoded = SessionEventCodec.encode(event)
        assertEquals(event, SessionEventCodec.decode(encoded.type, encoded.payloadJson))
        val rejected = SessionEventCodec.decode(encoded.type, encoded.payloadJson.replace("application/pdf", "text/html"))
        assertEquals(emptyList(), (rejected as SessionEvent.ToolResult).media)
    }

    @Test
    fun `tool preview survives a roundtrip including the total while legacy payload has none`() {
        val preview = dev.aiharness.core.session.ChangePreview.Builder().apply {
            repeat(31) { add("第 ${it + 1} 段", "旧值", "新值") }
        }.build()
        val event = SessionEvent.ToolResult("edit", "已修改", changes = preview)
        val encoded = SessionEventCodec.encode(event)
        assertEquals(event, SessionEventCodec.decode(encoded.type, encoded.payloadJson))
        val legacy = SessionEventCodec.decode(encoded.type, """{"callId":"edit","content":"已修改"}""") as SessionEvent.ToolResult
        assertEquals(dev.aiharness.core.session.ChangePreview.Empty, legacy.changes)
    }

    @Test
    fun `malformed preview entries are skipped without losing the result`() {
        val type = SessionEventTypes.TOOL_RESULT
        val payload = """{"callId":"edit","content":"摘要","changeCount":90,"changes":[null,3,{},
            {"label":"缺字段","before":"旧"}, {"label":"对象","before":{},"after":"新"},
            {"label":"数字","before":3,"after":"新"}, {"label":"","before":"旧","after":"新"},
            {"label":"表1 R2","before":"","after":"新"}]}"""
        val decoded = SessionEventCodec.decode(type, payload) as SessionEvent.ToolResult
        assertEquals("摘要", decoded.content)
        assertEquals(listOf(dev.aiharness.core.session.ChangeSegment("表1 R2", "", "新")), decoded.changes.segments)
        assertEquals(1, decoded.changes.total)
        val wrongType = SessionEventCodec.decode(type, """{"content":"摘要","changes":{"before":"旧"}}""") as SessionEvent.ToolResult
        assertEquals(dev.aiharness.core.session.ChangePreview.Empty, wrongType.changes)
    }

    @Test
    fun `unknown event type is skipped instead of throwing`() {
        assertNull(SessionEventCodec.decode("future/event", """{"x":1}"""))
    }

    @Test
    fun `malformed payload is skipped instead of throwing`() {
        assertNull(SessionEventCodec.decode(SessionEventTypes.USER_MESSAGE, "not-json"))
        assertNull(SessionEventCodec.decode(SessionEventTypes.USER_MESSAGE, "[]"))
    }

    @Test
    fun `legacy inbox has empty sources and future source names do not discard known sources`() {
        val old = SessionEventCodec.decode("inbox/put", """{"id":"old","text":"typed"}""")
        assertEquals(SessionEvent.InboxPut(dev.aiharness.core.session.PendingInput("old", "typed")), old)
        val newer = SessionEventCodec.decode("inbox/put", """{"id":"q","text":"synthetic","localSources":["RECORDING","FUTURE_SOURCE"]}""")
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING),
            (newer as SessionEvent.InboxPut).input.localSources)
    }

    @Test
    fun `missing optional fields fall back to defaults`() {
        val step = SessionEventCodec.decode(SessionEventTypes.ASSISTANT_STEP, """{"text":"只有正文"}""")
        assertEquals(SessionEvent.AssistantStep("只有正文", "", emptyList()), step)
        val user = SessionEventCodec.decode(SessionEventTypes.USER_MESSAGE, """{"content":"旧消息"}""")
        assertEquals(SessionEvent.UserMessage("旧消息", emptyList()), user)
    }
}
