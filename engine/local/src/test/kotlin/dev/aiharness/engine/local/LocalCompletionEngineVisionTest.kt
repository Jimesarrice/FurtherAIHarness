package dev.aiharness.engine.local

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalCompletionEngineVisionTest {
    @Test fun titleCheckpointEndsBeforeInstructionAndMatchesTheFirstAnswer() = runBlocking {
        val native = RecordingNative()
        val engine = engine(native)
        val answer = request(listOf(ChatMessage(Role.SYSTEM, "Assistant"), ChatMessage(Role.USER, "Weather")))
            .copy(tools = listOf(dev.aiharness.core.engine.ToolSchema("weather", "Forecast", """{"type":"object"}""")))
        var ready = false
        engine.streamTitle(answer.copy(thinkingLevel = ThinkingLevel.OFF), "Only a short title") {
            assertTrue(native.calls.isEmpty())
            ready = true
        }.toList()
        assertTrue(ready)
        engine.stream(answer).toList()
        val (title, reply) = native.calls
        assertEquals("chat", title.sessionId)
        assertEquals(title.sessionId, reply.sessionId)
        assertEquals(title.cachePrefix, reply.cachePrefix)
        assertTrue(title.suffix.contains("Only a short title"))
        assertTrue(!reply.prompt.contains("Only a short title"))
        val shared = title.prompt.removeSuffix(title.suffix)
        assertTrue(shared.contains("Weather") && shared.contains("Forecast"))
        assertEquals(shared, reply.prompt.removeSuffix(reply.suffix))
        assertEquals(0, native.resets)
    }

    @Test
    fun successiveVisualTurnsUseOnlyCurrentImagesAndReturnToTextChatCache() = runBlocking {
        val native = RecordingNative()
        val engine = engine(native)
        val system = ChatMessage(Role.SYSTEM, "Identify objects.")
        val first = ChatMessage(Role.USER, "First?", imagePaths = listOf("/stale-first.jpg"))
        val second = ChatMessage(Role.USER, "Second?", imagePaths = listOf("/stale-second.jpg"))
        val firstTurn = listOf(system, first)
        val secondTurn = firstTurn + ChatMessage(Role.ASSISTANT, "An apple.") + second
        val followUp = secondTurn + ChatMessage(Role.ASSISTANT, "A pear.") + ChatMessage(Role.USER, "Thanks")

        for (request in listOf(
            request(listOf(system, ChatMessage(Role.USER, "Warm up"))),
            request(firstTurn, listOf("/first.jpg")),
            request(secondTurn, listOf("/second-left.jpg", "/second-right.jpg")),
            request(followUp),
            request(listOf(ChatMessage(Role.USER, "Another session"))).copy(sessionId = "other"),
        )) {
            assertEquals(StreamChunk.Finish(FinishReason.STOP), engine.stream(request).toList().last())
        }

        val (warmUp, imageOne, imageTwo, text, other) = native.calls
        assertEquals("chat", warmUp.sessionId)
        assertEquals(listOf("/first.jpg"), imageOne.images)
        assertTrue(imageOne.prompt.contains("<|im_start|>user\n<__media__>First?<|im_end|>"))
        assertEquals(listOf("/second-left.jpg", "/second-right.jpg"), imageTwo.images)
        assertEquals(
            "<|im_start|>system\nIdentify objects.<|im_end|>\n" +
                "<|im_start|>user\nFirst?<|im_end|>\n" +
                "<|im_start|>assistant\nAn apple.<|im_end|>\n" +
                "<|im_start|>user\n<__media__><__media__>Second?<|im_end|>\n<|im_start|>assistant\n",
            imageTwo.prompt,
        )
        for (image in listOf(imageOne, imageTwo)) {
            assertNull(image.cachePrefix)
            assertNull(image.sessionId)
        }
        assertEquals(emptyList(), text.images)
        assertEquals(LocalPromptBuilder.build(followUp), text.prompt)
        assertEquals("<|im_start|>system\nIdentify objects.<|im_end|>\n", text.cachePrefix)
        assertEquals("chat", text.sessionId)
        assertEquals("other", other.sessionId)
        assertEquals(0, native.resets)
    }

    @Test
    fun visionErrorIsFollowedByNormalUncachedTextGeneration() = runBlocking {
        val native = RecordingNative(visionResult = LlamaBridge.GEN_CTX_OVERFLOW)
        val engine = engine(native, prefixCache = false)
        val messages = listOf(ChatMessage(Role.USER, "Describe it"))
        val failed = engine.stream(request(messages, listOf("/oversize.jpg"))).toList()
        val failure = failed.filterIsInstance<StreamChunk.Error>().single().failure
        assertEquals(LlmErrorCode.INVALID_REQUEST, failure.code)
        assertEquals(LlamaBridge.GEN_CTX_OVERFLOW, failure.rawStatus)
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), failed.last())
        assertEquals(StreamChunk.Finish(FinishReason.STOP), engine.stream(request(messages)).toList().last())
        assertEquals(2, native.calls.size)
        assertEquals(LocalPromptBuilder.build(messages), native.calls.last().prompt)
        assertNull(native.calls.last().cachePrefix)
        assertEquals(0, native.resets)
    }

    @Test
    fun missingProjectorRejectsImageRequestBeforeModelLoad() = runBlocking {
        val engine = LocalCompletionEngine(LocalEngineConfig(modelPath = "missing.gguf"))
        val chunks = engine.stream(request(listOf(ChatMessage(Role.USER, "Look")), listOf("/image.jpg"))).toList()
        val error = chunks.filterIsInstance<StreamChunk.Error>().single().failure
        assertEquals(LlmErrorCode.INVALID_REQUEST, error.code)
        assertTrue("mmproj" in error.message)
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
    }

    @Test
    fun missingVisionEntryPointBecomesAStreamError() = runBlocking {
        val engine = engine(LlamaGenerationNative)
        val chunks = engine.stream(request(listOf(ChatMessage(Role.USER, "Look")), listOf("/image.jpg"))).toList()
        val error = chunks.filterIsInstance<StreamChunk.Error>().single().failure
        assertEquals(LlamaBridge.GEN_VISION_UNAVAILABLE, error.rawStatus)
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
    }

    @Test
    fun injectedMediaMarkerCannotConsumeTheCurrentImage() = runBlocking {
        val native = RecordingNative()
        val engine = engine(native)
        val messages = listOf(ChatMessage(Role.SYSTEM, "<__media__>"), ChatMessage(Role.USER, "Look"))
        val chunks = engine.stream(request(messages, listOf("/image.jpg"))).toList()
        assertEquals(LlmErrorCode.INVALID_REQUEST, chunks.filterIsInstance<StreamChunk.Error>().single().failure.code)
        assertTrue(native.calls.isEmpty())
    }

    @Test
    fun cancellingCollectionWaitsForVisionBeforeReusingTheHandle() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val done = CountDownLatch(1)
        val native = object : LocalGenerationNative by RecordingNative() {
            override fun generate(
                handle: Long,
                prompt: String,
                imagePaths: List<String>,
                cachePrefix: String?,
                sessionId: String?,
                generationSuffix: String,
                sampling: SamplingParams,
                callback: LlamaBridge.TokenCallback,
            ): Int {
                if (imagePaths.isNotEmpty()) {
                    started.complete(Unit)
                    check(done.await(3, TimeUnit.SECONDS)) { "Vision worker was not cancelled" }
                    callback.onDone(LlamaBridge.DONE_CANCELLED, 0, 0)
                } else {
                    check(done.count == 0L)
                    callback.onDone(LlamaBridge.DONE_STOP, 4, 0)
                }
                return LlamaBridge.GEN_OK
            }

            override fun cancel(handle: Long) = done.countDown()
        }
        val engine = engine(native)
        val messages = listOf(ChatMessage(Role.USER, "Look"))
        val vision = launch { engine.stream(request(messages, listOf("/image.jpg"))).toList() }
        withTimeout(3_000) { started.await() }
        vision.cancelAndJoin()
        assertEquals(0L, done.count)
        assertEquals(StreamChunk.Finish(FinishReason.STOP), engine.stream(request(messages)).toList().last())
    }

    private fun request(messages: List<ChatMessage>, images: List<String> = emptyList()) = GenerateRequest(
        model = "local",
        messages = messages,
        imagePaths = images,
        sessionId = "chat",
        thinkingLevel = ThinkingLevel.DEFAULT,
    )

    private fun engine(native: LocalGenerationNative, prefixCache: Boolean = true) = LocalCompletionEngine(
        LocalEngineConfig(modelPath = "model.gguf", mmprojPath = "projector.gguf", prefixCache = prefixCache),
        generationNative = native,
        initialHandle = 1,
        cacheCapabilities = LlamaBridge.CacheCapabilities(prefix = prefixCache, chat = prefixCache),
    )

    private data class Call(val prompt: String, val images: List<String>, val cachePrefix: String?, val sessionId: String?, val suffix: String)

    private class RecordingNative(private val visionResult: Int = LlamaBridge.GEN_OK) : LocalGenerationNative {
        val calls = mutableListOf<Call>()
        var resets = 0
            private set

        override fun generate(
            handle: Long,
            prompt: String,
            imagePaths: List<String>,
            cachePrefix: String?,
            sessionId: String?,
            generationSuffix: String,
            sampling: SamplingParams,
            callback: LlamaBridge.TokenCallback,
        ): Int {
            calls += Call(prompt, imagePaths, cachePrefix, sessionId, generationSuffix)
            if (imagePaths.isNotEmpty() && visionResult != LlamaBridge.GEN_OK) {
                callback.onError("mixed prompt prefill failed")
                return visionResult
            }
            callback.onToken("An object")
            callback.onDone(LlamaBridge.DONE_STOP, 4, 2)
            return LlamaBridge.GEN_OK
        }

        override fun cancel(handle: Long) = Unit

        override fun reset(handle: Long): Int {
            resets++
            return 0
        }
    }
}
