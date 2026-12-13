package dev.aiharness.device

import java.net.URI
import java.util.Collections

/** 模型镜像按枚举顺序尝试。OFFICIAL 用于工具安装包。 */
enum class DownloadMirror { MODELSCOPE, HUGGINGFACE_MIRROR, HUGGINGFACE, OFFICIAL, SELF_HOSTED }

data class MirrorSource(val mirror: DownloadMirror, val url: String, val httpFallback: String? = null)

private val huggingFaceResolvePath = Regex("/[^/]+/[^/]+/resolve/[^/]+/.*")

/**
 * 按魔塔、hf-mirror.com、Hugging Face 官方、自建托底排序。调用方传入已确认的公开源，
 * 缺少魔塔时省略该项。只有无查询参数的 Hugging Face HTTPS resolve 地址会派生镜像。
 * 可重复调用，已有的同一镜像地址只保留一次。
 */
fun orderedModelSources(sources: List<MirrorSource>): List<MirrorSource> {
    val mirrors = sources.mapNotNull { source ->
        if (source.mirror != DownloadMirror.HUGGINGFACE) return@mapNotNull null
        val uri = runCatching { URI(source.url) }.getOrNull() ?: return@mapNotNull null
        if (uri.scheme != "https" || uri.host != "huggingface.co" || uri.port != -1 ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            !huggingFaceResolvePath.matches(uri.rawPath)
        ) return@mapNotNull null
        MirrorSource(DownloadMirror.HUGGINGFACE_MIRROR, "https://hf-mirror.com${uri.rawPath}")
    }
    return Collections.unmodifiableList((sources + mirrors)
        .distinctBy { it.mirror to it.url }
        .sortedBy { it.mirror })
}

data class DownloadableModel(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    /** 建议的最小设备总内存（GB），用于按内存提示选择。 */
    val minRamGb: Int,
    /** 实验室功能：不保证速度/稳定性。 */
    val lab: Boolean = false,
    val sources: List<MirrorSource>,
)

internal data class DownloadableVisionProjector(
    val download: DownloadableModel,
    val modelIds: Set<String>,
)

/** App 内可下载模型目录（单文件 GGUF）。 */
object DownloadCatalog {
    internal val visionProjectors: List<DownloadableVisionProjector>
        get() = DownloadManifests.loadedOrNull()?.visionProjectors.orEmpty()

    internal fun visionProjectorById(id: String): DownloadableVisionProjector? =
        visionProjectors.firstOrNull { it.download.id == id }

    val entries: List<DownloadableModel> get() = DownloadManifests.loadedOrNull()?.chatModels.orEmpty()

    fun byId(id: String): DownloadableModel? = entries.firstOrNull { it.id == id }

    fun byFileName(fileName: String): DownloadableModel? =
        entries.firstOrNull { it.fileName == fileName }

    /**
     * 按设备总内存给出首选：8GB 以下 2B；8-12GB 4B Q4；12-16GB 9B IQ2；
     * 16GB 以上 9B Q4。
     */
    fun recommendedFor(totalMemMb: Int): DownloadableModel? = when {
        totalMemMb < 8 * 1024 -> byId("qwen3.5-2b-q4km")
        totalMemMb < 12 * 1024 -> byId("qwen3.5-4b-q4km")
        totalMemMb < 16 * 1024 -> byId("qwen3.5-9b-iq2")
        else -> byId("qwen3.5-9b-q4")
    }
}
