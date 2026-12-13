package dev.aiharness.agent

/**
 * 简化 HTML 正文抽取（计划书 §4.6、08 分册 §3，R14）。
 *
 * 去 script/style/noscript 块 → 去标签 → 解码实体 → 折叠空白；单独抽取 title。
 * 完整 Readability（内容评分/噪点剔除）属后续 refinement；本抽取器为可用核心。
 */
object HtmlExtractor {

    private val scriptStyle = Regex("<(script|style|noscript)[^>]*>.*?</\\1>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val titleRe = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val tagRe = Regex("<[^>]*>")
    private val wsRe = Regex("[ \\t\\x0B\\f\\r]+")
    private val blankLinesRe = Regex("\\n{3,}")

    fun extractTitle(html: String): String? =
        titleRe.find(html)?.groupValues?.get(1)?.let { decodeEntities(stripTags(it)).trim() }?.ifBlank { null }

    /** HTML → 纯文本（去脚本/样式/标签，解码实体，折叠空白）。 */
    fun toText(html: String): String {
        var s = scriptStyle.replace(html, " ")
        // 块级标签转为换行，保留段落结构
        s = s.replace(Regex("</(p|div|section|article|li|h[1-6]|tr|br)>", RegexOption.IGNORE_CASE), "\n")
        s = s.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        s = stripTags(s)
        s = decodeEntities(s)
        s = wsRe.replace(s, " ")
        s = s.lines().joinToString("\n") { it.trim() }
        s = blankLinesRe.replace(s, "\n\n")
        return s.trim()
    }

    private fun stripTags(s: String): String = tagRe.replace(s, "")

    private fun decodeEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
}