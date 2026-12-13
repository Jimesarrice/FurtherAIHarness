package dev.aiharness.feature.workspace

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkspaceOfficePreviewTest {
    @Test
    fun docxReadsParagraphsAndTablesWithoutFollowingExternalRelationships() = withTempDirectory { dir ->
        val file = dir.resolve("sample.DOCX")
        zip(file,
            "[Content_Types].xml" to types("word/document.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
            "_rels/.rels" to rels("rDoc", "officeDocument", "word/document.xml"),
            "word/document.xml" to """
                <w:document xmlns:w="$WORD_NS" xmlns:r="$REL_NS" xmlns:xi="http://www.w3.org/2001/XInclude">
                <w:body><w:p><w:hyperlink r:id="link"><w:r><w:t>Hello &amp; <![CDATA[<world>]]></w:t></w:r></w:hyperlink></w:p>
                <xi:include href="urn:workspace-preview:inert"><xi:fallback><w:p><w:r><w:t>Ignored</w:t></w:r></w:p></xi:fallback></xi:include>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>A</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>
            """.trimIndent(),
            "word/_rels/document.xml.rels" to """<r:Relationships xmlns:r="$RELS_NS"><r:Relationship Id="link" Type="$REL_NS/hyperlink" Target="urn:workspace-preview:link" TargetMode="External"/></r:Relationships>""",
        )
        val preview = readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.DOCX) {}
        assertEquals(
            listOf(WordBlock.Paragraph("Hello & <world>"), WordBlock.Table(listOf(listOf("A", "B")))),
            (preview.content as OfficeContent.Word).blocks,
        )
    }

    @Test
    fun xlsxUsesWorkbookRelationshipOrderAndCachedValuesOnly() = withTempDirectory { dir ->
        val file = dir.resolve("book.xlsx")
        zip(file,
            "[Content_Types].xml" to types("xl/workbook.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml", "xl/worksheets/s1.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml", "xl/worksheets/s2.xml", "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"),
            "_rels/.rels" to rels("rDoc", "officeDocument", "xl/workbook.xml"),
            "xl/_rels/workbook.xml.rels" to rels("r2", "worksheet", "worksheets/s2.xml", "r1", "worksheet", "worksheets/s1.xml"),
            "xl/workbook.xml" to """<x:workbook xmlns:x="$SHEET_NS" xmlns:r="$REL_NS"><x:sheets><x:sheet name="Second" r:id="r2"/><x:sheet name="First" r:id="r1"/></x:sheets></x:workbook>""",
            "xl/worksheets/s1.xml" to """<x:worksheet xmlns:x="$SHEET_NS"><x:sheetData><x:row r="1"><x:c r="A1"><x:f>1+1</x:f><x:v>cached</x:v></x:c></x:row></x:sheetData></x:worksheet>""",
            "xl/worksheets/s2.xml" to """<x:worksheet xmlns:x="$SHEET_NS"><x:sheetData><x:row r="1"><x:c r="A1"><x:v>two</x:v></x:c></x:row></x:sheetData></x:worksheet>""",
        )
        val sheets = (readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.XLSX) {}.content as OfficeContent.Excel).sheets
        assertEquals(listOf("Second", "First"), sheets.map { it.name })
        assertEquals("two", sheets[0].rows.single().cells.single())
        assertEquals("cached", sheets[1].rows.single().cells.single())
    }

    @Test
    fun pptxReadsSlideTextInPresentationOrder() = withTempDirectory { dir ->
        val file = dir.resolve("slides.pptx")
        val slideType = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml"
        zip(file,
            "[Content_Types].xml" to types(
                "ppt/presentation.xml", "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml",
                "ppt/slides/one.xml", slideType, "ppt/slides/two.xml", slideType,
            ),
            "_rels/.rels" to rels("main", "officeDocument", "ppt/presentation.xml"),
            "ppt/presentation.xml" to """<p:presentation xmlns:p="$SLIDE_NS" xmlns:r="$REL_NS"><p:sldIdLst><p:sldId id="257" r:id="two"/><p:sldId id="256" r:id="one"/></p:sldIdLst></p:presentation>""",
            "ppt/_rels/presentation.xml.rels" to rels("one", "slide", "slides/one.xml", "two", "slide", "slides/two.xml"),
            "ppt/slides/one.xml" to slide("First"),
            "ppt/slides/two.xml" to slide("Second"),
        )
        val content = readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.PPTX) {}.content
        assertEquals(OfficeContent.PowerPoint(listOf(listOf("Second"), listOf("First"))), content)
    }

    @Test
    fun sourceUsesPrivateSnapshotAndRejectsSymlink() = withTempDirectory { dir ->
        val file = dir.resolve("safe.txt").apply { writeText("safe") }
        val source = WorkspacePreviewSource { file }
        val snapshot = source.open(1024)
        assertTrue(snapshot != file)
        assertEquals("safe", snapshot.readText())
        source.close()
        assertTrue(!snapshot.exists())

        val outside = dir.resolve("outside.txt").apply { writeText("outside") }
        val link = dir.resolve("link.txt")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (_: UnsupportedOperationException) {
            return@withTempDirectory
        } catch (_: SecurityException) {
            return@withTempDirectory
        } catch (_: java.nio.file.FileSystemException) {
            return@withTempDirectory
        }
        assertFailsWith<PreviewException> { WorkspacePreviewSource { link }.open(1024) }
    }

    @Test
    fun streamingParserRejectsDepthBeforeConversion() = withTempDirectory { dir ->
        val file = dir.resolve("deep.docx")
        val nested = buildString {
            repeat(80) { append("<w:custom>") }
            append("text")
            repeat(80) { append("</w:custom>") }
        }
        zip(file,
            "[Content_Types].xml" to types("word/document.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
            "_rels/.rels" to rels("rDoc", "officeDocument", "word/document.xml"),
            "word/document.xml" to "<w:document xmlns:w=\"$WORD_NS\"><w:body>$nested</w:body></w:document>",
        )
        assertFailsWith<PreviewException> {
            readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.DOCX) {}
        }
    }

    @Test
    fun streamingParserRejectsAttributeLimitBeforeConversion() = withTempDirectory { dir ->
        val file = dir.resolve("attributes.docx")
        val attributes = buildString { repeat(49) { append(" a$it=\"$it\"") } }
        zip(file,
            "[Content_Types].xml" to types("word/document.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
            "_rels/.rels" to rels("rDoc", "officeDocument", "word/document.xml"),
            "word/document.xml" to "<w:document xmlns:w=\"$WORD_NS\"><w:body><w:p$attributes/></w:body></w:document>",
        )
        val failure = assertFailsWith<PreviewException> {
            readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.DOCX) {}
        }
        assertEquals(PreviewFailure.LIMIT, failure.reason)
    }

    @Test
    fun officeCheckpointCancellationStopsParsing() = withTempDirectory { dir ->
        val file = dir.resolve("cancel.docx")
        zip(file,
            "[Content_Types].xml" to types("word/document.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
            "_rels/.rels" to rels("rDoc", "officeDocument", "word/document.xml"),
            "word/document.xml" to "<w:document xmlns:w=\"$WORD_NS\"><w:body><w:p><w:r><w:t>Hello</w:t></w:r></w:p></w:body></w:document>",
        )
        var checkpoints = 0
        assertFailsWith<CancellationException> {
            readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.DOCX) {
                if (++checkpoints > 4) throw CancellationException()
            }
        }
        assertTrue(checkpoints > 4)
    }

    @Test
    fun rejectsExternalRelationshipsAndNonZipOffice() = withTempDirectory { dir ->
        val file = dir.resolve("bad.pptx")
        zip(file,
            "[Content_Types].xml" to types("ppt/presentation.xml", "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"),
            "_rels/.rels" to """<r:Relationships xmlns:r="$RELS_NS"><r:Relationship Id="r" Type="$OFFICE_REL_NS/officeDocument" Target="https://example.invalid/presentation.xml" TargetMode="External"/></r:Relationships>""",
        )
        assertEquals(
            WorkspacePreviewResult.Failed(PreviewFailure.UNSUPPORTED),
            previewResult { readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.PPTX) {} },
        )
        val disguised = dir.resolve("disguised.docx").apply { writeText("not zip") }
        assertEquals(
            WorkspacePreviewResult.Failed(PreviewFailure.INVALID),
            previewResult { readWorkspaceOffice(WorkspacePreviewSource { disguised }, WorkspaceDocumentFormat.DOCX) {} },
        )
    }

    @Test
    fun rejectsBareDoctypeAndUnrelatedXmlAsInvalid() = withTempDirectory { dir ->
        val invalidParts = listOf(
            """<!DOCTYPE w:document><w:document xmlns:w="$WORD_NS"><w:body/></w:document>""",
            """<w:document xmlns:w="urn:workspace-preview:other-format"><w:body/></w:document>""",
        )
        invalidParts.forEachIndexed { index, xml ->
            val file = dir.resolve("invalid-$index.docx")
            zip(file,
                "[Content_Types].xml" to types("word/document.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
                "_rels/.rels" to rels("main", "officeDocument", "word/document.xml"),
                "word/document.xml" to xml,
            )
            assertEquals(
                WorkspacePreviewResult.Failed(PreviewFailure.INVALID),
                previewResult { readWorkspaceOffice(WorkspacePreviewSource { file }, WorkspaceDocumentFormat.DOCX) {} },
            )
        }
    }

    private fun slide(text: String): String = """<p:sld xmlns:p="$SLIDE_NS" xmlns:a="$DRAWING_NS"><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>$text</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""

    private fun zip(file: File, vararg entries: Pair<String, String>) {
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, body) -> out.putNextEntry(ZipEntry(name)); out.write(body.toByteArray()); out.closeEntry() }
        }
    }

    private fun types(vararg pairs: String): String = buildString {
        append("<t:Types xmlns:t=\"$CONTENT_TYPES_NS\">")
        pairs.asList().chunked(2).forEach { (part, type) -> append("<t:Override PartName=\"/$part\" ContentType=\"$type\"/>") }
        append("</t:Types>")
    }

    private fun rels(vararg values: String): String = buildString {
        append("<r:Relationships xmlns:r=\"$RELS_NS\">")
        values.asList().chunked(3).forEach { (id, kind, target) -> append("<r:Relationship Id=\"$id\" Type=\"$OFFICE_REL_NS/$kind\" Target=\"$target\"/>") }
        append("</r:Relationships>")
    }

    private fun withTempDirectory(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("workspace-office-").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    private companion object {
        const val CONTENT_TYPES_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
        const val RELS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val OFFICE_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val REL_NS = OFFICE_REL_NS
        const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        const val SLIDE_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
        const val DRAWING_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
    }
}
