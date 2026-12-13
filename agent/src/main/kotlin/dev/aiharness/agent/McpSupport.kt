package dev.aiharness.agent

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import dev.aiharness.core.engine.fingerprint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 用户配置的 MCP 服务器（HTTP JSON-RPC 入口）。 */
data class McpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val apiKey: String? = null,
    val enabled: Boolean = true,
    val disabledTools: Set<String> = emptySet(),
    val toolNamespace: String = mcpNamePart(name),
) {
    val discoveryKey: String get() = fingerprint(id, url, apiKey.orEmpty(), toolNamespace)
    fun exposedName(remoteName: String): String = "mcp_${toolNamespace}_${mcpNamePart(remoteName)}"
    fun isToolDisabled(remoteName: String, legacyNames: Set<String>): Boolean =
        remoteName in disabledTools || exposedName(remoteName) in legacyNames

    override fun toString(): String = "McpServerConfig(enabled=$enabled)"
}

private fun mcpNamePart(value: String): String =
    value.lowercase().replace(Regex("[^a-z0-9_]"), "_").take(24).ifBlank { "tool" }

// Preserve which three configurations the existing chat path could connect to.
const val MCP_CHAT_SERVER_LIMIT = 3

/** Schemas from authorized discovery, held in memory for the tool pickers. */
object McpDiscoveryCatalog {
    private const val MAX_ENTRIES = 32
    private val snapshots = MutableStateFlow<Map<String, List<McpToolInfo>>>(emptyMap())
    val tools = snapshots.asStateFlow()

    fun record(server: McpServerConfig, tools: List<McpToolInfo>) {
        val key = server.discoveryKey
        val snapshot = tools.sortedBy(McpToolInfo::name)
        snapshots.update { ((it - key) + (key to snapshot)).entries.toList().takeLast(MAX_ENTRIES).associate { it.toPair() } }
    }
}

enum class McpConfigIssue { NAME, URL, KEY, KEY_FOR_CHANGED_URL }

object McpConfigValidation {
    private fun endpoint(raw: String) = raw.toHttpUrlOrNull()?.takeIf {
        (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) &&
            raw.none { char -> char.isWhitespace() || char.isISOControl() || char == '\\' } &&
            it.username.isEmpty() && it.password.isEmpty() && it.fragment == null && it.toUri().host != null
    }

    fun authorizationTarget(server: McpServerConfig): dev.aiharness.core.engine.OutboundRecipient =
        dev.aiharness.core.engine.OutboundRecipient.endpoint(
            "MCP", checkNotNull(endpoint(server.url)).toString(), server.id, server.apiKey.orEmpty(),
            requiresFreshConsent = true,
        )

    fun validate(server: McpServerConfig): McpConfigIssue? = when {
        server.name.isBlank() || server.name.any(Char::isISOControl) -> McpConfigIssue.NAME
        endpoint(server.url) == null -> McpConfigIssue.URL
        server.apiKey?.any { it !in '!'..'~' } == true -> McpConfigIssue.KEY
        else -> null
    }

    fun keyNeedsReview(original: McpServerConfig?, url: String, replacement: String, removeKey: Boolean): Boolean =
        original?.apiKey != null && replacement.isBlank() && !removeKey &&
            endpoint(original.url) != endpoint(url)
}

data class McpToolInfo(
    val name: String,
    val description: String,
    val parametersJson: String,
)

object McpConfigCodec {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun encode(servers: List<McpServerConfig>): String = JsonArray(servers.map { it.toJson() }).toString()

    fun decode(raw: String): List<McpServerConfig> = decodeForEditing(raw).filter { it.hasRuntimeUrlPrefix() }

    fun decodeForEditing(raw: String): List<McpServerConfig> = array(raw)?.mapNotNull(::decodeServer).orEmpty()

    fun chatServers(configurations: List<McpServerConfig>): List<McpServerConfig> =
        configurations.filter { it.hasRuntimeUrlPrefix() }.take(MCP_CHAT_SERVER_LIMIT)

    private fun McpServerConfig.hasRuntimeUrlPrefix() = url.startsWith("http", ignoreCase = true)

    /** Update one entry while retaining unrelated or newer fields and unrecognized entries. */
    fun edit(
        raw: String,
        id: String,
        matchesCurrent: (McpServerConfig?) -> Boolean = { true },
        change: (McpServerConfig?) -> McpServerConfig?,
    ): String? {
        val entries = array(raw)?.toMutableList() ?: return null
        val matches = entries.indices.filter { (entries[it] as? JsonObject)?.text("id")?.trim() == id }
        if (matches.size > 1) return null
        val index = matches.singleOrNull()
        val current = index?.let { decodeServer(entries[it]) ?: return null }
        if (!matchesCurrent(current)) return null
        val updated = change(current)
        when {
            updated == null && index == null -> return null
            updated == null -> entries.removeAt(requireNotNull(index))
            updated.id != id -> return null
            index == null -> entries.add(updated.toJson())
            else -> entries[index] = JsonObject((entries[index] as JsonObject) + updated.toJson())
        }
        return JsonArray(entries).toString()
    }

    private fun array(raw: String): JsonArray? = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    private fun decodeServer(element: kotlinx.serialization.json.JsonElement): McpServerConfig? {
        val obj = element as? JsonObject ?: return null
        val id = obj.text("id")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val name = obj.text("name")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val url = obj.text("url")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return McpServerConfig(
            id = id,
            name = name,
            url = url,
            apiKey = obj.text("apiKey")?.takeIf(String::isNotBlank),
            enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
            disabledTools = (obj["disabledTools"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.toSet(),
            toolNamespace = obj.text("toolNamespace")?.takeIf { it == mcpNamePart(it) } ?: mcpNamePart(name),
        )
    }

    private fun McpServerConfig.toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("url", url)
        put("apiKey", apiKey.orEmpty())
        put("enabled", enabled)
        put("disabledTools", buildJsonArray { disabledTools.sorted().forEach { add(JsonPrimitive(it)) } })
        put("toolNamespace", toolNamespace)
    }
}

/**
 * MCP 最小 HTTP 客户端：JSON-RPC 2.0（initialize / tools/list / tools/call）。
 * 发现请求由调用方逐步授权，传输层只向已配置的端点发送请求。
 */
class McpHttpClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val media = "application/json".toMediaType()

    suspend fun listTools(
        server: McpServerConfig,
        authorize: suspend (String) -> Boolean = { true },
    ): List<McpToolInfo> {
        if (!authorize("initialize")) return emptyList()
        val initialized = rpc(server, "initialize", buildJsonObject {
            put("protocolVersion", "2024-11-05")
            put("capabilities", buildJsonObject { })
            put("clientInfo", buildJsonObject {
                put("name", "AndroidAIHarness")
                put("version", "1.0")
            })
        })
        if (initialized["error"] != null) throw IOException("MCP initialize 失败")
        if (!authorize("tools/list")) return emptyList()
        val result = rpc(server, "tools/list", buildJsonObject { })
        if (result["error"] != null) throw IOException("MCP tools/list 失败")
        val tools = (result["result"] as? JsonObject)?.get("tools") as? JsonArray
            ?: throw IOException("MCP tools/list 响应缺少工具列表")
        return tools.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            McpToolInfo(
                name = name,
                description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                parametersJson = obj["inputSchema"]?.toString() ?: """{"type":"object"}""",
            )
        }
    }

    suspend fun callTool(server: McpServerConfig, name: String, argumentsJson: String): ToolResult {
        val result = runCatching {
            val response = rpc(server, "tools/call", buildJsonObject {
                put("name", name)
                put("arguments", dev.aiharness.core.engine.ToolArguments.parseObject(argumentsJson))
            })
            val error = response["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            if (error != null) return ToolResult("MCP 调用失败：$error", isError = true)
            val content = response["result"]?.jsonObject?.get("content") as? JsonArray
            val text = content?.mapNotNull { block ->
                (block as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            }?.joinToString("\n").orEmpty()
            ToolResult(text.ifBlank { response["result"]?.toString().orEmpty() })
        }
        return result.getOrElse { ToolResult("MCP 调用失败：${it.message}", isError = true) }
    }

    private suspend fun rpc(server: McpServerConfig, method: String, params: JsonObject): JsonObject =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", System.nanoTime())
                put("method", method)
                put("params", params)
            }.toString()
            val builder = Request.Builder()
                .url(server.url)
                .post(payload.toRequestBody(media))
                .header("Accept", "application/json")
            if (!server.apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer ${server.apiKey}")
            client.newCall(builder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                json.parseToJsonElement(body).jsonObject
            }
        }
}
