package dev.aiharness.toolchain.embedded

import org.json.JSONObject

/** Matches allocator/runtime diagnostics, never ordinary javac errors or test assertions. */
object RuntimeDiagnostics {
    fun isEnvironmentFailure(result: ToolRuntime.Result): Boolean =
        result.exit == 78 && result.output.contains("AIH_RUNTIME_INCOMPATIBLE:") ||
        result.exit == 134 && Regex("Pointer tag for .* was truncated", RegexOption.IGNORE_CASE).containsMatchIn(result.output)
    fun failure(result: ToolRuntime.Result): JSONObject = JSONObject()
        .put("ok", false).put("runtime_verified", false)
        .put("error_code", "APK_TOOLCHAIN_RUNTIME_INCOMPATIBLE")
        .put("reason", "HEAP_POINTER_TAGGING")
        .put("retryable", false).put("stop_development", true)
        .put("message", "工具链原生运行时的堆指针标签检查未通过，已停止。不是Java语法或ART GC错误；请更新同签名工具链后重新自检。保留现有工程，不要新建探针、重装清数据或反复重启。")
        .put("native_exit", result.exit).put("native_diagnostic", result.output.takeLast(16000))
}
