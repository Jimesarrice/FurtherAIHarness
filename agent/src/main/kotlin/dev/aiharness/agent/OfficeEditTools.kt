package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.session.ChangePreview
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.*

/** Word editing tools. Untouched bytes stay as they were; in-place edits keep a backup and an undo token. */
class OfficeEditTools(private val fs: SafeFileSystem, private val files: FileOperations) {
    private val json = Json { ignoreUnknownKeys = true }
    private val placeholder = Regex("""\{\{[^{}]+\}\}""")

    val definitions: List<ToolDefinition> = listOf(
        tool("office_read", "读取 DOCX 正文纯文本（按段落换行），每次最多 20000 字符，用 offset 分页；不修改文件。", true, READ_PARAMS) { a ->
            val text = DocxEditor.text(source(a, write = false).readBytes())
            val offset = a.num("offset").toInt().coerceAtLeast(0)
            val chunk = text.drop(offset).take(MAX_CHARS)
            val next = offset + chunk.length
            ToolResult("chars=${text.length} offset=$offset next_offset=$next eof=${next >= text.length}\n$chunk")
        },
        tool("office_replace", "在已有 DOCX 内把 find 替换为 replace（跨样式片段也能匹配，其余内容与格式不变）；原地修改，自动备份并返回 undo_token。需 L2 审批。", false, REPLACE_PARAMS) { a ->
            val file = source(a, write = true)
            val find = a.str("find")
            require(find.isNotEmpty()) { "find 不能为空" }
            require("replace" in a) { "缺少 replace（要删除文字请传空字符串）" }
            val result = DocxEditor.replace(file.readBytes(), find, a.str("replace"))
            if (result.count == 0) ToolResult("未找到匹配内容，文件未修改。")
            else ToolResult("已替换 ${result.count} 处\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}", changes = result.changes)
        },
        tool("office_insert", "在 DOCX 正文段落后插入内容。path 为 DOCX 路径；after_paragraph（从 1 起）和 after_text（唯一段落内的锚文字，可跨 run）二选一。action=paragraph 传 text，继承锚段落和首个 run 的样式；action=image 传工作区内的 image_path（PNG/JPEG，最大 8MB）和正数 width_cm，高度等比。原地修改，自动备份并返回 undo_token。需 L2 审批。", false, INSERT_PARAMS) { a ->
            val file = source(a, write = true)
            require(("after_paragraph" in a) != ("after_text" in a)) { "after_paragraph 和 after_text 必须且只能传一个" }
            val afterParagraph = a["after_paragraph"]?.let {
                (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: error("after_paragraph 必须是整数")
            }
            val afterText = if ("after_text" in a) a.requiredString("after_text") else null
            val changes = ChangePreview.Builder()
            val bytes = when (a.requiredString("action")) {
                "paragraph" -> {
                    val text = a.requiredString("text")
                    DocxEditor.insertParagraph(file.readBytes(), afterParagraph, afterText, text).also {
                        changes.add("新增段落", "", text.replace("\r\n", "\n").replace('\r', '\n'))
                    }
                }
                "image" -> {
                    val width = (a["width_cm"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                        ?: error("width_cm 必须是正数")
                    DocxEditor.insertImage(file.readBytes(), afterParagraph, afterText, readImage(a.requiredString("image_path")), width).also {
                        changes.add("新增图片", "", "插入图片 宽 ${width.toString().removeSuffix(".0")} cm")
                    }
                }
                else -> error("action 须为 paragraph 或 image")
            }
            ToolResult("已插入内容\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, bytes)}", changes = changes.build())
        },
        tool("office_review_read", "读取 path 指定的 DOCX 正文的插入和删除修订，以及批注的作者、时间、正文和被批注的原文片段。输出纯文本，最多 20000 字符。只读，无需审批，不产生 undo_token。", true, REVIEW_PARAMS) { a ->
            ToolResult(DocxEditor.review(source(a, write = false).readBytes()))
        },
        tool("office_fill_template", "用 values 填充 DOCX 模板里的 {{key}} 占位符，另存为新的 destination（不覆盖，模板保持不变），并列出未填充的占位符。", false, FILL_PARAMS) { a ->
            val template = source(a, write = false)
            val target = fs.mutable(a.str("destination"))
            require(target.extension.equals("docx", true)) { "destination 必须是 .docx" }
            require(!target.exists()) { "destination 已存在，不覆盖" }
            val values = (a["values"] as? JsonObject ?: error("缺少 values 对象")).mapValues { it.value.jsonPrimitive.content }
            require(values.isNotEmpty() && values.size <= 200) { "values 需要 1..200 项" }
            val result = DocxEditor.fillTemplate(template.readBytes(), values)
            target.parentFile?.mkdirs()
            try { target.writeBytes(result.bytes) } catch (e: Exception) { target.delete(); throw e }
            val token = files.recordCreated(target.path)
            val left = placeholder.findAll(DocxEditor.text(result.bytes)).map { it.value }.distinct().toList()
            ToolResult("已生成 ${target.path}\n填充 ${result.count} 处\n未填充占位符：${left.joinToString().ifEmpty { "无" }}\nundo_token=$token")
        },
        tool("xlsx_read_range", "读取 XLSX 区域（如 A1:C5），返回制表符分隔的行；公式显示为 =公式，最多 10000 个单元格。sheet 省略时读第一个工作表。", true, XLSX_READ_PARAMS) { a ->
            val file = source(a, write = false, ext = "xlsx")
            val bytes = file.readBytes()
            val rows = XlsxEditor.read(bytes, a.str("sheet").ifEmpty { null }, a.str("range"))
            val text = rows.joinToString("\n") { it.joinToString("\t") }
            ToolResult("sheets=${XlsxEditor.sheetNames(bytes).joinToString("|")} rows=${rows.size}\n${text.take(MAX_CHARS)}${if (text.length > MAX_CHARS) "\n[已截断，请缩小区域]" else ""}")
        },
        tool("xlsx_write_range", "从 start 单元格起写入 values（二维字符串数组）。数字写为数值，以 = 开头写为公式，其余为文本；超过 15 位的数字按文本保存。原地修改，自动备份并返回 undo_token。需 L2 审批。", false, XLSX_WRITE_PARAMS) { a ->
            val file = source(a, write = true, ext = "xlsx")
            val rows = (a["values"] as? JsonArray ?: error("缺少 values 二维数组")).map { row ->
                (row as? JsonArray ?: error("values 必须是二维数组")).map { it.jsonPrimitive.content }
            }
            val result = XlsxEditor.write(file.readBytes(), a.str("sheet").ifEmpty { null }, a.str("start"), rows)
            ToolResult("已写入 ${result.cells} 个单元格\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}", changes = result.changes)
        },
        tool("xlsx_append_rows", "在 path 指定的 XLSX 中，从最后一个有单元格的行之后、A 列起追加 values（非空二维字符串数组，最多 10000 个单元格）。sheet 省略时用第一个工作表；空表从第 1 行开始。各新行沿用原末行对应列的样式。数字、=公式、文本的规则同 xlsx_write_range，超过 15 位的数字按文本保存。原地修改，自动备份并返回 undo_token。需 L2 审批。", false, XLSX_APPEND_PARAMS) { a ->
            val file = source(a, write = true, ext = "xlsx")
            val rows = (a["values"] as? JsonArray ?: error("缺少 values 二维数组")).map { row ->
                (row as? JsonArray ?: error("values 必须是二维数组")).map {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: error("values 中的单元格必须是字符串")
                }
            }
            val sheet = if ("sheet" in a) a.requiredString("sheet").ifEmpty { null } else null
            val result = XlsxEditor.appendRows(file.readBytes(), sheet, rows)
            ToolResult("已追加 ${rows.size} 行、${result.cells} 个单元格\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}", changes = result.changes)
        },
        tool("office_table_edit", "编辑 DOCX 表格（table/row/col 均从 1 起，合并单元格按物理单元格计）。action=read 读取表格文字；set_cells 从 row/col 起写入 values 二维数组，只改文字、保留格式；append_row 复制末行格式追加一行 values；delete_row 删除 row 行。非 read 原地修改，自动备份并返回 undo_token，需 L2 审批；read 无需审批。", false, TABLE_PARAMS) { a ->
            val action = a.str("action")
            val table = a.num("table", 1).toInt()
            if (action == "read") {
                val rows = DocxTables.read(source(a, write = false).readBytes(), table)
                val text = rows.joinToString("\n") { row -> row.joinToString("\t") { it.replace("\t", " ").replace("\n", "↵") } }
                ToolResult("rows=${rows.size} table=$table\n${text.take(MAX_CHARS)}${if (text.length > MAX_CHARS) "\n[已截断]" else ""}")
            } else {
                val file = source(a, write = true)
                val bytes = file.readBytes()
                val values = a["values"] as? JsonArray
                val result = when (action) {
                    "set_cells" -> DocxTables.setCells(bytes, table, a.num("row", 1).toInt(), a.num("col", 1).toInt(),
                        (values ?: error("缺少 values 二维数组")).map { row -> (row as? JsonArray ?: error("values 必须是二维数组")).map { it.jsonPrimitive.content } })
                    "append_row" -> DocxTables.appendRow(bytes, table, (values ?: error("缺少 values 数组")).map { it.jsonPrimitive.content })
                    "delete_row" -> DocxTables.deleteRow(bytes, table, a.num("row").toInt())
                    else -> error("action 须为 read、set_cells、append_row 或 delete_row")
                }
                ToolResult("已执行 $action（影响 ${result.cells} 个单元格）\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}", changes = result.changes)
            }
        },
        tool("pptx_read", "读取 PPTX 各幻灯片文字（按段落换行，用“--- 第 N 页 ---”分隔），每次最多 20000 字符，用 offset 分页；不修改文件。", true, READ_PARAMS) { a ->
            val text = PptxEditor.text(source(a, write = false, ext = "pptx").readBytes())
            val offset = a.num("offset").toInt().coerceAtLeast(0)
            val chunk = text.drop(offset).take(MAX_CHARS)
            val next = offset + chunk.length
            ToolResult("chars=${text.length} offset=$offset next_offset=$next eof=${next >= text.length}\n$chunk")
        },
        tool("pptx_replace", "在已有 PPTX 的所有幻灯片内把 find 替换为 replace（跨样式片段也能匹配，其余内容、版式与格式不变）；原地修改，自动备份并返回 undo_token。需 L2 审批。", false, REPLACE_PARAMS) { a ->
            val file = source(a, write = true, ext = "pptx")
            val find = a.str("find")
            require(find.isNotEmpty()) { "find 不能为空" }
            require("replace" in a) { "缺少 replace（要删除文字请传空字符串）" }
            val result = PptxEditor.replace(file.readBytes(), find, a.str("replace"))
            if (result.count == 0) ToolResult("未找到匹配内容，文件未修改。")
            else ToolResult("已替换 ${result.count} 处\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}", changes = result.changes)
        },
        tool("pptx_fill_template", "用 values 填充 path 指定的 PPTX 模板所有幻灯片中的 {{key}} 占位符（支持跨 run）。values 为 1..200 项键到文字的对象；destination 必须是不存在的 .pptx。模板不变，结果列出未填充占位符并返回 undo_token。按 L1 处理。", false, OFFICE_FILL_PARAMS) { a ->
            fillOfficeTemplate(a, "pptx") { bytes, values ->
                val result = PptxEditor.fillTemplate(bytes, values)
                TemplateOutput(result.bytes, result.count, result.remaining)
            }
        },
        tool("pptx_duplicate_slide", "复制 path 指定的 PPTX 中的第 slide 页（从 1 起），副本紧跟原页。copies 为 1..20（默认 1），复制后最多 300 页。保留版式等关系，不复制备注页关系。原地修改，自动备份并返回 undo_token，需 L2 审批。", false, DUPLICATE_PARAMS) { a ->
            val file = source(a, write = true, ext = "pptx")
            val result = PptxEditor.duplicateSlide(file.readBytes(), a.requiredInt("slide"), if ("copies" in a) a.requiredInt("copies") else 1)
            ToolResult("已复制 ${result.copies} 页，共 ${result.pages} 页\n路径 ${file.path}\nundo_token=${files.overwriteBytes(file.path, result.bytes)}")
        },
        tool("xlsx_fill_template", "用 values 填充 path 指定的 XLSX 模板中共享和内联字符串的 {{key}} 占位符。values 为 1..200 项键到文字的对象；destination 必须是不存在的 .xlsx。仅当整格恰为一个占位符且值为 1..15 位纯数字时写为数值，其余保持文本。共享字符串被多个单元格引用时，这些单元格使用相同填充值；不改公式、样式或合并区域。模板不变，列出未填充占位符并返回 undo_token。按 L1 处理。", false, OFFICE_FILL_PARAMS) { a ->
            fillOfficeTemplate(a, "xlsx") { bytes, values ->
                val result = XlsxEditor.fillTemplate(bytes, values)
                TemplateOutput(result.bytes, result.count, result.remaining)
            }
        },
    )

    private data class TemplateOutput(val bytes: ByteArray, val count: Int, val remaining: List<String>)

    private fun fillOfficeTemplate(
        a: JsonObject, ext: String, fill: (ByteArray, Map<String, String>) -> TemplateOutput,
    ): ToolResult {
        val template = source(a, write = false, ext = ext)
        val target = fs.mutable(a.requiredString("destination"))
        require(target.extension.equals(ext, true)) { "destination 必须是 .$ext" }
        require(!target.exists()) { "destination 已存在，不覆盖" }
        val input = a["values"] as? JsonObject ?: error("缺少 values 对象")
        require(input.size in 1..200) { "values 需要 1..200 项" }
        val values = input.mapValues { (key, value) ->
            require(key.isNotEmpty() && key.none { it == '{' || it == '}' } && DocxEditor.validXmlText(key)) { "values 的 key 不能为空或包含大括号、无效 XML 字符" }
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("values 的值必须是字符串")
            require(DocxEditor.validXmlText(text)) { "values 含不允许的 XML 字符" }
            text
        }
        val result = fill(template.readBytes(), values)
        target.parentFile?.mkdirs()
        val stream = try {
            Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        } catch (_: FileAlreadyExistsException) { error("destination 已存在，不覆盖") }
        val token = try {
            stream.use { it.write(result.bytes) }
            files.recordCreated(target.path)
        } catch (e: Exception) { target.delete(); throw e }
        return ToolResult("已生成 ${target.path}\n填充 ${result.count} 处\n未填充占位符：${result.remaining.joinToString().ifEmpty { "无" }}\nundo_token=$token")
    }

    private fun JsonObject.requiredInt(key: String): Int =
        (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("$key 必须是整数")

    private fun JsonObject.requiredString(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("$key 必须是字符串")

    private fun readImage(path: String): ByteArray {
        val file = fs.resolve(path)
        require(SafeFileSystem.contains(fs.workspace.canonicalFile, file) && file.isFile) { "image_path 必须是工作区内已有的图片文件" }
        val max = DocxEditor.MAX_IMAGE_BYTES
        require(file.length() <= max) { "图片超过 8MB" }
        return file.inputStream().use { input ->
            val out = ByteArrayOutputStream(file.length().coerceIn(0, max.toLong()).toInt())
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(out.size() + n <= max) { "图片超过 8MB" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun source(a: JsonObject, write: Boolean, ext: String = "docx"): File {
        val file = if (write) fs.mutable(a.str("path")) else fs.resolve(a.str("path"))
        require(file.isFile && file.extension.equals(ext, true)) { "仅支持已存在的 .$ext 文件：${file.path}" }
        require(file.length() <= MAX_BYTES) { "文件超过 32MB" }
        return file
    }

    private fun tool(name: String, description: String, read: Boolean, params: String, action: (JsonObject) -> ToolResult) =
        ToolDefinition(ToolSchema(name, description, params), read, false, ToolExecutor { raw ->
            synchronized(LOCK) { runCatching { action(json.parseToJsonElement(raw).jsonObject) }.getOrElse { ToolResult(it.message ?: "Office 操作失败", true) } }
        })

    companion object {
        private val LOCK = Any()
        const val MAX_CHARS = 20000
        const val MAX_BYTES = 32L * 1024 * 1024
        val NAMES = setOf("office_read", "office_replace", "office_fill_template", "office_table_edit", "office_insert", "office_review_read",
            "xlsx_read_range", "xlsx_write_range", "xlsx_append_rows", "xlsx_fill_template", "pptx_read", "pptx_replace", "pptx_fill_template", "pptx_duplicate_slide")
        private const val INSERT_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"action":{"type":"string","enum":["paragraph","image"]},"after_paragraph":{"type":"integer","minimum":1},"after_text":{"type":"string","minLength":1},"text":{"type":"string","minLength":1},"image_path":{"type":"string"},"width_cm":{"type":"number","exclusiveMinimum":0}},"required":["path","action"],"additionalProperties":false}"""
        private const val REVIEW_PARAMS = """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}"""
        private const val XLSX_APPEND_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"sheet":{"type":"string"},"values":{"type":"array","minItems":1,"items":{"type":"array","minItems":1,"items":{"type":"string"}}}},"required":["path","values"],"additionalProperties":false}"""
        private const val TABLE_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"action":{"type":"string","enum":["read","set_cells","append_row","delete_row"]},"table":{"type":"integer"},"row":{"type":"integer"},"col":{"type":"integer"},"values":{"type":"array","items":{"anyOf":[{"type":"string"},{"type":"array","items":{"type":"string"}}]}}},"required":["path","action"],"additionalProperties":false}"""
        private const val XLSX_READ_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"sheet":{"type":"string"},"range":{"type":"string"}},"required":["path","range"],"additionalProperties":false}"""
        private const val XLSX_WRITE_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"sheet":{"type":"string"},"start":{"type":"string"},"values":{"type":"array","items":{"type":"array","items":{"type":"string"}}}},"required":["path","start","values"],"additionalProperties":false}"""
        private const val READ_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"offset":{"type":"integer"}},"required":["path"],"additionalProperties":false}"""
        private const val REPLACE_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"find":{"type":"string"},"replace":{"type":"string"}},"required":["path","find","replace"],"additionalProperties":false}"""
        private const val DUPLICATE_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"slide":{"type":"integer","minimum":1},"copies":{"type":"integer","minimum":1,"maximum":20,"default":1}},"required":["path","slide"],"additionalProperties":false}"""
        private const val FILL_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"destination":{"type":"string"},"values":{"type":"object","additionalProperties":{"type":"string"}}},"required":["path","destination","values"],"additionalProperties":false}"""
        private const val OFFICE_FILL_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"destination":{"type":"string"},"values":{"type":"object","minProperties":1,"maxProperties":200,"additionalProperties":{"type":"string"}}},"required":["path","destination","values"],"additionalProperties":false}"""
    }
}
