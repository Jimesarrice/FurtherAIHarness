package dev.aiharness.engine.local

import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk

/**
 * 端侧 token → 统一流事件的组装器。
 *
 * 无工具时用 [ChunkAssembler]（纯文本 + stop 序列）；请求带工具时用
 * [LocalToolCallAssembler]（文本 + `<tool_call>` 协议）。
 */
interface LocalStreamAssembler {
    /** 命中 stop 序列或已捕获工具调用：引擎应 nativeCancel 收尾。 */
    val stopRequested: Boolean

    fun start(): List<StreamChunk>

    fun onToken(piece: String): List<StreamChunk>

    fun finish(reason: FinishReason, promptTokens: Int, generatedTokens: Int): List<StreamChunk>

    fun error(failure: LlmFailure): List<StreamChunk>
}
