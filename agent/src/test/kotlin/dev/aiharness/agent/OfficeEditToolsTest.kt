package dev.aiharness.agent

import dev.aiharness.core.session.ChangeSegment
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfficeEditToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private val word = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private val ns = "xmlns:w='$word'"
    private val types = "http://schemas.openxmlformats.org/package/2006/content-types"
    private val rels = "http://schemas.openxmlformats.org/package/2006/relationships"
    private val officeRels = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun zipParts(parts: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> parts.forEach { (n, c) -> z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun part(file: File, name: String): ByteArray = ZipFile(file).use { zip ->
        zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
    }

    private fun xmlPart(file: File, name: String) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(part(file, name).inputStream())

    private fun docxXml(body: String, extra: Map<String, String> = emptyMap()): ByteArray = zipParts(
        mapOf("[Content_Types].xml" to "<Types xmlns='$types'/>",
            "word/document.xml" to "<w:document $ns><w:body>$body</w:body></w:document>") + extra,
    )

    private fun docx(vararg paragraphs: String): ByteArray =
        docxXml(paragraphs.joinToString("") { "<w:p><w:r><w:t>$it</w:t></w:r></w:p>" })

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private class Fixture(val root: File, val ops: FileOperations, val tools: OfficeEditTools) {
        suspend fun call(name: String, args: String) = tools.definitions.first { it.name == name }.executor.execute(args)
    }

    private fun fixture(): Fixture {
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val ops = FileOperations(fs)
        return Fixture(root, ops, OfficeEditTools(fs, ops))
    }

    @Test fun readReturnsParagraphsAndPages() = runTest {
        val f = fixture()
        File(f.root, "a.docx").writeBytes(docx("第一段", "第二段"))
        val result = f.call("office_read", """{"path":"a.docx"}""")
        assertFalse(result.isError, result.content)
        assertTrue(result.content.endsWith("第一段\n第二段"))
        assertTrue(result.content.contains("eof=true"))
        val page = f.call("office_read", """{"path":"a.docx","offset":4}""")
        assertTrue(page.content.endsWith("第二段"))
    }

    @Test fun replaceEditsInPlaceKeepsBackupAndUndoes() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docx("第一段", "第二段")
        file.writeBytes(original)
        val result = f.call("office_replace", """{"path":"a.docx","find":"第一","replace":"首"}""")
        assertFalse(result.isError, result.content)
        assertEquals("首段\n第二段", DocxEditor.text(file.readBytes()))
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertContentEquals(original, file.readBytes())
    }

    @Test fun replaceWithoutMatchOrWithoutReplaceKeyLeavesFileAlone() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docx("第一段")
        file.writeBytes(original)
        val miss = f.call("office_replace", """{"path":"a.docx","find":"没有","replace":"x"}""")
        assertFalse(miss.isError, miss.content)
        assertFalse(miss.content.contains("undo_token"))
        assertTrue(f.call("office_replace", """{"path":"a.docx","find":"第一"}""").isError)
        assertTrue(f.call("office_replace", """{"path":"a.docx","find":"","replace":"x"}""").isError)
        assertContentEquals(original, file.readBytes())
    }

    @Test fun fillTemplateWritesNewFileReportsLeftoversAndUndoes() = runTest {
        val f = fixture()
        val template = docx("你好 {{name}}", "日期 {{date}}")
        File(f.root, "t.docx").writeBytes(template)
        val args = """{"path":"t.docx","destination":"out.docx","values":{"name":"王小明"}}"""
        val result = f.call("office_fill_template", args)
        assertFalse(result.isError, result.content)
        assertEquals("你好 王小明\n日期 {{date}}", DocxEditor.text(File(f.root, "out.docx").readBytes()))
        assertTrue(result.content.contains("{{date}}"))
        assertContentEquals(template, File(f.root, "t.docx").readBytes())
        assertTrue(f.call("office_fill_template", args).isError)
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertFalse(File(f.root, "out.docx").exists())
    }

    @Test fun definitionsHaveUniqueValidNamesDescriptionsAndReadOnlyFlags() {
        val tools = fixture().tools.definitions
        assertEquals(tools.size, tools.map { it.name }.toSet().size)
        assertEquals(OfficeEditTools.NAMES, tools.map { it.name }.toSet())
        assertTrue(tools.all { Regex("^[a-z]+(_[a-z]+)+$").matches(it.name) && it.schema.description.isNotBlank() })
        assertEquals(setOf("office_read", "office_review_read", "xlsx_read_range", "pptx_read"), tools.filter { it.isReadOnly }.map { it.name }.toSet())
        assertTrue(OfficeEditTools.NAMES.containsAll(listOf("office_insert", "office_review_read", "xlsx_append_rows")))
    }

    @Test fun insertsParagraphAfterSplitAnchorAndInheritsStyles() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docxXml("""<w:p><w:pPr><w:jc w:val="center"/></w:pPr><w:r><w:rPr><w:b/></w:rPr><w:t>锚</w:t></w:r><w:r><w:t>点</w:t></w:r></w:p><w:p><w:r><w:t>结尾</w:t></w:r></w:p>""")
        file.writeBytes(original)
        val result = f.call("office_insert", """{"path":"a.docx","action":"paragraph","after_text":"锚点","text":" 新 & < > "}""")
        assertFalse(result.isError, result.content)
        assertEquals("锚点\n 新 & < > \n结尾", DocxEditor.text(file.readBytes()))
        assertEquals(listOf(ChangeSegment("新增段落", "", " 新 & < > ")), result.changes.segments)
        val p = xmlPart(file, "word/document.xml").getElementsByTagNameNS(word, "p").item(1) as org.w3c.dom.Element
        assertEquals(1, p.getElementsByTagNameNS(word, "jc").length)
        assertEquals(1, p.getElementsByTagNameNS(word, "b").length)
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertContentEquals(hash(original), hash(file.readBytes()))
    }

    @Test fun insertsPngAndJpegWithValidPartsAndNoncollidingIds() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docxXml("<w:p/><w:sectPr/>", mapOf("word/styles.xml" to "<w:styles $ns/>"))
        file.writeBytes(original)
        val drawing = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
        val picture = "http://schemas.openxmlformats.org/drawingml/2006/main"
        listOf("png", "jpg", "png").forEachIndexed { i, ext ->
            val image = File(f.root, "source.$ext")
            assertTrue(ImageIO.write(BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB), ext, image))
            val result = f.call("office_insert", """{"path":"a.docx","action":"image","after_paragraph":${i + 1},"image_path":"source.$ext","width_cm":2}""")
            assertFalse(result.isError, result.content)
            assertEquals(listOf(ChangeSegment("新增图片", "", "插入图片 宽 2 cm")), result.changes.segments)
            val doc = xmlPart(file, "word/document.xml")
            val inline = doc.getElementsByTagNameNS(drawing, "inline")
            assertEquals(i + 1, inline.length)
            val extent = doc.getElementsByTagNameNS(drawing, "extent").item(i).attributes
            assertEquals("720000", extent.getNamedItem("cx").nodeValue)
            assertEquals("360000", extent.getNamedItem("cy").nodeValue)
            val docIds = doc.getElementsByTagNameNS(drawing, "docPr")
            assertEquals(i + 1, (0..i).map { docIds.item(it).attributes.getNamedItem("id").nodeValue }.toSet().size)
            val embed = doc.getElementsByTagNameNS(picture, "blip").item(i) as org.w3c.dom.Element
            val relationships = xmlPart(file, "word/_rels/document.xml.rels").getElementsByTagNameNS(rels, "Relationship")
            assertEquals(i + 1, relationships.length)
            val relationship = (0..i).map { relationships.item(it).attributes }.single {
                it.getNamedItem("Id").nodeValue == embed.getAttributeNS(officeRels, "embed")
            }
            assertEquals("$officeRels/image", relationship.getNamedItem("Type").nodeValue)
            assertContentEquals(image.readBytes(), part(file, "word/${relationship.getNamedItem("Target").nodeValue}"))
            val defaults = xmlPart(file, "[Content_Types].xml").getElementsByTagNameNS(types, "Default")
            assertEquals(minOf(i + 1, 2), defaults.length)
            val type = (0 until defaults.length).map { defaults.item(it).attributes }.single { it.getNamedItem("Extension").nodeValue == ext }
            assertEquals(if (ext == "png") "image/png" else "image/jpeg", type.getNamedItem("ContentType").nodeValue)
        }
        assertEquals("<w:styles $ns/>", part(file, "word/styles.xml").decodeToString())
    }

    @Test fun reviewReadsRevisionAndCommentTextAndKeepsFileUnchanged() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docxXml("""
            <w:p><w:commentRangeStart w:id="2"/><w:r><w:t>原</w:t></w:r>
            <w:ins w:id="3" w:author="甲 &amp; 乙" w:date="2026-11-30T10:00:00Z"><w:r><w:t>新增</w:t></w:r></w:ins>
            <w:del w:id="4" w:author="丙" w:date="2026-11-30T11:00:00Z"><w:r><w:delText>已删</w:delText></w:r></w:del></w:p>
            <w:p><w:r><w:t>文</w:t></w:r><w:commentRangeEnd w:id="2"/><w:r><w:t>不在批注范围</w:t></w:r></w:p>
        """.trimIndent(), mapOf("word/comments.xml" to """
            <w:comments $ns><w:comment w:id="2" w:author="丁" w:date="2026-11-30T12:00:00Z">
            <w:p><w:r><w:t>待核对</w:t></w:r></w:p><w:p><w:r><w:t>第二句</w:t></w:r></w:p></w:comment></w:comments>
        """.trimIndent()))
        file.writeBytes(original)
        val result = f.call("office_review_read", """{"path":"a.docx"}""")
        assertFalse(result.isError, result.content)
        for (text in listOf("甲 & 乙", "2026-11-30T10:00:00Z", "新增", "丙", "2026-11-30T11:00:00Z", "已删",
            "丁", "2026-11-30T12:00:00Z", "待核对\n第二句", "原新增\n文")) {
            assertTrue(text in result.content, "Missing $text in ${result.content}")
        }
        assertFalse("不在批注范围" in result.content)
        assertFalse("undo_token" in result.content)
        assertContentEquals(original, file.readBytes())
    }

    @Test fun reviewCapsEntireOutputAtTwentyThousandCharacters() = runTest {
        val f = fixture()
        File(f.root, "a.docx").writeBytes(docxXml("<w:p><w:ins><w:r><w:t>${"字".repeat(21_000)}</w:t></w:r></w:ins></w:p>"))
        val result = f.call("office_review_read", """{"path":"a.docx"}""")
        assertFalse(result.isError, result.content)
        assertTrue(result.content.length <= 20_000)
        assertTrue("截断" in result.content)
    }

    @Test fun insertRejectsInvalidArgumentsAndImageFilesWithoutWriting() = runTest {
        val f = fixture()
        val file = File(f.root, "a.docx")
        val original = docx("锚点", "锚点")
        file.writeBytes(original)
        File(f.root, "fake.png").writeText("not a PNG")
        java.io.RandomAccessFile(File(f.root, "big.png"), "rw").use { it.setLength(8L * 1024 * 1024 + 1) }
        for (args in listOf(
            """"action":"paragraph","after_paragraph":0,"text":"x"""",
            """"action":"paragraph","after_paragraph":4294967297,"text":"x"""",
            """"action":"paragraph","after_paragraph":1,"after_text":"锚点","text":"x"""",
            """"action":"paragraph","after_text":"锚点","text":"x"""",
            """"action":"paragraph","after_text":"不存在","text":"x"""",
            """"action":"paragraph","after_paragraph":1,"text":"\u0001"""",
            """"action":"image","after_paragraph":1,"image_path":"../fake.png","width_cm":1""",
            """"action":"image","after_paragraph":1,"image_path":"fake.png","width_cm":0""",
        )) assertTrue(f.call("office_insert", """{"path":"a.docx",$args}""").isError, args)
        val fake = f.call("office_insert", """{"path":"a.docx","action":"image","after_paragraph":1,"image_path":"fake.png","width_cm":1}""")
        assertTrue(fake.isError && "PNG" in fake.content, fake.content)
        val big = f.call("office_insert", """{"path":"a.docx","action":"image","after_paragraph":1,"image_path":"big.png","width_cm":1}""")
        assertTrue(big.isError && "8MB" in big.content, big.content)
        assertContentEquals(original, file.readBytes())
    }

    @Test fun appendsAfterLastUsedRowAndReusesColumnStylesAndWriteTypes() = runTest {
        val f = fixture()
        val file = File(f.root, "b.xlsx")
        val original = xlsx("""<dimension ref="A1:D7"/><sheetData><row r="3"><c r="A3"><v>1</v></c></row><row r="7"><c r="A7" s="2"><v>4</v></c><c r="B7" s="3"><f>A7+1</f></c><c r="D7" s="4"/></row><row r="12" ht="30"/></sheetData>""")
        file.writeBytes(original)
        val result = f.call("xlsx_append_rows", """{"path":"b.xlsx","sheet":"数据","values":[["2","=A8+1","1234567890123456","文本"],["-2.5","尾"]]}""")
        assertFalse(result.isError, result.content)
        assertEquals(listOf(ChangeSegment("数据!B8", "", "=A8+1")), result.changes.segments.filter { it.label == "数据!B8" })
        assertEquals(6, result.changes.total)
        val xml = part(file, "xl/worksheets/sheet1.xml").decodeToString()
        for (expected in listOf("""<dimension ref="A3:D9"/>""", """<c r="A8" s="2"><v>2</v></c>""", """<c r="B8" s="3"><f>A8+1</f></c>""",
            """<c r="C8" t="inlineStr">""", """<c r="D8" s="4" t="inlineStr">""", """<c r="A9" s="2"><v>-2.5</v></c>""", """<row r="12" ht="30"/>""")) {
            assertTrue(expected in xml, "Missing $expected in $xml")
        }
        val read = f.call("xlsx_read_range", """{"path":"b.xlsx","range":"A8:D9"}""")
        assertTrue("2\t=A8+1\t1234567890123456\t文本\n-2.5\t尾\t" in read.content, read.content)
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertContentEquals(hash(original), hash(file.readBytes()))
    }

    @Test fun appendHandlesEmptySheetAndRejectsInvalidRowsWithoutWriting() = runTest {
        val f = fixture()
        val file = File(f.root, "b.xlsx")
        val original = xlsx("<sheetData/>")
        file.writeBytes(original)
        for (args in listOf(""""values":[]""", """"values":[[]]""", """"values":[[1]]""", """"values":["x"]""", """"sheet":"不存在","values":[["x"]]""")) {
            assertTrue(f.call("xlsx_append_rows", """{"path":"b.xlsx",$args}""").isError, args)
        }
        assertContentEquals(original, file.readBytes())
        val result = f.call("xlsx_append_rows", """{"path":"b.xlsx","values":[["x"]]}""")
        assertFalse(result.isError, result.content)
        assertEquals(listOf(listOf("x")), XlsxEditor.read(file.readBytes(), null, "A1"))
        val full = xlsx("""<sheetData><row r="1048576"><c r="A1048576"><v>1</v></c></row></sheetData>""")
        file.writeBytes(full)
        assertTrue(f.call("xlsx_append_rows", """{"path":"b.xlsx","values":[["x"]]}""").isError)
        assertContentEquals(full, file.readBytes())
    }

    private fun xlsx(data: String = """<sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData>"""): ByteArray {
        val parts = linkedMapOf(
            "[Content_Types].xml" to "<Types/>",
            "xl/workbook.xml" to """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="数据" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="rId1" Type="t" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/worksheets/sheet1.xml" to "<worksheet>$data</worksheet>",
        )
        return zipParts(parts)
    }

    @Test fun xlsxWriteThenReadAndUndo() = runTest {
        val f = fixture()
        val file = File(f.root, "b.xlsx")
        val original = xlsx()
        file.writeBytes(original)
        val written = f.call("xlsx_write_range", """{"path":"b.xlsx","start":"B1","values":[["2","文本"],["=A1+1","x"]]}""")
        assertFalse(written.isError, written.content)
        val read = f.call("xlsx_read_range", """{"path":"b.xlsx","range":"A1:C2"}""")
        assertFalse(read.isError, read.content)
        assertTrue(read.content.contains("1\t2\t文本\n\t=A1+1\tx"), read.content)
        assertFalse(f.ops.restoreToken(written.content.substringAfter("undo_token=")).isError)
        assertContentEquals(original, file.readBytes())
    }

    @Test fun xlsxToolsRejectBadInputWithoutChangingFile() = runTest {
        val f = fixture()
        val file = File(f.root, "b.xlsx")
        val original = xlsx()
        file.writeBytes(original)
        File(f.root, "a.docx").writeBytes(docx("x"))
        assertTrue(f.call("xlsx_write_range", """{"path":"b.xlsx","start":"A1","values":"nope"}""").isError)
        assertTrue(f.call("xlsx_write_range", """{"path":"b.xlsx","sheet":"不存在","start":"A1","values":[["1"]]}""").isError)
        assertTrue(f.call("xlsx_read_range", """{"path":"a.docx","range":"A1"}""").isError)
        assertContentEquals(original, file.readBytes())
    }

    private val presentation = "http://schemas.openxmlformats.org/presentationml/2006/main"
    private val drawing = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private val slideType = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml"

    private fun pptx(order: List<Int> = listOf(8, 2)): ByteArray {
        val parts = linkedMapOf(
            "[Content_Types].xml" to "<Types xmlns='$types'>${order.joinToString("") { "<Override PartName='/ppt/slides/slide$it.xml' ContentType='$slideType'/>" }}</Types>",
            "ppt/presentation.xml" to "<p:presentation xmlns:p='$presentation' xmlns:r='$officeRels'><p:sldIdLst>" +
                order.mapIndexed { i, n ->
                    val entry = "<p:sldId id='${900 - i}' r:id='rId$n'"
                    if (n == 8) "$entry><p:extLst/></p:sldId>" else "$entry/>"
                }.joinToString("") +
                "</p:sldIdLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships xmlns='$rels'>" +
                order.joinToString("") { n -> "<Relationship Id='rId$n' Type='$officeRels/slide' Target='${if (n == 8) "/ppt/" else ""}slides/slide$n.xml'/>" } +
                "<Relationship Id='rId700' Type='$officeRels/theme' Target='theme/theme1.xml'/></Relationships>",
            "ppt/slides/_rels/slide8.xml.rels" to "<Relationships xmlns='$rels'><Relationship Id='rId1' Type='$officeRels/slideLayout' Target='../slideLayouts/slideLayout1.xml'/>" +
                "<Relationship Id='rId2' Type='$officeRels/notesSlide' Target='../notesSlides/notesSlide1.xml'></Relationship></Relationships>",
            "ppt/slideLayouts/slideLayout1.xml" to "<p:sldLayout xmlns:p='$presentation'><!-- {{name}} --></p:sldLayout>",
            "ppt/notesSlides/notesSlide1.xml" to "<p:notes xmlns:p='$presentation'/>",
        )
        order.forEach { n ->
            val body = if (n == 8) "<a:r><a:rPr b='1'/><a:t>你好 {{na</a:t></a:r><a:r><a:t>me}}</a:t></a:r>"
                else "<a:r><a:t>第 $n 部件 {{name}} {{pending}}</a:t></a:r>"
            parts["ppt/slides/slide$n.xml"] = "<p:sld xmlns:p='$presentation' xmlns:a='$drawing'><p:cSld><p:spTree><p:sp><p:txBody><a:bodyPr/><a:p>$body</a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"
        }
        return zipParts(parts)
    }

    @Test fun fillsPptxTemplateAcrossRunsReportsMissingAndDoesNotOverwrite() = runTest {
        val f = fixture()
        val template = File(f.root, "t.pptx")
        val original = pptx()
        template.writeBytes(original)
        val target = File(f.root, "out.pptx")
        val args = """{"path":"t.pptx","destination":"out.pptx","values":{"name":"王 & <李>"}}"""
        val result = f.call("pptx_fill_template", args)
        assertFalse(result.isError, result.content)
        assertTrue("填充 2 处" in result.content && "未填充占位符：{{pending}}" in result.content, result.content)
        assertEquals(listOf("你好 王 & <李>", "第 2 部件 王 & <李> {{pending}}"),
            PptxEditor.text(target.readBytes()).lines().filterNot { it.startsWith("---") })
        assertContentEquals(part(template, "ppt/slideLayouts/slideLayout1.xml"), part(target, "ppt/slideLayouts/slideLayout1.xml"))
        assertEquals(1, xmlPart(target, "ppt/slides/slide8.xml").getElementsByTagNameNS(drawing, "rPr").length)
        val created = target.readBytes()
        val exists = f.call("pptx_fill_template", args)
        assertTrue(exists.isError && "已存在" in exists.content, exists.content)
        assertContentEquals(created, target.readBytes())
        assertContentEquals(original, template.readBytes())
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertFalse(target.exists())
    }

    @Test fun duplicatesPptxSlidesInPresentationOrderAndUndoes() = runTest {
        val f = fixture()
        val file = File(f.root, "a.pptx")
        val original = pptx()
        file.writeBytes(original)
        val result = f.call("pptx_duplicate_slide", """{"path":"a.pptx","slide":1,"copies":2}""")
        assertFalse(result.isError, result.content)
        assertTrue("共 4 页" in result.content, result.content)
        val slideIds = xmlPart(file, "ppt/presentation.xml").getElementsByTagNameNS(presentation, "sldId")
        val relationships = xmlPart(file, "ppt/_rels/presentation.xml.rels").getElementsByTagNameNS(rels, "Relationship")
        val overrides = xmlPart(file, "[Content_Types].xml").getElementsByTagNameNS(types, "Override")
        assertEquals(4, slideIds.length)
        assertEquals(5, relationships.length)
        assertEquals(4, overrides.length)
        val targets = (0 until slideIds.length).map { i ->
            val entry = slideIds.item(i) as org.w3c.dom.Element
            assertEquals(listOf("900", "901", "902", "899")[i], entry.getAttribute("id"))
            val id = entry.getAttributeNS(officeRels, "id")
            val rel = (0 until relationships.length).map { relationships.item(it) as org.w3c.dom.Element }.single { it.getAttribute("Id") == id }
            assertEquals("$officeRels/slide", rel.getAttribute("Type"))
            val path = rel.getAttribute("Target").let { if (it.startsWith("/")) it.drop(1) else "ppt/$it" }
            val type = (0 until overrides.length).map { overrides.item(it) as org.w3c.dom.Element }.single { it.getAttribute("PartName") == "/$path" }
            assertEquals(slideType, type.getAttribute("ContentType"))
            path
        }
        assertEquals(4, targets.distinct().size)
        assertEquals("ppt/slides/slide8.xml", targets.first())
        assertEquals("ppt/slides/slide2.xml", targets.last())
        for (target in targets.subList(1, 3)) {
            assertContentEquals(part(file, targets.first()), part(file, target))
            val dupRels = xmlPart(file, "ppt/slides/_rels/${target.substringAfterLast('/')}.rels").getElementsByTagNameNS(rels, "Relationship")
            assertEquals(1, dupRels.length)
            assertEquals("$officeRels/slideLayout", (dupRels.item(0) as org.w3c.dom.Element).getAttribute("Type"))
        }
        val sourceRels = xmlPart(file, "ppt/slides/_rels/slide8.xml.rels").getElementsByTagNameNS(rels, "Relationship")
        assertEquals(2, sourceRels.length)
        val text = f.call("pptx_read", """{"path":"a.pptx"}""").content
        assertEquals(listOf("你好 {{name}}", "你好 {{name}}", "你好 {{name}}", "第 2 部件 {{name}} {{pending}}"),
            text.lines().drop(1).filterNot { it.startsWith("---") })
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertContentEquals(hash(original), hash(file.readBytes()))
        val defaultCopy = f.call("pptx_duplicate_slide", """{"path":"a.pptx","slide":2}""")
        assertFalse(defaultCopy.isError, defaultCopy.content)
        assertTrue("共 3 页" in defaultCopy.content, defaultCopy.content)
    }

    @Test fun rejectsInvalidSlideOrCopyCountWithoutWriting() = runTest {
        val f = fixture()
        val file = File(f.root, "a.pptx")
        val original = pptx()
        file.writeBytes(original)
        for (args in listOf(""""slide":0""", """"slide":3""", """"slide":1,"copies":0""", """"slide":1,"copies":21""", """"slide":1,"copies":"2"""")) {
            assertTrue(f.call("pptx_duplicate_slide", """{"path":"a.pptx",$args}""").isError, args)
        }
        assertContentEquals(original, file.readBytes())
        val full = pptx((1..300).toList())
        file.writeBytes(full)
        val limit = f.call("pptx_duplicate_slide", """{"path":"a.pptx","slide":1}""")
        assertTrue(limit.isError && "300" in limit.content, limit.content)
        assertContentEquals(full, file.readBytes())
    }

    @Test fun fillsXlsxSharedAndInlineTextConvertsOnlyWholeShortDigitsAndKeepsStructure() = runTest {
        val f = fixture()
        val template = File(f.root, "t.xlsx")
        val target = File(f.root, "out.xlsx")
        val formula = """<c r="D1" s="4" t="str"><f>"{{num}}"</f><v>{{num}}</v></c>"""
        val merge = """<mergeCells count="1"><mergeCell ref="A1:A2"/></mergeCells>"""
        val original = zipParts(mapOf(
            "[Content_Types].xml" to "<Types/>",
            "xl/workbook.xml" to """<workbook xmlns:r="$officeRels"><sheets><sheet name="数据" sheetId="1" r:id="rId1"/><sheet name="明细" sheetId="2" r:id="rId2"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="rId1" Type="$officeRels/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="$officeRels/worksheet" Target="worksheets/detail.xml"/></Relationships>""",
            "xl/worksheets/detail.xml" to """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><r><t>{{na</t></r><r><t>me}} {{other</t></r><r><t>}}</t></r></is></c></row></sheetData></worksheet>""",
            "xl/sharedStrings.xml" to """<sst count="3" uniqueCount="2"><si><r><rPr><b/></rPr><t>你好 {{na</t></r><r><t>me}}</t></r></si><si><t>{{num}}</t></si></sst>""",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData><row r="1" ht="25"><c r="A1" s="2" t="s"><v>0</v></c><c r="B1" s="3" t="s"><v>1</v></c><c r="C1" t="inlineStr"><is><t>{{long}}</t></is></c>$formula<c r="E1" t="inlineStr"><is><t>{{missing}}</t></is></c><c r="F1" t="s"><v>0</v></c><c r="G1" t="inlineStr" s="5"><is><t>{{num}}</t></is></c><c r="H1" t="inlineStr"><is><t>{{text}}</t></is></c><c r="I1" t="inlineStr"><is><t>共 {{num}}</t></is></c></row></sheetData>$merge</worksheet>""",
            "xl/styles.xml" to "<styleSheet/>",
            "xl/calcChain.xml" to "<calcChain/>",
        ))
        template.writeBytes(original)
        val args = """{"path":"t.xlsx","destination":"out.xlsx","values":{"name":"张 & 李","num":"123456789012345","long":"1234567890123456","text":"=SUM(A1)"}}"""
        val result = f.call("xlsx_fill_template", args)
        assertFalse(result.isError, result.content)
        assertEquals(setOf("{{missing}}", "{{other}}"), result.content.substringAfter("未填充占位符：").lineSequence().first().split(", ").toSet())
        assertEquals(listOf(listOf("张 & 李 {{other}}")), XlsxEditor.read(target.readBytes(), "明细", "A1"))
        val sheet = xmlPart(target, "xl/worksheets/sheet1.xml")
        val cells = sheet.getElementsByTagName("c")
        val byRef = (0 until cells.length).map { cells.item(it) as org.w3c.dom.Element }.associateBy { it.getAttribute("r") }
        for ((ref, style) in mapOf("B1" to "3", "G1" to "5")) {
            val cell = byRef.getValue(ref)
            assertTrue(cell.getAttribute("t") in listOf("", "n"))
            assertEquals(style, cell.getAttribute("s"))
            assertEquals("123456789012345", cell.getElementsByTagName("v").item(0).textContent)
        }
        for (ref in listOf("C1", "H1", "I1")) assertEquals("inlineStr", byRef.getValue(ref).getAttribute("t"))
        assertEquals(listOf(listOf("你好 张 & 李", "123456789012345", "1234567890123456", "=\"{{num}}\"", "{{missing}}", "你好 张 & 李", "123456789012345", "=SUM(A1)", "共 123456789012345")),
            XlsxEditor.read(target.readBytes(), null, "A1:I1"))
        val text = part(target, "xl/worksheets/sheet1.xml").decodeToString()
        assertTrue(formula in text && merge in text && "ht=\"25\"" in text)
        for (name in listOf("xl/styles.xml", "xl/calcChain.xml")) assertContentEquals(part(template, name), part(target, name))
        val shared = xmlPart(target, "xl/sharedStrings.xml")
        assertEquals("2", shared.documentElement.getAttribute("count"))
        assertEquals(1, shared.getElementsByTagName("rPr").length)
        val created = target.readBytes()
        val exists = f.call("xlsx_fill_template", args)
        assertTrue(exists.isError && "已存在" in exists.content, exists.content)
        assertContentEquals(created, target.readBytes())
        assertContentEquals(original, template.readBytes())
        assertFalse(f.ops.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertFalse(target.exists())
    }

    @Test fun rejectsNonStringOrOutOfRangeTemplateValues() = runTest {
        val f = fixture()
        for ((ext, original) in mapOf("pptx" to pptx(), "xlsx" to xlsx())) {
            val template = File(f.root, "t.$ext").apply { writeBytes(original) }
            for (values in listOf("{}", """{"x":1}""", """{"x":"\u0001"}""",
                (1..201).joinToString(",", "{", "}") { "\"$it\":\"a\"" })) {
                val result = f.call("${ext}_fill_template", """{"path":"t.$ext","destination":"out.$ext","values":$values}""")
                assertTrue(result.isError, result.content)
                assertFalse(File(f.root, "out.$ext").exists())
                assertContentEquals(original, template.readBytes())
            }
        }
    }

    @Test fun replacePreviewGroupsHitsByParagraphAndCapsBothSides() = runTest {
        val f = fixture()
        val before = "旧旧" + "字".repeat(320)
        val after = "新新" + "字".repeat(320)
        File(f.root, "a.docx").writeBytes(docx(*Array(31) { before }))
        val result = f.call("office_replace", """{"path":"a.docx","find":"旧","replace":"新"}""")
        assertFalse(result.isError, result.content)
        assertTrue(result.content.startsWith("已替换 62 处\n"))
        assertEquals(31, result.changes.total)
        assertEquals(30, result.changes.segments.size)
        assertEquals(ChangeSegment("第 1 段", before.take(299) + "…", after.take(299) + "…"), result.changes.segments.first())
        assertEquals("第 30 段", result.changes.segments.last().label)
        assertFalse("字" in result.content)
    }

    @Test fun pptxPreviewUsesPresentationOrderAndJoinsSplitRuns() = runTest {
        val f = fixture()
        File(f.root, "a.pptx").writeBytes(pptx())
        val result = f.call("pptx_replace", """{"path":"a.pptx","find":"{{name}}","replace":"甲 & 乙"}""")
        assertFalse(result.isError, result.content)
        assertEquals(listOf(
            ChangeSegment("第 1 页 · 第 1 段", "你好 {{name}}", "你好 甲 & 乙"),
            ChangeSegment("第 2 页 · 第 1 段", "第 2 部件 {{name}} {{pending}}", "第 2 部件 甲 & 乙 {{pending}}"),
        ), result.changes.segments)
    }

    @Test fun tablePreviewUsesActualCellAndRowText() = runTest {
        val f = fixture()
        fun cell(text: String) = "<w:tc><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:tc>"
        val row = "<w:tr>${cell("甲 &amp; 乙")}${cell("尾")}</w:tr>"
        File(f.root, "a.docx").writeBytes(docxXml("<w:tbl>$row</w:tbl>"))
        suspend fun edit(args: String) = f.call("office_table_edit", """{"path":"a.docx",$args}""").also {
            assertFalse(it.isError, it.content)
        }.changes.segments.single()
        assertEquals(ChangeSegment("表1 R1C1", "甲 & 乙", "新\n值"),
            edit(""""action":"set_cells","values":[["新\r\n值"]]"""))
        // The cloned row keeps the existing run's line break; the preview reflects the written XML.
        assertEquals(ChangeSegment("表1 R2", "", "追加\n\t"), edit(""""action":"append_row","values":["追加"]"""))
        assertEquals(ChangeSegment("表1 R1", "新\n值\t尾", ""), edit(""""action":"delete_row","row":1"""))
    }

    @Test fun xlsxPreviewShowsFormulaRatherThanCacheAndSkipsUnknownSharedFormula() = runTest {
        val f = fixture()
        File(f.root, "b.xlsx").writeBytes(xlsx("""<sheetData><row r="7"><c r="B7"><f>A7+1</f><v>50</v></c><c r="C7"><f t="shared" si="0"/><v>60</v></c></row></sheetData>"""))
        val result = f.call("xlsx_write_range", """{"path":"b.xlsx","start":"B7","values":[["=A7+2","x"]]}""")
        assertFalse(result.isError, result.content)
        assertEquals(listOf(ChangeSegment("数据!B7", "=A7+1", "=A7+2")), result.changes.segments)
    }

    @Test fun rejectsNonDocxAndTraversal() = runTest {
        val f = fixture()
        File(f.root, "a.txt").writeText("x")
        assertTrue(f.call("office_read", """{"path":"a.txt"}""").isError)
        assertTrue(f.call("office_read", """{"path":"../a.docx"}""").isError)
    }
}
