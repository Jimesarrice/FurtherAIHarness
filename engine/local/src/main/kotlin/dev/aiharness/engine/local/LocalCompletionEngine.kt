package dev.aiharness.engine.local

import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.UnloadableEngine
import dev.aiharness.engine.local.moe.ExpertsManifest
import dev.aiharness.engine.local.moe.MoeConfig
import dev.aiharness.engine.local.moe.MoeEnvBuilder
import dev.aiharness.engine.local.moe.MoeMemoryPlanner
import dev.aiharness.engine.local.moe.MoeMemoryPlanner.DeviceMemorySnapshot
import dev.aiharness.engine.local.moe.MoeModelProfile
import dev.aiharness.engine.local.moe.PrewarmTables
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 端侧流式推理引擎 —— CompletionEngine 的本地实现（计划书 §3.3 第三实现）。
 *
 * 职责链：
 *   load()：manifest 解析 → 内存预算规划（MoeMemoryPlanner）→ 预热表物化
 *           → env 装配（MoeEnvBuilder）→ nativeLoadModel → mmproj → prewarm；
 *   stream()：构造 prompt → 阻塞式 JNI prefill 和解码 → token 回调 → Flow<StreamChunk>。
 *
 * 生成、复位和卸载共用上下文锁。纯文本保留原有缓存策略，视觉请求从空 KV 开始，
 * 按 prompt 顺序联合预填充文本和图像，结束后清空活动 KV。
 */
class LocalCompletionEngine internal constructor(
    private val config: LocalEngineConfig,
    private val generationNative: LocalGenerationNative,
    initialHandle: Long,
    private var cacheCapabilities: LlamaBridge.CacheCapabilities,
) : CompletionEngine, UnloadableEngine {
    constructor(config: LocalEngineConfig) : this(config, LlamaGenerationNative, 0L, LlamaBridge.CacheCapabilities())

    override val id: String = "local-llama"

    private val contextLock = Mutex()
    private val handleLock = Any()
    private var activeGeneration: ActiveGeneration? = null

    private class ActiveGeneration(val handle: Long) {
        val stopRequested = AtomicBoolean(false)
    }

    @Volatile
    private var handle: Long = initialHandle

    /** 最近一次 load() 的后端选择（NPU/CPU + 降级原因），供界面/日志上报。load 前为 null。 */
    @Volatile
    var lastBackendChoice: BackendChoice? = null
        private set

    /** 最近一次 load() 的 MoE 规划（窗口/预热/内存预算），供诊断与调优；稠密路径为 null。 */
    @Volatile
    var lastMoePlan: MoeMemoryPlanner.MoePlan? = null
        private set

    @Volatile
    private var modelArchitecture = config.modelArchitecture

    override val acceptsTools: Boolean get() = modelArchitecture != GEMMA_3N_ARCHITECTURE

    val isLoaded: Boolean get() = handle != 0L

    /** 加载模型（幂等）。返回 native 模型信息 JSON。失败抛 IllegalStateException。 */
    suspend fun load(): String = contextLock.withLock { loadLocked() }

    private suspend fun loadLocked(): String = withContext(Dispatchers.IO) {
        LlamaBridge.ensureLoaded(config.nativeLibDir)
        if (handle != 0L) return@withContext LlamaBridge.nativeModelInfo(handle)

        // 一次快照同时供 MoE 预算与 NPU 层预算使用，避免两处读到不同的可用内存。
        val snapshot = config.deviceSnapshot()
        lastMoePlan = null
        var slotBank = config.moe.slotBank
        var nUbatch = config.nBatch
        var prewarmPath: String? = null
        var plan: MoeMemoryPlanner.MoePlan? = null

        if (config.moe.isMoeSsd) {
            val profile = config.profile
                ?: error("MoE-SSD 路径必须提供 MoeModelProfile")
            val manifestFile = File(config.moe.expertsDir, ExpertsManifest.MANIFEST_FILE_NAME)
            check(manifestFile.isFile) { "缺少 experts manifest：${manifestFile.absolutePath}" }
            val manifest = ExpertsManifest.parse(manifestFile.readText())
            val problems = manifest.validate()
            check(problems.isEmpty()) { "experts manifest 非法：$problems" }

            plan = MoeMemoryPlanner.plan(
                snapshot = snapshot,
                profile = profile,
                bytesPerSlot = manifest.bytesPerSlot(),
                nCtx = config.nCtx,
                config = config.moe,
            )
            slotBank = plan.slotBank
            nUbatch = plan.nUbatch
            lastMoePlan = plan

            if (plan.prewarmLevel > 0 && config.prewarmSource != null && config.prewarmDir != null) {
                prewarmPath = PrewarmTables.materialize(
                    tableId = plan.prewarmTableId,
                    level = plan.prewarmLevel,
                    cacheWindowC = plan.cacheWindowC,
                    source = config.prewarmSource,
                    write = { name, content ->
                        val f = File(config.prewarmDir, name)
                        f.parentFile?.mkdirs()
                        f.writeText(content)
                        f.absolutePath
                    },
                )
            }
        }

        val env = MoeEnvBuilder.build(
            plan = plan ?: MoeMemoryPlanner.MoePlan(
                slotBank = slotBank, cacheWindowC = 0, prefetchDepth = 0,
                prewarmLevel = 0, prewarmTableId = 0, specDraftNMax = 0,
                nUbatch = nUbatch, windowMiB = 0, reserveMiB = 0, budgetMiB = 0,
                notes = listOf("dense path"),
            ),
            config = config.moe,
            prewarmTablePath = prewarmPath,
        )

        // 后端选择（批次 5，交付报告-05 §2.3）：NPU 优先 / CPU 降级。
        // 设备探测失败保守按 CPU；NPU 加载失败自动降级 CPU 重试并记录原因。
        val devices = runCatching { BackendSelector.parseDevices(LlamaBridge.nativeDevices()) }
            .getOrElse { emptyList() }
        val modelBytes = runCatching { File(config.modelPath).length() }.getOrElse { 0L }
        val first = BackendSelector.select(
            devices = devices,
            modelBytes = modelBytes,
            policy = config.npuPolicy,
            availableBytes = snapshot.availableBytes,
        )

        val load = loadOnSelectedBackend(
            first = first,
            baseEnv = env,
            next = { current, failure ->
                BackendSelector.nextAfterFailure(current, devices, modelBytes, failure.stage.detail)
            },
        ) { choice, envMap ->
            val nativeHandle = LlamaBridge.nativeLoadModel(
                modelPath = config.modelPath,
                expertsDir = config.moe.expertsDir,
                slotBank = slotBank,
                nCtx = config.nCtx,
                nThreads = config.nThreads,
                nThreadsBatch = config.nThreadsBatch,
                nBatch = config.nBatch,
                nUbatch = nUbatch,
                useMmap = config.moe.useMmap,
                useMlock = config.useMlock,
                nGpuLayers = choice.nGpuLayers,
                envKeys = envMap.keys.toTypedArray(),
                envValues = envMap.values.toTypedArray(),
                deviceName = choice.deviceName.orEmpty(),
            )
            LlamaBridge.modelLoadResult(nativeHandle)
        }
        lastBackendChoice = load.choice
        val h = (load.result as? NativeModelLoad.Loaded)?.handle ?: error(checkNotNull(load.error))
        try {
            val modelInfo = LlamaBridge.nativeModelInfo(h)
            modelArchitecture = runCatching {
                Json.parseToJsonElement(modelInfo).jsonObject["arch"]?.jsonPrimitive?.content
            }.getOrNull() ?: config.modelArchitecture
            if (config.prefixCache) cacheCapabilities = LlamaBridge.cacheCapabilities()

            config.mmprojPath?.takeIf(String::isNotBlank)?.let { path ->
                val rc = LlamaBridge.nativeLoadMmproj(h, path, config.imageMaxSliceNums, config.nThreads)
                check(rc == 0) { "视觉投影加载失败（nativeLoadMmproj rc=$rc）" }
            }
            // 只有预热表已落盘才调用。
            if (prewarmPath != null) LlamaBridge.nativeMoePrewarm(h)

            handle = h
            modelInfo
        } catch (t: Throwable) {
            LlamaBridge.nativeUnload(h)
            throw t
        }
    }

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = generate(request)

    /** The suffix is excluded from the native turn checkpoint, including the title instruction. */
    fun streamTitle(request: GenerateRequest, instruction: String? = null, loaded: (() -> Unit)? = null): Flow<StreamChunk> =
        generate(request, instruction, loaded)

    private fun generate(request: GenerateRequest, titleInstruction: String? = null, loaded: (() -> Unit)? = null): Flow<StreamChunk> = callbackFlow {
        fun fail(failure: LlmFailure) {
            trySend(StreamChunk.Error(failure))
            trySend(StreamChunk.Finish(FinishReason.ERROR))
            close()
        }

        val images = request.imagePaths.toList()
        val vision = images.isNotEmpty()
        if (vision && config.mmprojPath.isNullOrBlank()) {
            fail(LlmFailure(LlmErrorCode.INVALID_REQUEST, "当前本地模型未配置视觉投影（mmproj），无法处理图片"))
            return@callbackFlow
        }
        if (!contextLock.tryLock()) {
            fail(LlmFailure(LlmErrorCode.INVALID_REQUEST, "本地推理上下文正在使用"))
            return@callbackFlow
        }

        var worker: Job? = null
        try {
            if (handle == 0L) {
                try {
                    loadLocked()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    fail(LlmFailure(LlmErrorCode.MODEL_LOAD, t.message ?: "端侧模型加载失败", cause = t))
                    return@callbackFlow
                }
            }
            ensureActive()
            loaded?.invoke()
            val h = handle
            val useCache = cacheCapabilities.prefix && !vision
            if (!vision && !useCache && (config.resetContextPerRequest || config.prefixCache)) {
                val rc = withContext(Dispatchers.IO) { generationNative.reset(h) }
                if (rc != 0) {
                    fail(LlmFailure(LlmErrorCode.INFERENCE, "上下文复位失败", rawStatus = rc))
                    return@callbackFlow
                }
            }

            val gemma3n = !acceptsTools
            val assistantSuffix = LocalPromptBuilder.thinkingSuffix(request.thinkingLevel)
                ?: LocalPromptBuilder.ASSISTANT_PLAIN
            val generationSuffix = if (titleInstruction == null) assistantSuffix else {
                require(!vision && !gemma3n)
                LocalPromptBuilder.build(listOf(dev.aiharness.core.engine.ChatMessage(
                    dev.aiharness.core.engine.Role.USER, titleInstruction)), thinkingSuffix = assistantSuffix)
            }
            val prompt = try {
                when {
                    vision -> LocalPromptBuilder.buildVision(request.messages, images.size, gemma3n, generationSuffix, request.tools)
                    gemma3n -> LocalPromptBuilder.buildGemma3n(request.messages)
                    else -> LocalPromptBuilder.build(request.messages, thinkingSuffix = generationSuffix, tools = request.tools)
                }
            } catch (e: IllegalArgumentException) {
                fail(LlmFailure(LlmErrorCode.INVALID_REQUEST, e.message ?: "端侧提示词无效", cause = e))
                return@callbackFlow
            }
            val assembler: LocalStreamAssembler = if (gemma3n || request.tools.isEmpty()) {
                ChunkAssembler(request.sampling.stopSequences)
            } else {
                LocalToolCallAssembler(
                    callIdPrefix = "local_${System.nanoTime()}",
                    tools = request.tools,
                    malformedSink = config.malformedSink,
                )
            }
            for (e in assembler.start()) trySend(e)

            val active = ActiveGeneration(h)
            synchronized(handleLock) { activeGeneration = active }
            worker = launch(Dispatchers.IO) {
                val generation = coroutineContext[Job]!!
                try {
                    // Gemma folds system instructions into the first user turn. Cache only full-prompt extensions there.
                    val prefix = if (useCache && !gemma3n) {
                        val sys = request.messages.firstOrNull { it.role == dev.aiharness.core.engine.Role.SYSTEM }
                        if (sys != null) {
                            LocalPromptBuilder.build(
                                messages = listOf(sys),
                                addGenerationPrompt = false,
                                tools = request.tools,
                            )
                        } else ""
                    } else ""
                    val repetition = dev.aiharness.core.engine.LocalRepetitionFilter()
                    fun sendFiltered(events: List<StreamChunk>) {
                        for (event in events) for (filtered in repetition.accept(event)) trySend(filtered)
                    }
                    // The return code carries the error category. Defer emitting until JNI returns.
                    var nativeError: String? = null
                    val callback = object : LlamaBridge.TokenCallback {
                        override fun onToken(text: String) {
                            if (!generation.isActive || active.stopRequested.get()) {
                                generationNative.cancel(h)
                                return
                            }
                            if (repetition.stopped) return
                            sendFiltered(assembler.onToken(text))
                            if (repetition.stopped || assembler.stopRequested) generationNative.cancel(h)
                        }

                        override fun onDone(reason: Int, promptTokens: Int, generatedTokens: Int) {
                            val fr = when {
                                assembler.stopRequested || repetition.stopped -> FinishReason.STOP
                                reason == LlamaBridge.DONE_CANCELLED || active.stopRequested.get() -> FinishReason.CANCELLED
                                reason == LlamaBridge.DONE_LENGTH -> FinishReason.LENGTH
                                else -> FinishReason.STOP
                            }
                            sendFiltered(assembler.finish(fr, promptTokens, generatedTokens))
                        }

                        override fun onError(message: String) {
                            nativeError = message
                        }
                    }

                    ensureActive()
                    if (active.stopRequested.get()) {
                        sendFiltered(assembler.finish(FinishReason.CANCELLED, 0, 0))
                        return@launch
                    }
                    val sessionId = request.sessionId.takeIf { useCache && cacheCapabilities.chat && !gemma3n }
                        ?.takeIf(String::isNotEmpty)
                    val rc = generationNative.generate(
                        handle = h,
                        prompt = prompt,
                        imagePaths = images,
                        cachePrefix = prefix.takeIf { useCache },
                        sessionId = sessionId,
                        generationSuffix = generationSuffix,
                        sampling = request.sampling,
                        callback = callback,
                    )
                    if (rc != LlamaBridge.GEN_OK) {
                        val code = when (rc) {
                            LlamaBridge.GEN_CTX_OVERFLOW, LlamaBridge.GEN_BUSY, LlamaBridge.GEN_INVALID_IMAGE ->
                                LlmErrorCode.INVALID_REQUEST
                            else -> LlmErrorCode.INFERENCE
                        }
                        val message = when {
                            rc == LlamaBridge.GEN_VISION_UNAVAILABLE -> "当前本地推理库或视觉投影不支持图文联合推理"
                            rc == LlamaBridge.GEN_CTX_OVERFLOW && vision -> "文本和图片超出本地模型上下文容量"
                            else -> nativeError ?: "端侧生成失败（rc=$rc）"
                        }
                        for (e in assembler.error(LlmFailure(code, message, rawStatus = rc))) trySend(e)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    for (e in assembler.error(LlmFailure(LlmErrorCode.INFERENCE, t.message ?: "端侧生成异常", cause = t))) trySend(e)
                } finally {
                    synchronized(handleLock) { activeGeneration = null }
                }
            }

            worker.join()
        } finally {
            cancelActiveGeneration()
            withContext(NonCancellable) { worker?.join() }
            synchronized(handleLock) { activeGeneration = null }
            contextLock.unlock()
            close()
        }
    }.buffer(Channel.UNLIMITED)

    override suspend fun stop() = cancelActiveGeneration()

    private fun cancelActiveGeneration() {
        synchronized(handleLock) {
            activeGeneration?.let { active ->
                if (active.stopRequested.compareAndSet(false, true)) generationNative.cancel(active.handle)
            }
        }
    }

    /** 清空活动 KV、循环状态及会话检查点，保留已加载模型。 */
    suspend fun resetContext(): Boolean = withContext(Dispatchers.IO) {
        cancelActiveGeneration()
        contextLock.withLock {
            val h = handle
            h != 0L && generationNative.reset(h) == 0
        }
    }

    /** 释放模型。之后可再次 load()。 */
    override suspend fun unload() = withContext(Dispatchers.IO) {
        cancelActiveGeneration()
        contextLock.withLock {
            val h = handle
            handle = 0L
            if (h != 0L) LlamaBridge.nativeUnload(h)
        }
    }

    /** 运行时调 LES 预读深度（omni 后端，会重建 decode 图）。 */
    fun setMoeLookaheadDepth(depth: Int) {
        if (!contextLock.tryLock()) return
        try {
            val h = handle
            if (h != 0L) LlamaBridge.nativeSetMoeLookaheadDepth(h, depth)
        } finally {
            contextLock.unlock()
        }
    }
}

// 实测设备的 llama-bench armv9.2_2 变体对比 4/6/8 线程：pp512、pp2048、tg128 都是 6 线程最快。
internal const val DECODE_THREAD_LIMIT = 6
internal const val PREFILL_THREAD_LIMIT = 6

internal fun inferenceThreadsForTopology(
    availableProcessors: Int,
    capacities: List<Int>,
    decodeLimit: Int,
    batchLimit: Int,
): DeviceInferenceThreads {
    val available = availableProcessors.coerceAtLeast(1)
    val peak = capacities.maxOrNull()
    // Include performance cores below the prime tier, but not efficiency cores.
    val performance = if (peak != null && peak > 0 && capacities.size >= available && capacities.all { it > 0 }) {
        capacities.count { it.toLong() * 10 >= peak.toLong() * 7 }
    } else {
        4
    }.coerceIn(1, available)
    return DeviceInferenceThreads(
        decode = minOf(performance, decodeLimit),
        prefill = minOf(performance, batchLimit),
    )
}

data class DeviceInferenceThreads(val decode: Int, val prefill: Int)

private const val GEMMA_3N_ARCHITECTURE = "gemma3n"

/** 引擎实例配置。deviceSnapshot 由 Android 侧注入 DeviceProfile::snapshot。 */
data class LocalEngineConfig(
    val modelPath: String,
    val mmprojPath: String? = null,
    val moe: MoeConfig = MoeConfig(),
    val profile: MoeModelProfile? = null,
    val nCtx: Int = 4096,
    val nThreads: Int = 4,
    val nThreadsBatch: Int = nThreads,
    val nBatch: Int = 2048,
    /** 仅保留构造参数兼容性；实际层数由后端选择结果决定，CPU 始终为 0。 */
    val nGpuLayers: Int = 0,
    /** NPU 策略（批次 5）：AUTO=有 Hexagon 且可驻留则 NPU 否则 CPU；加载失败自动降级 CPU。 */
    val npuPolicy: NpuPolicy = NpuPolicy.AUTO,
    val useMlock: Boolean = false,
    /** 图像切片上限（1 overview + ≤N 片；官方 demo 用户可调 1..9）。 */
    val imageMaxSliceNums: Int = 9,
    val nativeLibDir: String = "",
    /**
     * true = 每轮 stream() 前清空 KV/循环状态（模型缓存复用场景：prompt 每次都含完整历史）。
     * false = 保留跨轮 KV（旧行为，调用方自行保证只发增量）。
     */
    val resetContextPerRequest: Boolean = false,
    /**
     * true = 文本请求可复用系统前缀和多轮上下文。视觉请求使用独立的活动 KV，结束后清空。
     */
    val prefixCache: Boolean = false,
    val deviceSnapshot: () -> DeviceMemorySnapshot = { DeviceMemorySnapshot(0L, 0L, 0L) },
    val prewarmSource: PrewarmTables.TableSource? = null,
    val prewarmDir: File? = null,
    val malformedSink: MalformedCallSink? = null,
    /** Architecture read from the validated GGUF header before chat builds its request. */
    val modelArchitecture: String? = null,
)