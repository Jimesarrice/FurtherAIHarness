package dev.aiharness.agent.media

import java.net.URI
import java.util.Locale
import kotlinx.serialization.json.*

object MediaProviderProfiles {
    private val tokenHubHosts = setOf("aistore.hztele.com.cn", "ai.ctaigw.cn")
    private val arkHosts = setOf("ark.cn-beijing.volces.com", "ark.cn-shanghai.volces.com")
    private val miniMaxHosts = setOf("api.minimax.cn", "api.minimax.io", "api.minimaxi.com")
    private val openAiImageHosts = setOf("tokenmetro.com", "api.openai.com")
    private val h3 = Regex("(?:^|[/_-])minimax[-_. ](?:video[-_. ]?)?h3(?:$|[-_.])")
    private val gptImage = Regex("(?:^|/)(?:gpt-image(?:[-.]|$)|chatgpt-image-latest$)")

    const val TOKENMETRO_FLARE = "gpt-image-2.5-flare"
    const val HANGZHOU_WAN_CREATE = "/v1/video/generations"
    private const val SEEDANCE_CREATE = "/v1/contents/generations/tasks"
    private const val HANGZHOU_IMAGE = "Doubao-Seedream-5.0-lite"
    private const val HANGZHOU_VIDEO = "cdance2.5"

    fun isHangzhouWan(base: String, submitPath: String): Boolean =
        host(base) == "aistore.hztele.com.cn" && submitPath == HANGZHOU_WAN_CREATE

    fun suggestedModels(base: String, mode: String): List<String> = when (host(base)) {
        "tokenmetro.com" -> if (mode == "t2i") listOf(TOKENMETRO_FLARE) else emptyList()
        "aistore.hztele.com.cn" -> when (mode) {
            "t2i", "i2i" -> listOf(HANGZHOU_IMAGE)
            "t2v", "r2v" -> listOf(HANGZHOU_VIDEO)
            "i2v" -> listOf(HANGZHOU_VIDEO, "wan2.7-i2v", "minimax-h3")
            else -> emptyList()
        }
        "maas.qianwenaiapi.com" -> MediaProtocol.models(mode)
        else -> emptyList()
    }

    /** Replace inherited built-ins that belong to a different provider. Keep user templates. */
    fun effectiveDefault(base: String, mode: String, template: MediaTemplate): MediaTemplate {
        val provider = host(base)
        if (provider == "tokenmetro.com" && mode == "t2i" && template == MediaProtocol.presets().getValue(mode)) {
            return checkNotNull(preset(base, mode, TOKENMETRO_FLARE))
        }
        if (provider == "aistore.hztele.com.cn" && (template == MediaProtocol.presets().getValue(mode) || isOpenAiImageStock(mode, template))) {
            val model = when (mode) {
                "t2i", "i2i" -> HANGZHOU_IMAGE
                "t2v", "i2v", "r2v" -> HANGZHOU_VIDEO
                else -> null
            }
            val ownPreset = preset(base, mode, template.model)
            if (ownPreset != null) return ownPreset
            if (model != null) return checkNotNull(preset(base, mode, model))
        }
        return select(base, mode, template, template.model)
    }

    private fun isOpenAiImageStock(mode: String, template: MediaTemplate) =
        mode == "t2i" && gptImage.containsMatchIn(template.model.lowercase(Locale.ROOT)) &&
            template == openAiImage(template.model, template.submitPath.removeSuffix("/images/generations"))

    fun usesHangzhouSeedancePreset(base: String, mode: String, template: MediaTemplate): Boolean =
        host(base) == "aistore.hztele.com.cn" && mode.endsWith('v') &&
            template.model.equals(HANGZHOU_VIDEO, ignoreCase = true) && template == hangzhouSeedance(mode, template.model)

    private fun host(base: String): String = URI(MediaModelCatalog.address(base).origin).host.lowercase(Locale.ROOT)

    fun needsServiceTemplate(base: String, mode: String, template: MediaTemplate): Boolean {
        return host(base) in tokenHubHosts + arkHosts + miniMaxHosts + openAiImageHosts &&
            isDashScopeStock(mode, template)
    }

    private fun isDashScopeStock(mode: String, template: MediaTemplate): Boolean =
        template == MediaProtocol.selectModel(mode, MediaProtocol.presets().getValue(mode), template.model, true)

    fun select(base: String, mode: String, current: MediaTemplate, model: String): MediaTemplate {
        val id = MediaProtocol.validateModel(model)
        val legacy = MediaProtocol.presets().getValue(mode)
        val previousPreset = preset(base, mode, current.model)
        val dashScopeStock = isDashScopeStock(mode, current)
        if (dashScopeStock || current == previousPreset || isOpenAiImageStock(mode, current)) {
            preset(base, mode, id)?.let { return it }
            val fallback = if (dashScopeStock) current else legacy
            return MediaProtocol.selectModel(mode, fallback, id, base.trimEnd('/') == MediaProtocol.DEFAULT_ORIGIN)
        }
        return current.copy(model = id)
    }

    fun preset(base: String, mode: String, model: String): MediaTemplate? {
        val address = MediaModelCatalog.address(base)
        val host = URI(address.origin).host.lowercase(Locale.ROOT)
        val id = model.lowercase(Locale.ROOT)
        return when {
            mode == "t2i" && gptImage.containsMatchIn(id) && host in openAiImageHosts ->
                openAiImage(model, address.modelsPath.removeSuffix("/models").ifEmpty { "/v1" })
            mode in setOf("t2i", "i2i") && "seedream" in id && host in tokenHubHosts + arkHosts ->
                seedream(model, mode == "i2i", if (host in arkHosts) "/api/v3" else "/v1")
            mode.endsWith('v') && id == HANGZHOU_VIDEO && host == "aistore.hztele.com.cn" -> hangzhouSeedance(mode, model)
            mode == "i2v" && id == "wan2.7-i2v" && host == "aistore.hztele.com.cn" -> hangzhouWanI2v(model)
            mode in setOf("t2v", "i2v", "r2v") && h3.containsMatchIn(id) && host in tokenHubHosts + miniMaxHosts ->
                miniMaxH3(model, if (host in miniMaxHosts) "/v2" else "/v1")
            else -> null
        }
    }

    fun defaults(mode: String, template: MediaTemplate): JsonObject = buildJsonObject {
        when {
            template.body["content"] == JsonPrimitive("\$h3_content") -> {
                put("duration", 5)
                put("resolution", "768P")
                put("ratio", if (mode == "t2v") "16:9" else "adaptive")
            }
            mode.endsWith('v') && template == hangzhouSeedance(mode, template.model) -> {
                put("duration", 5)
                put("resolution", "480p")
                if (mode != "i2v") put("ratio", "16:9")
                put("generate_audio", false)
                put("watermark", false)
            }
            template.submitPath == HANGZHOU_WAN_CREATE && template.model.equals("wan2.7-i2v", ignoreCase = true) -> {
                put("duration", 5)
                put("resolution", "480P")
                put("resolution_ratio", "16:9")
            }
            template.parametersAtRoot && gptImage.containsMatchIn(template.model.lowercase(Locale.ROOT)) &&
                template.submitPath.endsWith("/images/generations") -> {
                put("size", "1024x1024")
                put("n", 1)
            }
            template.parametersAtRoot && template.model.contains("seedream", ignoreCase = true) -> {
                put("size", "2K")
                put("response_format", "url")
                put("watermark", false)
            }
            template.parametersAtRoot -> Unit
            mode.endsWith('i') -> { put("n", 1); put("size", "1024*1024"); put("watermark", false) }
            else -> {
                put("duration", 5)
                if (mode == "t2v") put("size", "1280*720") else put("resolution", "720P")
                put("watermark", false)
            }
        }
    }

    private fun openAiImage(model: String, prefix: String) = MediaTemplate(
        model = model,
        submitPath = "$prefix/images/generations",
        body = buildJsonObject { put("model", "\$model"); put("prompt", "\$prompt") },
        resultPaths = listOf("data.url"),
        parametersAtRoot = true,
    )

    private fun seedream(model: String, withImage: Boolean, prefix: String) = MediaTemplate(
        model = model,
        submitPath = "$prefix/images/generations",
        body = buildJsonObject {
            put("model", "\$model")
            put("prompt", "\$prompt")
            if (withImage) put("image", "\$image_or_images")
        },
        resultPaths = listOf("data.url", "images.url"),
        parametersAtRoot = true,
    )

    private fun hangzhouSeedance(mode: String, model: String) = MediaTemplate(
        model = model,
        submitPath = SEEDANCE_CREATE,
        body = buildJsonObject {
            put("model", "\$model")
            if (mode == "r2v") put("content", MediaProtocol.SEEDANCE_REFERENCE_CONTENT)
            else put("content", buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", "\$prompt") })
                if (mode == "i2v") add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject { put("url", "\$image") })
                })
            })
        },
        async = true,
        taskPath = "$SEEDANCE_CREATE/{task_id}",
        taskIdPath = "id",
        statusPath = "status",
        resultPaths = listOf("content.video_url", "content.video_urls", "output.video_url"),
        parametersAtRoot = true,
    )

    private fun hangzhouWanI2v(model: String) = MediaTemplate(
        model = model,
        submitPath = HANGZHOU_WAN_CREATE,
        body = buildJsonObject {
            put("model", "\$model")
            put("prompt", "\$prompt")
            put("img_url", "\$image")
        },
        async = true,
        taskPath = "$HANGZHOU_WAN_CREATE/{task_id}",
        taskIdPath = "requestId",
        statusPath = "data.status",
        resultPaths = listOf("data.task_result.out_video", "data.task_result.video_url"),
        parametersAtRoot = true,
    )

    private fun miniMaxH3(model: String, prefix: String) = MediaTemplate(
        model = model,
        submitPath = "$prefix/video_generation",
        body = buildJsonObject {
            put("model", "\$model")
            put("content", "\$h3_content")
        },
        async = true,
        taskPath = "$prefix/query/video_generation/{task_id}",
        taskIdPath = "task_id",
        statusPath = "task.status",
        resultPaths = listOf("task.content.url", "content.url", "video_url"),
        dashScopeAsync = false,
        parametersAtRoot = true,
    )
}
