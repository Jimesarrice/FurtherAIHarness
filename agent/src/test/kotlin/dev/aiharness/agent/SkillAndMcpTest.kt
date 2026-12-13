package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SkillAndMcpTest {

    @Test
    fun builtInSkillsArePortableAndUnique() {
        val ids = SkillCatalog.builtIn.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(SkillCatalog.builtIn.none { it.id == "shell" || it.id == "bash" })
        assertTrue(SkillCatalog.builtIn.any { it.id == "workspace" })
        assertTrue(SkillCatalog.builtIn.any { it.id == "deepseek" })
    }

    @Test
    fun apkDevelopmentSkillIsBuiltInAndKeepsSystemInstallDistinct() {
        val skill=SkillCatalog.byId("apk-development")!!
        assertTrue(skill in SkillCatalog.standard())
        assertFalse(skill in SkillCatalog.minimal())
        assertTrue(skill.tools.containsAll(setOf("apk_toolchain_prepare","termux_prepare","apk_development_guide","apk_build","apk_install","apk_app_status","apk_run")))
        assertTrue(skill.instructions.contains("INSTALL_REQUESTED"))
        assertTrue(skill.instructions.contains("allow-external-apps=true"))
        assertTrue(SkillCatalog.renderForPrompt(listOf(skill)).contains("失败则修复"))
    }

    @Test
    fun selectedSkillsIncludeCustomEntries() {
        val custom = CustomSkill(
            id = "mine",
            name = "我的 Skill",
            description = "自定义流程",
            instructions = "先读文档再写入",
            tools = listOf("doc_read"),
        )
        val selected = SkillCatalog.selected(setOf("core", "custom:mine"), listOf(custom))
        assertEquals(listOf("core", "custom:mine"), selected.map { it.id })
    }

    @Test
    fun customSkillCodecRoundTripsAndSkipsInvalid() {
        val raw = CustomSkillCodec.encode(
            listOf(CustomSkill("a", "A", "d", "i", listOf("calculate")))
        )
        val decoded = CustomSkillCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals("A", decoded.single().name)
        assertTrue(CustomSkillCodec.decode("""[{"id":"x"}]""").isEmpty())
        assertTrue(CustomSkillCodec.decode("not json").isEmpty())
    }

    @Test
    fun authoringToolsCreateSkillAndMcp() = runTest {
        var skill: CustomSkill? = null
        var server: McpServerConfig? = null
        val skillTool = AuthoringTools.skillCreate { skill = it }
        val mcpTool = AuthoringTools.mcpAdd { server = it }

        val skillResult = skillTool.executor.execute(
            """{"name":"复盘","description":"每周复盘","instructions":"先列事实再列行动","tools":["doc_read"]}"""
        )
        assertFalse(skillResult.isError)
        assertEquals("复盘", skill?.name)
        assertEquals(listOf("doc_read"), skill?.tools)

        val mcpResult = mcpTool.executor.execute(
            """{"name":"Docs","url":"http://127.0.0.1:9000/mcp","apiKey":"k"}"""
        )
        assertFalse(mcpResult.isError)
        assertEquals("http://127.0.0.1:9000/mcp", server?.url)

        assertTrue(skillTool.executor.execute("""{"name":""}""").isError)
        assertTrue(mcpTool.executor.execute("""{"name":"x","url":"file:///tmp"}""").isError)
    }

    @Test
    fun mcpDiscoveryAuthorizesEachStepBeforeTransport() = runTest {
        val server = McpServerConfig("fixture", "Fixture", "https://mcp.example/rpc", "fixture-key")
        for (permitted in 0..2) {
            val events = mutableListOf<String>()
            var checks = 0
            val client = McpHttpClient(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val body = Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()
                val method = Json.parseToJsonElement(body).jsonObject.getValue("method").jsonPrimitive.content
                events += "send:$method"
                assertEquals("Bearer fixture-key", request.header("Authorization"))
                val payload = if (method == "initialize") """{"result":{}}"""
                    else """{"result":{"tools":[{"name":"fixture_read","description":"Fixture"}]}}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(payload.toResponseBody()).build()
            }.build())
            val tools = client.listTools(server) { method ->
                events += "check:$method"
                ++checks <= permitted
            }
            assertEquals(when (permitted) {
                0 -> listOf("check:initialize")
                1 -> listOf("check:initialize", "send:initialize", "check:tools/list")
                else -> listOf("check:initialize", "send:initialize", "check:tools/list", "send:tools/list")
            }, events)
            assertEquals(if (permitted == 2) listOf("fixture_read") else emptyList(), tools.map { it.name })
        }
    }

    @Test
    fun mcpConfigCodecDropsInvalidUrls() {
        val raw = McpConfigCodec.encode(
            listOf(
                McpServerConfig("m1", "Docs", "http://127.0.0.1:9000/mcp", "k"),
                McpServerConfig("bad", "Bad", "file:///tmp/x"),
            )
        )
        val decoded = McpConfigCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals("Docs", decoded.single().name)
        assertEquals("k", decoded.single().apiKey)
    }
}
