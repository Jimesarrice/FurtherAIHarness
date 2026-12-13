package dev.aiharness.engine.local

internal enum class ModelLoadStage(val detail: String, val advice: String) {
    CPU_BACKEND("CPU 后端未注册", "检查安装包是否包含与设备匹配的 CPU 后端"),
    MODEL("GGUF 模型加载", "检查模型文件是否完整、可读，以及当前后端是否支持该架构和量化"),
    CONTEXT("推理上下文初始化（含默认 KV 重试）", "可尝试缩短上下文并释放设备内存"),
    DEVICE("选定的加速设备未注册", "检查原生后端和设备驱动"),
    UNKNOWN("nativeLoadModel 返回 0，未提供失败阶段", "请核对原生库版本并查看去敏诊断");

    companion object {
        // Keep these codes aligned with ModelLoadFailure in aiharness_jni.cpp.
        fun fromNative(code: Int) = when (code) {
            1 -> CPU_BACKEND
            2 -> MODEL
            3 -> CONTEXT
            4 -> DEVICE
            else -> UNKNOWN
        }
    }
}

internal sealed interface NativeModelLoad {
    data class Loaded(val handle: Long) : NativeModelLoad
    data class Failed(val stage: ModelLoadStage) : NativeModelLoad
}

internal data class RoutedModelLoad(val choice: BackendChoice, val result: NativeModelLoad, val error: String? = null)

/** Calls the real JNI loader in production and a recording loader in JVM tests. */
internal fun loadOnSelectedBackend(
    first: BackendChoice,
    baseEnv: Map<String, String>,
    next: ((BackendChoice, NativeModelLoad.Failed) -> BackendChoice?)? = null,
    attempt: (choice: BackendChoice, env: Map<String, String>) -> NativeModelLoad,
): RoutedModelLoad {
    if (next != null) return loadChain(first, baseEnv, next, attempt)
    val result = attempt(first, baseEnv + first.env)
    if (result !is NativeModelLoad.Failed) return RoutedModelLoad(first, result)

    fun describe(kind: BackendKind, failure: NativeModelLoad.Failed): String =
        "$kind 加载失败：${failure.stage.detail}；${failure.stage.advice}"

    val firstFailure = describe(first.kind, result)
    if (first.kind == BackendKind.CPU) {
        // Direct CPU reasons from BackendSelector contain only fixed text and numeric budgets.
        // Do not forward env values, native errors, or the fallback reason that embeds device metadata.
        return RoutedModelLoad(first, result, "$firstFailure；后端选择：${first.reason}")
    }

    val cpu = BackendSelector.fallbackToCpu(first, result.stage.detail)
    val retry = attempt(cpu, baseEnv)
    return when (retry) {
        is NativeModelLoad.Loaded -> RoutedModelLoad(cpu, retry)
        is NativeModelLoad.Failed -> RoutedModelLoad(cpu, retry, "$firstFailure；已尝试 CPU 回退，${describe(cpu.kind, retry)}")
    }
}

/** NPU -> GPU -> CPU：每次失败按调用方给的链取下一步，CPU 失败后停止。 */
private fun loadChain(
    first: BackendChoice,
    baseEnv: Map<String, String>,
    next: (BackendChoice, NativeModelLoad.Failed) -> BackendChoice?,
    attempt: (choice: BackendChoice, env: Map<String, String>) -> NativeModelLoad,
): RoutedModelLoad {
    val failures = mutableListOf<String>()
    var current = first
    while (true) {
        val result = attempt(current, baseEnv + current.env)
        if (result is NativeModelLoad.Loaded) {
            val note = failures.takeIf { it.isNotEmpty() }?.joinToString("；")
            return RoutedModelLoad(current, result, note)
        }
        val failure = result as NativeModelLoad.Failed
        failures += "${current.kind} 加载失败：${failure.stage.detail}"
        val candidate = if (current.kind == BackendKind.CPU) null else next(current, failure)
        if (candidate == null) {
            failures += "后端选择：${current.reason}"
            return RoutedModelLoad(current, failure, failures.joinToString("；"))
        }
        current = candidate
    }
}
