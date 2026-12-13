package dev.aiharness.feature.workspace

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertTrue

class SimpleDocxWriterTest {

    @Test
    fun `docx contains document xml and escaped text`() {
        val bytes = SimpleDocxWriter.write("标题\n\n正文 <tag> & \"quoted\"")
        assertTrue(bytes.isNotEmpty())

        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        assertTrue(entries.containsKey("[Content_Types].xml"))
        assertTrue(entries.containsKey("_rels/.rels"))
        val document = entries.getValue("word/document.xml")
        assertTrue(document.contains("标题"))
        assertTrue(document.contains("&lt;tag&gt;"))
        assertTrue(document.contains("&amp;"))
        assertTrue(document.contains("&quot;quoted&quot;"))
    }
}
