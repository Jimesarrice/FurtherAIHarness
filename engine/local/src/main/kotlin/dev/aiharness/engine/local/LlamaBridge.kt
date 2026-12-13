package dev.aiharness.engine.local

/**
 * llama.cpp JNI 桥（声明层）。
 *
 * 与 aiharness_jni.cpp 一一对应。设计约定：
 * - 扁平参数、不依赖 llama.cpp 的 common 库（官方 demo 用 common，
 *   本项目直连 llama.h + mtmd.h，减少构建面）；
 * - 句柄 = native Session 指针（Long），0 = 无效；
 * - MoE-SSD 参数（expertsDir/slotBank/env）只在 omni 后端生效，
 *   official 后端忽略 expertsDir 并照常加载（nativeCapabilities 探测）；
 * - env 约定：value 空串 = unsetenv（见 MoeEnvBuilder）。
 *
 * 本文件是纯 Kotlin（external 声明），JVM 可编译；
 * System.loadLibrary 只在 Android 运行时成功。
 */
object LlamaBridge {

    /** native 生成结束原因码（与 aiharness_jni.cpp 的 enum 对齐）。 */
    const val DONE_STOP = 0        // EOS / 模型自然结束
    const val DONE_LENGTH = 1      // nPredict 用完或上下文满
    const val DONE_CANCELLED = 2   // nativeCancel 生效

    /** nativeGenerate 返回码。 */
    const val GEN_OK = 0
    const val GEN_BAD_HANDLE = 1
    const val GEN_BUSY = 2
    const val GEN_TOKENIZE_FAILED = 3
    const val GEN_CTX_OVERFLOW = 4
    const val GEN_DECODE_FAILED = 5
    const val GEN_CALLBACK_EXCEPTION = 6
    const val GEN_VISION_UNAVAILABLE = 7
    const val GEN_INVALID_IMAGE = 8

    /** token 流回调。方法在 native 线程（即调用 nativeGenerate 的 JVM 线程）上同步执行。 */
    interface TokenCallback {
        fun onToken(text: String)
        fun onDone(reason: Int, promptTokens: Int, generatedTokens: Int)
        fun onError(message: String)
    }

    // ── 生命周期 ────────────────────────────────────────────────────────────
    external fun nativeInit(nativeLibDir: String)
    external fun nativeCapabilities(): String

    /**
     * 枚举所有 ggml 后端设备（跨注册表），返回 JSON 数组：
     * `[{"name","description","type","freeMb","totalMb"}, …]`。
     * type ∈ cpu/gpu/igpu/accel/meta。Hexagon NPU 设备 description="Hexagon"、name=HTP0[:N]、type=gpu。
     * 供 BackendSelector 做 NPU 优先 / CPU 降级选择。须先 ensureLoaded。
     */
    external fun nativeDevices(): String
    external fun nativeShutdown()

    // ── 模型 ────────────────────────────────────────────────────────────────
    /**
     * 加载模型 + 建上下文。env 在加载前应用（模型侧按 env 建张量布局）。
     * @param expertsDir experts/ 目录；null/空 = 稠密路径。
     * @return 句柄；0 = 失败（细节见 logcat）。
     */
    external fun nativeLoadModel(
        modelPath: String,
        expertsDir: String?,
        slotBank: Int,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nUbatch: Int,
        useMmap: Boolean,
        useMlock: Boolean,
        nGpuLayers: Int,
        envKeys: Array<String>,
        envValues: Array<String>,
    ): Long

    // Keep the original JNI descriptor for prebuilt Hexagon bundles and callers
    // that do not request distinct batch threads.
    fun nativeLoadModel(
        modelPath: String,
        expertsDir: String?,
        slotBank: Int,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nBatch: Int,
        nUbatch: Int,
        useMmap: Boolean,
        useMlock: Boolean,
        nGpuLayers: Int,
        envKeys: Array<String>,
        envValues: Array<String>,
        deviceName: String? = null,
    ): Long {
        if (deviceName != null) {
            try {
                return nativeLoadModelOnDevice(
                    modelPath, expertsDir, slotBank, nCtx, nThreads, nThreadsBatch,
                    nBatch, nUbatch, useMmap, useMlock, nGpuLayers, deviceName, envKeys, envValues,
                )
            } catch (_: UnsatisfiedLinkError) {
                // Older bundles use their registry's default device ordering.
            }
        }
        return try {
            nativeLoadModelWithBatchThreads(
                modelPath, expertsDir, slotBank, nCtx, nThreads, nThreadsBatch,
                nBatch, nUbatch, useMmap, useMlock, nGpuLayers, envKeys, envValues,
            )
        } catch (_: UnsatisfiedLinkError) {
            nativeLoadModel(
                modelPath, expertsDir, slotBank, nCtx, nThreads,
                nBatch, nUbatch, useMmap, useMlock, nGpuLayers, envKeys, envValues,
            )
        }
    }

    private external fun nativeLoadModelOnDevice(
        modelPath: String,
        expertsDir: String?,
        slotBank: Int,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nBatch: Int,
        nUbatch: Int,
        useMmap: Boolean,
        useMlock: Boolean,
        nGpuLayers: Int,
        deviceName: String,
        envKeys: Array<String>,
        envValues: Array<String>,
    ): Long

    private external fun nativeLoadModelWithBatchThreads(
        modelPath: String,
        expertsDir: String?,
        slotBank: Int,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nBatch: Int,
        nUbatch: Int,
        useMmap: Boolean,
        useMlock: Boolean,
        nGpuLayers: Int,
        envKeys: Array<String>,
        envValues: Array<String>,
    ): Long

    private external fun nativeLastModelLoadFailure(): Int

    // Read immediately after a zero handle on the same thread. An older prebuilt
    // library still supports loading but cannot tell us where its load failed.
    internal fun modelLoadResult(handle: Long): NativeModelLoad = if (handle != 0L) {
        NativeModelLoad.Loaded(handle)
    } else {
        val stage = try {
            ModelLoadStage.fromNative(nativeLastModelLoadFailure())
        } catch (_: UnsatisfiedLinkError) {
            ModelLoadStage.UNKNOWN
        }
        NativeModelLoad.Failed(stage)
    }

    /** 加载 mmproj（视觉塔）。返回 0 成功；1 无模型；2 加载失败。 */
    external fun nativeLoadMmproj(handle: Long, path: String, maxSliceNums: Int, nThreads: Int): Int

    /** 模型元信息 JSON（arch/描述/参数量/expert_count/上下文等）。 */
    external fun nativeModelInfo(handle: Long): String

    /** 旧入口只会把图片追加到当前 KV。聊天图像请求使用 [nativeGenerateVision]。 */
    external fun nativePrefillImage(handle: Long, imageData: ByteArray): Int

    // ── 生成 ────────────────────────────────────────────────────────────────
    /** 阻塞式流式生成；token 经 callback 回调。返回 GEN_* 码。 */
    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        nPredict: Int,
        temp: Float,
        topK: Int,
        topP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback,
    ): Int

    /** 逐个匹配 prompt 中的 MTMD 占位符与图像。该调用独占上下文，结束时清空活动 KV。 */
    external fun nativeGenerateVision(
        handle: Long,
        prompt: String,
        imagePaths: Array<String>,
        nPredict: Int,
        temp: Float,
        topK: Int,
        topP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback,
    ): Int

    /** 请求取消当前生成（幂等，线程安全）。 */
    external fun nativeCancel(handle: Long)

    /** Older Hexagon bundles may lack either cached-generation entry point. */
    internal fun cacheCapabilities(): CacheCapabilities {
        val capabilities = kotlinx.serialization.json.Json.parseToJsonElement(nativeCapabilities())
            as? kotlinx.serialization.json.JsonObject
        val supported = kotlinx.serialization.json.JsonPrimitive(true)
        return CacheCapabilities(
            prefix = capabilities?.get("prefixCache") == supported,
            chat = capabilities?.get("chatCache") == supported,
        )
    }

    internal data class CacheCapabilities(val prefix: Boolean = false, val chat: Boolean = false)

    /**
     * 带前缀快照 / 多轮严格延长复用的生成（WP-S3-F1b）。
     * @param prefix 固定前缀（system+工具定义）渲染出的 ChatML，必须是 prompt 的字符串前缀；
     *        空串 = 不存前缀快照，但仍可按 token 严格延长。
     * native 侧自管 KV 复用：延长 / 命中快照 / 未命中重建，生成结束保留 KV 供下一轮复用。
     */
    external fun nativeGenerateCached(
        handle: Long,
        prefix: String,
        prompt: String,
        nPredict: Int,
        temp: Float,
        topK: Int,
        topP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback,
    ): Int

    /** Reuse full history within a conversation, checkpointing before the exact assistant suffix. */
    external fun nativeGenerateChatCached(
        handle: Long,
        sessionId: String,
        prefix: String,
        prompt: String,
        generationSuffix: String,
        nPredict: Int,
        temp: Float,
        topK: Int,
        topP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback,
    ): Int

    /**
     * 清空上下文（attention KV + hybrid recurrent/GDN 状态），n_past 归零；模型保持加载。
     * 前缀快照保留（供复位后新对话继续命中）。
     * 返回 0 成功、1 无效句柄、2 生成进行中（不等待，上层先 cancel 再重试）、3 无 memory。
     */
    external fun nativeReset(handle: Long): Int

    // ── MoE 旋钮（omni 后端；official 为空操作） ─────────────────────────────
    external fun nativeSetMoeLookaheadDepth(handle: Long, depth: Int)
    external fun nativeMoePrewarm(handle: Long)
    external fun nativeMoePark(handle: Long)

    /** 释放模型/上下文/视觉塔。句柄随即失效。 */
    external fun nativeUnload(handle: Long)

    // ── 装载 ────────────────────────────────────────────────────────────────
    @Volatile
    private var loaded = false

    /**
     * 装载 native 库并初始化后端。
     * @param nativeLibDir Android applicationInfo.nativeLibraryDir（供 ggml 动态后端探测）；
     *        JVM 单测环境传空串即可（不会走到这里）。
     */
    fun ensureLoaded(nativeLibDir: String = "") {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            System.loadLibrary("aiharness_jni")
            nativeInit(nativeLibDir)
            loaded = true
        }
    }
}