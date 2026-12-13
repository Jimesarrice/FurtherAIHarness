package dev.aiharness.engine.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import dev.aiharness.core.engine.OutboundPrivacy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * DeepSeek 官方 API（与 OpenAI 兼容协议并列的官方扩展面）：
 * /models、/user/balance、/v1/tools/search、/v1/tools/fetch、/v1/tools/ocr、
 * /files（Files API）与带 file_id 的 /chat/completions。
 *
 * 只依赖 okhttp + kotlinx.serialization，JVM 可测；密钥只在调用参数中传递，不落日志。
 */
class DeepSeekApi(
    private val client: OkHttpClient = defaultClient(),
) {

    data class ModelInfo(
        val id: String,
        val name: String?,
        val contextWindow: Long?,
        val maxOutput: Long?,
        val inputModalities: List<String>,
        val effortLevels: List<String>,
        val defaultEffort: String?,
        val systemPromptUpdate: String?,
    )

    data class Balance(
        val available: Boolean,
        val currency: String?,
        val total: String?,
        val granted: String?,
        val toppedUp: String?,
    )

    data class SearchResult(
        val rerankScore: Double?,
        val title: String,
        val url: String,
        val snippet: String,
        val summary: String,
        val content: String,
        val siteName: String?,
        val date: String?,
        val authority: Int?,
    )

    data class FetchedPage(val title: String, val content: String)

    data class OcrPage(val index: Int, val text: String, val finishReason: String?)
    data class OcrResult(val id: String, val pageCount: Int, val pages: List<OcrPage>)

    data class FileInfo(
        val id: String,
        val filename: String,
        val bytes: Long,
        val purpose: String,
        val createdAt: Long?,
        val expiresAt: Long?,
    )

    class ApiException(
        message: String,
        val status: Int? = null,
        val retryable: Boolean = false,
    ) : Exception(message)

    // ── 模型 / 余额 ────────────────────────────────────────────────────────

    suspend fun listModels(baseUrl: String, apiKey: String): List<ModelInfo> =
        requestJson("GET", baseUrl, "/models", apiKey).let(DeepSeekJson::parseModels)

    suspend fun balance(baseUrl: String, apiKey: String): Balance =
        requestJson("GET", baseUrl, "/user/balance", apiKey).let(DeepSeekJson::parseBalance)

    // ── 工具 API ───────────────────────────────────────────────────────────

    suspend fun search(
        baseUrl: String,
        apiKey: String,
        query: String,
        count: Int = 10,
        needContent: Boolean = false,
        originalQuestion: String? = null,
    ): List<SearchResult> {
        require(query.isNotBlank()) { "搜索词不能为空" }
        val payload = buildString {
            append("{\"query\":").append(JsonPrimitive(query))
            append(",\"count\":").append(count.coerceIn(1, 50))
            append(",\"need_content\":").append(needContent)
            if (!originalQuestion.isNullOrBlank()) {
                append(",\"ori_question\":").append(JsonPrimitive(originalQuestion))
            }
            append('}')
        }
        return requestJson("POST", baseUrl, "/v1/tools/search", apiKey, payload)
            .let(DeepSeekJson::parseSearch)
    }

    suspend fun fetch(baseUrl: String, apiKey: String, url: String): FetchedPage {
        require(url.startsWith("http://") || url.startsWith("https://")) { "仅支持 http/https URL" }
        val payload = "{\"url\":${JsonPrimitive(url)}}"
        return requestJson("POST", baseUrl, "/v1/tools/fetch", apiKey, payload)
            .let(DeepSeekJson::parseFetch)
    }

    suspend fun ocr(
        baseUrl: String,
        apiKey: String,
        file: File,
        purpose: String = "text_recognition",
    ): OcrResult = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            // 官方要求 purpose 放在 file 之前。
            .addFormDataPart("purpose", purpose)
            .addFormDataPart("file", file.name, file.asRequestBody(mimeOf(file).toMediaType()))
            .build()
        val req = Request.Builder()
            .url(DeepSeekSupport.root(baseUrl) + "/v1/tools/ocr")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        execute(req).let(DeepSeekJson::parseOcr)
    }

    // ── Files API ──────────────────────────────────────────────────────────

    suspend fun uploadFile(
        baseUrl: String,
        apiKey: String,
        file: File,
        purpose: String,
    ): FileInfo = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("purpose", purpose)
            .addFormDataPart("file", file.name, file.asRequestBody(mimeOf(file).toMediaType()))
            .build()
        val req = Request.Builder()
            .url(DeepSeekSupport.root(baseUrl) + "/files")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        execute(req).let(DeepSeekJson::parseFile)
    }

    suspend fun listFiles(baseUrl: String, apiKey: String, limit: Int = 100): List<FileInfo> =
        requestJson("GET", baseUrl, "/files?limit=${limit.coerceIn(1, 1000)}", apiKey)
            .let(DeepSeekJson::parseFileList)

    suspend fun deleteFile(baseUrl: String, apiKey: String, fileId: String): Boolean {
        val body = requestJson("DELETE", baseUrl, "/files/$fileId", apiKey)
        return DeepSeekJson.parseDeleted(body)
    }

    /**
     * 上传文档后带 file_id 提问（官方文件解析路径）；模型固定 deepseek-flash。
     * 文档解析在上传阶段完成，这里只发对话请求。
     */
    suspend fun chatWithFile(
        baseUrl: String,
        apiKey: String,
        fileId: String,
        question: String,
        model: String = FILE_MODEL,
    ): String {
        val payload = buildString {
            append("{\"model\":").append(JsonPrimitive(model))
            append(",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":[")
            append("{\"type\":\"text\",\"text\":").append(JsonPrimitive(question))
            append("},{\"type\":\"file\",\"file_id\":").append(JsonPrimitive(fileId))
            append("}]}]}")
        }
        return requestJson("POST", baseUrl, "/chat/completions", apiKey, payload)
            .let(DeepSeekJson::parseChatText)
    }

    /** 把搜索结果拼成上下文后提问，用于“搜索并总结”。 */
    suspend fun chatWithSearch(
        baseUrl: String,
        apiKey: String,
        question: String,
        context: String,
        model: String = FILE_MODEL,
    ): String {
        val prompt = buildString {
            append("请基于以下实时搜索结果回答用户问题，并在正文中用链接标注来源。\n\n")
            append("用户问题：").append(question).append("\n\n搜索结果：\n").append(context)
        }
        val payload = buildString {
            append("{\"model\":").append(JsonPrimitive(model))
            append(",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":")
            append(JsonPrimitive(prompt)).append("}]}")
        }
        return requestJson("POST", baseUrl, "/chat/completions", apiKey, payload)
            .let(DeepSeekJson::parseChatText)
    }

    // ── HTTP ───────────────────────────────────────────────────────────────

    private suspend fun requestJson(
        method: String,
        baseUrl: String,
        path: String,
        apiKey: String,
        payload: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(DeepSeekSupport.root(baseUrl) + path)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.post(
                (payload ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType())
            )
        }
        execute(builder.build())
    }

    private suspend fun execute(req: Request): String {
        val transport = if (OutboundPrivacy.active() == null) client else client.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        try {
            transport.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val message = runCatching { DeepSeekJson.errorMessage(text) }
                        .getOrNull()
                        ?: "HTTP ${resp.code}"
                    throw ApiException(
                        message = message,
                        status = resp.code,
                        retryable = resp.code == 408 || resp.code == 429 || resp.code >= 500,
                    )
                }
                return text
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(e.message ?: "网络错误", retryable = true)
        }
    }

    private fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }

    companion object {
        const val FILE_MODEL = "deepseek-flash"
        const val PURPOSE_TEXT = "text_recognition"
        const val PURPOSE_RICH = "rich_layout_recognition"
        const val PURPOSE_USER_DATA = "user_data"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

object DeepSeekSupport {
    fun isDeepSeek(baseUrl: String): Boolean {
        val host = runCatching { java.net.URI(baseUrl.trim()).host }.getOrNull() ?: return false
        return host == "api.deepseek.com" || host.endsWith(".deepseek.com")
    }

    /** 官方基址可带或不带 /v1；所有端点统一挂到根上。 */
    fun root(baseUrl: String): String {
        var root = baseUrl.trim().trimEnd('/')
        while (root.endsWith("/v1")) root = root.dropLast(3).trimEnd('/')
        return root
    }
}

object DeepSeekJson {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun errorMessage(body: String): String {
        val root = parseObject(body) ?: return body.take(200)
        val error = root["error"] as? JsonObject
        return error?.str("message") ?: root.str("message") ?: body.take(200)
    }

    fun parseModels(body: String): List<DeepSeekApi.ModelInfo> {
        val root = parseObject(body) ?: return emptyList()
        return root.array("data").mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            val effort = o["effort"] as? JsonObject
            val api = (o["api_capabilities"] as? JsonObject)
                ?.get("anthropic_messages") as? JsonObject
            DeepSeekApi.ModelInfo(
                id = id,
                name = o.str("name"),
                contextWindow = o.long("context_window"),
                maxOutput = o.long("max_output_tokens"),
                inputModalities = o.array("input_modalities").mapNotNull { it.asString() },
                effortLevels = effort?.array("supported_levels")?.mapNotNull { it.asString() }.orEmpty(),
                defaultEffort = effort?.str("default_level"),
                systemPromptUpdate = api?.str("system_prompt_update"),
            )
        }
    }

    fun parseBalance(body: String): DeepSeekApi.Balance {
        val root = parseObject(body)
            ?: throw DeepSeekApi.ApiException("余额响应非法")
        val infos = root.array("balance_infos").mapNotNull { it as? JsonObject }
        val info = infos.firstOrNull { it.str("currency") == "CNY" } ?: infos.firstOrNull()
        return DeepSeekApi.Balance(
            available = root["is_available"]?.asBool() ?: false,
            currency = info?.str("currency"),
            total = info?.str("total_balance"),
            granted = info?.str("granted_balance"),
            toppedUp = info?.str("topped_up_balance"),
        )
    }

    fun parseSearch(body: String): List<DeepSeekApi.SearchResult> {
        val root = parseObject(body) ?: return emptyList()
        return root.array("results").mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            DeepSeekApi.SearchResult(
                rerankScore = o["rerank_score"]?.asDouble(),
                title = o.str("title").orEmpty(),
                url = o.str("url").orEmpty(),
                snippet = o.str("snippet").orEmpty(),
                summary = o.str("summary").orEmpty(),
                content = o.str("content").orEmpty(),
                siteName = o.str("site_name"),
                date = o.str("date"),
                authority = o["authority"]?.asInt(),
            )
        }
    }

    fun parseFetch(body: String): DeepSeekApi.FetchedPage {
        val root = parseObject(body) ?: throw DeepSeekApi.ApiException("抓取响应非法")
        return DeepSeekApi.FetchedPage(
            title = root.str("title").orEmpty(),
            content = root.str("content").orEmpty(),
        )
    }

    fun parseOcr(body: String): DeepSeekApi.OcrResult {
        val root = parseObject(body) ?: throw DeepSeekApi.ApiException("OCR 响应非法")
        val pages = root.array("pages").mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            DeepSeekApi.OcrPage(
                index = o["index"]?.asInt() ?: 0,
                text = o.str("text").orEmpty(),
                finishReason = o.str("finish_reason"),
            )
        }
        return DeepSeekApi.OcrResult(
            id = root.str("id").orEmpty(),
            pageCount = root["page_count"]?.asInt() ?: pages.size,
            pages = pages,
        )
    }

    fun parseFile(body: String): DeepSeekApi.FileInfo {
        val o = parseObject(body) ?: throw DeepSeekApi.ApiException("文件响应非法")
        return fileOf(o) ?: throw DeepSeekApi.ApiException("文件响应缺少 id")
    }

    fun parseFileList(body: String): List<DeepSeekApi.FileInfo> {
        val root = parseObject(body) ?: return emptyList()
        return root.array("data").mapNotNull { (it as? JsonObject)?.let(::fileOf) }
    }

    fun parseDeleted(body: String): Boolean =
        parseObject(body)?.get("deleted")?.asBool() ?: false

    fun parseChatText(body: String): String {
        val root = parseObject(body) ?: throw DeepSeekApi.ApiException("对话响应非法")
        val error = root["error"] as? JsonObject
        if (error != null) throw DeepSeekApi.ApiException(error.str("message") ?: "对话失败")
        val message = (root.array("choices").firstOrNull() as? JsonObject)
            ?.get("message") as? JsonObject
            ?: throw DeepSeekApi.ApiException("对话响应缺少 choices")
        val content = message["content"]
        if (content is JsonArray) {
            return content.mapNotNull { part ->
                (part as? JsonObject)?.takeIf { it.str("type") == "text" }?.str("text")
            }.joinToString("")
        }
        return content?.asString().orEmpty()
    }

    private fun fileOf(o: JsonObject): DeepSeekApi.FileInfo? {
        val id = o.str("id") ?: return null
        return DeepSeekApi.FileInfo(
            id = id,
            filename = o.str("filename").orEmpty(),
            bytes = o.long("bytes") ?: 0L,
            purpose = o.str("purpose").orEmpty(),
            createdAt = o.long("created_at"),
            expiresAt = o.long("expires_at"),
        )
    }

    private fun parseObject(body: String): JsonObject? =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.array(key: String): List<JsonElement> =
        (this[key] as? JsonArray)?.toList().orEmpty()

    private fun JsonElement.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement.asBool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement.asDouble(): Double? = asString()?.toDoubleOrNull()
    private fun JsonElement.asInt(): Int? = asString()?.toIntOrNull()
}
