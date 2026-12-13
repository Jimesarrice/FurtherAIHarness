package dev.aiharness.engine.local

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 缺 native 库（libaiharness_jni.so 未打进包）时，stream() 必须发出失败事件，而不是让
 * UnsatisfiedLinkError 逃出协程把进程崩掉。桌面 JVM 上没有该库，加载必然失败，正好复现。
 */
class LocalCompletionEngineLoadFailureTest {

    @Test
    fun missingNativeLibraryIsReportedAsStreamErrorInsteadOfCrashing() = runBlocking {
        val engine = LocalCompletionEngine(LocalEngineConfig(modelPath = "missing.gguf"))
        val request = GenerateRequest(model = "local", messages = listOf(ChatMessage(Role.USER, "hi")))

        val chunks = engine.stream(request).toList()

        assertTrue(chunks.any { it is StreamChunk.Error }, "加载失败必须以 Error 事件上报：$chunks")
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
        assertTrue(!engine.isLoaded)
    }
}
