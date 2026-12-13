package dev.aiharness.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpConfigEditorTest {
    @Test
    fun structuredEditsPreserveLegacyNamesCredentialsAndUnrelatedFields() {
        val raw = """[{"id":"one","name":"Old name","url":"https://example.invalid/mcp","apiKey":"fixture-secret","future":17},{"id":"two","name":"Other","url":"file:///tmp/example","future":true},"unknown"]"""
        val existing = McpConfigCodec.decodeForEditing(raw).first()
        assertEquals(listOf("one"), McpConfigCodec.decode(raw).map { it.id })
        assertTrue(existing.enabled)
        assertEquals(emptySet(), existing.disabledTools)
        assertFalse(existing.toString().contains("fixture-secret"))

        val updated = assertNotNull(McpConfigCodec.edit(raw, "one", { it == existing }) {
            it?.copy(name = "Renamed", enabled = false, disabledTools = setOf("raw.name"))
        })
        val saved = McpConfigCodec.decodeForEditing(updated).first()
        assertEquals("fixture-secret", saved.apiKey)
        assertEquals(existing.exposedName("raw.name"), saved.exposedName("raw.name"))
        assertTrue(saved.isToolDisabled("raw.name", emptySet()))
        assertTrue(saved.isToolDisabled("legacy", setOf(saved.exposedName("legacy"))))
        assertFalse(saved.enabled)
        val before = Json.parseToJsonElement(raw).jsonArray
        val after = Json.parseToJsonElement(updated).jsonArray
        assertEquals(before.first().jsonObject["future"], after.first().jsonObject["future"])
        assertEquals(before.drop(1), after.drop(1))
        assertNull(McpConfigCodec.edit(updated, "one", { it == existing }) { null })
    }

    @Test
    fun changingEndpointRequiresExplicitCredentialHandling() {
        val original = McpServerConfig("one", "Fixture", "https://example.invalid/mcp", "fixture-secret")
        val endpoint = "https://example.invalid/other-path"
        assertTrue(McpConfigValidation.keyNeedsReview(original, endpoint, "", false))
        assertFalse(McpConfigValidation.keyNeedsReview(original, endpoint, "", true))
        assertFalse(McpConfigValidation.keyNeedsReview(original, endpoint, "replacement", false))
        assertNull(McpConfigValidation.validate(original))
        assertEquals(McpConfigIssue.URL, McpConfigValidation.validate(original.copy(url = "https://user:pass@example.invalid/mcp")))
        assertEquals(McpConfigIssue.KEY, McpConfigValidation.validate(original.copy(apiKey = "bad\nkey")))
    }

    @Test
    fun disabledServerRetainsItsExistingChatSlot() {
        val servers = (1..4).map { McpServerConfig("$it", "Fixture", "https://example.invalid/$it", enabled = it != 1) }
        assertEquals(listOf("2", "3"), McpConfigCodec.chatServers(servers).filter { it.enabled }.map { it.id })
    }
}
