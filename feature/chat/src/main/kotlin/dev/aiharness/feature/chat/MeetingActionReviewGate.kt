package dev.aiharness.feature.chat

import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionParseException
import dev.aiharness.core.workspace.MeetingActionResponseParser
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import java.util.Collections.unmodifiableList

/**
 * Single-owner, in-memory gate. Serialize calls on the chat page's owner thread. Activate on every
 * entry (including returns to the same chat), deactivate on exit, and cancel on known source
 * replacement. Neither an activation nor a request is identified by text or reusable across entries.
 */
internal class MeetingActionReviewGate {
    class Activation internal constructor(val sessionId: String)
    class Request internal constructor()

    private class Pending(val request: Request, val original: MeetingTranscriptSnapshot)

    private var active: Activation? = null
    // Belongs only to active; replacing or dropping that activation clears the request.
    private var pending: Pending? = null

    fun activate(sessionId: String): Activation = Activation(sessionId).also {
        pending = null
        active = it
    }

    fun deactivate(activation: Activation) {
        if (active !== activation) return
        pending = null
        active = null
    }

    fun begin(activation: Activation, original: MeetingTranscriptSnapshot): Request? {
        if (active !== activation) return null
        return Request().also { pending = Pending(it, original) }
    }

    fun cancel(request: Request) {
        if (pending?.request === request) pending = null
    }

    /**
     * One completion attempt per request. Pass the independently current page activation and a
     * freshly captured meeting snapshot (null if unavailable), not values saved by the request.
     * Returned proposals are for immediate review only; this gate caches neither raw responses nor
     * results. Exact evidence proves occurrence, not entailment, and a proposal is not consent.
     */
    fun complete(
        request: Request,
        currentActivation: Activation?,
        currentSnapshot: MeetingTranscriptSnapshot?,
        rawResponse: String,
    ): MeetingActionCandidates? {
        val bound = pending ?: return null
        if (bound.request !== request) return null
        pending = null
        if (currentActivation == null || active !== currentActivation ||
            currentSnapshot?.source != bound.original.source
        ) return null

        val parsed = try {
            MeetingActionResponseParser.parse(rawResponse, bound.original)
        } catch (_: MeetingActionParseException) {
            return null
        }
        return parsed.copy(candidates = unmodifiableList(parsed.candidates.map {
            it.copy(uncertainties = unmodifiableList(it.uncertainties), evidence = unmodifiableList(it.evidence))
        }))
    }
}
