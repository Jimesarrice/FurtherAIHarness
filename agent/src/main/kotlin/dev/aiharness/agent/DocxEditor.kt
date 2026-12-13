package dev.aiharness.agent

import dev.aiharness.core.session.ChangePreview
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToLong
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * DOCX text editing on raw XML. Only runs whose text changes are rewritten; every other byte,
 * including run properties, stays as it was. Limitation: paragraphs nested inside text boxes
 * are matched by the outermost closing tag and are not handled separately.
 */
object DocxEditor {
    class Replaced(val bytes: ByteArray, val count: Int, val changes: ChangePreview = ChangePreview.Empty)

    internal val PARAGRAPH = Regex("""<w:p(?:\s[^>]*[^/>])?>.*?</w:p>""", RegexOption.DOT_MATCHES_ALL)
    internal val RUN = Regex("""<w:t(\s[^>]*)?>([^<]*)</w:t>""")
    /** Paragraph and text-run patterns of one markup family (WordprocessingML or DrawingML slides). */
    internal class Dialect(val paragraph: Regex, val run: Regex, val tag: String, val preserveSpace: Boolean)
    internal val WORD = Dialect(PARAGRAPH, RUN, "w:t", true)
    internal val SLIDE_TEXT = Dialect(
        Regex("""<a:p(?:\s[^>]*[^/>])?>.*?</a:p>""", RegexOption.DOT_MATCHES_ALL),
        Regex("""<a:t(\s[^>]*)?>([^<]*)</a:t>"""),
        "a:t",
        false,
    )
    private val NUMERIC = Regex("""&#(x?)([0-9a-fA-F]+);""")
    private val TEXT_PARTS = Regex("""word/(document|header\d*|footer\d*)\.xml""")

    fun replace(docx: ByteArray, find: String, replacement: String): Replaced =
        replaceAll(docx, listOf(find to replacement), ChangePreview.Builder())

    /** Replaces every {{key}} with its value; placeholders may be split across runs. */
    fun fillTemplate(docx: ByteArray, values: Map<String, String>): Replaced =
        replaceAll(docx, values.map { (k, v) -> "{{$k}}" to v })

    private fun replaceAll(docx: ByteArray, pairs: List<Pair<String, String>>, changes: ChangePreview.Builder? = null): Replaced {
        require(pairs.isNotEmpty() && pairs.all { it.first.isNotEmpty() }) { "查找内容不能为空" }
        val pkg = OoxmlPackage.read(docx)
        require("word/document.xml" in pkg.names()) { "不是 DOCX：缺少 word/document.xml" }
        var total = 0
        for (name in pkg.names().filter { TEXT_PARTS.matches(it) }) {
            var xml = pkg.text(name) ?: continue
            var changed = false
            val part = name.substringAfter('/').substringBeforeLast('.')
            val prefix = when {
                part.startsWith("header") -> "页眉${part.removePrefix("header")} · "
                part.startsWith("footer") -> "页脚${part.removePrefix("footer")} · "
                else -> ""
            }
            for ((find, rep) in pairs) {
                val (next, n) = replaceInXml(xml, find, rep, changes = changes, labelPrefix = prefix)
                if (n > 0) {
                    xml = next
                    total += n
                    changed = true
                }
            }
            if (changed) pkg.put(name, xml)
        }
        return Replaced(if (total > 0) pkg.toBytes() else docx, total, changes?.build() ?: ChangePreview.Empty)
    }

    /** Plain body text, one line per paragraph; used by office_read and to report leftover placeholders. */
    fun text(docx: ByteArray): String {
        val xml = OoxmlPackage.read(docx).text("word/document.xml") ?: throw IllegalArgumentException("不是 DOCX：缺少 word/document.xml")
        return PARAGRAPH.findAll(xml).joinToString("\n") { p -> RUN.findAll(p.value).joinToString("") { unescape(it.groupValues[2]) } }
    }

    private const val DOCUMENT = "word/document.xml"
    private const val COMMENTS = "word/comments.xml"
    private const val DOCUMENT_RELS = "word/_rels/document.xml.rels"
    private const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val RELS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val TYPES_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
    private const val OFFICE_RELS_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val DRAWING_NS = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
    private const val GRAPHIC_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val PICTURE_NS = "http://schemas.openxmlformats.org/drawingml/2006/picture"
    private const val MAX_EMU = 27_273_042_316_900L
    internal const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    // Tokenise markup without rewriting surrounding XML or mistaking a tag inside a comment for an element.
    private val MARKUP = Regex("""<!--.*?-->|<!\[CDATA\[.*?]]>|<\?.*?\?>|</?([\w:.-]+)(?:[^"'<>]++|"[^"]*"|'[^']*')*>""", RegexOption.DOT_MATCHES_ALL)
    private val DOC_PR = Regex("""<(?:[\w.-]+:)?docPr\b""")
    private val ATTR = Regex("""\s+([\w:.-]+)\s*=\s*(["'])(.*?)\2""", RegexOption.DOT_MATCHES_ALL)
    private val LINE_OR_TAB = Regex("\r\n|[\r\n\t]")

    private class XmlSpan(val open: MatchResult, val close: MatchResult?) {
        val start: Int get() = open.range.first
        val end: Int get() = (close ?: open).range.last + 1
    }

    private fun spans(xml: String, name: String, from: Int = 0, to: Int = xml.length): Sequence<XmlSpan> = sequence {
        var depth = 0
        var open: MatchResult? = null
        for (match in MARKUP.findAll(xml, from)) {
            if (match.range.last >= to) break
            if (match.groupValues[1] != name) continue
            when {
                match.value.startsWith("</") -> {
                    require(depth > 0) { "DOCX XML 元素未正确闭合：$name" }
                    if (--depth == 0) yield(XmlSpan(checkNotNull(open), match))
                }
                match.value.endsWith("/>") -> if (depth == 0) yield(XmlSpan(match, null))
                depth++ == 0 -> open = match
            }
        }
        require(depth == 0) { "DOCX XML 元素未正确闭合：$name" }
    }

    private fun anchor(xml: String, afterParagraph: Int?, afterText: String?): XmlSpan {
        require((afterParagraph == null) != (afterText == null)) { "after_paragraph 和 after_text 必须且只能传一个" }
        val body = spans(xml, "w:body").firstOrNull() ?: error("DOCX 缺少 w:body")
        val paragraphs = spans(xml, "w:p", body.open.range.last + 1, body.close?.range?.first ?: body.end)
        if (afterParagraph != null) {
            require(afterParagraph > 0) { "after_paragraph 从 1 起" }
            return paragraphs.elementAtOrNull(afterParagraph - 1) ?: error("after_paragraph 超出正文段落范围：$afterParagraph")
        }
        require(!afterText.isNullOrBlank()) { "after_text 不能为空" }
        val hits = paragraphs.filter { p ->
            val text = buildString {
                var insideText = false
                var pos = p.open.range.last + 1
                for (m in MARKUP.findAll(xml, pos)) {
                    if (m.range.last >= (p.close?.range?.first ?: p.end)) break
                    if (insideText) append(unescape(xml.substring(pos, m.range.first)))
                    if (m.groupValues[1] == "w:t") insideText = !m.value.startsWith("</") && !m.value.endsWith("/>")
                    pos = m.range.last + 1
                }
            }
            afterText in text
        }.take(2).toList()
        require(hits.isNotEmpty()) { "未找到 after_text 锚文字" }
        require(hits.size == 1) { "after_text 匹配多个段落，请改用 after_paragraph" }
        return hits.single()
    }

    private fun leadingProperties(xml: String, element: XmlSpan, name: String, excluded: List<String>): String {
        val from = element.open.range.last + 1
        val to = element.close?.range?.first ?: return ""
        val props = spans(xml, name, from, to).firstOrNull() ?: return ""
        if (!(from until props.start).all { xml[it].isWhitespace() }) return ""
        var raw = xml.substring(props.start, props.end)
        // A section break or tracked property change is not formatting for the new paragraph/run.
        for (tag in excluded) {
            for (span in spans(raw, tag).toList().asReversed()) raw = raw.removeRange(span.start, span.end)
        }
        return raw
    }

    fun insertParagraph(docx: ByteArray, afterParagraph: Int?, afterText: String?, text: String): ByteArray {
        require(text.isNotEmpty() && validXmlText(text)) { "text 不能为空或包含不允许的 XML 字符" }
        return insert(docx, afterParagraph, afterText) { _, xml, p ->
            val paragraphProperties = leadingProperties(xml, p, "w:pPr", listOf("w:sectPr", "w:pPrChange"))
            val run = spans(xml, "w:r", p.open.range.last + 1, p.close?.range?.first ?: p.end).firstOrNull()
            val runProperties = run?.let { leadingProperties(xml, it, "w:rPr", listOf("w:rPrChange")) }.orEmpty()
            val content = buildString {
                var pos = 0
                for (m in LINE_OR_TAB.findAll(text)) {
                    appendWordText(text.substring(pos, m.range.first))
                    append(if (m.value == "\t") "<w:tab/>" else "<w:br/>")
                    pos = m.range.last + 1
                }
                appendWordText(text.substring(pos))
            }
            "<w:p>$paragraphProperties<w:r>$runProperties$content</w:r></w:p>"
        }
    }

    private fun StringBuilder.appendWordText(text: String) {
        if (text.isNotEmpty()) append("<w:t xml:space=\"preserve\">").append(escape(text)).append("</w:t>")
    }

    private fun insert(
        docx: ByteArray, afterParagraph: Int?, afterText: String?, makeParagraph: (OoxmlPackage, String, XmlSpan) -> String,
    ): ByteArray {
        val pkg = OoxmlPackage.read(docx)
        val xml = pkg.text(DOCUMENT) ?: error("不是 DOCX：缺少 $DOCUMENT")
        val p = anchor(xml, afterParagraph, afterText)
        val paragraph = makeParagraph(pkg, xml, p)
        pkg.put(DOCUMENT, xml.substring(0, p.end) + paragraph + xml.substring(p.end))
        return pkg.toBytes()
    }

    fun insertImage(docx: ByteArray, afterParagraph: Int?, afterText: String?, image: ByteArray, widthCm: Double): ByteArray {
        require(image.size <= MAX_IMAGE_BYTES) { "图片超过 8MB" }
        val width = widthCm * 360_000
        require(width.isFinite() && width >= 0.5 && width <= MAX_EMU) { "width_cm 必须为可表示的正数" }
        val info = imageInfo(image) ?: error("仅支持有效的 PNG 或 JPEG 图片")
        val height = width * info.height / info.width
        require(height <= MAX_EMU) { "按比例计算的图片高度超出范围" }
        val cx = width.roundToLong()
        val cy = height.roundToLong().coerceAtLeast(1)
        return insert(docx, afterParagraph, afterText) { pkg, _, _ ->
            val names = pkg.names().mapTo(hashSetOf()) { it.lowercase() }
            val target = generateSequence(1) { it + 1 }.map { "media/image$it.${info.extension}" }
                .first { "word/$it" !in names }
            val rels = pkg.text(DOCUMENT_RELS) ?: "<Relationships xmlns=\"$RELS_NS\"/>"
            val relRoot = xmlRoot(rels)
            require(relRoot.localName == "Relationships" && relRoot.namespaceURI == RELS_NS) { "DOCX 图片关系部件无效" }
            val ids = relRoot.getElementsByTagNameNS(RELS_NS, "Relationship").let { nodes ->
                (0 until nodes.length).mapTo(hashSetOf()) { (nodes.item(it) as Element).getAttribute("Id") }
            }
            val relId = generateSequence(1) { it + 1 }.map { "rId$it" }.first { it !in ids }
            val newRels = appendChild(rels, relRoot) { prefix ->
                "<${prefix}Relationship Id=\"$relId\" Type=\"$OFFICE_RELS_NS/image\" Target=\"$target\"/>"
            }
            if (DOCUMENT_RELS in pkg.names()) pkg.put(DOCUMENT_RELS, newRels)
            else pkg.add(DOCUMENT_RELS, newRels.toByteArray(Charsets.UTF_8))
            ensureImageContentType(pkg, info)
            pkg.add("word/$target", image)
            val usedDrawingIds = hashSetOf<Long>()
            for (name in pkg.names().filter { TEXT_PARTS.matches(it) }) {
                val xml = pkg.text(name) ?: continue
                for (tag in MARKUP.findAll(xml).map { it.value }.filter { DOC_PR.containsMatchIn(it) }) {
                    ATTR.findAll(tag).firstOrNull { it.groupValues[1] == "id" }?.groupValues?.get(3)
                        ?.let { unescape(it).toLongOrNull() }?.let(usedDrawingIds::add)
                }
            }
            val id = generateSequence(1L) { it + 1 }.first { it !in usedDrawingIds }
            """<w:p><w:r><w:drawing><wp:inline xmlns:wp="$DRAWING_NS" xmlns:a="$GRAPHIC_NS" xmlns:pic="$PICTURE_NS" xmlns:r="$OFFICE_RELS_NS"><wp:extent cx="$cx" cy="$cy"/><wp:docPr id="$id" name="Picture $id"/><wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect="1"/></wp:cNvGraphicFramePr><a:graphic><a:graphicData uri="$PICTURE_NS"><pic:pic><pic:nvPicPr><pic:cNvPr id="$id" name="${target.substringAfter('/')}"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="$relId"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"""
        }
    }

    private fun appendChild(xml: String, root: Element, child: (String) -> String): String {
        val span = spans(xml, root.tagName).firstOrNull() ?: error("找不到 XML 根元素 ${root.tagName}")
        val markup = child(root.prefix?.let { "$it:" }.orEmpty())
        val close = span.close
        return if (close == null) xml.replaceRange(span.end - 2, span.end, ">$markup</${root.tagName}>")
        else xml.replaceRange(close.range.first, close.range.first, markup)
    }

    private fun ensureImageContentType(pkg: OoxmlPackage, info: ImageInfo) {
        val xml = checkNotNull(pkg.text(OoxmlPackage.CONTENT_TYPES))
        val root = xmlRoot(xml)
        require(root.localName == "Types" && root.namespaceURI == TYPES_NS) { "DOCX 内容类型部件无效" }
        val defaults = root.getElementsByTagNameNS(TYPES_NS, "Default")
        val existing = (0 until defaults.length).map { defaults.item(it) as Element }
            .firstOrNull { it.getAttribute("Extension").equals(info.extension, ignoreCase = true) }
        if (existing != null) {
            require(existing.getAttribute("ContentType").equals(info.mime, ignoreCase = true)) { "DOCX 图片扩展名的内容类型冲突：${info.extension}" }
            return
        }
        pkg.put(OoxmlPackage.CONTENT_TYPES, appendChild(xml, root) { prefix ->
            "<${prefix}Default Extension=\"${info.extension}\" ContentType=\"${info.mime}\"/>"
        })
    }

    private class ImageInfo(val extension: String, val mime: String, val width: Int, val height: Int)
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    /** Checks image signatures, framing and dimensions without allocating a decoded bitmap. */
    private fun imageInfo(bytes: ByteArray): ImageInfo? {
        fun u8(i: Int) = bytes[i].toInt() and 0xff
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun i32(i: Int) = (u16(i) shl 16) or u16(i + 2)
        if (bytes.size >= 33 && PNG_SIGNATURE.indices.all { PNG_SIGNATURE[it] == bytes[it] }) {
            if (i32(8) != 13 || i32(12) != 0x49484452) return null // IHDR
            val w = i32(16)
            val h = i32(20)
            if (w <= 0 || h <= 0) return null
            var at = 33
            var data = false
            while (at <= bytes.size - 12) {
                val length = i32(at)
                if (length < 0 || length > bytes.size - at - 12) return null
                when (i32(at + 4)) {
                    0x49444154 -> data = data || length > 0 // IDAT
                    0x49454e44 -> return if (data && length == 0) ImageInfo("png", "image/png", w, h) else null // IEND
                }
                at += length + 12
            }
        } else if (bytes.size >= 4 && u16(0) == 0xffd8 && u16(bytes.size - 2) == 0xffd9) {
            var at = 2
            var w = 0
            var h = 0
            while (at < bytes.size - 2 && u8(at++) == 0xff) {
                while (at < bytes.size && u8(at) == 0xff) at++
                if (at >= bytes.size - 2) break
                val marker = u8(at++)
                if (at > bytes.size - 2) break
                val length = u16(at)
                if (length < 2 || length > bytes.size - at - 2) return null
                if (marker == 0xda) return if (w > 0 && h > 0) ImageInfo("jpg", "image/jpeg", w, h) else null // SOS
                if (marker in 0xc0..0xcf && marker !in setOf(0xc4, 0xc8, 0xcc)) {
                    if (length < 8) return null
                    h = u16(at + 3)
                    w = u16(at + 5)
                }
                at += length
            }
        }
        return null
    }

    private fun xmlRoot(xml: String): Element {
        // OOXML needs no DTD. Reject it before handing untrusted input to JVM/Android XML parsers.
        require("<!DOCTYPE" !in xml) { "OOXML 不支持 DTD" }
        return DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    }

    private fun elements(root: Element): Sequence<Element> = sequence {
        var node: Node? = root
        while (node != null) {
            if (node is Element) yield(node)
            if (node.firstChild != null) {
                node = node.firstChild
            } else {
                while (node != null && node !== root && node.nextSibling == null) node = node.parentNode
                node = if (node === root) null else node?.nextSibling
            }
        }
    }

    private fun Element.wordAttr(name: String) = getAttributeNS(WORD_NS, name)

    private fun Element.reviewText(includeDeleted: Boolean): String? = when (localName) {
        "t" -> textContent
        "delText" -> if (includeDeleted) textContent else null
        "tab" -> "\t"
        "br", "cr" -> "\n"
        else -> null
    }

    /** Reads tracked insertions/deletions in the main document and classic Word comments. */
    fun review(docx: ByteArray): String {
        val pkg = OoxmlPackage.read(docx)
        val doc = xmlRoot(pkg.text(DOCUMENT) ?: error("不是 DOCX：缺少 $DOCUMENT"))
        val body = doc.getElementsByTagNameNS(WORD_NS, "body").item(0) as? Element ?: error("DOCX 缺少正文")
        val comments = pkg.text(COMMENTS)?.let(::xmlRoot)
        val ranges = if (comments != null) CommentRanges() else null
        val out = ReviewOutput()
        for (element in elements(body).filter { it.namespaceURI == WORD_NS }) {
            if (element.localName in setOf("ins", "del") && !out.full) {
                out.heading(if (element.localName == "ins") "修订（插入）" else "修订（删除）", element)
                out.appendText(element, includeDeleted = element.localName == "del")
            }
            ranges?.consume(element)
            if (out.full && ranges == null) break
        }
        if (comments != null && ranges != null) {
            for (comment in elements(comments).filter { it.namespaceURI == WORD_NS && it.localName == "comment" }) {
                if (out.full) break
                out.heading("批注", comment)
                out.appendText(comment, includeDeleted = false)
                out.append("\n原文：")
                val id = comment.wordAttr("id")
                val start = ranges.starts[id]
                val end = ranges.ends[id]
                if (start != null && end != null && end > start) out.append(ranges.text, start, end)
                else out.append("（无可定位的原文片段）")
            }
        }
        return out.result()
    }

    // Store one stream of visible text, and record range boundaries as offsets into it. This also
    // handles overlapping/cross-paragraph ranges without duplicating the anchored text in memory.
    private class CommentRanges {
        val starts = mutableMapOf<String, Int>()
        val ends = mutableMapOf<String, Int>()
        val text = StringBuilder()
        private var paragraphSeen = false

        fun consume(element: Element) {
            when (element.localName) {
                "commentRangeStart" -> starts[element.wordAttr("id")] = text.length
                "commentRangeEnd" -> ends[element.wordAttr("id")] = text.length
                "p" -> {
                    if (paragraphSeen) text.append('\n')
                    paragraphSeen = true
                }
                else -> element.reviewText(includeDeleted = false)?.let { value ->
                    val deleted = generateSequence(element.parentNode) { it.parentNode }
                        .any { it.namespaceURI == WORD_NS && it.localName == "del" }
                    if (!deleted) text.append(value)
                }
            }
        }
    }

    private class ReviewOutput {
        private val text = StringBuilder()
        val full: Boolean get() = text.length > OfficeEditTools.MAX_CHARS

        fun append(value: CharSequence, start: Int = 0, end: Int = value.length) {
            text.append(value, start, minOf(end, start + (OfficeEditTools.MAX_CHARS + 1 - text.length)))
        }

        fun heading(label: String, element: Element) {
            if (text.isNotEmpty()) append("\n\n")
            append("$label｜作者：")
            append(element.wordAttr("author").ifEmpty { "未知" })
            append("｜时间：")
            append(element.wordAttr("date").ifEmpty { "未知" })
            append("\n")
        }

        fun appendText(root: Element, includeDeleted: Boolean) {
            var paragraphSeen = false
            for (e in elements(root).filter { it.namespaceURI == WORD_NS }) {
                if (full) break
                if (e.localName == "p") {
                    if (paragraphSeen) append("\n")
                    paragraphSeen = true
                } else e.reviewText(includeDeleted)?.let { append(it) }
            }
        }

        fun result(): String {
            if (text.isEmpty()) return "未发现修订或批注。"
            if (!full) return text.toString()
            val suffix = "\n[已截断]"
            val end = OfficeEditTools.MAX_CHARS - suffix.length
            return text.substring(0, if (text[end - 1].isHighSurrogate()) end - 1 else end) + suffix
        }
    }

    internal fun validXmlText(s: String): Boolean = s.codePoints().allMatch { cp ->
        cp in 0x20..0xd7ff || cp in 0xe000..0xfffd || cp in 0x10000..0x10ffff || cp == 9 || cp == 10 || cp == 13
    }

    private val WORD_PARAGRAPH_OPEN = Regex("""<w:p(?=[\s/>])""")
    private val SLIDE_PARAGRAPH_OPEN = Regex("""<a:p(?=[\s/>])""")
    private val WORD_PREVIEW_TOKEN = Regex("""<w:t(?:\s[^>]*)?>([^<]*)</w:t>|<w:(br|cr|tab)(?=[\s/>])[^>]*/>""")
    private val SLIDE_PREVIEW_TOKEN = Regex("""<a:t(?:\s[^>]*)?>([^<]*)</a:t>|<a:(br)(?=[\s/>])[^>]*>""")

    private fun paragraphPreview(paragraph: String, dialect: Dialect): String =
        (if (dialect === WORD) WORD_PREVIEW_TOKEN else SLIDE_PREVIEW_TOKEN).findAll(paragraph).joinToString("") {
            when (it.groups[2]?.value) {
                "br", "cr" -> "\n"
                "tab" -> "\t"
                else -> unescape(it.groupValues[1])
            }
        }

    internal fun replaceInXml(
        xml: String, find: String, replacement: String, d: Dialect = WORD,
        changes: ChangePreview.Builder? = null, labelPrefix: String = "",
    ): Pair<String, Int> {
        var total = 0
        var index = 0
        val open = if (d === WORD) WORD_PARAGRAPH_OPEN else SLIDE_PARAGRAPH_OPEN
        val starts = changes?.takeIf { validXmlText(replacement) }?.let { open.findAll(xml).iterator() }
        var nextStart = starts?.takeIf { it.hasNext() }?.next()
        val out = d.paragraph.replace(xml) { m ->
            val (paragraph, n) = replaceInParagraph(m.value, find, replacement, d)
            total += n
            if (changes != null && starts != null && paragraph != m.value) {
                while ((nextStart?.range?.first ?: Int.MAX_VALUE) <= m.range.first) {
                    index++
                    nextStart = if (starts.hasNext()) starts.next() else null
                }
                // The replacement matcher cannot resolve nested paragraphs (e.g. text boxes).
                if ((nextStart?.range?.first ?: Int.MAX_VALUE) > m.range.last) {
                    val before = paragraphPreview(m.value, d)
                    val after = paragraphPreview(paragraph, d)
                    if (before != after) changes.add("${labelPrefix}第 $index 段", before, after)
                }
            }
            paragraph
        }
        return out to total
    }

    private fun replaceInParagraph(p: String, find: String, rep: String, d: Dialect): Pair<String, Int> {
        val runs = d.run.findAll(p).toList()
        if (runs.isEmpty()) return p to 0
        val texts = runs.map { unescape(it.groupValues[2]) }
        val joined = texts.joinToString("")
        val hits = ArrayList<Int>()
        var at = joined.indexOf(find)
        while (at >= 0) {
            hits += at
            at = joined.indexOf(find, at + find.length)
        }
        if (hits.isEmpty()) return p to 0
        val owner = IntArray(joined.length)
        var pos = 0
        texts.forEachIndexed { index, t -> repeat(t.length) { owner[pos++] = index } }
        val rebuilt = texts.map { StringBuilder() }
        var i = 0
        var h = 0
        while (i < joined.length) {
            if (h < hits.size && i == hits[h]) {
                rebuilt[owner[i]].append(rep)
                i += find.length
                h++
            } else {
                rebuilt[owner[i]].append(joined[i])
                i++
            }
        }
        val sb = StringBuilder()
        var last = 0
        runs.forEachIndexed { k, m ->
            sb.append(p, last, m.range.first)
            val newText = rebuilt[k].toString()
            if (newText == texts[k]) {
                sb.append(m.value)
            } else {
                var attrs = m.groupValues[1]
                if (d.preserveSpace && newText != newText.trim() && !attrs.contains("xml:space")) attrs += " xml:space='preserve'"
                sb.append('<').append(d.tag).append(attrs).append('>').append(escape(newText)).append("</").append(d.tag).append('>')
            }
            last = m.range.last + 1
        }
        sb.append(p, last, p.length)
        return sb.toString() to hits.size
    }

    internal fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    internal fun unescape(s: String): String {
        if ('&' !in s) return s
        return NUMERIC.replace(s) { m ->
            val code = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isEmpty()) 10 else 16)
            if (code == null || code !in 0..0x10FFFF) m.value else String(Character.toChars(code))
        }.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", '"'.toString()).replace("&apos;", "'").replace("&amp;", "&")
    }
}
