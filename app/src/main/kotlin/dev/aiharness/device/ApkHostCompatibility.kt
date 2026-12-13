package dev.aiharness.device

import android.os.Build
import android.system.Os
import android.system.OsConstants
import dev.aiharness.agent.ToolResult
import kotlinx.serialization.json.*

/** Host requirements for the currently published D toolchain, independent of generated APK targets. */
data class ApkHostCompatibility(
    val api: Int,
    val abis: List<String>,
    val pageSize: Long,
    val sideload: Boolean,
) {
    val reasons: List<String> get() = buildList {
        if (api < MIN_HOST_API) add("ANDROID_API_TOO_LOW")
        if (REQUIRED_ABI !in abis) add("ARM64_REQUIRED")
        if (pageSize > 0 && pageSize !in setOf(4096L, 16384L)) add("UNSUPPORTED_PAGE_SIZE")
        if (!sideload) add("D_TOOLCHAIN_UNAVAILABLE_IN_DISTRIBUTION")
    }
    val compatible: Boolean get() = reasons.isEmpty()
    private val requirements: String get() = "端侧 APK 开发${if (compatible) "宿主条件满足" else "不兼容（APK_DEVELOPMENT_INCOMPATIBLE）"}。" +
        "需要 Android 8.0 / API 26 或更高、arm64-v8a、4KiB/16KiB页和侧载版；当前 API $api，架构 ${abis.joinToString().ifBlank { "未知" }}，页大小 ${if (pageSize > 0) "$pageSize 字节" else "未探测"}。" +
        "API 36 是编译/目标版本，不要求手机为 Android 16；生成 APK 的最低版本为 Android 8.0 / API 26。"
    val message: String get() = requirements + if (compatible) "尚无当前版本的自检结果。" else
        "本次已停止，未下载或运行构建。请使用满足要求的设备或在电脑构建。不要重试、生成源码、下载工具链或自动改走 Termux；系统/架构限制不能通过重装、修改工程 minSdk 或反复授权解决。"

    fun json(runtimeVerified: Boolean = false, runtimeFailure: JsonObject? = null): JsonObject = buildJsonObject {
        val verified = compatible && runtimeFailure == null && runtimeVerified
        put("compatible", compatible)
        put("state", when {
            !compatible -> "APK_DEVELOPMENT_INCOMPATIBLE"
            runtimeFailure != null -> runtimeFailure.s("code",runtimeFailure.s("error_code",ApkRuntimeCompatibility.ERROR))
            verified -> "HOST_COMPATIBLE_RUNTIME_VERIFIED"
            else -> "HOST_COMPATIBLE_NOT_RUNTIME_VERIFIED"
        })
        put("host_min_android", "8.0"); put("host_min_api", MIN_HOST_API); put("required_abi", REQUIRED_ABI)
        put("current_api", api); put("current_abis", JsonArray(abis.map(::JsonPrimitive)))
        put("page_size_bytes", pageSize); put("sideload", sideload)
        put("compile_api", COMPILE_API); put("generated_apk_min_api", GENERATED_MIN_API); put("generated_apk_target_api", COMPILE_API)
        put("reasons", JsonArray(reasons.map(::JsonPrimitive))); put("runtime_verified", verified)
        put("retryable", false); put("stop_development", !compatible || runtimeFailure != null)
        put("message", when {
            !compatible -> message
            runtimeFailure != null -> requirements + runtimeFailure.s("message")
            verified -> requirements + "当前版本已通过运行时自检。"
            else -> message
        })
    }
    fun rejection(): ToolResult? = if (compatible) null else ToolResult(
        buildJsonObject { put("ok", false); put("error_code", "APK_DEVELOPMENT_INCOMPATIBLE"); put("retryable", false); put("stop_development", true); put("compatibility", json()); put("message", message) }.toString(),
        isError = true, terminalMessage = message,
    )
    fun requireCompatible() { check(compatible) { json().toString() } }

    companion object {
        const val MIN_HOST_API = 26
        const val GENERATED_MIN_API = 26
        const val COMPILE_API = 36
        const val REQUIRED_ABI = "arm64-v8a"
        fun current(sideload: Boolean) = ApkHostCompatibility(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.orEmpty().toList(),
            runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(0L), sideload)
    }
}
