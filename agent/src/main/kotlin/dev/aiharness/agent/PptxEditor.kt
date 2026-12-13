package dev.aiharness.agent

import dev.aiharness.core.session.ChangePreview
import java.net.URI

/** PPTX editing on raw XML. Text replacements reuse the run-aware DrawingML matcher. */
object PptxEditor {
    class Replaced(val bytes: ByteArray, val count: Int, val changes: ChangePreview)
    class Filled(val bytes: ByteArray, val count: Int, val remaining: List<String>)
    class Duplicated(val bytes: ByteArray, val copies: Int, val pages: Int)

    private val SLIDE = Regex("""ppt/slides/slide(\d+)\.xml""")
    private const val PRESENTATION = "ppt/presentation.xml"
    private const val PRESENTATION_RELS = "ppt/_rels/presentation.xml.rels"
    private const val SLIDE_CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml"
    private const val MAX_SLIDE_ID = 2147483647L
    private val SLIDE_LIST = Regex("""<((?:[\w.-]+:)?sldIdLst)\b[^>]*?(?:\s*/>|>(.*?)</\1\s*>)""", RegexOption.DOT_MATCHES_ALL)
    private val SLIDE_ID = Regex("""<((?:[\w.-]+:)?sldId)(?=\s|/?>)[^>]*?(?:/>|>.*?</\1\s*>)""", RegexOption.DOT_MATCHES_ALL)
    private val PLACEHOLDER = Regex("""\{\{[^{}]+\}\}""")
    private val RELATIONSHIP = emptyElement("Relationship")
    private val OVERRIDE = emptyElement("Override")
    private val REL_ID = Regex("""\s([\w.-]+:id)\s*=""")
    private data class SlideList(val entries: List<MatchResult>, val start: Int)

    private fun slideList(xml: String): SlideList {
        val list = SLIDE_LIST.find(xml) ?: return SlideList(emptyList(), 0)
        val body = list.groups[2] ?: return SlideList(emptyList(), 0)
        return SlideList(SLIDE_ID.findAll(body.value).toList(), body.range.first)
    }

    private fun slideRelation(entry: MatchResult): Pair<String, String> {
        val attribute = REL_ID.find(entry.value)?.groupValues?.get(1) ?: error("幻灯片缺少关系 ID")
        return attribute to (attr(entry.value, attribute) ?: error("幻灯片缺少关系 ID"))
    }

    private fun slideTarget(relationship: String): String {
        require(attr(relationship, "Type")?.endsWith("/slide") == true && attr(relationship, "TargetMode") != "External") { "无效的幻灯片关系" }
        val target = attr(relationship, "Target") ?: error("幻灯片关系缺少 Target")
        val uri = URI("/$PRESENTATION").resolve(DocxEditor.unescape(target)).normalize()
        val path = uri.path?.removePrefix("/")
        require(!uri.isAbsolute && uri.authority == null && uri.query == null && uri.fragment == null && path != null && SLIDE.matches(path)) { "不支持的幻灯片部件：$target" }
        return path
    }

    private fun slides(pkg: OoxmlPackage): List<String> {
        val xml = pkg.text(PRESENTATION)
        if (xml != null) {
            val entries = slideList(xml).entries
            require(entries.isNotEmpty()) { "不是 PPTX：没有幻灯片" }
            val rels = pkg.text(PRESENTATION_RELS) ?: error("PPTX 缺少 presentation.xml.rels")
            val byId = RELATIONSHIP.findAll(rels).associateBy { attr(it.value, "Id") }
            val names = pkg.names().toSet()
            return entries.map { entry ->
                val id = slideRelation(entry).second
                val path = slideTarget(byId[id]?.value ?: error("找不到幻灯片关系：$id"))
                require(path in names) { "幻灯片部件不存在：$path" }
                path
            }
        }
        // Retain support for minimal packages without presentation metadata.
        val parts = pkg.names().mapNotNull { name -> SLIDE.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()?.let { it to name } }
        require(parts.isNotEmpty()) { "不是 PPTX：没有幻灯片" }
        return parts.sortedBy { it.first }.map { it.second }
    }

    fun replace(pptx: ByteArray, find: String, replacement: String): Replaced {
        require(find.isNotEmpty()) { "查找内容不能为空" }
        val pkg = OoxmlPackage.read(pptx)
        val changes = ChangePreview.Builder()
        val count = replaceSlideText(pkg, listOf(find to replacement), changes)
        return Replaced(if (count > 0) pkg.toBytes() else pptx, count, changes.build())
    }

    fun fillTemplate(pptx: ByteArray, values: Map<String, String>): Filled {
        val pkg = OoxmlPackage.read(pptx)
        val count = replaceSlideText(pkg, values.map { (key, value) -> "{{$key}}" to value })
        val remaining = slides(pkg).asSequence().flatMap { paragraphs(pkg.text(it).orEmpty()) }
            .flatMap { PLACEHOLDER.findAll(it) }.map { it.value }.distinct().toList()
        return Filled(if (count > 0) pkg.toBytes() else pptx, count, remaining)
    }

    private fun replaceSlideText(
        pkg: OoxmlPackage, pairs: List<Pair<String, String>>, changes: ChangePreview.Builder? = null,
    ): Int {
        var total = 0
        val seen = hashSetOf<String>()
        for ((i, name) in slides(pkg).withIndex()) {
            if (!seen.add(name)) continue
            val original = pkg.text(name) ?: continue
            var xml = original
            for ((find, replacement) in pairs) {
                val (next, count) = DocxEditor.replaceInXml(xml, find, replacement, DocxEditor.SLIDE_TEXT, changes, "第 ${i + 1} 页 · ")
                xml = next
                total += count
            }
            if (xml != original) pkg.put(name, xml)
        }
        return total
    }

    /** Duplicates a slide in presentation order and registers every new slide package part. */
    fun duplicateSlide(pptx: ByteArray, slide: Int, copies: Int = 1): Duplicated {
        require(copies in 1..20) { "copies 需要 1..20" }
        val pkg = OoxmlPackage.read(pptx)
        val presentation = pkg.text(PRESENTATION) ?: error("不是 PPTX：缺少 $PRESENTATION")
        val rels = pkg.text(PRESENTATION_RELS) ?: error("PPTX 缺少 presentation.xml.rels")
        val types = checkNotNull(pkg.text(OoxmlPackage.CONTENT_TYPES))
        val (entries, start) = slideList(presentation)
        require(slide in 1..entries.size) { "slide 超出范围：共有 ${entries.size} 页，页码从 1 起" }
        require(entries.size + copies <= 300) { "幻灯片总页数不能超过 300（当前 ${entries.size} 页）" }
        val source = entries[slide - 1]
        val (relAttribute, sourceRelId) = slideRelation(source)
        val relationships = RELATIONSHIP.findAll(rels).toList()
        val sourceRel = relationships.singleOrNull { attr(it.value, "Id") == sourceRelId } ?: error("找不到唯一的幻灯片关系：$sourceRelId")
        val sourcePath = slideTarget(sourceRel.value)
        val sourceBytes = pkg.bytes(sourcePath) ?: error("幻灯片部件不存在：$sourcePath")
        val sourceRelsPath = "ppt/slides/_rels/${sourcePath.substringAfterLast('/')}.rels"
        val copiedRels = pkg.text(sourceRelsPath)?.let { xml ->
            RELATIONSHIP.replace(xml) { match ->
                if (attr(match.value, "Type")?.endsWith("/notesSlide") == true) "" else match.value
            }.toByteArray(Charsets.UTF_8)
        }
        val slideRelType = checkNotNull(attr(sourceRel.value, "Type"))
        val overrideTag = OVERRIDE.find(types)?.groupValues?.get(1) ?: "Override"
        val occupied = pkg.names().toMutableSet().apply {
            addAll(OVERRIDE.findAll(types).mapNotNull { attr(it.value, "PartName")?.removePrefix("/") })
            addAll(relationships.mapNotNull { runCatching { slideTarget(it.value) }.getOrNull() })
        }
        val relIds = relationships.mapNotNull { attr(it.value, "Id") }.toMutableSet()
        val ids = entries.map { attr(it.value, "id")?.toLongOrNull()?.takeIf { id -> id in 0..MAX_SLIDE_ID } ?: error("无效的幻灯片 ID") }
        var nextId = maxOf(ids.max(), 255L) + 1
        require(nextId + copies - 1 <= MAX_SLIDE_ID) { "幻灯片 ID 已用尽" }
        var partNumber = 1
        var relationshipNumber = 1
        val addedEntries = StringBuilder()
        val addedRels = StringBuilder()
        val addedTypes = StringBuilder()
        repeat(copies) {
            var newPath: String
            var newRelsPath: String
            do {
                newPath = "ppt/slides/slide$partNumber.xml"
                newRelsPath = "ppt/slides/_rels/slide${partNumber++}.xml.rels"
            } while (newPath in occupied || newRelsPath in occupied)
            pkg.add(newPath, sourceBytes)
            if (copiedRels != null) pkg.add(newRelsPath, copiedRels)
            var relId: String
            do { relId = "rId${relationshipNumber++}" } while (!relIds.add(relId))
            addedEntries.append("<${source.groupValues[1]} id=\"${nextId++}\" $relAttribute=\"$relId\"/>")
            addedRels.append("<${sourceRel.groupValues[1]} Id=\"$relId\" Type=\"$slideRelType\" Target=\"${newPath.removePrefix("ppt/")}\"/>")
            addedTypes.append("<$overrideTag PartName=\"/$newPath\" ContentType=\"$SLIDE_CONTENT_TYPE\"/>")
        }
        val insertAt = start + source.range.last + 1
        pkg.put(PRESENTATION, presentation.replaceRange(insertAt, insertAt, addedEntries))
        pkg.put(PRESENTATION_RELS, appendChildren(rels, "Relationships", addedRels.toString()))
        pkg.put(OoxmlPackage.CONTENT_TYPES, appendChildren(types, "Types", addedTypes.toString()))
        return Duplicated(pkg.toBytes(), copies, entries.size + copies)
    }

    private fun emptyElement(local: String) = Regex("""<((?:[\w.-]+:)?$local)(?=\s|/?>)[^>]*?(?:\s*/>|>\s*</\1\s*>)""")

    private fun attr(tag: String, name: String): String? =
        Regex("""\s${Regex.escape(name)}\s*=\s*(['"])(.*?)\1""", RegexOption.DOT_MATCHES_ALL).find(tag)?.groupValues?.get(2)

    private fun appendChildren(xml: String, root: String, children: String): String {
        val end = Regex("""</(?:[\w.-]+:)?$root\s*>""").findAll(xml).lastOrNull() ?: error("PPTX 缺少 $root 结束标签")
        return xml.replaceRange(end.range.first, end.range.first, children)
    }

    private fun paragraphs(xml: String): Sequence<String> {
        val d = DocxEditor.SLIDE_TEXT
        return d.paragraph.findAll(xml).map { p -> d.run.findAll(p.value).joinToString("") { DocxEditor.unescape(it.groupValues[2]) } }
    }

    /** Slide texts in presentation order, one line per paragraph. */
    fun text(pptx: ByteArray): String {
        val pkg = OoxmlPackage.read(pptx)
        return slides(pkg).mapIndexed { i, name ->
            "--- 第 ${i + 1} 页 ---\n${paragraphs(pkg.text(name).orEmpty()).joinToString("\n")}"
        }.joinToString("\n")
    }
}
