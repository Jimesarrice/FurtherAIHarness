package dev.aiharness.feature.chat

import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalModelWork
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import dev.aiharness.core.engine.ChatMessage
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionTitleGeneratorTest {
    private class RecordingEngine(private val response: suspend FlowCollector<StreamChunk>.() -> Unit) : CompletionEngine {
        override val id = "title-fake"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest) = flow {
            requests += request
            response(this)
        }
        override suspend fun stop() = Unit
    }

    private class Source(
        private val engines: Map<String, CompletionEngine>,
        private val allowTitles: Boolean = true,
    ) : LocalChatModelSource {
        val acquired = mutableListOf<String>()
        val released = mutableListOf<CompletionEngine>()
        override fun observeModels() = flowOf(engines.keys.map { LocalChatModel(it, "irrelevant display name") })
        override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine {
            assertTrue(LocalModelWork.mutex.isLocked)
            acquired += fileName
            return engines.getValue(fileName)
        }
        override fun createTitleEngine(fileName: String, contextLimit: Int): CompletionEngine? =
            if (allowTitles) createEngine(fileName, contextLimit) else null

        override suspend fun releaseEngine(engine: CompletionEngine) { released += engine }
    }

    private fun reply(text: String) = RecordingEngine {
        emit(StreamChunk.TextDelta(0, text))
        emit(StreamChunk.Finish(FinishReason.STOP))
    }

    private val answer = GenerateRequest("online", listOf(ChatMessage(Role.USER, "normal")), sessionId = "chat")

    @Test fun `2B receives only bounded text not attachments tools or history`() = runTest {
        val small = reply("工作总结")
        val source = Source(linkedMapOf("model-4B.gguf" to reply("错误顺序"), "model-2b.gguf" to small))
        var prepared = 0
        val generator = SessionTitleGenerator(source, this) { assertTrue(LocalModelWork.mutex.isLocked); prepared++ }
        val text = "会".repeat(499) + "😀" + "suffix"
        val media = ChatMessage(Role.USER, "private", imagePaths = listOf("private.png"))
        assertEquals("工作总结", generator.generate(text, answer.copy(imagePaths = media.imagePaths), reply("错误"), false, media) { error("unexpected cloud") })
        assertEquals(listOf("model-2b.gguf"), source.acquired)
        assertEquals(listOf<CompletionEngine>(small), source.released)
        assertEquals(1, prepared)
        val request = small.requests.single()
        assertEquals("model-2b.gguf", request.model)
        assertEquals(listOf(Role.SYSTEM, Role.USER), request.messages.map { it.role })
        assertEquals("会".repeat(499) + "😀", request.messages.last().content)
        assertEquals(ThinkingLevel.OFF, request.thinkingLevel)
        assertTrue(request.imagePaths.isEmpty() && request.tools.isEmpty())
        assertTrue(request.messages.all { it.imagePaths.isEmpty() && it.media.isEmpty() && it.toolCalls.isEmpty() })
        assertNull(request.sessionId)
    }

    @Test fun `selected local engine needs no second lease even when 2B exists`() = runTest {
        val current = reply("有效标题")
        val source = Source(mapOf("model-2B.gguf" to reply("错误")))
        val generator = SessionTitleGenerator(source, this) { error("no second lock") }
        assertEquals("有效标题", generator.generate("question", answer.copy(model = "model-7B.gguf"), current, true) { false })
        assertTrue(source.acquired.isEmpty() && source.released.isEmpty())
        assertEquals("chat", current.requests.single().sessionId)
        assertEquals("model-7B.gguf", current.requests.single().model)
    }

    @Test fun `no 4B substitution and fallback requires current authorization`() = runTest {
        val source = Source(listOf("model-4B", "model-32B", "Model-1.2B", "mmproj-Qwen-2B").associate { "$it.gguf" to reply("错误") })
        val generator = SessionTitleGenerator(source, this) {}
        val cloud = reply("在线标题")
        assertNull(generator.generate("question", answer, cloud, false) { false })
        assertTrue(cloud.requests.isEmpty())
        assertEquals("在线标题", generator.generate("question", answer, cloud, false) { true })
        assertTrue(source.acquired.isEmpty())
    }

    @Test fun `only media bypasses 2B and only local receives native vision paths`() = runTest {
        val source = Source(mapOf("model-2B.gguf" to reply("错误")))
        val generator = SessionTitleGenerator(source, this) {}
        val media = ChatMessage(Role.USER, "photo", imagePaths = listOf("photo.png"))
        val selected = reply("图片说明")
        assertEquals("图片说明", generator.generate("", answer, selected, false, media) { true })
        assertEquals(media, selected.requests.single().messages.last())
        assertEquals("图片说明", generator.generate("", answer.copy(imagePaths = media.imagePaths), selected, true, media.withoutAttachmentFiles()) { false })
        assertEquals(media.imagePaths, selected.requests.last().imagePaths)
        assertTrue(source.acquired.isEmpty())
    }

    @Test fun `a vision answer receives the image but the preceding title has no path or media`() = runTest {
        val selected = reply("图文任务")
        val source = Source(emptyMap())
        val generator = SessionTitleGenerator(source, this) {}
        val media = ChatMessage(Role.USER, "private", imagePaths = listOf("/private/photo.jpg"))
        val vision = answer.copy(imagePaths = media.imagePaths, messages = listOf(media))
        assertEquals("图文任务", generator.generate("概括内容", vision, selected, true, media) { false })
        val title = selected.requests.single()
        assertEquals(ChatMessage(Role.USER, "概括内容"), title.messages.last())
        assertTrue(title.imagePaths.isEmpty() && title.tools.isEmpty())
        assertTrue(title.messages.none { "private" in it.content })
    }

    @Test fun `a failed selected model is not tried twice and tool chunks are rejected`() = runTest {
        val selected = RecordingEngine {
            emit(StreamChunk.TextDelta(0, "有效标题"))
            emit(StreamChunk.ToolCallDelta(1, "ignored", "calculate", "{}"))
            emit(StreamChunk.Finish(FinishReason.STOP))
        }
        val source = Source(mapOf("model-2B.gguf" to selected))
        val generator = SessionTitleGenerator(source, this) {}
        assertNull(generator.generate("question", answer, selected, true) { false })
        assertEquals(1, selected.requests.size)
        assertTrue(source.acquired.isEmpty())
    }

    @Test fun `timeout starts cloud at 1500ms without waiting for blocking cleanup`() = runTest {
        val stalled = RecordingEngine {
            try { awaitCancellation() } finally { withContext(NonCancellable) { delay(4_000) } }
        }
        val source = Source(mapOf("model-2B.gguf" to stalled))
        val generator = SessionTitleGenerator(source, this) {}
        val cloud = reply("在线标题")
        assertEquals("在线标题", generator.generate("question", answer, cloud, false) { true })
        assertEquals(1_500L, testScheduler.currentTime)
        assertEquals(1, cloud.requests.size)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<CompletionEngine>(stalled), source.released)
        assertFalse(LocalModelWork.mutex.isLocked)
    }

    @Test fun `slow generation after readiness does not trigger load fallback`() = runTest {
        val small = RecordingEngine {
            delay(1_400)
            emit(StreamChunk.TextDelta(0, "工作"))
            delay(2_000)
            emit(StreamChunk.TextDelta(0, "总结"))
            emit(StreamChunk.Finish(FinishReason.STOP))
        }
        val generator = SessionTitleGenerator(Source(mapOf("gemma-E2B-it.gguf" to small)), this) {}
        assertEquals("工作总结", generator.generate("question", answer, reply("unexpected"), false) { error("unexpected cloud") })
        assertEquals(3_400L, testScheduler.currentTime)
    }

    @Test fun `parent cancellation releases the lease without invoking fallback`() = runTest {
        val stalled = RecordingEngine { awaitCancellation() }
        val source = Source(mapOf("model-2B.gguf" to stalled))
        val generator = SessionTitleGenerator(source, this) {}
        val cloud = reply("未授权")
        val job = launch { generator.generate("question", answer, cloud, false) { true } }
        runCurrent()
        assertEquals(1, stalled.requests.size)
        job.cancelAndJoin()
        runCurrent()
        assertFalse(LocalModelWork.mutex.isLocked)
        assertEquals(listOf<CompletionEngine>(stalled), source.released)
        assertTrue(cloud.requests.isEmpty())
    }

    @Test fun `sanitizer drops reasoning tool markup and formatting and rejects bad titles`() {
        val sanitize = SessionTitleGenerator.Companion::sanitize
        assertEquals("工作总结", sanitize("<think>内部过程\n更多</think>\n<tool_call>{}</tool_call>\n## **『工作总结』**\n第二行"))
        assertEquals("项目排期", sanitize("```text\n标题：\"项目排期\"\n```"))
        assertEquals("会".repeat(15) + "😀", sanitize("会".repeat(15) + "😀"))
        for (bad in listOf("", "<think>未闭合", "<tool_call>{}</tool_call>", "--", "[link](site)", "abc\u0000def", "会".repeat(16) + "😀")) {
            assertNull(sanitize(bad), bad)
        }
    }
}
