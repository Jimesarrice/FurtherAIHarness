package dev.aiharness.feature.workspace

import dev.aiharness.core.markdown.*
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Semantic Markdown -> OOXML. No cloud conversion, macros or external resource fetches. */
object SimpleDocxWriter {
    private const val W="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val R="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    fun write(text:String):ByteArray {
        val links=linkedMapOf<String,String>()
        var listId=10
        val lists=StringBuilder()
        fun inline(source:String,forceBold:Boolean=false,code:Boolean=false):String{
            val runs=if(code)listOf(MarkdownRun(source,code=true))else markdownRuns(source)
            return runs.joinToString(""){run->
                val properties=buildString{
                    if(run.bold || forceBold)append("<w:b/>")
                    if(run.italic)append("<w:i/>")
                    if(run.strike)append("<w:strike/>")
                    if(run.code)append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/><w:shd w:fill=\"F1F3F5\"/>")
                    if(run.url!=null)append("<w:color w:val=\"1769AA\"/><w:u w:val=\"single\"/>")
                }
                val content=run.text.split('\n').joinToString("<w:br/>"){line->line.split('\t').joinToString("<w:tab/>"){"<w:t xml:space=\"preserve\">${escape(it)}</w:t>"}}
                val xml="<w:r><w:rPr>$properties</w:rPr>$content</w:r>"
                if(run.url!=null){val id=links.getOrPut(run.url!!){"link${links.size+1}"};"<w:hyperlink r:id=\"$id\">$xml</w:hyperlink>"}else xml
            }
        }
        fun paragraph(text:String,style:String="Normal",properties:String="",bold:Boolean=false,code:Boolean=false)=
            "<w:p><w:pPr><w:pStyle w:val=\"$style\"/>$properties</w:pPr>${inline(text,bold,code)}</w:p>"
        val body=buildString{
            parseMarkdownDocument(text).forEach{node->when(node){
                is MarkdownNode.Heading -> append(paragraph(node.text,"Heading${node.level}"))
                is MarkdownNode.Paragraph -> append(paragraph(node.text))
                is MarkdownNode.Quote -> append(paragraph(node.text,"Quote"))
                is MarkdownNode.Code -> node.code.split('\n').forEach{append(paragraph(it,"Code",code=true))}
                MarkdownNode.Rule -> append(paragraph("",properties="<w:pBdr><w:bottom w:val=\"single\" w:sz=\"6\" w:color=\"999999\"/></w:pBdr>"))
                is MarkdownNode.Image -> append(paragraph("[图片] ${node.alt} — ${node.source}","Caption"))
                is MarkdownNode.Bullets -> {
                    val id=++listId
                    val start=node.items.firstOrNull()?.marker?.takeWhile{it.isDigit()}?.toIntOrNull() ?: 1
                    lists.append("<w:num w:numId=\"$id\"><w:abstractNumId w:val=\"${if(node.ordered)1 else 0}\"/><w:lvlOverride w:ilvl=\"0\"><w:startOverride w:val=\"$start\"/></w:lvlOverride></w:num>")
                    node.items.forEach{item->
                        val level=item.level.coerceIn(0,8)
                        if(item.checked==null)append(paragraph(item.text,properties="<w:numPr><w:ilvl w:val=\"$level\"/><w:numId w:val=\"$id\"/></w:numPr>"))
                        else append(paragraph((if(item.checked==true)"☑ " else "☐ ")+item.text,properties="<w:ind w:left=\"${(level+1)*360}\"/>"))
                    }
                }
                is MarkdownNode.Table -> {
                    val columns=node.headers.size.coerceAtLeast(1)
                    val width=9026/columns
                    append("<w:tbl><w:tblPr><w:tblW w:w=\"9026\" w:type=\"dxa\"/><w:tblBorders>")
                    listOf("top","left","bottom","right","insideH","insideV").forEach{append("<w:$it w:val=\"single\" w:sz=\"4\" w:color=\"B8BEC5\"/>")}
                    append("</w:tblBorders><w:tblLayout w:type=\"fixed\"/></w:tblPr><w:tblGrid>")
                    repeat(columns){append("<w:gridCol w:w=\"$width\"/>")};append("</w:tblGrid>")
                    (listOf(node.headers)+node.rows).forEachIndexed{index,row->
                        append("<w:tr><w:trPr>${if(index==0)"<w:tblHeader/>" else ""}</w:trPr>")
                        repeat(columns){col->append("<w:tc><w:tcPr><w:tcW w:w=\"$width\" w:type=\"dxa\"/>${if(index==0)"<w:shd w:fill=\"E8EEF5\"/>" else ""}</w:tcPr>${paragraph(row.getOrNull(col).orEmpty(),bold=index==0)}</w:tc>")}
                        append("</w:tr>")
                    };append("</w:tbl>")
                }
            }}
        }
        val header="<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        val styles=buildString{
            append("$header<w:styles xmlns:w=\"$W\"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Microsoft YaHei\"/><w:sz w:val=\"22\"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after=\"140\" w:line=\"300\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>")
            append("<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>")
            for(level in 1..6)append("<w:style w:type=\"paragraph\" w:styleId=\"Heading$level\"><w:name w:val=\"heading $level\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:pPr><w:keepNext/><w:keepLines/><w:spacing w:before=\"240\" w:after=\"120\"/><w:outlineLvl w:val=\"${level-1}\"/></w:pPr><w:rPr><w:b/><w:sz w:val=\"${listOf(40,34,28,26,24,22)[level-1]}\"/></w:rPr></w:style>")
            append("<w:style w:type=\"paragraph\" w:styleId=\"Code\"><w:name w:val=\"Code\"/><w:basedOn w:val=\"Normal\"/><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/><w:shd w:fill=\"F1F3F5\"/></w:pPr><w:rPr><w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/><w:sz w:val=\"19\"/></w:rPr></w:style>")
            append("<w:style w:type=\"paragraph\" w:styleId=\"Quote\"><w:name w:val=\"Quote\"/><w:basedOn w:val=\"Normal\"/><w:pPr><w:ind w:left=\"400\"/><w:pBdr><w:left w:val=\"single\" w:sz=\"16\" w:space=\"8\" w:color=\"8899AA\"/></w:pBdr></w:pPr><w:rPr><w:i/><w:color w:val=\"555555\"/></w:rPr></w:style>")
            append("<w:style w:type=\"paragraph\" w:styleId=\"Caption\"><w:name w:val=\"Caption\"/><w:basedOn w:val=\"Normal\"/><w:rPr><w:i/></w:rPr></w:style></w:styles>")
        }
        val numbering=buildString{
            append("$header<w:numbering xmlns:w=\"$W\">")
            repeat(2){kind->append("<w:abstractNum w:abstractNumId=\"$kind\"><w:multiLevelType w:val=\"multilevel\"/>")
                repeat(9){level->append("<w:lvl w:ilvl=\"$level\"><w:start w:val=\"1\"/><w:numFmt w:val=\"${if(kind==1)"decimal" else "bullet"}\"/><w:lvlText w:val=\"${if(kind==1)"%${level+1}." else "•"}\"/><w:lvlJc w:val=\"left\"/><w:pPr><w:ind w:left=\"${(level+1)*360}\" w:hanging=\"240\"/></w:pPr></w:lvl>")}
                append("</w:abstractNum>")
            };append(lists);append("</w:numbering>")
        }
        val document="$header<w:document xmlns:w=\"$W\" xmlns:r=\"$R\"><w:body>$body<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr></w:body></w:document>"
        val types="$header<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/><Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/><Override PartName=\"/word/numbering.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml\"/></Types>"
        val rootRels="$header<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"doc\" Type=\"$R/officeDocument\" Target=\"word/document.xml\"/></Relationships>"
        val rels="$header<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"styles\" Type=\"$R/styles\" Target=\"styles.xml\"/><Relationship Id=\"numbering\" Type=\"$R/numbering\" Target=\"numbering.xml\"/>"+links.entries.joinToString(""){(url,id)->"<Relationship Id=\"$id\" Type=\"$R/hyperlink\" Target=\"${escape(url)}\" TargetMode=\"External\"/>"}+"</Relationships>"
        val output=ByteArrayOutputStream()
        ZipOutputStream(output).use{zip->mapOf("[Content_Types].xml" to types,"_rels/.rels" to rootRels,"word/document.xml" to document,"word/_rels/document.xml.rels" to rels,"word/styles.xml" to styles,"word/numbering.xml" to numbering).forEach{(name,xml)->zip.putNextEntry(ZipEntry(name));zip.write(xml.toByteArray(Charsets.UTF_8));zip.closeEntry()}}
        return output.toByteArray()
    }
    private fun escape(text:String)=buildString{text.codePoints().forEach{cp->when(cp){38->append("&amp;");60->append("&lt;");62->append("&gt;");34->append("&quot;");39->append("&apos;");else->if(cp==9 || cp==10 || cp==13 || cp in 32..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF)appendCodePoint(cp)}}}
}
