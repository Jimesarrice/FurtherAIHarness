package dev.aiharness.engine.cloud

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeepSeekApiTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun searchRequestCarriesQueryAndAuth() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        DeepSeekApi().search(server.url("/").toString(), "sk-test", "deepseek 发布", count = 3)
        val req = server.takeRequest()
        assertEquals("/v1/tools/search", req.path)
        assertEquals("Bearer sk-test", req.getHeader("Authorization"))
        val body = req.body.readUtf8()
        assertTrue(body, body.contains("\"query\":\"deepseek 发布\""))
        assertTrue(body, body.contains("\"count\":3"))
    }

    @Test
    fun chatWithFileSendsFileBlock() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"答案"}}]}"""))
        val answer = DeepSeekApi().chatWithFile(
            server.url("/").toString(), "sk-test", "file-api-1", "总结"
        )
        assertEquals("答案", answer)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body, body.contains("\"type\":\"file\""))
        assertTrue(body, body.contains("\"file_id\":\"file-api-1\""))
    }

    @Test
    fun parsesRichModelMetadata() {
        val body = """
            {"object":"list","data":[
              {"id":"deepseek-flash","object":"model","owned_by":"deepseek","name":"DeepSeek-V4.1-Flash",
               "context_window":1048576,"max_output_tokens":393216,
               "input_modalities":["text","image"],"output_modalities":["text"],
               "effort":{"supported_levels":["low","high","max"],"default_level":"high"},
               "api_capabilities":{"anthropic_messages":{"system_prompt_update":"in-history"}}},
              {"id":"deepseek-v4-pro","name":"DeepSeek-V4-Pro","context_window":1048576,
               "max_output_tokens":393216,"input_modalities":["text"]}
            ]}
        """.trimIndent()
        val models = DeepSeekJson.parseModels(body)
        assertEquals(2, models.size)
        assertEquals("deepseek-flash", models[0].id)
        assertEquals("DeepSeek-V4.1-Flash", models[0].name)
        assertEquals(1048576L, models[0].contextWindow)
        assertEquals(listOf("text", "image"), models[0].inputModalities)
        assertEquals(listOf("low", "high", "max"), models[0].effortLevels)
        assertEquals("high", models[0].defaultEffort)
        assertEquals("in-history", models[0].systemPromptUpdate)
        assertEquals(emptyList<String>(), models[1].inputModalities - listOf("text"))
    }

    @Test
    fun parsesBalance() {
        val body = """
            {"is_available":true,"balance_infos":[
              {"currency":"USD","total_balance":"1.00","granted_balance":"0.00","topped_up_balance":"1.00"},
              {"currency":"CNY","total_balance":"9.75","granted_balance":"0.00","topped_up_balance":"9.75"}
            ]}
        """.trimIndent()
        val b = DeepSeekJson.parseBalance(body)
        assertTrue(b.available)
        assertEquals("CNY", b.currency)
        assertEquals("9.75", b.total)
    }

    @Test
    fun parsesSearchResults() {
        val body = """
            {"results":[{"rerank_score":2.35,"title":"T","url":"https://e.com","snippet":"S",
            "summary":"L","content":"C","site_name":"Site","date":"2026-01-01T00:00:00+00:00","authority":3}]}
        """.trimIndent()
        val r = DeepSeekJson.parseSearch(body)
        assertEquals(1, r.size)
        assertEquals("T", r[0].title)
        assertEquals(2.35, r[0].rerankScore!!, 0.001)
        assertEquals(3, r[0].authority)
    }

    @Test
    fun parsesOcrPages() {
        val body = """
            {"id":"ocr-1","object":"ocr.result","page_count":2,"pages":[
              {"index":0,"text":"page one","finish_reason":"stop"},
              {"index":1,"text":"page two","finish_reason":"length"}]}
        """.trimIndent()
        val o = DeepSeekJson.parseOcr(body)
        assertEquals(2, o.pageCount)
        assertEquals("page two", o.pages[1].text)
        assertEquals("length", o.pages[1].finishReason)
    }

    @Test
    fun parsesFileAndChatContent() {
        val file = """
            {"id":"file-api-1","object":"file","bytes":42,"created_at":1760000000,
             "filename":"note.txt","purpose":"user_data"}
        """.trimIndent()
        val f = DeepSeekJson.parseFile(file)
        assertEquals("note.txt", f.filename)
        assertEquals(42L, f.bytes)
        val list = DeepSeekJson.parseFileList("""{"object":"list","data":[$file]}""")
        assertEquals(1, list.size)

        val chat = """{"choices":[{"message":{"content":[{"type":"text","text":"答案"}]}}]}"""
        assertEquals("答案", DeepSeekJson.parseChatText(chat))
        assertTrue(DeepSeekJson.parseDeleted("""{"id":"f","deleted":true}"""))
        assertFalse(DeepSeekJson.parseDeleted("""{"id":"f","deleted":false}"""))
    }

    @Test
    fun extractsErrorMessage() {
        assertEquals(
            "余额不足",
            DeepSeekJson.errorMessage("""{"error":{"message":"余额不足","type":"x"}}"""),
        )
    }

    @Test
    fun rootStripsV1() {
        assertEquals("https://api.deepseek.com", DeepSeekSupport.root("https://api.deepseek.com/v1/"))
        assertEquals("https://api.deepseek.com", DeepSeekSupport.root("https://api.deepseek.com"))
        assertTrue(DeepSeekSupport.isDeepSeek("https://api.deepseek.com"))
        assertFalse(DeepSeekSupport.isDeepSeek("https://example.com"))
    }
}
