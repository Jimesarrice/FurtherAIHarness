package dev.aiharness.feature.workspace

import java.nio.file.Files
import java.util.zip.ZipFile

internal data class OfficePreview(val content: OfficeContent, val truncated: Boolean)
internal sealed interface OfficeContent {
    data class Word(val blocks: List<WordBlock>) : OfficeContent
    data class Excel(val sheets: List<OfficeSheet>) : OfficeContent
    data class PowerPoint(val slides: List<List<String>>) : OfficeContent
}
internal sealed interface WordBlock {
    data class Paragraph(val text: String) : WordBlock
    data class Table(val rows: List<List<String>>) : WordBlock
}
internal data class OfficeSheet(val name: String, val rows: List<OfficeSheetRow>)
internal data class OfficeSheetRow(val number: Int, val cells: List<String>)

private const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
private const val SHEET = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
private const val SLIDES = "http://schemas.openxmlformats.org/presentationml/2006/main"
private const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
private const val STRICT = "http://purl.oclc.org/ooxml/"
private const val OFFICE_TYPE = "application/vnd.openxmlformats-officedocument."
private const val MAX_BLOCKS = 240
private const val MAX_TABLE_ROWS = 64
private const val MAX_COLUMNS = 16
private const val MAX_SHEETS = 24
private const val MAX_SHEET_ROWS = 80
private const val MAX_SLIDES = 80
private const val MAX_SLIDE_PARAGRAPHS = 80
private const val MAX_TEXT_ITEM = 2048
private const val MAX_OUTPUT_TEXT = 96_000

internal fun readWorkspaceOffice(
    source: WorkspacePreviewSource,
    format: WorkspaceDocumentFormat,
    checkpoint: () -> Unit,
): OfficePreview {
    val file = source.open(MAX_OFFICE_BYTES)
    try {
        val budget = OfficeOutputBudget(checkpoint)
        val content = readOfficePackage(file, checkpoint) { pkg ->
            when (format) {
                WorkspaceDocumentFormat.DOCX -> OfficeContent.Word(readWord(pkg, budget))
                WorkspaceDocumentFormat.XLSX -> OfficeContent.Excel(readExcel(pkg, budget))
                WorkspaceDocumentFormat.PPTX -> OfficeContent.PowerPoint(readSlides(pkg, budget))
                else -> unsupportedOffice()
            }
        }
        source.verify()
        return OfficePreview(content, budget.truncated)
    } finally {
        source.close()
    }
}

private class OfficeOutputBudget(private val onCheckpoint: () -> Unit) {
    var truncated = false
        private set
    private var remaining = MAX_OUTPUT_TEXT

    fun checkpoint() = onCheckpoint()

    fun <T> limit(values: List<T>, max: Int): List<T> {
        checkpoint()
        if (values.size > max) truncated = true
        return values.take(max)
    }

    fun text(value: String): String {
        val end = minOf(value.length, remaining, MAX_TEXT_ITEM).let {
            if (it in 1 until value.length && value[it - 1].isHighSurrogate()) it - 1 else it
        }
        if (end < value.length) truncated = true
        remaining -= end
        return if (end == value.length) value else value.substring(0, end)
    }

    fun clipped() { truncated = true }
}

private fun OfficeElement.mainRoot(name: String, standard: String, strictSuffix: String): OfficeElement {
    if (ns != standard && ns != STRICT + strictSuffix) invalidOffice()
    return expect(ns, name)
}

private fun readWord(pkg: OfficePreviewPackage, budget: OfficeOutputBudget): List<WordBlock> {
    val (_, root) = pkg.mainPart(OFFICE_TYPE + "wordprocessingml.document.main+xml")
    val body = root.mainRoot("document", WORD, "wordprocessingml/main").child("body") ?: invalidOffice()
    val blocks = body.children.filter { it.ns == body.ns && (it.name == "p" || it.name == "tbl") }
    return budget.limit(blocks, MAX_BLOCKS).map { block ->
        budget.checkpoint()
        if (block.name == "p") WordBlock.Paragraph(budget.text(block.wordParagraph()))
        else WordBlock.Table(budget.limit(block.children("tr"), MAX_TABLE_ROWS).map { row ->
            budget.checkpoint()
            budget.limit(row.children("tc"), MAX_COLUMNS).map { cell ->
                budget.checkpoint()
                budget.text(cell.children("p").joinToString("\n") { it.wordParagraph() })
            }
        })
    }
}

private fun OfficeElement.wordParagraph(): String = buildString {
    fun appendRuns(parent: OfficeElement) {
        for (child in parent.children) {
            if (child.ns != parent.ns) continue
            when (child.name) {
                "r" -> child.children.filter { it.ns == parent.ns }.forEach {
                    when (it.name) {
                        "t" -> append(it.text())
                        "tab" -> append('\t')
                        "br", "cr" -> append('\n')
                    }
                }
                "hyperlink", "ins", "sdtContent" -> appendRuns(child) // Only text, never the linked target.
                "sdt" -> child.child("sdtContent")?.let(::appendRuns)
            }
        }
    }
    appendRuns(this@wordParagraph)
}

private fun readExcel(pkg: OfficePreviewPackage, budget: OfficeOutputBudget): List<OfficeSheet> {
    val (part, root) = pkg.mainPart(OFFICE_TYPE + "spreadsheetml.sheet.main+xml")
    val workbook = root.mainRoot("workbook", SHEET, "spreadsheetml/main")
    val sheets = workbook.child("sheets")?.children("sheet") ?: invalidOffice()
    if (sheets.isEmpty()) return emptyList()
    val rels = pkg.relationships(part)
    // Load shared text only if a displayed cell references it. Rich text runs are concatenated.
    val shared by lazy {
        val rel = rels.values.filter { it.isType("sharedStrings") }.singleOrNull() ?: invalidOffice()
        pkg.typedXml(pkg.target(part, rel, "sharedStrings"), OFFICE_TYPE + "spreadsheetml.sharedStrings+xml")
            .expect(workbook.ns, "sst").children("si")
    }
    return budget.limit(sheets, MAX_SHEETS).map { sheet ->
        budget.checkpoint()
        val rel = rels[sheet.relationshipId()] ?: invalidOffice()
        val path = pkg.target(part, rel, "worksheet")
        val data = pkg.typedXml(path, OFFICE_TYPE + "spreadsheetml.worksheet+xml").expect(workbook.ns, "worksheet")
            .child("sheetData") ?: invalidOffice()
        val name = budget.text(sheet.attr("name")?.takeIf(String::isNotBlank) ?: invalidOffice())
        val rows = mutableListOf<OfficeSheetRow>()
        var lastRow = 0
        for (row in data.children("row")) {
            budget.checkpoint()
            val number = row.attr("r")?.let { it.toIntOrNull() ?: invalidOffice() } ?: lastRow + 1
            if (number !in 1..1_048_576 || number <= lastRow) invalidOffice()
            lastRow = number
            if (rows.size >= MAX_SHEET_ROWS) {
                budget.clipped()
                break
            }
            val cells = mutableListOf<String>()
            var lastColumn = 0
            for (cell in row.children("c")) {
                budget.checkpoint()
                val column = cell.attr("r")?.let { cellColumn(it, number) } ?: lastColumn + 1
                if (column !in 1..16_384 || column <= lastColumn) invalidOffice()
                lastColumn = column
                if (column > MAX_COLUMNS) {
                    budget.clipped()
                    continue
                }
                // Showing a cached value requires no formula evaluation. Never read the formula itself.
                val raw = cell.child("v")?.text()
                val text = when (cell.attr("t")) {
                    "s" -> raw?.trim()?.toIntOrNull()?.let { shared.getOrNull(it)?.spreadsheetText() } ?: invalidOffice()
                    "inlineStr" -> cell.child("is")?.spreadsheetText().orEmpty()
                    null, "n", "b", "e", "str", "d" -> raw.orEmpty()
                    else -> unsupportedOffice()
                }
                while (cells.size < column - 1) cells.add("")
                cells.add(budget.text(text))
            }
            rows.add(OfficeSheetRow(number, cells))
        }
        OfficeSheet(name, rows)
    }
}

private fun cellColumn(reference: String, row: Int): Int {
    val letters = reference.takeWhile { it in 'A'..'Z' }
    if (letters.length !in 1..3 || reference.substring(letters.length).toIntOrNull() != row) invalidOffice()
    return letters.fold(0) { column, char -> column * 26 + (char - 'A') + 1 }
}

private fun OfficeElement.spreadsheetText(): String = buildString {
    for (child in children) {
        if (child.ns != ns) continue
        when (child.name) {
            "t" -> append(child.text())
            "r" -> child.child("t")?.let { append(it.text()) }
        }
    }
}

private fun readSlides(pkg: OfficePreviewPackage, budget: OfficeOutputBudget): List<List<String>> {
    val (part, root) = pkg.mainPart(OFFICE_TYPE + "presentationml.presentation.main+xml")
    val presentation = root.mainRoot("presentation", SLIDES, "presentationml/main")
    val slides = presentation.child("sldIdLst")?.children("sldId").orEmpty()
    if (slides.isEmpty()) return emptyList()
    val rels = pkg.relationships(part)
    val a = if (presentation.ns == SLIDES) DRAWING else STRICT + "drawingml/main"
    return budget.limit(slides, MAX_SLIDES).map { slide ->
        budget.checkpoint()
        val path = pkg.target(part, rels[slide.relationshipId()] ?: invalidOffice(), "slide")
        val shapes = pkg.typedXml(path, OFFICE_TYPE + "presentationml.slide+xml").expect(presentation.ns, "sld")
            .child("cSld")?.child("spTree") ?: invalidOffice()
        fun OfficeElement.paragraphs(): Sequence<OfficeElement> = children("p", a).asSequence()
        fun OfficeElement.shapeParagraphs(): Sequence<OfficeElement> = sequence {
            for (shape in children) {
                budget.checkpoint()
                if (shape.ns != ns) continue
                when (shape.name) {
                    "sp" -> shape.child("txBody")?.let { yieldAll(it.paragraphs()) }
                    "grpSp" -> yieldAll(shape.shapeParagraphs())
                    "graphicFrame" -> {
                        val table = shape.child("graphic", a)?.child("graphicData", a)?.child("tbl", a)
                        table?.children("tr", a)?.forEach { row ->
                            row.children("tc", a).forEach { cell ->
                                cell.child("txBody", a)?.let { yieldAll(it.paragraphs()) }
                            }
                        }
                    }
                }
            }
        }
        val paragraphs = shapes.shapeParagraphs().take(MAX_SLIDE_PARAGRAPHS + 1).toList()
        budget.limit(paragraphs, MAX_SLIDE_PARAGRAPHS).mapNotNull { para ->
            val line = buildString {
                para.children.filter { it.ns == a }.forEach { run ->
                    when (run.name) {
                        "r", "fld" -> run.child("t")?.let { append(it.text()) }
                        "br" -> append('\n')
                    }
                }
            }
            if (line.isBlank()) null else budget.text(line)
        }
    }
}
