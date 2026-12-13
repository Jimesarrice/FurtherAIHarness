package dev.aiharness.engine.bmoe

import java.util.Locale
import java.io.File

enum class BmoeProfile {
    QWEN4_35B,
}

internal data class BmoeLaunch(val first: File, val profile: BmoeProfile, val pair: VerifiedModelPair.Identity? = null)

/**
 * BigMoeOnEdge 的纯策略层：选择器、缓存预算、端点与模型判定。
 * 不依赖 Android，JVM 可测。
 */
object BmoePlanner {

    /** 本地/局域网统一端口（OpenAI 兼容 API）。 */
    const val PORT: Int = 8766

    /** 识别已退役的 35B-A3B 文件，供调用方提示用户。 */
    fun isMoeOnEdgeCandidate(fileName: String): Boolean {
        val n = fileName.uppercase(Locale.ROOT)
        return !Qwen4Model.matchesFamily(fileName) && n.endsWith(".GGUF") && n.contains("35B") && n.contains("A3B")
    }

    internal fun resolveLaunch(
        qwen4Root: File,
        model: File,
        share: Boolean,
        approvedPair: VerifiedModelPair = Qwen4Model.files,
    ): BmoeLaunch {
        require(Qwen4Model.classification(model) == GgufModelKind.QWEN4) {
            "无法确认受支持的 BigMoeOnEdge 模型：${model.name}"
        }
        require(!share) { "Qwen4 仅支持本机文本聊天，不允许局域网共享。" }
        val pair = approvedPair.requireFirst(qwen4Root, model)
        return BmoeLaunch(pair.first, BmoeProfile.QWEN4_35B, pair)
    }

    fun qwen4CacheMbFor(availableMb: Int): Int {
        val spare = availableMb.toLong() - Qwen4Model.DENSE_MIB - 2304 - 64
        require(spare >= 0) { "Qwen4 可用内存不足，无法容纳权重和工作缓冲区。" }
        return (spare / 128 * 128).coerceAtMost(5120).toInt().takeIf { it >= 1500 } ?: 0
    }

    internal fun profileArgs(profile: BmoeProfile, cacheMb: Int): List<String> = when (profile) {
        BmoeProfile.QWEN4_35B -> listOf(
            "--moe-stream", "--no-auto", "--cache-mb", cacheMb.toString(), "--overlap", "--no-think",
            "--dense-weights", "mmap", "--dense-mapped", "per_layer_token_embd.weight",
            "--ctx-size", Qwen4Model.CONTEXT.toString(), "--threads", "4", "--io-threads", "4", "--ubatch", "16",
            "--row-stream", "--row-stream-mb", "64",
        )
    }

    // The native hook is not architecture-gated. The CPU profile must not inherit
    // module, device, or diagnostic settings from the app.
    internal fun configureCpuEnvironment(environment: MutableMap<String, String>, libraryPath: String) {
        environment["LD_LIBRARY_PATH"] = libraryPath
        for (key in listOf("Q4_HTP_MODULE", "ADSP_LIBRARY_PATH", "GGML_HEXAGON_DEVICES", "GGML_HEXAGON_PROFILE")) {
            environment.remove(key)
        }
    }

    internal fun cpuReadyMessage(profile: BmoeProfile, share: Boolean): String = when (profile) {
        BmoeProfile.QWEN4_35B -> if (share) "局域网 API 已就绪" else "CPU（NPU 尚未完成验证）"
    }

    fun apiBaseUrl(port: Int = PORT): String = "http://127.0.0.1:$port/v1"

    fun lanBaseUrl(ip: String?, port: Int = PORT): String? =
        ip?.takeIf { it.isNotBlank() }?.let { "http://$it:$port/v1" }

    /** 连接信息（给界面复制/展示；不含真实密钥时由调用方拼接）。 */
    fun connectionHint(ip: String?, port: Int = PORT): String =
        "OpenAI Base URL: ${lanBaseUrl(ip, port) ?: apiBaseUrl(port)}\n" +
            "Models: GET /v1/models\n" +
            "Chat: POST /v1/chat/completions"
}
