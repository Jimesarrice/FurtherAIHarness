package dev.aiharness.agent

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class OfficeCompareTest {
    @Test fun reportsReplacedLineWithLineNumbers() {
        val d = OfficeCompare.diff("a\nb\nc", "a\nB\nc")
        assertEquals(1, d.added)
        assertEquals(1, d.removed)
        assertTrue(d.text.contains("-L2 b"))
        assertTrue(d.text.contains("+L2 B"))
    }

    @Test fun reportsAdditionAndNoChange() {
        val added = OfficeCompare.diff("a\nb", "a\nb\nc")
        assertEquals(1, added.added)
        assertEquals(0, added.removed)
        assertEquals("+L3 c", added.text)
        assertFalse(OfficeCompare.diff("a\nb", "a\nb").changed)
    }

    @Test fun middleChangeKeepsCommonLines() {
        val d = OfficeCompare.diff("a\nb\nc\nd", "a\nx\ny\nd")
        assertEquals(2, d.added)
        assertEquals(2, d.removed)
        assertFalse(d.text.contains("L1"))
        assertFalse(d.text.contains("L4"))
    }

    @Test fun hugeRewriteIsSummarisedNotDiffed() {
        val a = (1..1001).joinToString("\n") { "a$it" }
        val b = (1..1001).joinToString("\n") { "b$it" }
        val d = OfficeCompare.diff(a, b)
        assertTrue(d.text.contains("改动过大"))
        assertEquals(1001, d.removed)
        assertEquals(1001, d.added)
    }

    @Test fun extractsXlsxRowsAndRejectsUnknownTypes() {
        val parts = linkedMapOf(
            "[Content_Types].xml" to "<Types/>",
            "xl/workbook.xml" to "<workbook xmlns:r='http://schemas.openxmlformats.org/officeDocument/2006/relationships'><sheets><sheet name='数据' sheetId='1' r:id='rId1'/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id='rId1' Type='t' Target='worksheets/sheet1.xml'/></Relationships>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r='1'><c r='A1'><v>1</v></c><c r='B1' t='inlineStr'><is><t>文本</t></is></c></row><row r='3'><c r='A3' t='inlineStr'><is><t>x</t></is></c></row></sheetData></worksheet>",
        )
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> parts.forEach { (n, c) -> z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        assertEquals("--- 工作表 数据 ---\nR1: 1\t文本\nR3: x", OfficeCompare.text("xlsx", out.toByteArray()))
        assertFailsWith<IllegalArgumentException> { OfficeCompare.text("txt", out.toByteArray()) }
    }
}
