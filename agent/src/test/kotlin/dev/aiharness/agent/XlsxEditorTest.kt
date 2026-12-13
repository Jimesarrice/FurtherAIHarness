package dev.aiharness.agent

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class XlsxEditorTest {
    private val sheet1 = """<worksheet><dimension ref="A1:C2"/><sheetData><row r="1" spans="1:3"><c r="A1" t="s"><v>0</v></c><c r="B1" s="5"><v>42</v></c><c r="C1" t="inlineStr"><is><t>行内</t></is></c></row><row r="2"><c r="A2" t="s"><v>1</v></c></row></sheetData><pageMargins/></worksheet>"""

    private fun xlsx(firstSheet: String = sheet1): ByteArray {
        val parts = linkedMapOf(
            "[Content_Types].xml" to """<Types><Override PartName="/xl/calcChain.xml" ContentType="x"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="y"/></Types>""",
            "xl/workbook.xml" to """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="数据" sheetId="1" r:id="rId1"/><sheet name="其他" sheetId="2" r:id="rId2"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="rId1" Type="t" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="t" Target="worksheets/sheet2.xml"/><Relationship Id="rId9" Type="c" Target="calcChain.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to """<sst><si><t>名称</t></si><si><r><t>数</t></r><r><t>量</t></r></si></sst>""",
            "xl/worksheets/sheet1.xml" to firstSheet,
            "xl/worksheets/sheet2.xml" to """<worksheet><sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData></worksheet>""",
            "xl/calcChain.xml" to "<calcChain/>",
        )
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            parts.forEach { (name, content) ->
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun readsSharedInlineAndNumericCellsAndSheetNames() {
        val file = xlsx()
        assertEquals(listOf("数据", "其他"), XlsxEditor.sheetNames(file))
        assertEquals(listOf(listOf("名称", "42", "行内"), listOf("数量", "", "")), XlsxEditor.read(file, null, "A1:C2"))
        assertEquals(listOf(listOf("1")), XlsxEditor.read(file, "其他", "A1"))
    }

    @Test fun readsFormulaTextBeforeCachedValueAndFallsBackForSharedFollowers() {
        val file = xlsx("""<worksheet><sheetData>
            <row r="4"><c r="B4"><f>SUM(B2:B3)</f><v>42</v></c><c r="C4"><v>5</v></c>
            <c r="D4" t="inlineStr"><is><t>1234567890123456</t></is></c></row>
            <row r="5"><c r="B5" t="str"><f t="shared" si="0" ref="B5:B7">A5&amp;"!"</f><v>cached!</v></c></row>
            <row r="6"><c r="B6" t="str"><f t="shared" si="0"/><v>next&amp;!</v></c></row>
            <row r="7"><c r="B7"><f t="shared" si="0"></f><v>9</v></c></row>
        </sheetData></worksheet>""")
        assertEquals(listOf(listOf("=SUM(B2:B3)", "5", "1234567890123456")), XlsxEditor.read(file, null, "B4:D4"))
        assertEquals(listOf(listOf("=A5&\"!\""), listOf("next&!"), listOf("9")), XlsxEditor.read(file, null, "B5:B7"))
    }

    @Test fun writeKeepsStyleOrderTypesAndOtherParts() {
        val file = xlsx()
        val values = listOf(listOf("7", "文本"), listOf("110101199001011234", "=A1&\"!\""))
        val written = XlsxEditor.write(file, null, "B1", values)
        assertEquals(4, written.cells)
        val before = OoxmlPackage.read(file)
        val pkg = OoxmlPackage.read(written.bytes)
        val xml = pkg.text("xl/worksheets/sheet1.xml")!!
        assertTrue(xml.contains("""<c r="B1" s="5"><v>7</v></c>"""))
        assertTrue(xml.contains("""<t xml:space="preserve">文本</t>"""))
        assertFalse(xml.contains("<v>110101199001011234"))
        assertTrue(xml.contains("""<f>A1&amp;"!"</f>"""))
        assertFalse(xml.contains("spans"))
        assertTrue(xml.indexOf("""<c r="A2"""") < xml.indexOf("""<c r="B2"""") && xml.indexOf("""<c r="B2"""") < xml.indexOf("""<c r="C2""""))
        assertTrue(xml.endsWith("<pageMargins/></worksheet>"))
        assertEquals(listOf(listOf("名称", "7", "文本"), listOf("数量", "110101199001011234", "=A1&\"!\"")), XlsxEditor.read(written.bytes, null, "A1:C2"))
        assertEquals(before.text("xl/worksheets/sheet2.xml"), pkg.text("xl/worksheets/sheet2.xml"))
        assertEquals(before.text("xl/sharedStrings.xml"), pkg.text("xl/sharedStrings.xml"))
        assertFalse("xl/calcChain.xml" in pkg.names())
        assertFalse(pkg.text("[Content_Types].xml")!!.contains("calcChain"))
        assertTrue(pkg.text("[Content_Types].xml")!!.contains("sheet1.xml"))
        assertFalse(pkg.text("xl/_rels/workbook.xml.rels")!!.contains("calcChain"))
        assertTrue(pkg.text("xl/_rels/workbook.xml.rels")!!.contains("rId2"))
    }

    @Test fun writingBelowDataGrowsDimension() {
        val more = XlsxEditor.write(xlsx(), "数据", "A4", listOf(listOf("末行")))
        assertTrue(OoxmlPackage.read(more.bytes).text("xl/worksheets/sheet1.xml")!!.contains("""<dimension ref="A1:C4"/>"""))
    }

    @Test fun rejectsBadSheetRangeAndOversizedRequests() {
        val file = xlsx()
        assertFailsWith<IllegalArgumentException> { XlsxEditor.read(file, "不存在", "A1") }
        assertFailsWith<IllegalArgumentException> { XlsxEditor.read(file, null, "1A") }
        assertFailsWith<IllegalArgumentException> { XlsxEditor.read(file, null, "A1:ZZ99999") }
        assertFailsWith<IllegalArgumentException> { XlsxEditor.write(file, null, "A1", emptyList()) }
        assertFailsWith<IllegalArgumentException> { XlsxEditor.write(file, null, "A1", listOf(listOf("bad\u0001"))) }
    }
}
