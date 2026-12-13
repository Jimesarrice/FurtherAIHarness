package dev.aiharness.device

/**
 * In-memory, one-shot connection admission. No production caller. All operations are synchronous
 * and perform no I/O. Admission does not authorize recording, audio frames, networking, fallback,
 * or sending recognized text. It does not eliminate the race between the check and future handoff.
 */
internal class RealtimeDictationConnectionGate {
    class Activation internal constructor()
    class CaptureIdentity internal constructor()

    /**
     * Non-secret identity of the effective configuration and credential generation. The trusted
     * host must obtain it independently of consent, retaining identity only while unchanged.
     * Every observed change, including rollback, requires a fresh token. The gate neither reads
     * nor retains credentials and cannot detect rollback between observations.
     */
    class ConfigurationIdentity

    class Target(val recipient: RealtimeDictationRecipient, val configuration: ConfigurationIdentity)

    /** A null route means realtime was not shown. The host reports what was actually displayed. */
    data class DisplayedRecipient(
        val origin: String,
        val model: String,
        val route: RealtimeDictationRecipient.Route?,
    )

    class Proposal internal constructor(val display: DisplayedRecipient, val capture: CaptureIdentity)

    private class Attempt(val proposal: Proposal, val target: Target) {
        var confirmed = false
    }

    private var active: Activation? = null
    private var attempt: Attempt? = null

    /** Always call anew on foreground entry, even for the same page. */
    @Synchronized
    fun activate(): Activation = Activation().also {
        active = it
        attempt = null
    }

    /** Replaces even an equal target; bind the new capture identity to the original capture. */
    @Synchronized
    fun propose(activation: Activation, target: Target): Proposal? {
        if (active !== activation) return null
        val recipient = target.recipient
        val display = DisplayedRecipient(recipient.origin, recipient.model, recipient.route)
        return Proposal(display, CaptureIdentity()).also { attempt = Attempt(it, target) }
    }

    /** Only a trusted host may call after explicit positive consent for this exact display. */
    @Synchronized
    fun confirm(activation: Activation, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        val current = currentAttempt(activation, proposal) ?: return false
        if (current.confirmed || proposal.display != displayed) return false
        current.confirmed = true
        return true
    }

    /** Reject, cancel, or stop only the matching attempt. */
    @Synchronized
    fun revoke(activation: Activation, proposal: Proposal) {
        if (currentAttempt(activation, proposal) != null) attempt = null
    }

    @Synchronized
    fun leave(activation: Activation) {
        if (active !== activation) return
        active = null
        attempt = null
    }

    /**
     * Check the original capture and complete target independently observed just before handoff,
     * not a snapshot taken from the proposal. A missing or changed target revokes only a matching
     * attempt. Success consumes the attempt atomically; even an unknown outcome cannot reopen it.
     */
    @Synchronized
    fun admit(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
    ): Boolean {
        val current = currentAttempt(activation, proposal) ?: return false
        if (current.proposal.capture !== actualCapture) return false
        if (actualTarget == null || actualTarget.recipient != current.target.recipient ||
            actualTarget.configuration !== current.target.configuration
        ) {
            attempt = null
            return false
        }
        if (!current.confirmed) return false
        attempt = null
        return true
    }

    // Called only under this gate's monitor.
    private fun currentAttempt(activation: Activation, proposal: Proposal): Attempt? =
        if (active === activation) attempt?.takeIf { it.proposal === proposal } else null
}
