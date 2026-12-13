package dev.aiharness.agent

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocxTablesTest {
    @get:Rule val temp = TemporaryFolder()
    private val ns = "xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'"

    private fun cell(text: String, rpr: String = "") =
        "<w:tc><w:tcPr><w:tcW w:w=\"100\" w:type=\"dxa\"/></w:tcPr><w:p><w:pPr><w:pStyle w:val=\"Normal\"/></w:pPr><w:r>$rpr<w:t>$text</w:t></w:r></w:p></w:tc>"

    private fun row(vararg cells: String, header: Boolean = false) =
        "<w:tr>${if (header) "<w:trPr><w:tblHeader/></w:trPr>" else ""}${cells.joinToString("")}</w:tr>"

    private fun table(vararg rows: String) = "<w:tbl><w:tblPr/><w:tblGrid/>${rows.joinToString("")}</w:tbl>"

    private fun docx(vararg tables: String): ByteArray {
        val body = "<w:p><w:r><w:t>前言</w:t></w:r></w:p>${tables.joinToString("")}<w:p><w:r><w:t>结尾</w:t></w:r></w:p>"
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            linkedMapOf(
                "[Content_Types].xml" to "<Types/>",
                "word/document.xml" to "<w:document $ns><w:body>$body</w:body></w:document>",
                "word/styles.xml" to "<w:styles><x/></w:styles>",
            ).forEach { (name, content) ->
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun standard() = docx(table(row(cell("姓名", "<w:rPr><w:b/></w:rPr>"), cell("数量"), header = true), row(cell("甲"), cell("1"))))

    private fun xml(bytes: ByteArray) = OoxmlPackage.read(bytes).text("word/document.xml")!!

    @Test fun readsCellTextAndCountsTables() {
        val file = standard()
        assertEquals(1, DocxTables.count(file))
        assertEquals(listOf(listOf("姓名", "数量"), listOf("甲", "1")), DocxTables.read(file, 1))
    }

    @Test fun setCellsKeepsFormattingAndOtherParts() {
        val file = standard()
        val edited = DocxTables.setCells(file, 1, 1, 1, listOf(listOf("名称 & 称谓")))
        assertEquals(1, edited.cells)
        val document = xml(edited.bytes)
        assertTrue(document.contains("<w:rPr><w:b/></w:rPr>"))
        assertTrue(document.contains("<w:tcW w:w=\"100\" w:type=\"dxa\"/>"))
        assertTrue(document.contains("<w:t xml:space=\"preserve\">名称 &amp; 称谓</w:t>"))
        assertTrue(document.contains("前言") && document.contains("结尾"))
        assertEquals(OoxmlPackage.read(file).text("word/styles.xml"), OoxmlPackage.read(edited.bytes).text("word/styles.xml"))
        assertEquals(listOf(listOf("名称 & 称谓", "数量"), listOf("甲", "1")), DocxTables.read(edited.bytes, 1))
    }

    @Test fun multilineTextUsesBreaksAndRoundTrips() {
        val edited = DocxTables.setCells(standard(), 1, 2, 2, listOf(listOf("a\nb")))
        assertTrue(xml(edited.bytes).contains("<w:br/>"))
        assertEquals("a\nb", DocxTables.read(edited.bytes, 1)[1][1])
    }

    @Test fun appendRowClonesLastRowAndDropsHeaderFlag() {
        val added = DocxTables.appendRow(standard(), 1, listOf("乙", "2"))
        assertEquals(listOf(listOf("姓名", "数量"), listOf("甲", "1"), listOf("乙", "2")), DocxTables.read(added.bytes, 1))
        assertEquals(6, Regex("<w:tcW ").findAll(xml(added.bytes)).count())
        val headerOnly = docx(table(row(cell("a"), cell("b"), header = true)))
        val cloned = DocxTables.appendRow(headerOnly, 1, listOf("x", "y"))
        assertEquals(listOf(listOf("a", "b"), listOf("x", "y")), DocxTables.read(cloned.bytes, 1))
        assertEquals(1, Regex("<w:tblHeader/>").findAll(xml(cloned.bytes)).count())
        assertFailsWith<IllegalArgumentException> { DocxTables.appendRow(standard(), 1, listOf("1", "2", "3")) }
    }

    @Test fun deleteRowRemovesRowButKeepsAtLeastOne() {
        val deleted = DocxTables.deleteRow(standard(), 1, 2)
        assertEquals(listOf(listOf("姓名", "数量")), DocxTables.read(deleted.bytes, 1))
        assertFailsWith<IllegalArgumentException> { DocxTables.deleteRow(deleted.bytes, 1, 1) }
    }

    @Test fun rejectsOutOfRangeAndControlCharacters() {
        val file = standard()
        assertFailsWith<IllegalArgumentException> { DocxTables.setCells(file, 1, 3, 1, listOf(listOf("x"))) }
        assertFailsWith<IllegalArgumentException> { DocxTables.setCells(file, 1, 1, 2, listOf(listOf("x", "y"))) }
        assertFailsWith<IllegalArgumentException> { DocxTables.read(file, 2) }
        assertFailsWith<IllegalArgumentException> { DocxTables.setCells(file, 1, 1, 1, listOf(listOf("bad\u0001"))) }
    }

    @Test fun nestedTableCellsAreNotEditedAndNotCounted() {
        val nested = "<w:tc><w:tcPr/><w:tbl><w:tblPr/><w:tr><w:tc><w:p><w:r><w:t>n</w:t></w:r></w:p></w:tc></w:tr></w:tbl><w:p/></w:tc>"
        val file = docx(table("<w:tr>$nested</w:tr>"))
        assertEquals(1, DocxTables.count(file))
        assertEquals(1, DocxTables.read(file, 1).size)
        assertFailsWith<IllegalArgumentException> { DocxTables.setCells(file, 1, 1, 1, listOf(listOf("x"))) }
    }

    @Test fun toolEditsReadsAndUndoes() = runTest {
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val ops = FileOperations(fs)
        val tools = OfficeEditTools(fs, ops)
        suspend fun call(args: String) = tools.definitions.first { it.name == "office_table_edit" }.executor.execute(args)
        val original = standard()
        File(root, "t.docx").writeBytes(original)
        val edited = call("""{"path":"t.docx","action":"set_cells","table":1,"row":2,"col":2,"values":[["9"]]}""")
        assertFalse(edited.isError, edited.content)
        val read = call("""{"path":"t.docx","action":"read"}""")
        assertTrue(read.content.contains("甲\t9"), read.content)
        assertFalse(ops.restoreToken(edited.content.substringAfter("undo_token=")).isError)
        assertContentEquals(original, File(root, "t.docx").readBytes())
        assertTrue(call("""{"path":"t.docx","action":"explode"}""").isError)
    }
}
