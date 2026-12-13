package dev.aiharness.feature.chat

import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpConfigValidation
import dev.aiharness.agent.McpDiscoveryCatalog
import dev.aiharness.agent.McpHttpClient
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.McpToolInfo
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject

enum class McpRefreshResult { SUCCESS, BLOCKED, FAILED }

/** Explicit settings discovery reads schemas. Chat retains its own selection and execution policy. */
class McpSettingsDiscovery @Inject constructor(
    private val store: SettingsStore,
    private val audit: LocalContentAudit,
) {
    private val client = McpHttpClient()

    suspend fun refresh(
        server: McpServerConfig,
        confirm: suspend (destination: String, method: String) -> Boolean,
    ): McpRefreshResult = refreshMcpTools(server, { store.settings.first() }, audit, confirm,
        { authorize -> client.listTools(server, authorize) })
}

internal suspend fun refreshMcpTools(
    server: McpServerConfig,
    readSettings: suspend () -> AppSettings,
    audit: LocalContentAudit,
    confirm: suspend (destination: String, method: String) -> Boolean,
    listTools: suspend (authorize: suspend (String) -> Boolean) -> List<McpToolInfo>,
): McpRefreshResult {
    if (McpConfigValidation.validate(server) != null) return McpRefreshResult.FAILED
    val recipient = McpConfigValidation.authorizationTarget(server)
    suspend fun snapshot(): PrivacySnapshot {
        val settings = readSettings()
        val current = McpConfigCodec.chatServers(McpConfigCodec.decodeForEditing(settings.mcpServersJson))
            .singleOrNull { it.id == server.id }
        return settings.privacySnapshot().let { snapshot ->
            if (current?.enabled == true && current.discoveryKey == server.discoveryKey) snapshot
            else snapshot.copy(mode = LocalContentPrivacy.LOCAL_ONLY)
        }
    }
    return try {
        var blocked = false
        val tools = listTools { method ->
            val gate = LocalContentGate(
                sessionId = "settings:mcp", destination = recipient.label, audit = audit,
                onward = true, requiresFreshConsent = recipient.requiresFreshConsent, readMode = ::snapshot,
            ) { confirm(recipient.label, method) }
            gate.authorize(setOf(LocalContentSource.CLOUD_FILES)).also { if (!it) blocked = true }
        }
        if (blocked || snapshot().mode == LocalContentPrivacy.LOCAL_ONLY) McpRefreshResult.BLOCKED
        else {
            McpDiscoveryCatalog.record(server, tools)
            McpRefreshResult.SUCCESS
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        McpRefreshResult.FAILED
    }
}
