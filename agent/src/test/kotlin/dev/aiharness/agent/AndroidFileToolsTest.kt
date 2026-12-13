package dev.aiharness.agent

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidFileToolsTest {

    private fun tools(): Pair<AndroidFileTools, File> {
        val root = Files.createTempDirectory("aih-files").toFile()
        return AndroidFileTools(root) to root
    }

    private fun def(tools: AndroidFileTools, name: String) = tools.definitions.first { it.name == name }

    @Test
    fun writeReadListSearchRoundTrip() = runTest {
        val (tools, _) = tools()
        val write = def(tools, "file_write").executor.execute(
            """{"path":"notes/today.md","content":"# 今天\n完成上下文探测"}"""
        )
        assertFalse(write.isError)
        val read = def(tools, "file_read").executor.execute("""{"path":"notes/today.md"}""")
        assertTrue(read.content.contains("完成上下文探测"))
        val list = def(tools, "file_list").executor.execute("""{"path":"notes"}""")
        assertTrue(list.content.contains("today.md"))
        val search = def(tools, "file_search").executor.execute("""{"query":"上下文"}""")
        assertTrue(search.content.contains("today.md:2"))
    }

    @Test
    fun pathTraversalIsRejected() = runTest {
        val (tools, _) = tools()
        for (name in listOf("file_read", "file_write", "file_list", "file_search")) {
            val args = when (name) {
                "file_write" -> """{"path":"../escape.txt","content":"x"}"""
                "file_search" -> """{"query":"x","path":"../"}"""
                else -> """{"path":"../"}"""
            }
            val result = def(tools, name).executor.execute(args)
            assertTrue(result.isError, "$name 应拒绝越界路径")
            assertTrue(result.content.contains("越界"))
        }
    }

    @Test
    fun readOnlyRootAllowsReadButNotWrite() = runTest {
        val root = Files.createTempDirectory("aih-files").toFile()
        val attach = Files.createTempDirectory("aih-attach").toFile()
        File(attach, "note.txt").writeText("attachment")
        val tools = AndroidFileTools(root, readOnlyRoots = listOf(attach))
        val attachPath = File(attach, "note.txt").absolutePath.replace('\\', '/')
        val writePath = File(attach, "x.txt").absolutePath.replace('\\', '/')
        val read = tools.definitions.first { it.name == "file_read" }
            .executor.execute("""{"path":"$attachPath"}""")
        assertTrue(read.content.contains("attachment"))
        val write = tools.definitions.first { it.name == "file_write" }
            .executor.execute("""{"path":"$writePath","content":"x"}""")
        assertTrue(write.isError)
        assertTrue(write.content.contains("只读"))
    }

    @Test
    fun viewImageSummarizesSvgAndRejectsEscape() = runTest {
        val (tools, root) = tools()
        File(root, "icon.svg").writeText(
            """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24">
               <title>图标</title><path fill="#ff0000" d="M0 0h24v24H0z"/>
               <text x="2" y="12">你好</text></svg>"""
        )
        val result = def(tools, "view_image").executor.execute("""{"path":"icon.svg"}""")
        assertFalse(result.isError)
        assertTrue(result.content.contains("类型：SVG"))
        assertTrue(result.content.contains("24×24"))
        assertTrue(result.content.contains("你好"))
        assertTrue(result.content.contains("#ff0000"))
        assertTrue(result.content.contains("![icon.svg]"))

        val escape = def(tools, "view_image").executor.execute("""{"path":"../a.svg"}""")
        assertTrue(escape.isError)
    }

    @Test
    fun oversizedReadIsTruncated() = runTest {
        val (tools, root) = tools()
        File(root, "big.txt").writeText("x".repeat(30_000))
        val read = def(tools, "file_read").executor.execute("""{"path":"big.txt"}""")
        assertTrue(read.content.contains("已截断"))
        assertTrue(read.content.length in 20_000..20_100)
        assertEquals(20_000, read.content.substringBefore("\n…").length)
    }
}
