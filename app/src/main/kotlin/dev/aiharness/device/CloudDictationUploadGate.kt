package dev.aiharness.device

import java.net.URI

/**
 * In-memory admission for raw-audio uploads, not for sending recognized text to chat or elsewhere.
 * The host must invalidate on stop/cancel/leave and activate anew on every page entry or chat switch,
 * even for the same chat. The producer must attach the new capture identity to the actual capture,
 * not recover it from whichever consent happens to be current when an utterance arrives.
 *
 * Operations are synchronized and never perform I/O or suspend. Admission is advisory: the client
 * transport must enforce the same recipient, configuration and lifecycle/cancellation at handoff.
 * It must not call a route-resolving transcribe API that can substitute a target after admission.
 * Invalidation cannot retract bytes already uploaded.
 */
internal class CloudDictationUploadGate {
    class Activation internal constructor(val chatId: String)
    class CaptureIdentity internal constructor()

    /**
     * Non-secret opaque identity of the exact effective request configuration. The trusted host
     * must independently obtain it from the actual configuration before every handoff. Preserve
     * identity across reads of one unchanged configuration; issue a fresh identity on any change
     * (including credentials or the full request URL, even if the displayed origin stays the same)
     * and never reuse a prior identity on rollback. Do not derive it from the display fields.
     */
    class ConfigurationIdentity

    enum class RouteKind { MODEL, FIXED_OPERATION }

    /** Display-safe provider and route labels plus a normalized origin supplied by the host. */
    data class DisplayedRecipient(
        val provider: String,
        val routeKind: RouteKind,
        val modelOrOperation: String,
        val origin: String,
    ) {
        init {
            val uri = runCatching { URI(origin) }.getOrNull()
            require(uri != null && (uri.scheme == "https" || uri.scheme == "http") && uri.host != null &&
                uri.rawUserInfo == null && uri.rawPath == "" && uri.rawQuery == null && uri.rawFragment == null
            ) { "Expected a display-safe origin, not a request URL" }
            require(provider.isNotBlank() && modelOrOperation.isNotBlank())
        }
    }

    data class Recipient(val display: DisplayedRecipient, val configuration: ConfigurationIdentity)
    class Proposal internal constructor(val display: DisplayedRecipient, val capture: CaptureIdentity)

    private class Attempt(val proposal: Proposal, val recipient: Recipient) {
        var confirmed = false
        var lastOrdinal = -1L
    }

    private var active: Activation? = null
    private var attempt: Attempt? = null

    @Synchronized
    fun activate(chatId: String): Activation = Activation(chatId).also {
        active = it
        attempt = null
    }

    @Synchronized
    fun isCurrentActivation(activation: Activation): Boolean = active === activation

    /** Replaces even an equal proposal; an unknown target clears the current attempt. */
    @Synchronized
    fun propose(activation: Activation, recipient: Recipient?): Proposal? {
        if (active !== activation) return null
        attempt = recipient?.let { Attempt(Proposal(it.display, CaptureIdentity()), it) }
        return attempt?.proposal
    }

    /** Call only for explicit positive consent on this exact proposal and displayed recipient. */
    @Synchronized
    fun confirm(activation: Activation, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        val current = attempt ?: return false
        if (active !== activation || current.proposal !== proposal || current.confirmed ||
            proposal.display != displayed
        ) return false
        current.confirmed = true
        return true
    }

    @Synchronized
    fun stop(activation: Activation, proposal: Proposal) {
        if (active === activation && attempt?.proposal === proposal) attempt = null
    }

    @Synchronized
    fun leave(activation: Activation) {
        if (active === activation) {
            active = null
            attempt = null
        }
    }

    /** Side-effect-free preflight before observing a freshly resolved recipient. Not admission. */
    @Synchronized
    fun canConsiderAudioUpload(activation: Activation, actualCapture: CaptureIdentity?, ordinal: Long): Boolean =
        eligibleAttempt(activation, actualCapture, ordinal) != null

    /**
     * Check the actual capture and independently re-read target, never a fallback or cached
     * consent snapshot. A current, fresh utterance with an unknown or changed target revokes the
     * attempt. Ordinals are non-negative and strictly increasing per capture; gaps are allowed.
     * Stale calls cannot consume an ordinal or revoke a replacement attempt.
     */
    @Synchronized
    fun admitAudioUpload(
        activation: Activation,
        actualCapture: CaptureIdentity?,
        actualRecipient: Recipient?,
        ordinal: Long,
    ): Boolean {
        val current = eligibleAttempt(activation, actualCapture, ordinal) ?: return false
        if (actualRecipient != current.recipient) {
            attempt = null
            return false
        }
        current.lastOrdinal = ordinal
        return true
    }

    // Called only under this gate's monitor.
    private fun eligibleAttempt(activation: Activation, capture: CaptureIdentity?, ordinal: Long): Attempt? =
        attempt?.takeIf {
            active === activation && it.confirmed && it.proposal.capture === capture && ordinal > it.lastOrdinal
        }
}
