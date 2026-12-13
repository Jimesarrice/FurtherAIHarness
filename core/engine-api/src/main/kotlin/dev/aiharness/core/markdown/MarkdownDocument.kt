package dev.aiharness.core.markdown

sealed interface MarkdownNode {
    data class Heading(val level: Int, val text: String) : MarkdownNode
    data class Paragraph(val text: String) : MarkdownNode
    data class Code(val language: String, val code: String) : MarkdownNode
    data class Bullets(val ordered: Boolean, val items: List<MarkdownItem>) : MarkdownNode
    data class Quote(val text: String) : MarkdownNode
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownNode
    data object Rule : MarkdownNode
    data class Image(val alt: String, val source: String) : MarkdownNode
}

data class MarkdownItem(
    val text: String,
    val level: Int,
    val marker: String,
    val checked: Boolean? = null,
)

private val fencePattern = Regex("""^\s*(```+|~~~+)\s*([^\s`]*)""")
private val headingPattern = Regex("""^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
private val rulePattern = Regex("""^\s{0,3}([-*_])(?:\s*\1){2,}\s*$""")
private val listPattern = Regex("""^(\s*)([-*+]|\d+[.)])\s+(.*)$""")
private val taskPattern = Regex("""^\[([ xX])]\s+(.*)$""")
private val imagePattern = Regex("""!\[([^\]]*)]\(\s*<?([^)\s>]+)>?(?:\s+"[^"]*")?\s*\)""")
private val tableSeparator = Regex("""^:?-{3,}:?$""")

fun parseMarkdownDocument(source: String): List<MarkdownNode> {
    val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = ArrayList<MarkdownNode>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) {
            i++
            continue
        }
        val fence = fencePattern.find(line)
        if (fence != null) {
            val marker = fence.groupValues[1]
            val language = fence.groupValues[2]
            val body = ArrayList<String>()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith(marker.take(3))) {
                body += lines[i]
                i++
            }
            if (i < lines.size) i++
            blocks += MarkdownNode.Code(language, body.joinToString("\n"))
            continue
        }
        val heading = headingPattern.find(line)
        if (heading != null) {
            blocks += MarkdownNode.Heading(heading.groupValues[1].length, heading.groupValues[2])
            i++
            continue
        }
        if (rulePattern.matches(line)) {
            blocks += MarkdownNode.Rule
            i++
            continue
        }
        if (line.trimStart().startsWith(">")) {
            val quote = ArrayList<String>()
            while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                quote += lines[i].trimStart().removePrefix(">").removePrefix(" ")
                i++
            }
            blocks += MarkdownNode.Quote(quote.joinToString("\n"))
            continue
        }
        if (isTableStart(lines, i)) {
            val headers = splitTableRow(lines[i])
            i += 2
            val rows = ArrayList<List<String>>()
            while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                rows += splitTableRow(lines[i])
                i++
            }
            blocks += MarkdownNode.Table(headers, rows)
            continue
        }
        val list = listPattern.find(line)
        if (list != null) {
            val ordered = list.groupValues[2].first().isDigit()
            val items = ArrayList<MarkdownItem>()
            while (i < lines.size) {
                val match = listPattern.find(lines[i]) ?: break
                if (match.groupValues[2].first().isDigit() != ordered) break
                val indent = match.groupValues[1].replace("\t", "    ").length / 2
                var content = match.groupValues[3]
                var checked: Boolean? = null
                taskPattern.find(content)?.let { task ->
                    checked = task.groupValues[1].equals("x", ignoreCase = true)
                    content = task.groupValues[2]
                }
                i++
                while (i < lines.size && lines[i].isNotBlank() &&
                    listPattern.find(lines[i]) == null && lines[i].startsWith(" ")
                ) {
                    content += "\n" + lines[i].trim()
                    i++
                }
                items += MarkdownItem(
                    text = content,
                    level = indent,
                    marker = if (ordered) match.groupValues[2] else bulletMarker(indent),
                    checked = checked,
                )
            }
            blocks += MarkdownNode.Bullets(ordered, items)
            continue
        }
        val image = imagePattern.matchEntire(line.trim())
        if (image != null) {
            blocks += MarkdownNode.Image(image.groupValues[1], image.groupValues[2])
            i++
            continue
        }

        val paragraph = ArrayList<String>()
        while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines, i)) {
            paragraph += lines[i]
            i++
        }
        if (paragraph.isEmpty()) {
            paragraph += line
            i++
        }
        val raw = paragraph.joinToString("\n")
        var text = raw
        val images = ArrayList<MarkdownNode.Image>()
        while (true) {
            val match = imagePattern.find(text) ?: break
            images += MarkdownNode.Image(match.groupValues[1], match.groupValues[2])
            text = text.removeRange(match.range)
        }
        if (text.isNotBlank()) blocks += MarkdownNode.Paragraph(text.trim())
        blocks += images
    }
    return blocks
}

private fun startsBlock(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    if (fencePattern.find(line) != null) return true
    if (headingPattern.find(line) != null) return true
    if (rulePattern.matches(line)) return true
    if (line.trimStart().startsWith(">")) return true
    if (listPattern.find(line) != null) return true
    if (imagePattern.matchEntire(line.trim()) != null) return true
    return isTableStart(lines, index)
}

private fun isTableStart(lines: List<String>, index: Int): Boolean {
    if (index + 1 >= lines.size || !lines[index].contains('|')) return false
    val separator = splitTableRow(lines[index + 1])
    return separator.isNotEmpty() && separator.all { tableSeparator.matches(it) }
}

private fun splitTableRow(line: String): List<String> {
    var value = line.trim()
    if (value.startsWith("|")) value = value.drop(1)
    if (value.endsWith("|")) value = value.dropLast(1)
    return value.split('|').map { it.trim() }
}

private fun bulletMarker(level: Int): String = when (level % 3) {
    0 -> "•"
    1 -> "◦"
    else -> "▪"
}
