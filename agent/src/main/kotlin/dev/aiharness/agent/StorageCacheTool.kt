package dev.aiharness.agent

import dev.aiharness.core.engine.ReadAloudCache
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** An on-device bulk action, with a host snapshot bound to one real approval. */
class StorageCacheTool(private val cache: ReadAloudCache, private val audit: (ToolResult) -> Unit = {}) {
    val definition = ToolDefinition(
        schema = ToolSchema(NAME, "清理由应用生成、超过24小时的朗读临时音频。只清理用户本次确认的快照；不清理附件、文档、模型、下载断点或回收站。无需参数。",
            """{"type":"object","properties":{},"additionalProperties":false}"""),
        isReadOnly = false,
        approvalLevel = { 2 },
        requiresConfirmation = true,
        executor = ToolExecutor { ToolResult("CACHE_APPROVAL_REQUIRED", isError = true) },
        prepareApproval = { raw -> withContext(Dispatchers.IO) {
            require(ToolArguments.parseObject(raw).isEmpty()) { "此工具不接受路径或其他参数" }
            val plan = try { cache.preview() } catch (_: Exception) { error("CACHE_PREVIEW_UNAVAILABLE") }
            require(plan.entries.size <= 50) { "朗读缓存条目过多，请在设置 → 存储空间管理中审阅和清理。" }
            PreparedToolCall(buildString {
                append("永久清理 ${plan.entries.size} 个超过24小时的朗读缓存文件（${plan.bytes} 字节）。")
                for (entry in plan.entries) append("\n${entry.name} | ${entry.bytes} 字节 | ${entry.modified.toInstant()}")
                append("\n不删除聊天附件、模型或回收站文件。")
            },
                execute = { withContext(Dispatchers.IO) {
                    val result = try {
                        val cleared = cache.clear(plan)
                        ToolResult(buildJsonObject {
                            put("deleted_files", cleared.deleted)
                            put("removed_logical_bytes", cleared.bytes)
                            put("failed_files", cleared.failed)
                        }.toString(), isError = cleared.failed > 0)
                    } catch (_: IllegalStateException) { ToolResult("CACHE_SNAPSHOT_CHANGED", isError = true) }
                    catch (_: IllegalArgumentException) { ToolResult("CACHE_APPROVAL_REQUIRED", isError = true) }
                    runCatching { audit(result) }
                    result
                } },
                declined = { runCatching { audit(ToolResult("CACHE_APPROVAL_DENIED", isError = true)) } },
            )
        } },
    )

    companion object { const val NAME = "app_cache_clear" }
}
