package dev.aiharness.feature.chat

import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Records metadata only. Failure to write the authorization is a denial. */
fun interface LocalContentAudit {
    suspend fun record(sessionId: String, destination: String, sources: Set<LocalContentSource>, decision: String)
}

internal data class PrivacySnapshot(
    val mode: LocalContentPrivacy,
    val revision: Long = 0,
    val explicitlySelected: Boolean = false,
    val readable: Boolean = true,
)

internal fun AppSettings.privacySnapshot() =
    PrivacySnapshot(localContentPrivacy, localContentPrivacyRevision, localContentPrivacyExplicit, localContentPrivacyReadable)

internal enum class PrivacyBlock(val resource: Int, val fallback: String) {
    LOCAL_ONLY(dev.aiharness.core.ui.R.string.privacy_block_local_only, "当前选择了「仅端侧处理」。本次操作需要向设备外发送本地内容，已停止。"),
    DECLINED(dev.aiharness.core.ui.R.string.privacy_block_declined, "你已拒绝本次发送。"),
    TIMEOUT(dev.aiharness.core.ui.R.string.privacy_block_timeout, "授权确认超时，本次未发送。"),
    UNAVAILABLE(dev.aiharness.core.ui.R.string.privacy_block_unavailable, "无法显示授权确认，本次未发送。"),
    AUDIT(dev.aiharness.core.ui.R.string.privacy_block_audit, "无法保存授权记录，本次未发送。请检查设备存储空间。"),
    CHANGED(dev.aiharness.core.ui.R.string.privacy_block_changed, "隐私设置或发送目标已变化，请重新确认后再试。"),
    READ(dev.aiharness.core.ui.R.string.privacy_block_read, "无法读取隐私设置，本次未发送。请稍后重试。"),
}

internal class LocalContentGate(
    private val sessionId: String,
    private val destination: String,
    private val audit: LocalContentAudit?,
    private val mode: LocalContentPrivacy = LocalContentPrivacy.ASK,
    private val onward: Boolean = false,
    private val requiresFreshConsent: Boolean = false,
    private val readMode: suspend () -> PrivacySnapshot = { PrivacySnapshot(mode) },
    private val confirm: suspend (Set<LocalContentSource>) -> Boolean,
) {
    suspend fun authorize(sources: Set<LocalContentSource>, expected: PrivacySnapshot? = null): Boolean =
        rejection(sources, expected) == null

    /** Return the reason for this request only; concurrent calls must not share a last-error field. */
    suspend fun rejection(sources: Set<LocalContentSource>, expected: PrivacySnapshot? = null): PrivacyBlock? {
        if (sources.isEmpty()) return null
        val writer = audit ?: return PrivacyBlock.AUDIT
        val snapshot = readMode()
        if (!snapshot.readable) return PrivacyBlock.READ
        if (expected != null && snapshot != expected) return PrivacyBlock.CHANGED
        val decision = when {
            snapshot.mode == LocalContentPrivacy.LOCAL_ONLY -> "denied"
            snapshot.mode == LocalContentPrivacy.ASK || requiresFreshConsent ||
                (onward && !snapshot.explicitlySelected) -> ask(writer, sources)
            else -> "approved"
        }
        if (!record(writer, sources, decision)) return PrivacyBlock.AUDIT
        return when (decision) {
            "approved" -> {
                val current = readMode()
                when {
                    !current.readable -> PrivacyBlock.READ
                    current != snapshot -> PrivacyBlock.CHANGED
                    else -> null
                }
            }
            "timeout" -> PrivacyBlock.TIMEOUT
            "denied" -> if (snapshot.mode == LocalContentPrivacy.LOCAL_ONLY) PrivacyBlock.LOCAL_ONLY else PrivacyBlock.DECLINED
            else -> PrivacyBlock.UNAVAILABLE
        }
    }

    private suspend fun ask(writer: LocalContentAudit, sources: Set<LocalContentSource>): String = try {
        when (withTimeoutOrNull(120_000) { confirm(sources) }) {
            true -> "approved"
            false -> "denied"
            null -> "timeout"
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) { runCatching { writer.record(sessionId, destination, sources, "cancelled") } }
        throw e
    } catch (_: Exception) {
        "unavailable"
    }

    private suspend fun record(writer: LocalContentAudit, sources: Set<LocalContentSource>, decision: String): Boolean = try {
        writer.record(sessionId, destination, sources, decision)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

internal const val LOCAL_CONTENT_BLOCKED = "本次外发未获授权，未执行。"

/** A foreground action launched from settings, not from an agent turn. */
class SettingsOutboundPrivacy @javax.inject.Inject constructor(
    private val store: dev.aiharness.core.data.settings.SettingsStore,
    private val audit: LocalContentAudit,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
) {
    fun mediaRequest(confirm: suspend (String) -> Boolean) = dev.aiharness.core.engine.OutboundPrivacy(
        setOf(LocalContentSource.CLOUD_FILES), context.getString(dev.aiharness.core.ui.R.string.s7_privacy_blocked),
    ) { recipient, _, sources ->
        val gate = LocalContentGate("settings:media", recipient.label, audit, onward = true,
            requiresFreshConsent = recipient.requiresFreshConsent, readMode = { store.settings.first().privacySnapshot() },
        ) { confirm(recipient.label) }
        gate.rejection(sources)?.let { throw dev.aiharness.core.engine.OutboundPrivacyDenied(context.getString(it.resource)) }
        true
    }
}
