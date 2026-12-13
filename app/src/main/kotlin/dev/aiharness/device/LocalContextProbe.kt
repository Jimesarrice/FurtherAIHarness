package dev.aiharness.device

import android.app.ActivityManager
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.settings.ContextPresets
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.LocalModelWork
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.engine.local.DeviceProfile
import dev.aiharness.engine.local.LlamaBridge
import dev.aiharness.engine.local.LocalCompletionEngine
import dev.aiharness.engine.local.LocalEngineConfig
import dev.aiharness.engine.local.NpuPolicy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class ContextProbeResult(
    val modelName: String,
    val stableContext: Int?,
    val tested: List<Int>,
    val note: String,
)

/**
 * 端侧上下文稳定性探测：按 8K→200K 逐档真实加载并生成 1 token。
 * 先按“模型大小 + 每 token KV 预留”估算可用内存，避免把设备打进 OOM；
 * 第一档失败即停止（更大档只会更差）。结论只作为建议，是否设为默认由用户确认。
 */
@Singleton
class LocalContextProbe @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: LocalModelStore,
    private val localModels: AppLocalChatModelSource,
) {
    suspend fun probe(
        modelName: String,
        candidates: List<Int> = ContextPresets.LOCAL,
        onProgress: (String) -> Unit = {},
    ): ContextProbeResult = LocalModelWork.mutex.withLock {
        LocalInferenceGuard.withLocal { probeLocked(modelName, candidates, onProgress) }
    }

    private suspend fun probeLocked(modelName:String,candidates:List<Int>,onProgress:(String)->Unit):ContextProbeResult = withContext(Dispatchers.IO) {
        retiredLocalModelReason(modelName)?.let {
            return@withContext ContextProbeResult(modelName, null, emptyList(), it)
        }
        val model = store.byName(modelName)
        if (model == null) {
            val note = if (Qwen4MobiModel.matchesFamily(modelName)) Qwen4MobiModel.IMPORT_REQUIRED else "模型不存在：$modelName"
            return@withContext ContextProbeResult(modelName, null, emptyList(), note)
        }
        if (model.isQwen4) {
            val limit = Qwen4MobiModel.contextLimit
            val experimental = limit > Qwen4MobiModel.STANDARD_CONTEXT
            if (experimental) {
                Qwen4MobiModel.runtimeError(context)?.let {
                    return@withContext ContextProbeResult(modelName, null, emptyList(), it)
                }
                if (!model.ready) {
                    return@withContext ContextProbeResult(modelName, null, emptyList(), Qwen4MobiModel.IMPORT_REQUIRED)
                }
            }
            return@withContext ContextProbeResult(modelName, limit.takeUnless { experimental }, emptyList(),
                if (experimental) "Qwen4 MobiInfer 构建启用了 64K 实验档，可在本地上下文设置中选择。此探测未运行推理。"
                else "Qwen4 MobiInfer 当前构建上限为 $limit token。")
        }
        try {
            Qwen4MobiModel.requireOther(model.file)
        } catch (e: IllegalArgumentException) {
            return@withContext ContextProbeResult(modelName, null, emptyList(), e.message ?: "无法确认 GGUF 模型架构。")
        }
        val nativeLibDir = LocalNativeLibDir.path(context)
        LlamaBridge.ensureLoaded(nativeLibDir)
        if (candidates.isNotEmpty()) localModels.unloadForMeeting()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val available = mi.availMem
        val kvPerToken = maxOf(64L * 1024, model.sizeBytes / 20_000)
        val tested = ArrayList<Int>()
        var stable: Int? = null
        var failure = ""

        for (candidate in candidates.sorted()) {
            val estimate = model.sizeBytes + candidate * kvPerToken + 1_500L * 1024 * 1024
            if (estimate > available * 0.85) {
                failure = "估算内存不足（需要约 ${estimate / 1048576} MB，可用 ${available / 1048576} MB）"
                break
            }
            tested += candidate
            onProgress("测试 ${candidate / 1024}K 上下文…")
            val engine = LocalCompletionEngine(
                LocalEngineConfig(
                    modelPath = model.file.absolutePath,
                    nCtx = candidate,
                    nThreads = DeviceProfile.inferenceThreads.decode,
                    nThreadsBatch = DeviceProfile.inferenceThreads.prefill,
                    nBatch = 128,
                    npuPolicy = NpuPolicy.AUTO,
                    nativeLibDir = nativeLibDir,
                    resetContextPerRequest = true,
                    deviceSnapshot = { DeviceProfile.snapshot(context) },
                )
            )
            val ok = try {
                withTimeout(180_000) {
                    engine.load()
                    var text = ""
                    var error: String? = null
                    engine.stream(
                        GenerateRequest(
                            model = model.name,
                            messages = listOf(ChatMessage(Role.USER, "Reply with OK.")),
                            sampling = SamplingParams(maxTokens = 1, temperature = 0f),
                            contextLimit = candidate,
                        )
                    ).collect { chunk ->
                        when (chunk) {
                            is StreamChunk.TextDelta -> text += chunk.text
                            is StreamChunk.Error -> error = chunk.failure.message
                            else -> Unit
                        }
                    }
                    error == null
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                if(cancel is kotlinx.coroutines.TimeoutCancellationException)false else throw cancel
            } catch (t: Exception) {
                false
            } finally {
                withContext(kotlinx.coroutines.NonCancellable){engine.unload()}
            }
            if (!ok) {
                failure = "在 ${candidate / 1024}K 加载或生成失败"
                break
            }
            stable = candidate
        }
        val note = when {
            stable == null -> "未找到稳定档位。$failure"
            failure.isBlank() && tested.size == candidates.size -> "所有候选档位均通过；仍建议保守选择。"
            else -> "最高稳定档位 ${stable / 1024}K；$failure"
        }
        ContextProbeResult(model.name, stable, tested, note)
    }
}
