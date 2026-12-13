package dev.aiharness.device

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.OfficeCompare
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Hands an Office file to an external editor (WPS etc.) as a private writable copy. The original is only replaced by apply,
 * after the user has seen the text diff, with a backup and an undo token; it is refused if the original changed meanwhile.
 */
class OfficeExternalEdit(
    private val context: Context,
    private val capabilities: CapabilityBroker,
    private val fs: SafeFileSystem,
    private val files: FileOperations,
) {
    val definition = ToolDefinition(
        ToolSchema("office_open_external", DESCRIPTION, PARAMS),
        false,
        executor = ToolExecutor { raw ->
            withContext(Dispatchers.IO) {
                try {
                    dispatch(ToolArguments.parseObject(raw))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ToolResult(e.message ?: "外部编辑失败", true)
                }
            }
        },
        approvalLevel = { raw -> level(raw) },
        approvalSummary = { raw -> summary(raw) },
    )

    private class Stage(val dir: File, val staged: File, val source: File, val sha: String)

    private fun level(raw: String): Int = when (runCatching { ToolArguments.parseObject(raw).s("action") }.getOrDefault("")) {
        "compare" -> 0
        "apply" -> 2
        else -> 1
    }

    private suspend fun dispatch(a: JsonObject): ToolResult = when (a.s("action")) {
        "open" -> open(a)
        "compare" -> compare(a.s("token"))
        "apply" -> apply(a.s("token"))
        else -> error("action 须为 open、compare 或 apply")
    }

    private fun root() = File(context.cacheDir, "outgoing").apply { mkdirs() }

    private fun stage(token: String): Stage {
        require(TOKEN.matches(token)) { "无效的编辑会话 token" }
        val dir = File(root(), "office-edit-$token")
        val meta = File(dir, ".origin")
        require(meta.isFile) { "编辑会话不存在或已结束，请重新 open" }
        val o = Json.parseToJsonElement(meta.readText()).jsonObject
        val staged = File(dir, o.s("name"))
        require(staged.isFile && staged.canonicalFile.parentFile == dir.canonicalFile) { "编辑副本不存在" }
        return Stage(dir, staged, fs.resolve(o.s("source")), o.s("sha256"))
    }

    private suspend fun open(a: JsonObject): ToolResult {
        val source = fs.resolve(a.s("path"))
        val mime = MIMES[source.extension.lowercase()] ?: error("仅支持 docx、xlsx、pptx")
        require(source.isFile && source.length() in 1..OFFICE_FILE_LIMIT) { "需要非空且不超过 32 MiB 的普通文件" }
        fs.mutable(source.path)
        val root = root()
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith("office-edit-") && System.currentTimeMillis() - it.lastModified() > 86_400_000L }
            ?.forEach { it.deleteRecursively() }
        val token = UUID.randomUUID().toString()
        val dir = File(root, "office-edit-$token").apply { mkdirs() }
        try {
            val staged = File(dir, source.name)
            source.copyTo(staged)
            File(dir, ".origin").writeText(buildJsonObject {
                put("source", source.path)
                put("name", source.name)
                put("sha256", FileOperations.hash(source))
            }.toString())
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", staged)
            val intent = Intent(Intent.ACTION_EDIT).setDataAndType(uri, mime).apply {
                clipData = ClipData.newRawUri("document", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            capabilities.ensureForeground()
            withContext(Dispatchers.Main) {
                try {
                    capabilities.launchVisible(intent)
                } catch (_: ActivityNotFoundException) {
                    error("INTENT_HANDLER_NOT_FOUND：没有可编辑此文件的应用")
                } catch (_: SecurityException) {
                    error("INTENT_SECURITY_DENIED：系统拒绝打开编辑器")
                }
            }
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
        return ToolResult("已把私有副本交给外部编辑器；原文件未改动。\ntoken=$token\n在编辑器里修改并保存后，用 action=compare 查看文字对比，确认后用 action=apply 替换原文件。")
    }

    private fun compare(token: String): ToolResult {
        val s = stage(token)
        val ext = s.source.extension
        val d = OfficeCompare.diff(OfficeCompare.text(ext, s.source.readBytes()), OfficeCompare.text(ext, s.staged.readBytes()))
        val warn = if (FileOperations.hash(s.source) != s.sha) "警告：原文件在打开后已被修改，apply 将被拒绝。\n" else ""
        val scope = if (ext.equals("xlsx", true)) "；xlsx 仅比较各工作表 ${OfficeCompare.SHEET_RANGE}" else ""
        val head = if (d.changed) "新增 ${d.added} 行，删除 ${d.removed} 行" else "无文字改动（编辑器可能尚未保存）"
        return ToolResult("$warn$head（仅比较文字，不含格式$scope）\n${d.text.take(6000)}")
    }

    private fun apply(token: String): ToolResult {
        val s = stage(token)
        require(FileOperations.hash(s.source) == s.sha) { "原文件在打开后已变化，拒绝覆盖；请重新 open" }
        require(s.staged.length() in 1..OFFICE_FILE_LIMIT) { "编辑副本为空或超过 32 MiB" }
        val bytes = s.staged.readBytes()
        OfficeCompare.text(s.source.extension, bytes)
        if (bytes.contentEquals(s.source.readBytes())) {
            s.dir.deleteRecursively()
            return ToolResult("编辑器没有保存任何改动，原文件未修改。")
        }
        val undo = files.overwriteBytes(s.source.path, bytes)
        s.dir.deleteRecursively()
        return ToolResult("已用编辑结果替换原文件\n路径 ${s.source.path}\nundo_token=$undo")
    }

    private fun summary(raw: String): String = runCatching {
        val a = ToolArguments.parseObject(raw)
        when (a.s("action")) {
            "open" -> "把 ${fs.resolve(a.s("path")).path} 的私有可写副本交给外部编辑器打开；确认 apply 前原文件不会改动"
            "apply" -> {
                val s = stage(a.s("token"))
                val ext = s.source.extension
                val d = OfficeCompare.diff(OfficeCompare.text(ext, s.source.readBytes()), OfficeCompare.text(ext, s.staged.readBytes()))
                "用外部编辑器保存的结果替换原文件\n文件：${s.source.path}\n文字改动：新增 ${d.added} 行，删除 ${d.removed} 行（不含格式）\n替换前自动备份，可用 undo_token 撤销"
            }
            else -> raw
        }
    }.getOrDefault(raw)

    private companion object {
        val TOKEN = Regex("[a-f0-9-]{36}")
        val MIMES = mapOf(
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        )
        const val DESCRIPTION = "把 DOCX/XLSX/PPTX 的私有可写副本用 ACTION_EDIT 交给 WPS 等外部编辑器处理复杂排版：action=open（传 path，返回 token，L1）；编辑并保存后 action=compare（传 token）逐行对比文字改动，无需审批；确认后 action=apply（传 token）备份并替换原文件，返回 undo_token，L2。原文件在 apply 前不会被修改，若已变化则拒绝。"
        const val PARAMS = """{"type":"object","properties":{"action":{"type":"string","enum":["open","compare","apply"]},"path":{"type":"string"},"token":{"type":"string"}},"required":["action"],"additionalProperties":false}"""
    }
}
