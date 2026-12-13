package dev.aiharness.device

import dev.aiharness.agent.ToolResult
import kotlinx.serialization.json.*

/** Trusted host classification of actual signed-IPC exit codes and allocator diagnostics. */
object ApkRuntimeCompatibility {
    const val ERROR = "APK_TOOLCHAIN_RUNTIME_INCOMPATIBLE"
    const val UPDATE = "APK_TOOLCHAIN_UPDATE_REQUIRED"
    private val truncated = Regex("Pointer tag for .* was truncated", RegexOption.IGNORE_CASE)
    fun classify(result: JsonObject): JsonObject? {
        val stages = (result["stages"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val output = listOf("log", "probe", "native_diagnostic", "error").joinToString("\n") { (result[it] as? JsonPrimitive)?.contentOrNull.orEmpty() }
        val probe=(result["probe"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val probeExits=Regex("(?m)^(javac|D8|apksigner|aapt2|busybox) exit=(78|134)$").findAll(probe).map{it.groupValues[2].toInt()}.toSet()
        val guarded = (stages.any { it["exit"]?.jsonPrimitive?.intOrNull == 78 } || result["native_exit"]?.jsonPrimitive?.intOrNull == 78 || 78 in probeExits) && output.contains("AIH_RUNTIME_INCOMPATIBLE:")
        val aborted = (stages.any { it["exit"]?.jsonPrimitive?.intOrNull == 134 } || 134 in probeExits) && truncated.containsMatchIn(output)
        if (!guarded && !aborted) return null
        val message = "端侧 APK 工具链运行时不兼容：构建子进程的堆指针标签检查失败，已停止后续模型调用。" +
            "这发生在独立 OpenJDK/HotSpot 或原生工具中，不能据此诊断为 ART GC，也不能说明游戏代码已编译通过。" +
            "请保留现有工程，更新内置工具链分支的主APP，然后在D设置运行检查。此分支无需安装独立工具链。不要卸载或清数据，以免丢失工程开发签名；不要新建探针工程、反复重启、改minSdk或自动切换Termux。"
        return JsonObject(result + mapOf("ok" to JsonPrimitive(false), "error_code" to JsonPrimitive(ERROR),
            "retryable" to JsonPrimitive(false), "stop_development" to JsonPrimitive(true), "runtime_verified" to JsonPrimitive(false),
            "reason" to JsonPrimitive("HEAP_POINTER_TAGGING"), "message" to JsonPrimitive(message)))
    }
    fun updateRequired(version: String?): JsonObject = buildJsonObject {
        put("ok", false); put("error_code", UPDATE); put("retryable", false); put("stop_development", true)
        put("runtime_verified", false); put("installed_version", version.orEmpty()); put("required_version", "1.0.1")
        put("message", "Android 11 / API 30 的旧版D工具链存在堆指针标签兼容缺陷。当前工具链 ${version.orEmpty()}，请覆盖更新同签名工具链至1.0.1或更高后再检查；本次已停止，不写新源码、不建探针、不反复重启。请勿卸载或清数据，避免丢失工程开发签名。")
    }
    fun asToolResult(failure: JsonObject) = ToolResult(failure.toString(), isError = true,
        terminalMessage = failure["message"]!!.jsonPrimitive.content)
}
