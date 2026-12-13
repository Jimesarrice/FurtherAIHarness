package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.LocalModelWork
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.engine.local.BackendChoice
import dev.aiharness.engine.local.BackendDevice
import dev.aiharness.engine.local.BackendSelector
import dev.aiharness.engine.local.DeviceProfile
import dev.aiharness.engine.local.LlamaBridge
import dev.aiharness.engine.local.LocalCompletionEngine
import dev.aiharness.engine.local.LocalEngineConfig
import dev.aiharness.engine.local.NpuPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

internal fun retiredLocalModelReason(fileName: String): String? {
    val name = fileName.uppercase(java.util.Locale.ROOT)
    val oldQwen4 = Qwen4MobiModel.matchesFamily(name) && "UD-IQ2_M" in name
    val oldMoe = !Qwen4MobiModel.matchesFamily(name) && "35B" in name && "A3B" in name
    return if (name.endsWith(".GGUF") && (oldMoe || oldQwen4)) {
        "原模型已退役：$fileName。请选择其他模型，或导入 Qwen4-35B MobiInfer 模型目录后切换。"
    } else null
}

data class SelfTestResult(
    val backendKind: String,
    val nGpuLayers: Int,
    val reason: String,
    val loadMs: Long,
    val wallMs: Long,
    val text: String,
    val finish: String,
    val outputTokens: Int,
    val error: String?,
) {
    val tokPerSec: Double
        get() = if (outputTokens > 0 && wallMs > 0) outputTokens * 1000.0 / wallMs else -1.0
}

/**
 * App 内的端侧推理入口：探测 ggml 设备 → 预览路线 → 加载并流式试跑。
 *
 * 与真机测试走同一套生产代码（LocalCompletionEngine + BackendSelector + 层预算），
 * 因此「NPU 优先 / 预算不足或无 NPU 自动 CPU」在这里直接生效。
 */
@Singleton
class LocalInferenceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val localModels: AppLocalChatModelSource,
) {
    @Volatile
    private var engine: LocalCompletionEngine? = null

    suspend fun probeDevices(): List<BackendDevice> = withContext(Dispatchers.IO) {
        LlamaBridge.ensureLoaded(nativeLibDir())
        BackendSelector.parseDevices(LlamaBridge.nativeDevices())
    }

    suspend fun previewRoute(model: LocalModelInfo): BackendChoice = withContext(Dispatchers.IO) {
        requireJniModel(model)
        val devices = probeDevices()
        val snapshot = DeviceProfile.snapshot(context)
        BackendSelector.select(
            devices = devices,
            modelBytes = model.sizeBytes,
            policy = NpuPolicy.AUTO,
            availableBytes = snapshot.availableBytes,
        )
    }

    suspend fun runSelfTest(
        model: LocalModelInfo,
        maxTokens: Int = 16,
        onText: (String) -> Unit,
    ): SelfTestResult = LocalModelWork.mutex.withLock {
        LocalInferenceGuard.withLocal { runSelfTestLocked(model, maxTokens, onText) }
    }

    private fun requireJniModel(model: LocalModelInfo) {
        require(!model.isQwen4) { "Qwen4 使用独立的 MobiInfer Hexagon NPU 运行时，请在本机聊天中使用。" }
        retiredLocalModelReason(model.name)?.let { throw IllegalArgumentException(it) }
        Qwen4MobiModel.requireOther(model.file)
    }

    private suspend fun runSelfTestLocked(model: LocalModelInfo, maxTokens: Int, onText: (String) -> Unit): SelfTestResult {
        requireJniModel(model)
        LlamaBridge.ensureLoaded(nativeLibDir())
        localModels.unloadForMeeting()
        val e = LocalCompletionEngine(
            LocalEngineConfig(
                modelPath = model.file.absolutePath,
                nCtx = 256,
                nThreads = DeviceProfile.inferenceThreads.decode,
                nThreadsBatch = DeviceProfile.inferenceThreads.prefill,
                nBatch = 128,
                npuPolicy = NpuPolicy.AUTO,
                nativeLibDir = nativeLibDir(),
                deviceSnapshot = { DeviceProfile.snapshot(context) },
            )
        )
        engine = e
        return try {
            val tLoad = System.currentTimeMillis()
            e.load()
            val loadMs = System.currentTimeMillis() - tLoad
            val choice = e.lastBackendChoice ?: error("后端选择结果缺失")

            val request = GenerateRequest(
                model = model.name,
                messages = listOf(ChatMessage(Role.USER, "用一句话介绍你自己。")),
                sampling = SamplingParams(
                    maxTokens = maxTokens,
                    temperature = 0.7f,
                    topK = 100,
                    topP = 0.95f,
                    repeatPenalty = 1.03f,
                    seed = 42,
                ),
                contextLimit = 256,
            )
            val sb = StringBuilder()
            var finish: FinishReason? = null
            var usageTokens = 0
            var error: String? = null
            val t0 = System.currentTimeMillis()
            e.stream(request).collect { chunk ->
                when (chunk) {
                    is StreamChunk.TextDelta -> {
                        sb.append(chunk.text)
                        onText(sb.toString())
                    }
                    is StreamChunk.Finish -> finish = chunk.reason
                    is StreamChunk.Usage -> usageTokens = chunk.usage.outputTokens
                    is StreamChunk.Error -> error = chunk.failure.message
                    else -> Unit
                }
            }
            val wall = System.currentTimeMillis() - t0
            SelfTestResult(
                backendKind = choice.kind.name,
                nGpuLayers = choice.nGpuLayers,
                reason = choice.reason,
                loadMs = loadMs,
                wallMs = wall,
                text = sb.toString(),
                finish = finish?.name ?: "",
                outputTokens = if (usageTokens > 0) usageTokens else sb.length,
                error = error,
            )
        } finally {
            // 协程被取消（页面退出/停止）时 withContext 会直接抛取消，必须 NonCancellable 才能释放 native。
            withContext(NonCancellable) { e.unload() }
            engine = null
        }
    }

    suspend fun stop() {
        engine?.stop()
    }

    private fun nativeLibDir(): String = LocalNativeLibDir.path(context)
}
