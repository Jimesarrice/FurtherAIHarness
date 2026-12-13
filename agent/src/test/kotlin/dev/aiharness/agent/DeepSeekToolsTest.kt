package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeepSeekToolsTest {

    private class FakeBackend : DeepSeekToolBackend {
        val calls = mutableListOf<String>()
        override suspend fun isAvailable(): Boolean = true
        override suspend fun search(query: String, count: Int, needContent: Boolean): String {
            calls += "search:$query:$count:$needContent"
            return "搜索结果"
        }

        override suspend fun fetch(url: String): String {
            calls += "fetch:$url"
            return "页面正文"
        }

        override suspend fun ocr(filePath: String, richLayout: Boolean): String {
            calls += "ocr:$filePath:$richLayout"
            return "OCR 文本"
        }

        override suspend fun analyzeFile(filePath: String, question: String, richLayout: Boolean): String {
            calls += "analyze:$filePath:$question:$richLayout"
            return "文件回答"
        }

        override suspend fun files(): String {
            calls += "files"
            return "file-1 | note.txt"
        }

        override suspend fun deleteFile(fileId: String): String {
            calls += "delete:$fileId"
            return "已删除 $fileId"
        }

        override suspend fun balance(): String {
            calls += "balance"
            return "CNY 9.71"
        }

        override suspend fun models(): String {
            calls += "models"
            return "deepseek-flash"
        }
    }

    private fun tool(name: String): ToolDefinition =
        DeepSeekTools.definitions(FakeBackend()).first { it.name == name }

    @Test
    fun `exposes all deepseek skills with unique names`() {
        val names = DeepSeekTools.definitions(FakeBackend()).map { it.name }
        assertEquals(
            listOf(
                "deepseek_search", "deepseek_fetch", "deepseek_ocr", "deepseek_file_analyze",
                "deepseek_files", "deepseek_file_delete", "deepseek_balance", "deepseek_models",
            ),
            names,
        )
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `search passes parsed arguments and clamps count`() = runTest {
        val backend = FakeBackend()
        val search = DeepSeekTools.definitions(backend).first { it.name == "deepseek_search" }
        val result = search.executor.execute("""{"query":"deepseek","count":99,"need_content":true}""")
        assertFalse(result.isError)
        assertEquals("搜索结果", result.content)
        assertEquals(listOf("search:deepseek:50:true"), backend.calls)
    }

    @Test
    fun `missing query is an error result`() = runTest {
        val result = tool("deepseek_search").executor.execute("{}")
        assertTrue(result.isError)
        assertTrue(result.content.contains("query"))
    }

    @Test
    fun `fetch requires http url`() = runTest {
        val result = tool("deepseek_fetch").executor.execute("""{"url":"file:///etc/passwd"}""")
        assertTrue(result.isError)
    }

    @Test
    fun `file deletion requires file id and is not read only`() = runTest {
        val delete = tool("deepseek_file_delete")
        assertFalse(delete.isReadOnly)
        val missing = delete.executor.execute("{}")
        assertTrue(missing.isError)
        val ok = delete.executor.execute("""{"file_id":"file-api-1"}""")
        assertFalse(ok.isError)
        assertEquals("已删除 file-api-1", ok.content)
    }

    @Test
    fun `privacy denial remains distinguishable from backend failure`() = runTest {
        val denied = object : DeepSeekToolBackend by FakeBackend() {
            override suspend fun fetch(url: String): String = throw dev.aiharness.core.engine.OutboundPrivacyDenied("denied")
        }
        val fetch = DeepSeekTools.definitions(denied).first { it.name == "deepseek_fetch" }
        kotlin.test.assertFailsWith<dev.aiharness.core.engine.OutboundPrivacyDenied> {
            fetch.executor.execute("""{"url":"https://example.org"}""")
        }
    }

    @Test
    fun `backend exception becomes tool error`() = runTest {
        val failing = object : DeepSeekToolBackend by FakeBackend() {
            override suspend fun balance(): String = error("boom")
        }
        val balance = DeepSeekTools.definitions(failing).first { it.name == "deepseek_balance" }
        val result = balance.executor.execute("{}")
        assertTrue(result.isError)
        assertTrue(result.content.contains("boom"))
    }

    @Test
    fun `read only flags protect destructive tools`() {
        val defs = DeepSeekTools.definitions(FakeBackend()).associateBy { it.name }
        assertTrue(defs.getValue("deepseek_search").isReadOnly)
        assertTrue(defs.getValue("deepseek_file_analyze").isReadOnly)
        assertTrue(defs.getValue("deepseek_files").isReadOnly)
        assertFalse(defs.getValue("deepseek_file_delete").isReadOnly)
    }
}
