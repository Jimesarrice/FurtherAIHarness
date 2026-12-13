package dev.aiharness.agent.media

import java.net.URI
import java.util.Locale
import kotlinx.serialization.json.*

data class MediaModel(val id: String, val label: String = id, val modes: Set<String> = emptySet()) {
    fun json(): JsonObject = buildJsonObject {
        put("id", id)
        if (label != id) put("name", label)
        if (modes.isNotEmpty()) put("modes", JsonArray(modes.sorted().map(::JsonPrimitive)))
    }
}

object MediaModelCatalog {
    private val imageModes = setOf("t2i", "i2i")
    private val videoModes = setOf("t2v", "i2v", "r2v")
    private val imageFamilies = Regex("seedream|qwen[-_.]image|wan[0-9.]+[-_]image|gpt[-_]image|imagen|flux|dall[-_]e|stable[-_]diffusion|h3[-_]image")
    private val videoFamilies = Regex("seedance|cdance|hailuo|minimax[-_. ](?:video[-_. ]?)?h3|wan[0-9.]+[-_]video|happyhorse|(?:^|[/_-])(?:veo|sora|kling|vidu|pixverse|hunyuan[-_]video)(?:[-_.0-9]|$)")
    private val modeNames = mapOf(
        "t2i" to "t2i", "text-to-image" to "t2i", "i2i" to "i2i", "image-to-image" to "i2i",
        "t2v" to "t2v", "t2va" to "t2v", "text-to-video" to "t2v", "i2v" to "i2v",
        "i2va" to "i2v", "image-to-video" to "i2v", "r2v" to "r2v", "r2va" to "r2v", "reference-to-video" to "r2v",
    )

    data class Address(val origin: String, val modelsPath: String = "")

    fun address(value: String): Address {
        val uri = try { URI(value.trim()) } catch (_: Exception) { throw IllegalArgumentException("请输入有效的 HTTPS 媒体服务地址") }
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "填写不带认证信息、查询或片段的 HTTPS 服务地址"
        }
        val authority = MediaProtocol.origin("https://${uri.rawAuthority}")
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val versionPath = "(?:/[A-Za-z0-9_-]+){0,4}/v[0-9]{1,2}"
        require(path.isEmpty() || path == "/models" || path.matches(Regex("$versionPath(?:/models|/images/generations)?"))) {
            "填写 HTTPS 服务根地址、带版本的 API 地址或文生图接口地址"
        }
        val prefix = path.removeSuffix("/images/generations")
        return Address(authority, if (prefix.isEmpty() || prefix.endsWith("/models")) prefix else "$prefix/models")
    }

    fun paths(origin: String, configured: String): List<String> {
        if (configured.isNotBlank()) return listOf(MediaProtocol.path(configured))
        return when (URI(origin).host.lowercase(Locale.ROOT)) {
            "ark.cn-beijing.volces.com", "ark.cn-shanghai.volces.com" -> listOf("/api/v3/models", "/v1/models")
            "maas.qianwenaiapi.com", "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com" ->
                listOf("/compatible-mode/v1/models", "/v1/models")
            else -> listOf("/v1/models", "/models", "/api/v1/models")
        }
    }

    /** null means the response was not a catalog; an empty list can be a genuine empty catalog. */
    fun parse(response: JsonObject): List<MediaModel>? {
        val code = response.string("code")
        if ((response["error"] != null && response["error"] != JsonNull) ||
            (code != null && !code.equals("success", true) && code !in setOf("0", "200"))) return null
        val data = response["data"]
        val candidates = response["models"] ?: (data as? JsonObject)?.let { it["models"] ?: it["data"] ?: it["items"] }
            ?: response["items"] ?: data as? JsonArray ?: return null
        val options = when (candidates) {
            is JsonArray -> candidates.asSequence().take(4_000).mapNotNull { row ->
                when (row) {
                    is JsonObject -> model(row.string("id") ?: row.string("model_id") ?: row.string("model_name") ?: row.string("name"), row)
                    is JsonPrimitive -> model(row.takeIf { it.isString }?.content, null)
                    else -> null
                }
            }.toList()
            is JsonObject -> candidates.entries.asSequence().take(4_000).mapNotNull { (id, metadata) -> model(id, metadata as? JsonObject) }.toList()
            else -> return null
        }
        if (options.isEmpty() && ((candidates is JsonArray && candidates.isNotEmpty()) || (candidates is JsonObject && candidates.isNotEmpty()))) return null
        return options.groupBy { it.id }.values.map { group ->
            group.first().copy(modes = group.flatMap { it.modes }.toSet())
        }.sortedWith(compareBy<MediaModel> { it.modes.isEmpty() }.thenBy { it.id.lowercase(Locale.ROOT) }.thenBy { it.id })
    }

    private fun model(raw: String?, metadata: JsonObject?): MediaModel? {
        val id = raw?.let { runCatching { MediaProtocol.validateModel(it) }.getOrNull() } ?: return null
        val label = (metadata?.string("display_name") ?: metadata?.string("name"))
            ?.takeIf { it.length in 1..160 && it.none(Char::isISOControl) } ?: id
        val name = "$id $label".lowercase(Locale.ROOT)
        val modes = metadata.tokens("modes", "mode", "task_type", "endpoint_types").mapNotNull { modeNames[it.replace('_', '-')] }.toSet()
        val outputs = metadata.tokens("output_modalities", "output_modality", "type", "model_type", "category") +
            (metadata?.get("architecture") as? JsonObject).tokens("output_modalities")
        val explicit = id.lowercase(Locale.ROOT).split('/', ':').flatMap { part ->
            modeNames.filterKeys { name -> part == name || part.endsWith("-$name") || part.endsWith("_$name") }.values
        }.toSet()
        return MediaModel(id, label, when {
            modes.isNotEmpty() -> modes
            explicit.isNotEmpty() -> explicit
            "video" in outputs || "视频生成" in outputs -> videoModes
            "image" in outputs || "image_generation" in outputs || "图片生成" in outputs -> imageModes
            imageFamilies.containsMatchIn(name) -> imageModes
            videoFamilies.containsMatchIn(name) -> videoModes
            else -> emptySet()
        })
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject?.tokens(vararg keys: String): Set<String> = keys.flatMap { key ->
        when (val value = this?.get(key)) {
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(value.contentOrNull)
            else -> emptyList()
        }
    }.map { it.trim().lowercase(Locale.ROOT) }.toSet()
}
