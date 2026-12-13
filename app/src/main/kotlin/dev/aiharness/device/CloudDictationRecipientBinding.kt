package dev.aiharness.device

import dev.aiharness.device.CloudDictationUploadGate.ConfigurationIdentity
import dev.aiharness.device.CloudDictationUploadGate.DisplayedRecipient
import dev.aiharness.device.CloudDictationUploadGate.Recipient
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * Maps observations of one effective ASR target to the gate's recipient, without resolving a route.
 * The caller must supply the exact resolved request fields and an independent credential revision
 * at proposal and handoff. Production must bind those to the final transport, including preventing
 * target substitution after admission. This helper cannot atomically read preferences or detect
 * changes that happen and revert between observations.
 */
internal class CloudDictationRecipientBinding {
    /** Resolver-owned non-secret token: reuse for one revision, replace when credentials change. */
    class CredentialIdentity

    /**
     * An immutable resolver snapshot, not a base URL or preferred provider. The label and the
     * model/operation must be non-secret display text supplied by the caller; never pass a key.
     * The discriminator distinguishes exact request variants not captured by the other fields.
     */
    data class EffectiveRequest(
        val providerId: String,
        val providerLabel: String,
        val routeKind: RouteKind,
        val modelOrOperation: String,
        val requestUrl: String,
        val credentialIdentity: CredentialIdentity,
        val routeDiscriminator: String,
    ) {
        override fun toString(): String = "EffectiveRequest(redacted)"
    }

    private class Bound(val request: EffectiveRequest, val recipient: Recipient)
    private var previous: Bound? = null

    /** Invalid or absent observations break continuity. Only the immediately preceding state is retained. */
    @Synchronized
    fun observe(request: EffectiveRequest?): Recipient? {
        previous?.let { if (it.request == request) return it.recipient }
        previous = request?.let {
            val display = display(it) ?: return@let null
            Bound(it, Recipient(display, ConfigurationIdentity()))
        }
        return previous?.recipient
    }

    private fun display(request: EffectiveRequest): DisplayedRecipient? {
        if (request.providerId.isBlank() || request.routeDiscriminator.isBlank() ||
            !providerLabel.matches(request.providerLabel) || !routeLabel.matches(request.modelOrOperation) ||
            "//" in request.modelOrOperation
        ) return null
        val origin = displayOrigin(request.requestUrl) ?: return null
        return DisplayedRecipient(request.providerLabel, request.routeKind, request.modelOrOperation, origin)
    }

    private fun displayOrigin(url: String): String? {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        // Fail closed on cleartext and URL credential/parameter channels. Never display the path.
        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null
        ) return null
        val host = uri.host ?: return null
        val port = uri.port
        val suffix = when (port) {
            -1 -> ""
            in 1..65535 -> ":$port"
            else -> return null
        }
        if ('%' in host || uri.rawAuthority != host + suffix) return null
        return "https://${host.lowercase(Locale.ROOT)}${if (port == 443) "" else suffix}"
    }

    private companion object {
        val providerLabel = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N} ._()-]*")
        val routeLabel = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*")
    }
}
