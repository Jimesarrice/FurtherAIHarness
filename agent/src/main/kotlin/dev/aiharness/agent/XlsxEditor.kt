package dev.aiharness.agent

import dev.aiharness.core.session.ChangePreview
import java.util.TreeMap

/**
 * XLSX cell range read/write on raw XML. Only the target worksheet is re-serialised from its cells; every other
 * part keeps its bytes. Written text uses inline strings, so sharedStrings.xml stays untouched.
 */
object XlsxEditor {
    class Written(val bytes: ByteArray, val cells: Int, val changes: ChangePreview)
    class Filled(val bytes: ByteArray, val count: Int, val remaining: List<String>)

    private val FILL_PLACEHOLDER = Regex("""\{\{([^{}]+)\}\}""")
    private val INLINE = Regex("""<is(?=\s|/?>)[^>]*?(?:/>|>.*?</is\s*>)""", RegexOption.DOT_MATCHES_ALL)
    private val FILL_SHEET = Regex("""xl/worksheets/[^/]+\.xml""")
    private val FILL_RUN = Regex("""<rPh\b[^>]*?(?:/>|>.*?</rPh\s*>)|<t(\s[^>]*?)?>([^<]*)</t\s*>""", RegexOption.DOT_MATCHES_ALL)
    private val STRING_TYPE = Regex("""\s+t\s*=\s*(['"])(s|inlineStr)\1""")
    private val DIGITS = Regex("""[0-9]{1,15}""")
    private val SHARED_COUNT = Regex("""<sst\b[^>]*?\scount\s*=\s*(['"])([0-9]+)\1""")

    /** Fills shared and inline strings without reserializing the sheet or its formula cells. */
    fun fillTemplate(xlsx: ByteArray, values: Map<String, String>): Filled {
        val pkg = OoxmlPackage.read(xlsx)
        require(pkg.text("xl/workbook.xml") != null) { "不是 XLSX：缺少 xl/workbook.xml" }
        val sharedPath = "xl/sharedStrings.xml"
        val sharedXml = pkg.text(sharedPath)
        val remaining = linkedSetOf<String>()
        var total = 0
        val sharedNumbers = mutableListOf<String?>()
        val updatedShared = sharedXml?.let { xml ->
            SI.replace(xml) { item ->
                val fill = fillString(item.value, values, remaining)
                sharedNumbers.add(fill.number)
                total += fill.count
                fill.xml
            }
        }
        var convertedSharedRefs = 0
        for (path in pkg.names().filter { FILL_SHEET.matches(it) }) {
            val xml = checkNotNull(pkg.text(path))
            val start = SHEET_DATA.find(xml)?.takeIf { it.groupValues[1] == ">" }?.range?.last?.plus(1) ?: continue
            val end = xml.indexOf("</sheetData>", start)
            require(end >= 0) { "sheetData 未闭合" }
            val data = xml.substring(start, end)
            val updated = CELL.replace(data) { cell ->
                val attrs = cell.groupValues[1]
                val inner = cell.groupValues[2]
                if (F.find(inner) != null) return@replace cell.value
                when (STRING_TYPE.find(attrs)?.groupValues?.get(2)) {
                    "s" -> {
                        val value = V.find(inner) ?: return@replace cell.value
                        val index = value.groupValues[1].trim().toIntOrNull() ?: return@replace cell.value
                        val number = sharedNumbers.getOrNull(index) ?: return@replace cell.value
                        convertedSharedRefs++
                        "<c${STRING_TYPE.replaceFirst(attrs, "")}>${inner.replaceRange(value.range, "<v>$number</v>")}</c>"
                    }
                    "inlineStr" -> {
                        val item = INLINE.find(inner) ?: return@replace cell.value
                        val fill = fillString(item.value, values, remaining)
                        total += fill.count
                        if (fill.count == 0) cell.value
                        else if (fill.number != null) {
                            "<c${STRING_TYPE.replaceFirst(attrs, "")}>${inner.replaceRange(item.range, "<v>${fill.number}</v>")}</c>"
                        } else "<c$attrs>${inner.replaceRange(item.range, fill.xml)}</c>"
                    }
                    else -> cell.value
                }
            }
            if (updated != data) pkg.put(path, xml.replaceRange(start, end, updated))
        }
        if (updatedShared != null && updatedShared != sharedXml) {
            val countAttr = SHARED_COUNT.find(updatedShared)?.groups?.get(2)
            val count = countAttr?.value?.toLongOrNull()
            val next = if (convertedSharedRefs > 0 && countAttr != null && count != null && count >= convertedSharedRefs) {
                updatedShared.replaceRange(countAttr.range, (count - convertedSharedRefs).toString())
            } else updatedShared
            pkg.put(sharedPath, next)
        }
        return Filled(if (total > 0) pkg.toBytes() else xlsx, total, remaining.toList())
    }

    private data class StringFill(val xml: String, val count: Int, val number: String? = null)

    private fun fillString(xml: String, values: Map<String, String>, remaining: MutableSet<String>): StringFill {
        // Phonetic annotation runs are not part of the cell's displayed text.
        val runs = FILL_RUN.findAll(xml).filter { it.groups[2] != null }.toList()
        val text = runs.map { DocxEditor.unescape(it.groupValues[2]) }
        val joined = text.joinToString("")
        val matches = FILL_PLACEHOLDER.findAll(joined).toList()
        val hits = matches.mapNotNull { match -> values[match.groupValues[1]]?.let { match.range to it } }
        if (hits.isEmpty()) {
            matches.forEach { remaining += it.value }
            return StringFill(xml, 0)
        }
        val number = hits.singleOrNull()?.takeIf { (range, value) -> range.first == 0 && range.last + 1 == joined.length && DIGITS.matches(value) }?.second
        val next = StringBuilder()
        val resultText = StringBuilder()
        var last = 0
        var offset = 0
        var hitIndex = 0
        var coveredUntil = 0
        for ((index, run) in runs.withIndex()) {
            val original = text[index]
            val end = offset + original.length
            val rebuilt = buildString {
                var cursor = maxOf(offset, coveredUntil)
                while (hitIndex < hits.size && hits[hitIndex].first.first < end) {
                    val (range, value) = hits[hitIndex++]
                    append(original, cursor - offset, range.first - offset)
                    append(value)
                    coveredUntil = range.last + 1
                    cursor = coveredUntil
                }
                if (cursor < end) append(original, cursor - offset, original.length)
            }
            resultText.append(rebuilt)
            next.append(xml, last, run.range.first)
            if (rebuilt == original) next.append(run.value)
            else {
                var attrs = run.groupValues[1]
                if (rebuilt != rebuilt.trim() && !attrs.contains("xml:space")) attrs += " xml:space=\"preserve\""
                next.append("<t$attrs>").append(DocxEditor.escape(rebuilt)).append("</t>")
            }
            last = run.range.last + 1
            offset = end
        }
        FILL_PLACEHOLDER.findAll(resultText).forEach { remaining += it.value }
        return StringFill(next.append(xml, last, xml.length).toString(), hits.size, number)
    }

    const val MAX_CELLS = 10_000
    private const val MAX_COL = 16384
    private const val MAX_ROW = 1048576
    private val SHEET_TAG = Regex("""<sheet\b[^>]*>""")
    private val REL_TAG = Regex("""<Relationship\b[^>]*>""")
    private val SHEET_DATA = Regex("""<sheetData\b[^>]*?(/>|>)""")
    private val ROW = Regex("""<row\b([^>]*?)(?:/>|>(.*?)</row>)""", RegexOption.DOT_MATCHES_ALL)
    private val CELL = Regex("""<c\b([^>]*?)(?:/>|>(.*?)</c>)""", RegexOption.DOT_MATCHES_ALL)
    private val SI = Regex("""<si\b[^>]*?(?:/>|>(.*?)</si>)""", RegexOption.DOT_MATCHES_ALL)
    private val T = Regex("""<t\b[^>]*>([^<]*)</t>""")
    private val V = Regex("""<v\b[^>]*>([^<]*)</v>""")
    private val F = Regex("""<f\b[^>]*?(?:/>|>([^<]*)</f>)""")
    private val REF = Regex("""([A-Z]{1,3})([0-9]{1,7})""")
    private val NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?""")
    private val DIMENSION = Regex("""<dimension\b[^>]*/>""")
    private val SPANS = Regex("""\s+spans=(["'])(.*?)\1""")

    private class Row(var attrs: String, val cells: TreeMap<Int, String> = TreeMap())
    private class Sheet(val before: String, val rows: TreeMap<Int, Row>, val after: String)

    fun sheetNames(xlsx: ByteArray): List<String> =
        OoxmlPackage.read(xlsx).text("xl/workbook.xml").orEmpty().let { wb ->
            SHEET_TAG.findAll(wb).map { DocxEditor.unescape(attr(it.value, "name").orEmpty()) }.toList()
        }

    fun read(xlsx: ByteArray, sheet: String?, range: String): List<List<String>> {
        val ends = range.trim().split(":")
        require(ends.size in 1..2) { "range 格式如 A1:C5 或 B2" }
        val (ca, ra) = parseRef(ends.first())
        val (cb, rb) = parseRef(ends.last())
        val c1 = minOf(ca, cb); val c2 = maxOf(ca, cb); val r1 = minOf(ra, rb); val r2 = maxOf(ra, rb)
        require((c2 - c1 + 1).toLong() * (r2 - r1 + 1) <= MAX_CELLS) { "区域最多 $MAX_CELLS 个单元格，请分块读取" }
        val pkg = OoxmlPackage.read(xlsx)
        val rows = parseSheet(pkg.text(worksheet(pkg, sheet).path)!!).rows
        val shared = sharedStrings(pkg)
        return (r1..r2).map { r ->
            (c1..c2).map { c ->
                rows[r]?.cells?.get(c)?.let { raw -> CELL.find(raw)!!.let { value(it.groupValues[1], it.groupValues[2], shared) } }.orEmpty()
            }
        }
    }

    /** Writes [values] with the top-left cell at [start]. Numbers become numeric cells, "=..." becomes a formula, everything else inline text. */
    fun write(xlsx: ByteArray, sheet: String?, start: String, values: List<List<String>>): Written {
        val (c0, r0) = parseRef(start)
        return writeCells(xlsx, sheet, values) { _ -> c0 to r0 }
    }

    /** Appends from column A after the last row containing cells (including explicit blank cells). */
    fun appendRows(xlsx: ByteArray, sheet: String?, values: List<List<String>>): Written {
        require(values.all { it.isNotEmpty() }) { "values 中的每一行至少需要一个单元格" }
        return writeCells(xlsx, sheet, values, append = true) { s ->
            1 to ((s.rows.descendingMap().entries.firstOrNull { it.value.cells.isNotEmpty() }?.key ?: 0) + 1)
        }
    }

    private fun writeCells(
        xlsx: ByteArray,
        sheet: String?,
        values: List<List<String>>,
        append: Boolean = false,
        start: (Sheet) -> Pair<Int, Int>,
    ): Written {
        val total = values.sumOf { it.size.toLong() }
        require(total in 1L..MAX_CELLS.toLong()) { "写入需要 1..$MAX_CELLS 个单元格" }
        require(values.all { line -> line.all(DocxEditor::validXmlText) }) { "文本含不允许的 XML 字符" }
        val pkg = OoxmlPackage.read(xlsx)
        val (name, path) = worksheet(pkg, sheet)
        val parsed = parseSheet(pkg.text(path)!!)
        val (c0, r0) = start(parsed)
        require(c0.toLong() + values.maxOf { it.size } - 1 <= MAX_COL && r0 in 1..MAX_ROW &&
            r0.toLong() + values.size - 1 <= MAX_ROW) { "写入区域超出工作表范围" }
        val template = if (append) parsed.rows[r0 - 1]?.cells.orEmpty() else null
        val changes = ChangePreview.Builder()
        val shared by lazy { sharedStrings(pkg, preview = true) }
        values.forEachIndexed { dr, line ->
            line.forEachIndexed { dc, text ->
                val r = r0 + dr
                val c = c0 + dc
                val row = parsed.rows.getOrPut(r) { Row(" r=\"$r\"") }
                row.attrs = SPANS.replace(row.attrs, "")
                val style = (template ?: row.cells)[c]?.let { attr(CELL.find(it)!!.groupValues[1], "s") }
                val ref = "${colName(c)}$r"
                val original = row.cells[c]
                if (name.isNotEmpty()) {
                    val before = if (original == null) "" else previewValue(original) { shared }
                    if (before != null && before != text) changes.add("$name!$ref", before, text)
                }
                row.cells[c] = cellXml(ref, style, text)
            }
        }
        pkg.put(path, render(parsed))
        dropCalcChain(pkg)
        return Written(pkg.toBytes(), total.toInt(), changes.build())
    }

    private fun cellXml(ref: String, style: String?, text: String): String {
        val s = style?.let { " s=\"$it\"" }.orEmpty()
        return when {
            text.isEmpty() -> "<c r=\"$ref\"$s/>"
            text.length > 1 && text.startsWith("=") -> "<c r=\"$ref\"$s><f>${DocxEditor.escape(text.drop(1))}</f></c>"
            NUMBER.matches(text) && text.count { it.isDigit() } <= 15 -> "<c r=\"$ref\"$s><v>$text</v></c>"
            else -> "<c r=\"$ref\"$s t=\"inlineStr\"><is><t xml:space=\"preserve\">${DocxEditor.escape(text)}</t></is></c>"
        }
    }

    private fun value(attrs: String, inner: String, shared: List<String>): String {
        // Only the anchor of a shared formula carries its text; followers may have a cached value.
        F.find(inner)?.groups?.get(1)?.value?.takeIf { it.isNotEmpty() }?.let {
            return "=" + DocxEditor.unescape(it)
        }
        return when (attr(attrs, "t")) {
            "s" -> shared.getOrNull(V.find(inner)?.groupValues?.get(1)?.trim()?.toIntOrNull() ?: -1).orEmpty()
            "inlineStr" -> T.findAll(inner).joinToString("") { DocxEditor.unescape(it.groupValues[1]) }
            else -> V.find(inner)?.let { DocxEditor.unescape(it.groupValues[1]) }.orEmpty()
        }
    }

    private fun previewValue(raw: String, shared: () -> List<String>): String? {
        val cell = CELL.matchEntire(raw) ?: return null
        val attrs = cell.groupValues[1]
        val inner = cell.groupValues[2]
        val formula = F.find(inner)
        // A shared formula follower has no formula text. Its cache is not a reliable substitute.
        if (formula != null) return formula.groups[1]?.value?.takeIf { it.isNotEmpty() }?.let { "=" + DocxEditor.unescape(it) }
        return when (attr(attrs, "t")) {
            "s" -> V.find(inner)?.groupValues?.get(1)?.trim()?.toIntOrNull()?.let { shared().getOrNull(it) }
            "inlineStr" -> INLINE.find(inner)?.value?.let(::inlinePreview)
            null, "n", "b", "e", "d", "str" -> value(attrs, inner, emptyList())
            else -> null
        }
    }

    private fun inlinePreview(xml: String): String = FILL_RUN.findAll(xml).joinToString("") {
        DocxEditor.unescape(it.groupValues[2])
    }

    private fun sharedStrings(pkg: OoxmlPackage, preview: Boolean = false): List<String> =
        pkg.text("xl/sharedStrings.xml")?.let { xml ->
            SI.findAll(xml).map { m ->
                if (preview) inlinePreview(m.groupValues[1])
                else T.findAll(m.groupValues[1]).joinToString("") { DocxEditor.unescape(it.groupValues[1]) }
            }.toList()
        }.orEmpty()

    private data class Worksheet(val name: String, val path: String)

    private fun worksheet(pkg: OoxmlPackage, sheet: String?): Worksheet {
        val workbook = pkg.text("xl/workbook.xml") ?: throw IllegalArgumentException("不是 XLSX：缺少 xl/workbook.xml")
        val tags = SHEET_TAG.findAll(workbook).map { it.value }.toList()
        val names = tags.map { DocxEditor.unescape(attr(it, "name").orEmpty()) }
        val index = if (sheet.isNullOrEmpty()) 0 else names.indexOf(sheet)
        require(index in tags.indices) { "找不到工作表：${sheet ?: "(第一个)"}；可用：${names.joinToString()}" }
        val id = requireNotNull(attr(tags[index], "r:id")) { "工作表缺少 r:id" }
        val rels = pkg.text("xl/_rels/workbook.xml.rels") ?: throw IllegalArgumentException("XLSX 缺少 workbook.xml.rels")
        val target = REL_TAG.findAll(rels).map { it.value }.firstOrNull { attr(it, "Id") == id }?.let { attr(it, "Target") }
        requireNotNull(target) { "找不到工作表部件：$id" }
        val path = if (target.startsWith("/")) target.drop(1) else "xl/$target"
        require(path in pkg.names()) { "工作表部件不存在：$path" }
        return Worksheet(names[index], path)
    }

    private fun parseSheet(xml: String): Sheet {
        val open = SHEET_DATA.find(xml) ?: throw IllegalArgumentException("工作表缺少 sheetData")
        val rows = TreeMap<Int, Row>()
        val before = xml.substring(0, open.range.first)
        if (open.groupValues[1] == "/>") return Sheet(before, rows, xml.substring(open.range.last + 1))
        val end = xml.indexOf("</sheetData>", open.range.last)
        require(end >= 0) { "sheetData 未闭合" }
        var lastRow = 0
        for (m in ROW.findAll(xml.substring(open.range.last + 1, end))) {
            var attrs = m.groupValues[1]
            val n = attr(attrs, "r")?.toIntOrNull() ?: (lastRow + 1)
            if (attr(attrs, "r") == null) attrs = " r=\"$n\"$attrs"
            lastRow = n
            val row = rows.getOrPut(n) { Row(attrs) }
            var lastCol = 0
            for (c in CELL.findAll(m.groupValues[2])) {
                val ref = attr(c.groupValues[1], "r")?.let { REF.matchEntire(it) }
                val col = ref?.let { colIndex(it.groupValues[1]) } ?: (lastCol + 1)
                lastCol = col
                row.cells[col] = c.value
            }
        }
        return Sheet(before, rows, xml.substring(end + "</sheetData>".length))
    }

    private fun render(s: Sheet): String {
        val body = if (s.rows.isEmpty()) "<sheetData/>" else buildString {
            append("<sheetData>")
            for (row in s.rows.values) {
                if (row.cells.isEmpty()) append("<row").append(row.attrs).append("/>")
                else append("<row").append(row.attrs).append('>').append(row.cells.values.joinToString("")).append("</row>")
            }
            append("</sheetData>")
        }
        val filled = s.rows.filter { it.value.cells.isNotEmpty() }
        var before = s.before
        if (filled.isNotEmpty()) {
            val cols = filled.values.flatMap { it.cells.keys }
            val first = "${colName(cols.min())}${filled.keys.min()}"
            val last = "${colName(cols.max())}${filled.keys.max()}"
            before = DIMENSION.replace(before, "<dimension ref=\"${if (first == last) first else "$first:$last"}\"/>")
        }
        return before + body + s.after
    }

    /** A stale calcChain makes Excel and WPS show a repair prompt after formula cells change. */
    private fun dropCalcChain(pkg: OoxmlPackage) {
        if ("xl/calcChain.xml" !in pkg.names()) return
        pkg.remove("xl/calcChain.xml")
        pkg.text(OoxmlPackage.CONTENT_TYPES)?.let { pkg.put(OoxmlPackage.CONTENT_TYPES, it.replace(Regex("""<Override\b[^>]*calcChain[^>]*/>"""), "")) }
        pkg.text("xl/_rels/workbook.xml.rels")?.let { pkg.put("xl/_rels/workbook.xml.rels", it.replace(Regex("""<Relationship\b[^>]*calcChain[^>]*/>"""), "")) }
    }

    private fun attr(tag: String, name: String): String? =
        Regex("""(?<![\w:])${Regex.escape(name)}=(["'])(.*?)\1""").find(tag)?.groupValues?.get(2)

    private fun parseRef(ref: String): Pair<Int, Int> {
        val m = REF.matchEntire(ref.trim().uppercase()) ?: throw IllegalArgumentException("无效单元格：$ref")
        val col = colIndex(m.groupValues[1])
        val row = m.groupValues[2].toInt()
        require(col in 1..MAX_COL && row in 1..MAX_ROW) { "单元格超出范围：$ref" }
        return col to row
    }

    private fun colIndex(letters: String): Int = letters.fold(0) { acc, ch -> acc * 26 + (ch - 'A' + 1) }

    private fun colName(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n > 0) {
            n--
            sb.append('A' + n % 26)
            n /= 26
        }
        return sb.reverse().toString()
    }
}
