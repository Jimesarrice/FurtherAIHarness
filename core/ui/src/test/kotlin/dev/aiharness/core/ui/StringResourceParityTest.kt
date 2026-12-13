package dev.aiharness.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 中英文资源键集一致性门禁（计划书 §9.1：「中英文切换无遗漏硬编码」的第一道防线）。
 *
 * 直接读磁盘上的两份 strings.xml 比对，不依赖 Android 资源运行时，
 * 因此在普通 JVM 单测里就能跑。漏译/多译/格式参数不一致都会红。
 */
class StringResourceParityTest {

    private fun resDir(): File {
        // Gradle 单测的工作目录通常是模块目录；从几个候选里找，避免依赖具体执行位置。
        val candidates = listOf(
            File("src/main/res"),
            File("core/ui/src/main/res"),
            File("../core/ui/src/main/res"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 res 目录，候选=${candidates.map { it.absolutePath }}")
    }

    private fun parse(f: File): Map<String, String> {
        assertTrue("缺少资源文件 ${f.absolutePath}", f.isFile)
        val doc = DocumentBuilderFactory.newInstance().apply {
            // 关掉外部实体解析：这是测试代码，但同样不该给 XXE 留口子。
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(f)
        val nodes = doc.getElementsByTagName("string")
        val out = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as org.w3c.dom.Element
            // Author names and repository addresses use Android's default-resource fallback.
            if (e.getAttribute("translatable") == "false") continue
            out[e.getAttribute("name")] = e.textContent
        }
        return out
    }

    @Test
    fun zhAndEnHaveIdenticalKeySets() {
        val dir = resDir()
        val zh = parse(File(dir, "values/strings.xml"))
        val en = parse(File(dir, "values-en/strings.xml"))
        assertTrue("中文资源为空", zh.isNotEmpty())
        assertEquals("英文缺键", emptySet<String>(), zh.keys - en.keys)
        assertEquals("英文多键", emptySet<String>(), en.keys - zh.keys)
    }

    @Test
    fun formatArgumentsMatchAcrossLocales() {
        val dir = resDir()
        val zh = parse(File(dir, "values/strings.xml"))
        val en = parse(File(dir, "values-en/strings.xml"))
        // %1$s / %1$d 这类位置参数必须两边一致，否则运行时抛 MissingFormatArgumentException。
        val re = Regex("%\\d+\\$[sd]")
        for ((k, v) in zh) {
            val a = re.findAll(v).map { it.value }.sorted().toList()
            val b = re.findAll(en.getValue(k)).map { it.value }.sorted().toList()
            assertEquals("键 $k 的格式参数不一致", a, b)
        }
    }

    @Test
    fun noEmptyTranslations() {
        val dir = resDir()
        for (loc in listOf("values", "values-en")) {
            val m = parse(File(dir, "$loc/strings.xml"))
            val blank = m.filterValues { it.isBlank() }.keys
            assertEquals("$loc 存在空翻译", emptySet<String>(), blank)
        }
    }

    @Test
    fun englishLocaleActuallyDiffersFromDefault() {
        // 防「复制一份中文当英文」：刻意同形的键排除后，必须有实质差异。
        // 白名单是**精确相等**断言，不是「包含」——新增任何一对同形译文都会让这里红，
        // 必须显式登记理由才能放行，避免白名单悄悄膨胀成漏译的遮羞布。
        val dir = resDir()
        val zh = parse(File(dir, "values/strings.xml"))
        val en = parse(File(dir, "values-en/strings.xml"))
        val same = zh.keys.filter { zh[it] == en[it] }
        val allowedSame = setOf(
            // 语言名用各自母语书写，两边本来就该同形。
            "settings_language_zh",
            "settings_language_en",
            // 纯计量单位后缀 "%1$d tokens"：token 是技术术语，中文界面同样写 tokens
            // （计划书 §4.4 原文即「请求 token 不超过此值」），不译成「令牌」。
            "settings_context_limit_value",
            // 搜索服务商为品牌名，不翻译。
            "settings_web_search_provider_tavily",
            "settings_web_search_provider_brave",
            // S11: the library names and the exact required license credit are not translated.
            "local_image_library_qwen",
            "local_image_library_mnn",
            "local_image_attribution",
        )
        assertEquals("除白名单外不应有完全相同的译文", allowedSame, same.toSet())
    }
}