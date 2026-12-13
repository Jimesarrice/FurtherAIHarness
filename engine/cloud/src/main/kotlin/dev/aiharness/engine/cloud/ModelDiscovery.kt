package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ModelCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ThinkingSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 模型发现归一（计划书 §4.1 步骤 2–4，02 分册 §2 DSH discovery 策略）。
 *
 * - 响应归一：兼容标准 `data[]` 与网关 `models{}` map；容量字段多名归一
 *   （context_length / context_window / limit.context / max_completion_tokens / top_provider.…）；
 * - 响应体上限 **4MiB**（防超大响应撑爆内存）；
 * - 404 / 结构异常 / 网络失败 → 降级：内置目录有零网络候选则用之，否则 [DiscoveryResult.manualFallback]=true
 *   （上层「手工输入模型 ID」，**不阻塞添加**）；
 * - baseUrl /v1 歧义：按 [BaseUrlNormalizer.candidates] 先本址再另一形态重试一次（03 分册 §1）。
 *
 * 认证按协议：OpenAI `Authorization: Bearer`；Anthropic `x-api-key` + `anthropic-version`。
 * 密钥经 lambda 注入，不落构造参数、不进日志（与适配器同口径）。
 */

/** 一个发现到的模型（id + 从响应容量字段归一的窗口/输出上限，可能为 null）。 */
data class DiscoveredModel(
    val id: String,
    val contextWindow: Long? = null,
    val maxOutput: Long? = null,
    val ownedBy: String? = null,
    /** 供应商标注的展示名；DeepSeek /models 会返回。 */
    val displayName: String? = null,
    val inputModalities: List<String> = emptyList(),
    val effortLevels: List<String> = emptyList(),
    val defaultEffort: String? = null,
    /** Anthropic 兼容层的 system 提示更新语义（leading-only / in-history）。 */
    val systemPromptUpdate: String? = null,
)

/**
 * 发现结果。
 * @property manualFallback true=网络/结构失败且无内置候选，上层应提示手工输入模型 ID（不阻塞）。
 * @property fromCatalog true=模型来自内置目录零网络候选（非实时拉取）。
 * @property baseUrlUsed 实际成功的基址（/v1 歧义重试后），null=全失败。
 */
data class DiscoveryResult(
    val models: List<DiscoveredModel> = emptyList(),
    val manualFallback: Boolean = false,
    val fromCatalog: Boolean = false,
    val baseUrlUsed: String? = null,
)

class ModelDiscovery(
    private val client: OkHttpClient = defaultClient(),
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 纯归一解析（可离线单测）：data[] 或 models{} map → [DiscoveredModel]。
     * 超 4MiB 或解析失败 → 空列表（调用方据此降级）。
     */
    fun normalize(body: String): List<DiscoveredModel> {
        if (body.length > MAX_BODY_CHARS) return emptyList()
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        return try {
            when {
                root["data"] != null -> root["data"]!!.jsonArray.mapNotNull { el ->
                    val o = el.jsonObject
                    val id = o.str("id") ?: return@mapNotNull null
                    DiscoveredModel(
                        id = id,
                        contextWindow = contextWindow(o),
                        maxOutput = maxOutput(o),
                        ownedBy = o.str("owned_by") ?: o.str("display_name"),
                        displayName = o.str("name"),
                        inputModalities = o.stringList("input_modalities"),
                        effortLevels = (o["effort"] as? JsonObject).stringList("supported_levels"),
                        defaultEffort = (o["effort"] as? JsonObject).str("default_level"),
                        systemPromptUpdate = ((o["api_capabilities"] as? JsonObject)
                            ?.get("anthropic_messages") as? JsonObject)?.str("system_prompt_update"),
                    )
                }
                root["models"] != null -> {
                    val models = root["models"]!!
                    when (models) {
                        is JsonObject -> models.entries.mapNotNull { (id, v) ->
                            val o = v as? JsonObject ?: JsonObject(emptyMap())
                            DiscoveredModel(id, contextWindow(o), maxOutput(o), o.str("owned_by"))
                        }
                        else -> models.jsonArray.mapNotNull { el ->
                            val o = el.jsonObject
                            val id = o.str("id") ?: return@mapNotNull null
                            DiscoveredModel(id, contextWindow(o), maxOutput(o), o.str("owned_by"))
                        }
                    }
                }
                else -> emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 容量字段多名归一：上下文窗口。 */
    private fun contextWindow(o: JsonObject): Long? =
        o.long("context_length") ?: o.long("context_window") ?: o.long("max_context_length")
            ?: o.long("max_input_tokens") ?: o["limit"]?.jsonObject?.long("context")

    /** 容量字段多名归一：最大输出。 */
    private fun maxOutput(o: JsonObject): Long? =
        o.long("max_completion_tokens") ?: o.long("max_output_tokens")
            ?: o["limit"]?.jsonObject?.long("output")
            ?: o["top_provider"]?.jsonObject?.long("max_completion_tokens")

    /**
     * 发现编排：baseUrl 候选重试 → GET /models（协议认证）→ 归一；
     * 全失败→内置目录零网络候选或 manualFallback。suspend，IO 线程执行。
     */
    suspend fun discover(
        baseUrl: String,
        protocol: ProviderProtocol,
        apiKeyProvider: () -> String? = { null },
        extraHeaders: Map<String, String> = emptyMap(),
        anthropicVersion: String = "2023-06-01",
    ): DiscoveryResult = withContext(Dispatchers.IO) {
        if (protocol == ProviderProtocol.GEMINI) {
            return@withContext discoverGemini(baseUrl, apiKeyProvider, extraHeaders) ?: catalogFallback(baseUrl)
        }
        val endpoint = if (protocol == ProviderProtocol.OPENAI) {
            OpenAiUrlPolicy.parse(baseUrl) ?: return@withContext DiscoveryResult(manualFallback = true)
        } else null
        val candidates = BaseUrlNormalizer.candidates(endpoint?.baseUrl ?: baseUrl)
        val discoveryClient = endpoint?.client(client) ?: client
        for (base in candidates) {
            val suffix = if (protocol == ProviderProtocol.ANTHROPIC) "/models?limit=1000" else "/models"
            val builder = Request.Builder().url(base + suffix).get()
            val key = apiKeyProvider()
            if (!key.isNullOrBlank()) {
                when (protocol) {
                    ProviderProtocol.OPENAI -> builder.header("Authorization", "Bearer $key")
                    ProviderProtocol.ANTHROPIC -> {
                        builder.header("x-api-key", key)
                        builder.header("anthropic-version", anthropicVersion)
                    }
                    ProviderProtocol.GEMINI -> error("Gemini discovery uses its native endpoint")
                }
            }
            for ((k, v) in extraHeaders) builder.header(k, v)

            val resp = try {
                val request = builder.build()
                discoveryClient.newCall(endpoint?.route(request) ?: request).execute()
            } catch (_: IOException) {
                if (endpoint != null) break
                continue // Anthropic retains its existing discovery behavior.
            }
            if (endpoint != null && !resp.isSuccessful && resp.code != 404) {
                resp.close()
                break
            }
            val models = resp.use { r ->
                if (!r.isSuccessful) return@use null
                val body = readCapped(r) ?: return@use null
                normalize(body).ifEmpty { null }
            }
            if (models != null) {
                return@withContext DiscoveryResult(models, manualFallback = false, fromCatalog = false, baseUrlUsed = base)
            }
        }
        catalogFallback(baseUrl)
    }

    private fun discoverGemini(
        baseUrl: String,
        apiKeyProvider: () -> String?,
        extraHeaders: Map<String, String>,
    ): DiscoveryResult? {
        val gateway = GeminiEndpoint.parse(baseUrl) ?: return null
        val endpoint = gateway.transport
        val base = gateway.baseUrl
        val discoveryClient = endpoint.client(client)
        val modelsUrl = gateway.url.newBuilder().addPathSegment("models").build()
        val key = apiKeyProvider()
        val models = linkedMapOf<String, DiscoveredModel>()
        val seenTokens = mutableSetOf<String>()
        var pageToken: String? = null
        do {
            val builder = Request.Builder().url(modelsUrl).get()
            if (!key.isNullOrBlank()) builder.header("x-goog-api-key", key)
            for ((name, value) in extraHeaders) builder.header(name, value)
            val request = builder.build().let { request ->
                if (pageToken == null) request
                else request.newBuilder().url(request.url.newBuilder().addQueryParameter("pageToken", pageToken).build()).build()
            }
            val page = try {
                discoveryClient.newCall(endpoint.route(request)).execute().use { response ->
                    if (!response.isSuccessful) null else readCapped(response)?.let(::parseGeminiPage)
                }
            } catch (_: IOException) {
                null
            } ?: break
            page.first.forEach { models.putIfAbsent(it.id, it) }
            pageToken = page.second?.takeIf(seenTokens::add)
        } while (pageToken != null)
        return if (models.isEmpty()) null else DiscoveryResult(models.values.toList(), baseUrlUsed = base)
    }

    private fun parseGeminiPage(body: String): Pair<List<DiscoveredModel>, String?>? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val models = (root["models"] as? JsonArray).orEmpty().mapNotNull { item ->
            val model = item as? JsonObject ?: return@mapNotNull null
            val methods = model["supportedGenerationMethods"] as? JsonArray ?: return@mapNotNull null
            if (methods.none { (it as? JsonPrimitive)?.contentOrNull == "generateContent" }) return@mapNotNull null
            val id = (model["name"] as? JsonPrimitive)?.contentOrNull?.removePrefix("models/")
                ?.takeIf { it.isNotBlank() && '/' !in it } ?: return@mapNotNull null
            DiscoveredModel(
                id = id,
                contextWindow = (model["inputTokenLimit"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
                maxOutput = (model["outputTokenLimit"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
                displayName = (model["displayName"] as? JsonPrimitive)?.contentOrNull,
            )
        }
        val next = (root["nextPageToken"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        return models to next
    }

    private fun catalogFallback(baseUrl: String): DiscoveryResult {
        val catalog = ProviderCatalog.catalogCandidates(baseUrl)
        return if (catalog.isNotEmpty()) {
            DiscoveryResult(catalog.map { DiscoveredModel(it) }, fromCatalog = true)
        } else {
            DiscoveryResult(manualFallback = true)
        }
    }

    /**
     * 发现到的模型 → 能力档案：内置规则猜测 + 响应容量字段覆盖（响应有真实窗口则用之）。
     * source 保持 BUILTIN_RULE（猜测+元数据），用户手工修正后升 USER_MANUAL。
     */
    fun capabilitiesFor(model: DiscoveredModel, providerId: String? = null): ModelCapabilities {
        val guessed = ProviderCatalog.guessCapabilities(model.id, providerId)
        val levels = model.effortLevels.mapNotNull(::thinkingLevelOf)
        val declaredThinking = if (levels.isNotEmpty()) {
            ThinkingSpec(
                form = ThinkingForm.EFFORT,
                levels = levels,
                defaultLevel = thinkingLevelOf(model.defaultEffort) ?: ThinkingLevel.MEDIUM,
            )
        } else {
            guessed.thinking
        }
        return guessed.copy(
            contextWindow = model.contextWindow ?: guessed.contextWindow,
            maxOutput = model.maxOutput ?: guessed.maxOutput,
            vision = guessed.vision || "image" in model.inputModalities,
            // DeepSeek 官方模型通过 Files API 支持文件；该扩展以 effort/systems 元数据标识。
            fileIn = guessed.fileIn || model.systemPromptUpdate != null,
            tools = guessed.tools || model.effortLevels.isNotEmpty(),
            thinking = declaredThinking,
        )
    }

    private fun thinkingLevelOf(wire: String?): ThinkingLevel? = when (wire?.lowercase()) {
        "off", "none" -> ThinkingLevel.OFF
        "minimal", "low" -> ThinkingLevel.LOW
        "medium" -> ThinkingLevel.MEDIUM
        "high" -> ThinkingLevel.HIGH
        "xhigh" -> ThinkingLevel.VERY_HIGH
        "max" -> ThinkingLevel.MAX
        else -> null
    }

    /** 读响应体，上限 4MiB（超限返回 null，防撑爆内存）。 */
    private fun readCapped(resp: Response): String? {
        val source = resp.body?.source() ?: return null
        return try {
            source.request(MAX_BODY_BYTES + 1)
            if (source.buffer.size > MAX_BODY_BYTES) null
            else source.buffer.readString(Charsets.UTF_8)
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val MAX_BODY_BYTES: Long = 4L * 1024 * 1024
        /** normalize 的字符级防御上限（4MiB 字节至少 4MiB/4 字符，取宽裕 4MiB 字符）。 */
        const val MAX_BODY_CHARS: Int = 4 * 1024 * 1024

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15_000, TimeUnit.MILLISECONDS)
            .readTimeout(30_000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

private fun JsonObject?.str(key: String): String? = this?.get(key)?.jsonPrimitive?.contentOrNull
private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
private fun JsonObject?.stringList(key: String): List<String> =
    (this?.get(key) as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()