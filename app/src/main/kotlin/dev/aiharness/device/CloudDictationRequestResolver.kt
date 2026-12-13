package dev.aiharness.device

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.settings.SettingsStore.AsrSettings
import dev.aiharness.device.CloudDictationRecipientBinding.CredentialIdentity
import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationRequestHandoff.BoundTransport
import dev.aiharness.device.CloudDictationRequestHandoff.ResolvedRequest
import dev.aiharness.device.CloudDictationTransportAdapter.BoundBearer
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.DEEPSEEK_ASR
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.DEEPSEEK_MULTIPART
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.OPENAI_MULTIPART
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import dev.aiharness.engine.cloud.DeepSeekSupport
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Unwired SP19E bridge. Use one instance for an attempt's proposal and fresh handoffs, then close it.
 * No retries or fallback. The mutex serializes observations, not external writers; close never waits
 * for that mutex or for storage. Repeated reads catch sampled differences, not an unseen rollback, a
 * change between stores after their last reads, or a change after resolution. Consent cannot retract
 * audio already transmitted.
 */
internal class CloudDictationRequestResolver(
    private val readSettings: suspend () -> AsrSettings?,
    private val readProviders: suspend () -> List<ProviderEntity>,
    private val readCredential: suspend (ProviderEntity) -> String?,
    private val transport: CloudDictationTransportAdapter,
    private val classifyHost: (String) -> HostKind = ::voiceHost,
) {
    internal enum class HostKind { OFFICIAL_OPENAI, OFFICIAL_DEEPSEEK, DEEPSEEK_SUBDOMAIN, OTHER }

    private data class Selection(
        val provider: ProviderEntity,
        val preferredId: String,
        val host: HostKind,
        val model: String?,
    )

    // keyRef points to a mutable vault entry, not a revision. Only the last verified comparison
    // is kept, in this instance; do not persist, stringify, or derive an identity from the key.
    private class Previous(val selection: Selection, val key: String, val effective: EffectiveRequest)
    private val publication = Any()
    private var closed = false
    private var previous: Previous? = null
    private var pending: BoundTransport? = null
    private val observations = Mutex()

    /** Permanent; drops resolver-owned key state and any still-unused binding without awaiting reads. */
    fun close() = synchronized(publication) {
        closed = true
        previous = null
        pending?.discard()
        pending = null
    }

    /** Only the non-secret snapshot leaves the resolver for proposal. */
    suspend fun resolveProposal(): EffectiveRequest? {
        val resolved = resolveFresh() ?: return null
        try {
            currentCoroutineContext().ensureActive()
            return synchronized(publication) { if (closed) null else resolved.effective }
        } finally {
            resolved.transport.discard()
        }
    }

    /** Re-read independently of consent. Consume or discard the binding before another read. */
    suspend fun resolveFresh(): ResolvedRequest? {
        if (isClosed()) return null
        return observations.withLock {
            if (isClosed()) return@withLock null
            var published = false
            var bound: BoundTransport? = null
            try {
                val context = currentCoroutineContext()
                context.ensureActive()
                val observed = readVerified() ?: return@withLock null
                bound = transport.bind(observed.effective, BoundBearer(observed.effective, observed.key))
                    ?: return@withLock null
                val resolved = ResolvedRequest(observed.effective, bound)
                synchronized(publication) {
                    context.ensureActive()
                    if (closed) return@withLock null
                    pending?.discard()
                    pending = resolved.transport
                    previous = observed
                    published = true
                    resolved
                }
            } catch (_: CancellationException) {
                throw CancellationException("Cloud dictation observation cancelled")
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null // Storage/validation failures are unavailable, never diagnostics.
            } finally {
                // A cancelled waiter never enters this block. An incomplete active read breaks continuity.
                if (!published) synchronized(publication) {
                    bound?.discard()
                    previous = null
                    pending?.discard()
                    pending = null
                }
            }
        }
    }

    private fun isClosed() = synchronized(publication) { closed }

    private suspend fun readVerified(): Previous? {
        val selected = readSelection() ?: return null
        val url = requestUrl(selected) ?: return null
        val provider = selected.provider
        if (provider.keyRef.isNullOrBlank()) return null
        if (isClosed()) return null
        val key = readCredential(provider)?.takeIf(String::isNotBlank) ?: return null
        // Bracket both vault reads with relevant config reads. One mismatch is terminal.
        if (isClosed() || readSelection() != selected || isClosed() || readCredential(provider) != key ||
            isClosed() || readSelection() != selected
        ) return null
        currentCoroutineContext().ensureActive()

        val modelOrOperation = selected.model ?: DEEPSEEK_ASR
        // Labels come from app configuration, not vault data. Refuse the exact bearer if pasted
        // into one of the fields that we would export as non-secret.
        if (key in provider.name || key in provider.id || key in modelOrOperation || key in url) return null
        val same = synchronized(publication) {
            if (closed) return null
            previous?.takeIf { it.selection == selected && it.key == key }
        }
        val effective = same?.effective ?: EffectiveRequest(
            providerId = provider.id,
            providerLabel = provider.name,
            routeKind = if (selected.model != null) RouteKind.MODEL else RouteKind.FIXED_OPERATION,
            modelOrOperation = modelOrOperation,
            requestUrl = url,
            credentialIdentity = CredentialIdentity(),
            routeDiscriminator = if (selected.model != null) OPENAI_MULTIPART else DEEPSEEK_MULTIPART,
        )
        // Wire validation happens before publication, outside the lifecycle lock.
        if (CloudDictationRecipientBinding().observe(effective) == null) return null
        return Previous(selected, key, effective)
    }

    private suspend fun readSelection(): Selection? {
        if (isClosed()) return null
        val settings = readSettings() ?: return null
        if (isClosed()) return null
        val providers = readProviders()
        val preferred = settings.audioProviderId
        val (provider, host) = if (preferred.isNotBlank()) {
            val explicit = providers.singleOrNull { it.id == preferred } ?: return null
            explicit to classifyHost(explicit.baseUrl)
        } else {
            // Same official-host candidate set as legacy ASR, but never pick a winner among
            // multiple candidates or probe credentials to choose another destination.
            providers.map { it to classifyHost(it.baseUrl) }.singleOrNull { (_, kind) ->
                kind == HostKind.OFFICIAL_OPENAI || kind == HostKind.OFFICIAL_DEEPSEEK
            } ?: return null
        }
        if (provider.apiType !in ProviderRepository.OPENAI_API_TYPES) return null
        val model = when (host) {
            HostKind.OFFICIAL_DEEPSEEK, HostKind.DEEPSEEK_SUBDOMAIN -> null
            else -> settings.asrModel
        }
        // The legacy ASR wire contract does not use custom provider headers or chat models.
        return Selection(provider.copy(headersJson = "{}", generationOptions = ProviderGenerationOptions()), preferred, host, model)
    }

    private fun requestUrl(selected: Selection): String? {
        val raw = selected.provider.baseUrl
        if (raw.length !in 1..2048) return null
        val base = parseUri(raw) ?: return null
        if (base.scheme != "https" || base.host == null || base.rawUserInfo != null ||
            base.rawQuery != null || base.rawFragment != null
        ) return null
        val path = base.rawPath
        // Only a canonical origin or a v1 base (including a safe gateway prefix). In
        // particular, a full operation, other API version, or path requiring rewrite isn't a base.
        if (path != "" && path != "/" && !VERSIONED_BASE.matches(path)) return null
        val prefix = raw.removeSuffix("/").removeSuffix("/v1")
        // Legacy DeepSeek would strip repeated /v1. Do not silently rewrite that base.
        if (selected.model == null && prefix.endsWith("/v1")) return null
        return prefix + if (selected.model != null) "/v1/audio/transcriptions" else "/v1/tools/asr"
    }

    companion object {
        private val VERSIONED_BASE = Regex("/(?:[A-Za-z0-9._~-]+/)*v1/?")

        private fun parseUri(raw: String): URI? = try { URI(raw) } catch (_: URISyntaxException) { null }

        private fun voiceHost(raw: String): HostKind = when (parseUri(raw)?.host) {
            "api.openai.com" -> HostKind.OFFICIAL_OPENAI
            "api.deepseek.com" -> HostKind.OFFICIAL_DEEPSEEK
            else -> if (DeepSeekSupport.isDeepSeek(raw)) HostKind.DEEPSEEK_SUBDOMAIN else HostKind.OTHER
        }

        /** Read-only adapters for the dedicated opt-in route, never legacy ASR. */
        fun fromRepositories(
            settings: SettingsStore,
            providers: ProviderRepository,
            transport: CloudDictationTransportAdapter,
            isEnabled: () -> Boolean,
        ) = CloudDictationRequestResolver(
            readSettings = { if (isEnabled()) settings.readCloudDictationAsrSettings() else null },
            readProviders = { providers.observeProviders().first() },
            readCredential = { withContext(Dispatchers.IO) { if (isEnabled()) providers.apiKeyFor(it) else null } },
            transport = transport,
        )
    }
}
