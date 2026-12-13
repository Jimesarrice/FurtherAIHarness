package dev.aiharness.agent

import dev.aiharness.core.session.ChangePreview

/** Word table read/edit on raw XML. Only cell text changes; cell properties, run properties and every other part keep their bytes. */
object DocxTables {
    class Edited(val bytes: ByteArray, val cells: Int, val changes: ChangePreview)

    private const val PART = "word/document.xml"
    private const val MAX_CELLS = 2000
    private val TOKEN = Regex("""<w:t(?:\s[^>]*)?>([^<]*)</w:t>|<w:br\b[^>]*/>|<w:tab\b[^>]*/>""")
    private val TC_OPEN = Regex("""^<w:tc(?=[\s/>])[^>]*>""")
    private val TCPR = Regex("""<w:tcPr(?=[\s/>])[^>]*?(?:/>|>.*?</w:tcPr>)""", RegexOption.DOT_MATCHES_ALL)
    private val FIRST_P = Regex("""<w:p(?=[\s/>])[^>]*?(?:/>|>.*?</w:p>)""", RegexOption.DOT_MATCHES_ALL)
    private val HEADER_FLAG = Regex("""<w:tblHeader\b[^>]*/>""")

    private class Doc(val pkg: OoxmlPackage, val xml: String)

    private fun load(docx: ByteArray): Doc {
        val pkg = OoxmlPackage.read(docx)
        return Doc(pkg, pkg.text(PART) ?: throw IllegalArgumentException("不是 DOCX：缺少 word/document.xml"))
    }

    private fun Doc.table(index: Int): IntRange {
        val all = elements(xml, "w:tbl", 0, xml.length)
        require(all.isNotEmpty()) { "文档没有表格" }
        require(index in 1..all.size) { "table 超出范围：文档共 ${all.size} 个表格" }
        return all[index - 1]
    }

    private fun Doc.finish(newXml: String, cells: Int, changes: ChangePreview.Builder): Edited {
        pkg.put(PART, newXml)
        return Edited(pkg.toBytes(), cells, changes.build())
    }

    /** Number of top-level tables; tables nested in cells are not counted. */
    fun count(docx: ByteArray): Int = load(docx).let { elements(it.xml, "w:tbl", 0, it.xml.length).size }

    /** Cell texts of table [table] (1-based). Merged cells count as one physical cell. */
    fun read(docx: ByteArray, table: Int): List<List<String>> {
        val d = load(docx)
        val t = d.table(table)
        return elements(d.xml, "w:tr", t.first, t.last + 1).map { r ->
            elements(d.xml, "w:tc", r.first, r.last + 1).map { c -> cellText(d.xml.substring(c.first, c.last + 1)) }
        }
    }

    /** Writes [values] with the top-left cell at [row],[col] (1-based). Keeps the first paragraph and run formatting of each cell. */
    fun setCells(docx: ByteArray, table: Int, row: Int, col: Int, values: List<List<String>>): Edited {
        val total = values.sumOf { it.size }
        require(total in 1..MAX_CELLS) { "写入需要 1..$MAX_CELLS 个单元格" }
        val d = load(docx)
        val t = d.table(table)
        val rows = elements(d.xml, "w:tr", t.first, t.last + 1)
        require(row >= 1 && row + values.size - 1 <= rows.size) { "row 超出范围：表格共 ${rows.size} 行" }
        val changes = ChangePreview.Builder()
        val edits = ArrayList<Pair<IntRange, String>>()
        values.forEachIndexed { dr, line ->
            val cells = elements(d.xml, "w:tc", rows[row - 1 + dr].first, rows[row - 1 + dr].last + 1)
            require(col >= 1 && col + line.size - 1 <= cells.size) { "第 ${row + dr} 行只有 ${cells.size} 个单元格" }
            line.forEachIndexed { dc, text ->
                val r = cells[col - 1 + dc]
                val original = d.xml.substring(r.first, r.last + 1)
                val edited = setCellXml(original, text)
                edits += r to edited
                val before = cellText(original)
                val after = cellText(edited)
                if (before != after) changes.add("表$table R${row + dr}C${col + dc}", before, after)
            }
        }
        val out = edits.sortedByDescending { it.first.first }.fold(d.xml) { acc, (range, replacement) -> acc.replaceRange(range.first, range.last + 1, replacement) }
        return d.finish(out, total, changes)
    }

    /** Appends a copy of the last row (header flag dropped) filled with [values]; missing trailing cells are emptied. */
    fun appendRow(docx: ByteArray, table: Int, values: List<String>): Edited {
        require(values.isNotEmpty() && values.size <= MAX_CELLS) { "values 需要至少一项" }
        val d = load(docx)
        val t = d.table(table)
        val rows = elements(d.xml, "w:tr", t.first, t.last + 1)
        require(rows.isNotEmpty()) { "表格没有行可复制" }
        val last = rows.last()
        val rowXml = d.xml.substring(last.first, last.last + 1)
        val cells = elements(rowXml, "w:tc", 0, rowXml.length)
        require(values.size <= cells.size) { "values 多于表格列数（${cells.size}）" }
        val cloned = cells.withIndex().sortedByDescending { it.value.first }.fold(rowXml) { acc, (i, r) ->
            acc.replaceRange(r.first, r.last + 1, setCellXml(rowXml.substring(r.first, r.last + 1), values.getOrElse(i) { "" }))
        }.replace(HEADER_FLAG, "")
        val changes = ChangePreview.Builder()
        rowPreview(cloned)?.let { changes.add("表$table R${rows.size + 1}", "", it) }
        return d.finish(d.xml.substring(0, last.last + 1) + cloned + d.xml.substring(last.last + 1), values.size, changes)
    }

    fun deleteRow(docx: ByteArray, table: Int, row: Int): Edited {
        val d = load(docx)
        val t = d.table(table)
        val rows = elements(d.xml, "w:tr", t.first, t.last + 1)
        require(rows.size > 1) { "表格只剩一行，不能删除" }
        require(row in 1..rows.size) { "row 超出范围：表格共 ${rows.size} 行" }
        val r = rows[row - 1]
        val changes = ChangePreview.Builder()
        rowPreview(d.xml.substring(r.first, r.last + 1))?.let { changes.add("表$table R$row", it, "") }
        return d.finish(d.xml.removeRange(r.first, r.last + 1), 0, changes)
    }

    private fun rowPreview(xml: String): String? {
        if (xml.contains("<w:tbl")) return null // Do not present nested table text as an ordinary row.
        val values = elements(xml, "w:tc", 0, xml.length).map { cellText(xml.substring(it.first, it.last + 1)) }
        return if (values.all { it.isEmpty() }) "（空行）" else values.joinToString("\t")
    }

    private fun cellText(cell: String): String =
        DocxEditor.PARAGRAPH.findAll(cell).joinToString("\n") { p ->
            TOKEN.findAll(p.value).joinToString("") { m ->
                when {
                    m.value.startsWith("<w:br") -> "\n"
                    m.value.startsWith("<w:tab") -> "\t"
                    else -> DocxEditor.unescape(m.groupValues[1])
                }
            }
        }

    private fun textXml(text: String): String =
        "<w:t xml:space=\"preserve\">" + text.split("\n").joinToString("</w:t><w:br/><w:t xml:space=\"preserve\">") { DocxEditor.escape(it) } + "</w:t>"

    private fun newParagraph(p: String?, text: String): String {
        val t = textXml(text)
        if (p == null) return "<w:p><w:r>$t</w:r></w:p>"
        if (p.endsWith("/>")) return p.dropLast(2) + "><w:r>$t</w:r></w:p>"
        val runs = DocxEditor.RUN.findAll(p).toList()
        if (runs.isEmpty()) return p.removeSuffix("</w:p>") + "<w:r>$t</w:r></w:p>"
        val sb = StringBuilder()
        var last = 0
        runs.forEachIndexed { i, m ->
            sb.append(p, last, m.range.first)
            sb.append(if (i == 0) t else "<w:t></w:t>")
            last = m.range.last + 1
        }
        sb.append(p, last, p.length)
        return sb.toString()
    }

    private fun setCellXml(cell: String, rawText: String): String {
        require(!cell.contains("<w:tbl")) { "单元格含嵌套表格，不支持编辑" }
        val text = rawText.replace("\r\n", "\n")
        require(text.none { it < ' ' && it != '\n' }) { "文本含不允许的控制字符" }
        val open = TC_OPEN.find(cell) ?: throw IllegalArgumentException("单元格结构异常")
        if (open.value.endsWith("/>")) return "<w:tc>" + newParagraph(null, text) + "</w:tc>"
        val inner = cell.substring(open.range.last + 1)
        val tcPr = TCPR.find(inner)?.value.orEmpty()
        return open.value + tcPr + newParagraph(FIRST_P.find(inner)?.value, text) + "</w:tc>"
    }

    /** Outermost balanced elements named [tag] inside [from, to); same-name nesting is depth-counted. */
    private fun elements(xml: String, tag: String, from: Int, to: Int): List<IntRange> {
        val t = Regex.escape(tag)
        val marks = Regex("""<$t(?=[\s/>])[^>]*>|</$t>""")
        val out = ArrayList<IntRange>()
        var depth = 0
        var start = 0
        for (m in marks.findAll(xml, from)) {
            if (m.range.first >= to) break
            if (m.value.startsWith("</")) {
                if (depth > 0 && --depth == 0) out += start..m.range.last
            } else if (m.value.endsWith("/>")) {
                if (depth == 0) out += m.range
            } else {
                if (depth == 0) start = m.range.first
                depth++
            }
        }
        return out
    }
}
