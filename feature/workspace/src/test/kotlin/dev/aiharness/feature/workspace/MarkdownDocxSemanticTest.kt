package dev.aiharness.feature.workspace

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.*

class MarkdownDocxSemanticTest {
    @Test fun `markdown exports native heading numbering table styles and hyperlinks without raw markers`() {
        val input="""
            # 项目计划
            **重点**和*说明*与[链接](https://example.com/?a=1&b=2)。

            3. 任务甲
            4. 任务乙

            > 引用内容

            | 指标 | 数值 |
            | --- | --- |
            | **收入** | 12.5 |

            ```kotlin
            val x = "<测试>"
            ```
        """.trimIndent()
        val entries=mutableMapOf<String,String>()
        ZipInputStream(ByteArrayInputStream(SimpleDocxWriter.write(input))).use{zip->
            var entry=zip.nextEntry
            while(entry!=null){entries[entry.name]=zip.readBytes().toString(Charsets.UTF_8);entry=zip.nextEntry}
        }
        val factory=DocumentBuilderFactory.newInstance().apply{isNamespaceAware=true;setFeature("http://apache.org/xml/features/disallow-doctype-decl",true)}
        entries.filterKeys{it.endsWith("xml") || it.endsWith("rels")}.forEach{(_,xml)->factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))}
        val document=entries.getValue("word/document.xml")
        assertContains(document,"w:pStyle w:val=\"Heading1\"")
        assertContains(document,"<w:numPr>")
        assertContains(document,"<w:tbl>")
        assertContains(document,"<w:tblHeader/>")
        assertContains(document,"<w:hyperlink r:id=")
        assertContains(document,"<w:b/>")
        assertContains(document,"<w:i/>")
        assertContains(document,"w:pStyle w:val=\"Code\"")
        assertFalse(document.contains("**重点**"))
        assertFalse(document.contains("# 项目计划"))
        assertContains(entries.getValue("word/numbering.xml"),"w:startOverride w:val=\"3\"")
        assertContains(entries.getValue("word/_rels/document.xml.rels"),"https://example.com/?a=1&amp;b=2")
    }
}
