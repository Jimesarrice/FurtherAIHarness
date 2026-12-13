package dev.aiharness.device

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

/** In-place PDF annotation and form filling. Every change keeps a backup and returns an undo_token; encrypted PDFs are refused. */
class PdfEditTools(context: Context, private val fs: SafeFileSystem, private val files: FileOperations) {
    init { PDFBoxResourceLoader.init(context.applicationContext) }

    val definitions: List<ToolDefinition> = listOf(
        tool("pdf_annotate", "在已有 PDF 的指定页添加批注：action=highlight 高亮 text 的匹配文字（occurrence 指定第几处，省略为该页全部，最多 50 处）；action=note 在 x,y（PDF 点，左下角为原点）添加文字批注 contents。原地修改，自动备份并返回 undo_token。需 L2 审批。", ANNOTATE) { annotate(it) },
        tool("pdf_form_fill", "读取或填写 PDF 的 AcroForm 表单：action=list 列出字段名、类型、当前值和可选项；action=fill 用 values（字段名到文字）填写，复选框传 true/false；flatten=true 时填完后压平为不可编辑内容。原地修改，自动备份并返回 undo_token；fill 需 L2 审批，list 无需审批。", FORM) { formFill(it) },
    )

    private fun tool(name: String, description: String, schema: String, action: (JsonObject) -> ToolResult) =
        ToolDefinition(ToolSchema(name, description, schema), false, false, ToolExecutor { raw ->
            synchronized(LOCK) { runCatching { action(Json.parseToJsonElement(raw).jsonObject) }.getOrElse { ToolResult(it.message ?: "PDF 编辑失败", true) } }
        })

    /** Loads the PDF at path, lets [change] modify it, then replaces the file with a backup. [change] must throw when nothing changed. */
    private fun edit(a: JsonObject, change: (PDDocument) -> String): ToolResult {
        val file = fs.mutable(a.s("path"))
        require(file.isFile && file.extension.equals("pdf", true)) { "仅支持已存在的 .pdf 文件：${file.path}" }
        require(file.length() in 1..MAX_BYTES) { "PDF 为空或超过 40MiB" }
        val out = ByteArrayOutputStream()
        val summary = PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            require(!doc.isEncrypted) { "不处理加密 PDF" }
            require(doc.numberOfPages in 1..MAX_PAGES) { "PDF 页数需在 1..$MAX_PAGES 之间" }
            val message = change(doc)
            doc.save(out)
            message
        }
        val token = files.overwriteBytes(file.path, out.toByteArray())
        return ToolResult("$summary\n路径 ${file.path}\nundo_token=$token", media = listOf(dev.aiharness.core.engine.ChatMedia(file.path, "application/pdf")))
    }

    // SECTION annotate: highlight and note
    private fun annotate(a: JsonObject): ToolResult = edit(a) { doc ->
        val number = a.optInt("page") ?: error("缺少 page（从 1 起）")
        require(number in 1..doc.numberOfPages) { "page 须在 1..${doc.numberOfPages}" }
        val page = doc.getPage(number - 1)
        when (a.s("action")) {
            "highlight" -> highlight(doc, page, number, a)
            "note" -> note(doc, page, number, a)
            else -> error("action 须为 highlight 或 note")
        }
    }

    private val author = "Further AI Harness"
    private val maxMatches = 50

    private fun JsonObject.optInt(key: String): Int? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    private fun JsonObject.optFloat(key: String): Float? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
    private fun JsonObject.optText(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Collects every glyph position of the selected page; owners[i] is the glyph behind haystack[i], or null for the inserted word gap. */
    private class Collector : PDFTextStripper() {
        val text = StringBuilder()
        val owners = ArrayList<TextPosition?>()
        override fun writeString(string: String, textPositions: List<TextPosition>) {
            textPositions.forEach { p ->
                text.append(p.unicode)
                repeat(p.unicode.length) { owners.add(p) }
            }
            text.append(' ')
            owners.add(null)
        }
    }

    private fun parseColor(name: String?): PDColor {
        val rgb = when (val v = name?.trim()?.lowercase().orEmpty()) {
            "", "yellow" -> floatArrayOf(1f, 1f, 0f)
            "green" -> floatArrayOf(0.4f, 1f, 0.4f)
            "pink" -> floatArrayOf(1f, 0.6f, 0.8f)
            "blue" -> floatArrayOf(0.5f, 0.8f, 1f)
            else -> {
                require(Regex("#[0-9a-f]{6}").matches(v)) { "color 须为 yellow、green、pink、blue 或 #RRGGBB" }
                FloatArray(3) { v.substring(1 + it * 2, 3 + it * 2).toInt(16) / 255f }
            }
        }
        return PDColor(rgb, PDDeviceRGB.INSTANCE)
    }

    private fun highlight(doc: PDDocument, page: PDPage, number: Int, a: JsonObject): String {
        val query = a.optText("text").orEmpty().trim().replace(Regex("\\s+"), " ")
        require(query.isNotEmpty() && query.length <= 200) { "highlight 需要 1..200 字符的 text" }
        require(page.rotation % 360 == 0) { "高亮暂不支持旋转页面；可改用 action=note" }
        val occurrence = a.optInt("occurrence")
        require(occurrence == null || occurrence >= 1) { "occurrence 从 1 起" }
        val color = parseColor(a.optText("color"))
        val collector = Collector().apply { setStartPage(number); setEndPage(number); setSortByPosition(true) }
        collector.getText(doc)
        val haystack = collector.text.toString()
        val starts = ArrayList<Int>()
        var from = 0
        while (starts.size <= maxMatches) {
            val index = haystack.indexOf(query, from, ignoreCase = true)
            if (index < 0) break
            starts.add(index)
            from = index + query.length
        }
        val chosen = if (occurrence != null) listOfNotNull(starts.getOrNull(occurrence - 1)) else starts
        require(chosen.isNotEmpty()) { "第 $number 页没有找到「$query」（扫描件没有文字层时无法按文字高亮）" }
        require(chosen.size <= maxMatches) { "匹配超过 $maxMatches 处，请用 occurrence 指定" }
        val box = page.getCropBox()
        val created = chosen.map { start ->
            val rects = ArrayList<FloatArray>()
            val positions = (start until start + query.length).mapNotNull { collector.owners.getOrNull(it) }.distinct()
            for (p in positions) {
                val size = (if (p.fontSizeInPt > 0f) p.fontSizeInPt else p.heightDir).coerceAtLeast(1f)
                val baseline = box.upperRightY - p.yDirAdj
                val left = box.lowerLeftX + p.xDirAdj
                val right = left + p.widthDirAdj
                val bottom = baseline - 0.2f * size
                val top = baseline + 0.8f * size
                val last = rects.lastOrNull()
                if (last != null && kotlin.math.abs(last[1] - bottom) < 0.5f * size) {
                    last[0] = minOf(last[0], left); last[1] = minOf(last[1], bottom)
                    last[2] = maxOf(last[2], right); last[3] = maxOf(last[3], top)
                } else rects.add(floatArrayOf(left, bottom, right, top))
            }
            require(rects.isNotEmpty()) { "无法定位匹配文字" }
            val quads = FloatArray(rects.size * 8)
            rects.forEachIndexed { i, r -> floatArrayOf(r[0], r[3], r[2], r[3], r[0], r[1], r[2], r[1]).copyInto(quads, i * 8) }
            val minX = rects.minOf { it[0] }
            val minY = rects.minOf { it[1] }
            val maxX = rects.maxOf { it[2] }
            val maxY = rects.maxOf { it[3] }
            PDAnnotationTextMarkup(PDAnnotationTextMarkup.SUB_TYPE_HIGHLIGHT).also { ann ->
                ann.setRectangle(PDRectangle(minX, minY, maxX - minX, maxY - minY))
                ann.setQuadPoints(quads)
                ann.setColor(color)
                ann.setPrinted(true)
                ann.setTitlePopup(author)
                ann.setCreationDate(java.util.Calendar.getInstance())
                a.optText("contents")?.takeIf { it.isNotBlank() }?.let { ann.setContents(it.take(2000)) }
                ann.constructAppearances(doc)
            }
        }
        val list = page.getAnnotations().toMutableList()
        list.addAll(created)
        page.setAnnotations(list)
        return "已在第 $number 页添加 ${created.size} 处高亮「$query」"
    }

    private fun note(doc: PDDocument, page: PDPage, number: Int, a: JsonObject): String {
        val contents = a.optText("contents").orEmpty().trim()
        require(contents.isNotEmpty() && contents.length <= 2000) { "note 需要 1..2000 字符的 contents" }
        val x = a.optFloat("x") ?: error("note 需要 x（PDF 点，左下角为原点）")
        val y = a.optFloat("y") ?: error("note 需要 y（PDF 点，左下角为原点）")
        val box = page.getMediaBox()
        require(x in box.lowerLeftX..(box.upperRightX - 20f) && y in box.lowerLeftY..(box.upperRightY - 20f)) {
            "x、y 须在页面内（页面 ${box.width} x ${box.height} 点，原点在左下角）"
        }
        val annotation = PDAnnotationText()
        annotation.setRectangle(PDRectangle(x, y, 20f, 20f))
        annotation.setContents(contents)
        annotation.setColor(parseColor(a.optText("color")))
        annotation.setPrinted(true)
        annotation.setTitlePopup(author)
        annotation.setCreationDate(java.util.Calendar.getInstance())
        annotation.constructAppearances(doc)
        val list = page.getAnnotations().toMutableList()
        list.add(annotation)
        page.setAnnotations(list)
        return "已在第 $number 页 ($x, $y) 添加文字批注"
    }

    // SECTION form: list, fill, flatten
    private fun formFill(a: JsonObject): ToolResult = when (a.s("action")) {
        "list" -> formList(a)
        "fill" -> edit(a) { doc -> fillForm(doc, a) }
        else -> error("action 须为 list 或 fill")
    }

    private val maxFields = 300

    private fun acroForm(doc: PDDocument): PDAcroForm {
        val form = doc.documentCatalog.acroForm ?: error("该 PDF 没有可填写的表单字段")
        require(!form.xfaIsDynamic()) { "不支持动态 XFA 表单" }
        return form
    }

    private fun fieldKind(field: PDField): String = when (field) {
        is PDCheckBox -> "checkbox"
        is PDRadioButton -> "radio"
        is PDPushButton -> "button"
        is PDComboBox -> "combo"
        is PDListBox -> "list"
        is PDTextField -> "text"
        is PDSignatureField -> "signature"
        else -> field.fieldType ?: "other"
    }

    private fun formList(a: JsonObject): ToolResult {
        val file = fs.resolve(a.s("path"))
        require(file.isFile && file.extension.equals("pdf", true)) { "仅支持已存在的 .pdf 文件：${file.path}" }
        require(file.length() in 1..MAX_BYTES) { "PDF 为空或超过 40MiB" }
        return PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            require(!doc.isEncrypted) { "不处理加密 PDF" }
            val form = doc.documentCatalog.acroForm ?: return@use ToolResult("该 PDF 没有表单字段。")
            require(!form.xfaIsDynamic()) { "不支持动态 XFA 表单" }
            val fields = form.fieldTree.filter { it !is PDNonTerminalField }
            val lines = fields.take(maxFields).map { f ->
                val extra = when (f) {
                    is PDCheckBox -> "勾选值=${f.onValue}"
                    is PDRadioButton -> "可选=${f.onValues.joinToString("|")}"
                    is PDChoice -> "可选=${f.options.joinToString("|")}"
                    is PDTextField -> if (f.maxLen > 0) "最大长度=${f.maxLen}" else ""
                    else -> ""
                }
                listOf(f.fullyQualifiedName, fieldKind(f), f.valueAsString.take(200), extra, if (f.isReadOnly) "只读" else "").joinToString(" | ")
            }
            val head = "fields=${fields.size}${if (fields.size > maxFields) "（仅列出前 $maxFields 个）" else ""}  列：名称 | 类型 | 当前值 | 可选项 | 只读"
            ToolResult((head + "\n" + lines.joinToString("\n")).take(20000))
        }
    }

    private fun fillForm(doc: PDDocument, a: JsonObject): String {
        val form = acroForm(doc)
        val values = a["values"] as? JsonObject ?: error("fill 需要 values 对象（字段名到文字，复选框传 true/false）")
        require(values.size in 1..maxFields) { "values 需要 1..$maxFields 项" }
        val problems = ArrayList<String>()
        for ((name, raw) in values) {
            val field = form.getField(name)
            val primitive = raw as? JsonPrimitive
            when {
                field == null || field is PDNonTerminalField -> problems.add("$name：字段不存在或不是可填字段（先用 action=list 查看）")
                primitive == null -> problems.add("$name：值须是字符串或布尔")
                field.isReadOnly -> problems.add("$name：只读字段")
                else -> try {
                    setField(field, primitive)
                } catch (e: Exception) {
                    problems.add("$name：${e.message}")
                }
            }
        }
        require(problems.isEmpty()) { "未修改文件，${problems.size} 个字段有问题：\n" + problems.joinToString("\n") }
        val flatten = (a["flatten"] as? JsonPrimitive)?.booleanOrNull == true
        if (flatten) {
            try {
                form.flatten(form.fields, true)
            } catch (e: java.io.IOException) {
                error("压平失败，文件未修改：${e.message}")
            }
        }
        return "已填写 ${values.size} 个字段" + if (flatten) "，并压平为不可编辑内容" else ""
    }

    private fun setField(field: PDField, value: JsonPrimitive) {
        when (field) {
            is PDCheckBox -> {
                val on = value.booleanOrNull ?: error("复选框须传 true 或 false")
                if (on) field.check() else field.unCheck()
            }
            is PDRadioButton -> {
                require(value.isString && value.content in field.onValues) { "单选项须是 ${field.onValues.joinToString("、")} 之一" }
                field.setValue(value.content)
            }
            is PDChoice -> {
                val text = value.content
                require(text in field.options || text in field.optionsExportValues) { "可选值：${field.options.joinToString("、")}" }
                field.setValue(text)
            }
            is PDTextField -> {
                val text = value.content
                require(field.maxLen < 0 || text.length <= field.maxLen) { "超过最大长度 ${field.maxLen}" }
                field.setValue(text)
            }
            else -> error("不支持填写 ${fieldKind(field)} 字段")
        }
    }

    companion object {
        private val LOCK = Any()
        const val MAX_BYTES = 40L * 1024 * 1024
        const val MAX_PAGES = 200
        val NAMES = setOf("pdf_annotate", "pdf_form_fill")
        private const val ANNOTATE = """{"type":"object","properties":{"path":{"type":"string"},"action":{"type":"string","enum":["highlight","note"]},"page":{"type":"integer"},"text":{"type":"string"},"occurrence":{"type":"integer"},"color":{"type":"string"},"contents":{"type":"string"},"x":{"type":"number"},"y":{"type":"number"}},"required":["path","action","page"],"additionalProperties":false}"""
        private const val FORM = """{"type":"object","properties":{"path":{"type":"string"},"action":{"type":"string","enum":["list","fill"]},"values":{"type":"object","additionalProperties":{"anyOf":[{"type":"string"},{"type":"boolean"}]}},"flatten":{"type":"boolean"}},"required":["path","action"],"additionalProperties":false}"""
    }
}
