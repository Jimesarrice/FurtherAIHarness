package dev.aiharness.feature.chat

import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpDiscoveryCatalog
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.McpToolInfo
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpSettingsDiscoveryTest {
    @Test
    fun `refresh discovers new IDs even with a chat allowlist and asks for each request`() = runTest {
        val server = McpServerConfig("explicit-refresh", "Fixture", "https://example.invalid/mcp?private=example", "token-fixture")
        val settings = AppSettings(standardTools = "calculate", geekTools = "calculate",
            mcpServersJson = McpConfigCodec.encode(listOf(server)), localContentPrivacy = LocalContentPrivacy.ALLOW)
        val confirmations = mutableListOf<Pair<String, String>>()
        val decisions = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val discovered = listOf(McpToolInfo("find_document", "Fixture tool", "{}"))
        val result = refreshMcpTools(server, { settings }, LocalContentAudit { _, destination, sources, decision ->
            assertEquals("MCP · https://example.invalid", destination)
            assertEquals(setOf(LocalContentSource.CLOUD_FILES), sources)
            decisions += decision
        }, { destination, method ->
            confirmations += destination to method
            true
        }) { authorize ->
            for (method in listOf("initialize", "tools/list")) {
                assertTrue(authorize(method))
                sent += method
            }
            discovered
        }
        assertEquals(McpRefreshResult.SUCCESS, result)
        assertEquals(listOf("initialize", "tools/list"), sent)
        val expectedConfirmations: List<Pair<String, String>> = listOf(
            Pair("MCP · https://example.invalid", "initialize"),
            Pair("MCP · https://example.invalid", "tools/list"),
        )
        val actualConfirmations: List<Pair<String, String>> = confirmations.toList()
        assertEquals<List<Pair<String, String>>>(expectedConfirmations, actualConfirmations)
        assertEquals(listOf("approved", "approved"), decisions)
        assertEquals(discovered, McpDiscoveryCatalog.tools.value[server.discoveryKey])
    }

    @Test
    fun `local only and disabled servers cannot send discovery requests`() = runTest {
        val server = McpServerConfig("blocked-refresh", "Fixture", "https://example.invalid/mcp")
        for ((privacy, current) in listOf(
            LocalContentPrivacy.LOCAL_ONLY to server,
            LocalContentPrivacy.ALLOW to server.copy(enabled = false),
        )) {
            val settings = AppSettings(localContentPrivacy = privacy, mcpServersJson = McpConfigCodec.encode(listOf(current)))
            var confirmations = 0
            val result = refreshMcpTools(server, { settings }, LocalContentAudit { _, _, _, _ -> },
                confirm = { _, _ -> confirmations++; true }) { authorize ->
                assertFalse(authorize("initialize"))
                emptyList()
            }
            assertEquals(0, confirmations)
            assertEquals(McpRefreshResult.BLOCKED, result)
            assertNull(McpDiscoveryCatalog.tools.value[server.discoveryKey])
        }
    }

    @Test
    fun `configuration changed during consent prevents sending the tool list`() = runTest {
        val server = McpServerConfig("changed-refresh", "Fixture", "https://example.invalid/mcp")
        var settings = AppSettings(mcpServersJson = McpConfigCodec.encode(listOf(server)), localContentPrivacy = LocalContentPrivacy.ASK)
        val confirmations = mutableListOf<String>()
        val result = refreshMcpTools(server, { settings }, LocalContentAudit { _, _, _, _ -> },
            confirm = { _, method ->
                confirmations += method
                if (method == "tools/list") {
                    settings = settings.copy(mcpServersJson = McpConfigCodec.encode(listOf(server.copy(apiKey = "different-key"))))
                }
                true
            }) { authorize ->
                assertTrue(authorize("initialize"))
                assertFalse(authorize("tools/list"))
                emptyList()
            }
        assertEquals(McpRefreshResult.BLOCKED, result)
        assertEquals(listOf("initialize", "tools/list"), confirmations)
        assertNull(McpDiscoveryCatalog.tools.value[server.discoveryKey])
    }
}
