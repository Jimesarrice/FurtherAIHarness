package dev.aiharness.feature.chat

import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.UnloadableEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

data class LocalChatModel(
    val fileName: String,
    val displayName: String,
)

/**
 * 本机模型给聊天层的最小接口（由 app 实现：文件仓 + LocalCompletionEngine）。
 * 本地模型不进 providers/models 表，模型选择用合成 id `local:<fileName>` 持久化到 sessions.modelRef。
 */
interface LocalChatModelSource {

    fun observeModels(): Flow<List<LocalChatModel>>

    /** Hardware window for a local profile that needs a bounded text-only prompt. */
    fun boundedTextContext(fileName: String): Int? = null

    fun boundedTextBudget(fileName: String, context: Int) = dev.aiharness.core.engine.BoundedTextBudget(context)

    /** A missing strict-profile selection must require a user decision, never default to cloud. */
    fun unavailableSelection(fileName: String): String? = null

    /** Whether the loaded local model can accept original images in GenerateRequest.imagePaths. */
    fun supportsVision(fileName: String): Boolean = false

    /** Extract document text or image OCR on-device. Returns null when no text can be extracted. */
    suspend fun analyzeAttachment(path: String, isImage: Boolean): String? = null

    fun createEngine(fileName: String, contextLimit: Int = 8192): CompletionEngine

    /** Leased only for a cloud turn's optional 2B pass, never for the selected local model. */
    fun createTitleEngine(fileName: String, contextLimit: Int): CompletionEngine? = createEngine(fileName, contextLimit)

    /** Signal actual readiness, not construction of a lazy engine. */
    fun streamTitle(engine: CompletionEngine, request: GenerateRequest, loaded: () -> Unit): Flow<StreamChunk> =
        engine.stream(request).onEach { loaded() }

    /** Route a text-only title to the same backend that will handle the image afterwards. */
    fun textTitleBeforeVision(engine: CompletionEngine, request: GenerateRequest): Flow<StreamChunk> = engine.stream(request)

    /** Optional native branch after the exact first prompt, without adding the title to history. */
    fun branchTitle(engine: CompletionEngine, request: GenerateRequest, instruction: String): Flow<StreamChunk>? = null

    /** 归还引擎租约；本机实现可保留模型供后续对话复用，缺省立即卸载。 */
    suspend fun releaseEngine(engine: CompletionEngine) {
        (engine as? UnloadableEngine)?.unload()
    }

    companion object {
        const val PROVIDER_ID = "local-device"
        const val API_TYPE = "local"
        const val MODEL_PREFIX = "local:"
        const val PROVIDER_NAME = "本机"
    }
}
