package dev.aiharness.device

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.context.TokenMeter
import dev.aiharness.core.engine.BoundedTextBudget
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.engine.local.DeviceProfile
import dev.aiharness.engine.local.LocalCompletionEngine
import dev.aiharness.engine.local.LocalEngineConfig
import dev.aiharness.engine.local.LocalToolCallDropFileWriter
import dev.aiharness.engine.local.MalformedCallSink
import dev.aiharness.engine.local.NpuPolicy
import dev.aiharness.feature.chat.LocalChatModel
import dev.aiharness.feature.chat.LocalChatModelSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 App 的模型仓接到聊天层：模型列表来自 filesDir/models，引擎为生产 LocalCompletionEngine。
 *
 * 进程内保留一个聊天模型及其推理状态供后续回合复用。换模型时先卸载旧模型，再加载新模型；
 * 语音、图像和 Qwen4 可显式请求交接内存。
 */
@Singleton
class AppLocalChatModelSource internal constructor(
    private val context: Context,
    private val store: LocalModelStore,
    private val mobiInfer: MobiInferRuntime,
    private val attachments: LocalChatAttachments,
    private val projectorFor: (String) -> File? = store::visionProjectorFor,
    private val createDenseBackend: (LocalEngineConfig) -> DenseBackend,
) : LocalChatModelSource {
    @Inject internal constructor(
        @ApplicationContext context: Context,
        store: LocalModelStore,
        mobiInfer: MobiInferRuntime,
        attachments: LocalChatAttachments,
    ) : this(context, store, mobiInfer, attachments, createDenseBackend = ::nativeDenseBackend)

    internal constructor(
        context: Context,
        store: LocalModelStore,
        mobiInfer: MobiInferRuntime,
        createDenseBackend: (LocalEngineConfig) -> DenseBackend = ::nativeDenseBackend,
    ) : this(context, store, mobiInfer, defaultAttachments(context), createDenseBackend = createDenseBackend)

    internal class DenseBackend(
        val engine: CompletionEngine,
        val isLoaded: () -> Boolean,
        val unload: suspend () -> Unit,
    )

    private data class ProjectorVersion(val file: File, val bytes: Long, val modified: FileTime, val fileKey: Any?)

    private inner class DenseEngine(
        val fileName: String,
        val stamp: String,
        val forTitle: Boolean,
        private val model: LocalModelInfo,
        val contextLimit: Int,
        private val architecture: String,
        val textBackend: DenseBackend,
    ) : CompletionEngine by textBackend.engine {
        var leases = 0
        private var visionBackend: Pair<ProjectorVersion, DenseBackend>? = null
        @Volatile private var activeBackend: DenseBackend? = null

        override suspend fun stop() {
            activeBackend?.engine?.stop()
        }

        override fun stream(request: GenerateRequest) = generate(request)

        private fun visionEngine(projector: ProjectorVersion): DenseBackend =
            visionBackend?.takeIf { it.first == projector }?.second
                ?: newBackend(model, contextLimit, architecture, projector.file).also { visionBackend = projector to it }

        fun generate(request: GenerateRequest, instruction: String? = null, loaded: (() -> Unit)? = null,
                     prepareVision: Boolean = false) = flow {
            denseUse.withLock {
                synchronized(lock) {
                    check(leases > 0) { "本地模型租约已结束" }
                    // A title can be skipped even if a chat acquired and used its lease first.
                    if (forTitle && resident != null) return@withLock
                }
                if (request.imagePaths.isEmpty()) {
                    // Select the upcoming vision backend without passing the image to the title prompt.
                    val projector = if (prepareVision) withContext(Dispatchers.IO) { projectorVersion(fileName) } else null
                    val backend = projector?.let(::visionEngine) ?: textBackend
                    emitAll(streamWithBackend(backend, request, instruction, loaded))
                } else {
                    val projector = if (forTitle) null else withContext(Dispatchers.IO) { projectorVersion(fileName) }
                    if (projector == null) {
                        emit(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, "本机模型没有可用的视觉投影。")))
                        emit(StreamChunk.Finish(FinishReason.ERROR))
                        return@withLock
                    }
                    attachments.withVisionImages(request.imagePaths) { images ->
                        if (images == null) {
                            emit(StreamChunk.Error(LlmFailure(LlmErrorCode.INVALID_REQUEST, "图片必须是已导入的聊天附件，且符合本机视觉大小限制。")))
                            emit(StreamChunk.Finish(FinishReason.ERROR))
                        } else {
                            emitAll(streamWithBackend(visionEngine(projector), request.copy(imagePaths = images)))
                        }
                    }
                }
            }
        }

        private fun streamWithBackend(
            backend: DenseBackend, request: GenerateRequest, instruction: String? = null, loaded: (() -> Unit)? = null,
        ) = flow {
            val previous = synchronized(lock) { resident }
            if (previous != null && previous.backend !== backend) unloadResident(previous, "switch")
            val current = Resident(this@DenseEngine, backend)
            synchronized(lock) { resident = current }
            activeBackend = backend
            try {
                val engine = backend.engine
                if (engine is LocalCompletionEngine && (instruction != null || loaded != null)) {
                    emitAll(engine.streamTitle(request, instruction, loaded))
                } else {
                    loaded?.invoke()
                    emitAll(engine.stream(request))
                }
            } finally {
                activeBackend = null
                if (forTitle) unloadResident(current, "title")
                else if (!backend.isLoaded()) synchronized(lock) { resident = null }
            }
        }
    }

    private class Resident(val entry: DenseEngine, val backend: DenseBackend)

    private val lock = Any()
    // Serializes native generation, switches, and explicit handoffs. Leases may be acquired while another turn runs.
    private val denseUse = Mutex()
    private val leased = mutableSetOf<DenseEngine>()
    private var resident: Resident? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dropWriter by lazy {
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            LocalToolCallDropFileWriter(File(context.filesDir, "diagnostics/local-tool-call-drops"))
        } else null
    }
    private val dropWriterDispatcher by lazy { Dispatchers.IO.limitedParallelism(1) }

    override fun observeModels(): Flow<List<LocalChatModel>> =
        store.models.map { models ->
            models.filter { retiredLocalModelReason(it.name) == null }.map { model ->
                LocalChatModel(
                    fileName = model.name,
                    displayName = if (model.isQwen4) Qwen4MobiModel.DISPLAY_NAME else model.name.removeSuffix(".gguf"),
                )
            }
        }

    override fun boundedTextContext(fileName: String): Int? {
        if (fileName == Qwen4MobiModel.NAME) return Qwen4MobiModel.contextLimit
        val model = store.byName(fileName) ?: return null
        val architecture = runCatching { Qwen4MobiModel.requireOther(model.file) }.getOrNull()
        return modelContextLimit(architecture)
    }

    override fun boundedTextBudget(fileName: String, context: Int): BoundedTextBudget =
        if (fileName == Qwen4MobiModel.NAME) BoundedTextBudget(context, TokenMeter(safetyFactor = 1.0)::estimate)
        else super.boundedTextBudget(fileName, context)

    override fun unavailableSelection(fileName: String): String? =
        retiredLocalModelReason(fileName) ?: Qwen4MobiModel.IMPORT_REQUIRED.takeIf { Qwen4MobiModel.matchesFamily(fileName) }

    override fun supportsVision(fileName: String): Boolean =
        fileName != Qwen4MobiModel.NAME && retiredLocalModelReason(fileName) == null && projectorFor(fileName) != null

    override suspend fun analyzeAttachment(path: String, isImage: Boolean): String? = attachments.analyze(path, isImage)

    private fun projectorVersion(fileName: String): ProjectorVersion? {
        val file = projectorFor(fileName)?.absoluteFile ?: return null
        return try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.size() <= 0) return null
            ProjectorVersion(file, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
        } catch (_: IOException) {
            null
        }
    }

    override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine =
        checkNotNull(acquireEngine(fileName, contextLimit, forTitle = false))

    override fun createTitleEngine(fileName: String, contextLimit: Int): CompletionEngine? =
        acquireEngine(fileName, contextLimit, forTitle = true)

    override fun streamTitle(engine: CompletionEngine, request: GenerateRequest, loaded: () -> Unit): Flow<StreamChunk> =
        if (engine is DenseEngine) engine.generate(request, loaded = loaded) else super.streamTitle(engine, request, loaded)

    override fun branchTitle(engine: CompletionEngine, request: GenerateRequest, instruction: String): Flow<StreamChunk>? =
        (engine as? DenseEngine)?.takeIf { it.acceptsTools }?.generate(request, instruction)

    override fun textTitleBeforeVision(engine: CompletionEngine, request: GenerateRequest): Flow<StreamChunk> =
        if (engine is DenseEngine) engine.generate(request, prepareVision = true) else engine.stream(request)

    private fun acquireEngine(fileName: String, contextLimit: Int, forTitle: Boolean): CompletionEngine? {
        retiredLocalModelReason(fileName)?.let { error(it) }
        LocalInferenceGuard.acquireLocal()
        var acquired: CompletionEngine? = null
        try {
            acquired = synchronized(lock) {
                if (forTitle && leased.isNotEmpty()) return@synchronized null
                val model = store.byName(fileName) ?: error(unavailableSelection(fileName) ?: "本机模型不存在：$fileName")
                if (model.isQwen4) {
                    return@synchronized mobiInfer.engine(
                        contextLimit.coerceIn(1024, Qwen4MobiModel.contextLimit),
                        ::unloadForMeeting,
                    )
                }
                val architecture = Qwen4MobiModel.requireOther(model.file)
                val effectiveContext = contextLimit.coerceIn(1024, modelContextLimit(architecture) ?: 200_000)
                val stamp = "${model.sizeBytes}:${model.file.lastModified()}:$effectiveContext:$architecture"
                fun DenseEngine.matches() = this.fileName == fileName && this.stamp == stamp && this.forTitle == forTitle
                // Reuse idle matching weights, never displace another chat just for an auxiliary title.
                val warm = resident?.takeIf { forTitle }?.let { current ->
                    val entry = current.entry
                    val expected = "${model.sizeBytes}:${model.file.lastModified()}:${entry.contextLimit}:$architecture"
                    if (entry.fileName != fileName || entry.stamp != expected || entry.forTitle ||
                        entry.contextLimit < effectiveContext || current.backend !== entry.textBackend) return@synchronized null
                    entry
                }
                val entry = warm ?: resident?.entry?.takeIf { it.matches() } ?: leased.firstOrNull { it.matches() }
                    ?: DenseEngine(fileName, stamp, forTitle, model, effectiveContext, architecture,
                        newBackend(model, effectiveContext, architecture)).also {
                        Log.i(TAG, "cache create file=$fileName size=${model.sizeBytes} nCtx=$effectiveContext")
                    }
                Log.i(TAG, "cache lease file=$fileName leases=${entry.leases + 1}")
                entry.leases++
                leased.add(entry)
                entry
            }
            return acquired
        } finally {
            if (acquired == null) LocalInferenceGuard.releaseLocal()
        }
    }

    suspend fun unloadForMeeting() {
        fun checkNoDenseLeases() = check(leased.isEmpty()) { "本地模型仍被使用，请结束推理" }
        // Fail fast if invoked by an active chat; recheck once holding the same mutex as generation.
        synchronized(lock) { checkNoDenseLeases() }
        denseUse.withLock {
            val previous = synchronized(lock) { checkNoDenseLeases(); resident }
            if (previous != null) unloadResident(previous, "handoff")
        }
    }

    override suspend fun releaseEngine(engine: CompletionEngine) {
        if (engine is DenseEngine) synchronized(lock) {
            check(engine in leased && engine.leases > 0) { "本地模型租约已结束" }
            if (--engine.leases == 0) leased.remove(engine)
        }
        LocalInferenceGuard.releaseLocal()
    }

    /** Keep the resident reference until native cleanup completes, under [denseUse]. */
    private suspend fun unloadResident(current: Resident, reason: String) = withContext(NonCancellable) {
        Log.i(TAG, "cache unload ($reason) file=${current.entry.fileName}")
        current.backend.unload()
        synchronized(lock) { resident = null }
    }

    private fun newBackend(model: LocalModelInfo, contextLimit: Int, architecture: String, projector: File? = null) = createDenseBackend(
        LocalEngineConfig(
            modelPath = model.file.absolutePath,
            modelArchitecture = architecture,
            mmprojPath = projector?.absolutePath,
            nCtx = contextLimit,
            nThreads = DeviceProfile.inferenceThreads.decode,
            nThreadsBatch = DeviceProfile.inferenceThreads.prefill,
            nBatch = 512,
            npuPolicy = NpuPolicy.AUTO,
            nativeLibDir = LocalNativeLibDir.path(context),
            resetContextPerRequest = true,
            prefixCache = true,
            deviceSnapshot = { DeviceProfile.snapshot(context) },
            malformedSink = dropWriter?.let { writer ->
                val modelFileName = model.file.name
                MalformedCallSink { sample ->
                    scope.launch(dropWriterDispatcher) { runCatching { writer.write(sample, modelFileName) } }
                }
            },
        )
    )

    private fun modelContextLimit(architecture: String?) =
        GEMMA_3N_CONTEXT.takeIf { architecture.equals(GEMMA_3N_ARCHITECTURE, ignoreCase = true) }

    private companion object {
        private fun defaultAttachments(context: Context): LocalChatAttachments {
            val ocr by lazy { LocalOcr(context, SpeechAssets(context)) }
            return LocalChatAttachments(context, LocalDocumentParser(context), Lazy { ocr })
        }

        private fun nativeDenseBackend(config: LocalEngineConfig): DenseBackend {
            val engine = LocalCompletionEngine(config)
            return DenseBackend(engine, { engine.isLoaded }, { engine.unload() })
        }

        const val TAG = "AIH-LOCAL"
        const val GEMMA_3N_ARCHITECTURE = "gemma3n"
        // The 32K CPU configuration terminated before the first token on device.
        const val GEMMA_3N_CONTEXT = 16_384
    }
}
