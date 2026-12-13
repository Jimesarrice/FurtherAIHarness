package dev.aiharness.core.engine

/**
 * Unwired result reducer for already typed, in-memory cloud dictation input. No wire semantics.
 * One owner thread (or a serialized caller) must bind the [Token] from [begin] to that capture
 * and apply returned events in the same serialized operation. [SpeechInputSession] still owns
 * draft state and must be cancelled by its owner when that capture is revoked or replaced.
 *
 * Text limits count UTF-16 code units (String.length). Finals are retained only as a bounded
 * exact-replay ledger for the open capture. No content survives in the gate after termination.
 */
internal class RealtimeDictationResultGate(
    private val maxIndices: Int = MAX_INDICES,
    private val maxUpdates: Int = MAX_UPDATES,
    private val maxFinalUnits: Int = MAX_FINAL_UNITS,
    private val route: SpeechInputRoute = SpeechInputRoute.CLOUD,
) {
    class Token internal constructor()

    sealed interface Inbound {
        sealed interface Text : Inbound {
            val index: Int
            val text: String
        }

        data class Partial(override val index: Int, override val text: String) : Text
        data class Final(override val index: Int, override val text: String) : Text
        data object CleanEnd : Inbound
        data object AbnormalEof : Inbound
        data object SourceFailure : Inbound
    }

    private class Capture(val token: Token) {
        val finals = mutableListOf<String>()
        var finalUnits = 0
        var partial: String? = null
        var updates = 0
    }

    private var current: Capture? = null

    /** Replace any open capture immediately; previously issued tokens can never be reused. */
    fun begin(): Token = Token().also { current = Capture(it) }

    /** Stop and Cancel both revoke immediately in this slice; no drain or terminal event. */
    fun revoke(token: Token): Boolean {
        if (current?.token !== token) return false
        current = null
        return true
    }

    /** A clean end needs an explicit nonblank final and no unresolved index, even after a clear. */
    fun onResult(token: Token, inbound: Inbound): SpeechInputEvent? {
        val capture = current ?: return null
        if (capture.token !== token) return null
        return when (inbound) {
            is Inbound.Text -> onText(capture, inbound)
            Inbound.CleanEnd -> if (capture.finals.isNotEmpty() && capture.partial == null) {
                current = null
                SpeechInputEvent.Completed
            } else {
                fail()
            }
            Inbound.AbnormalEof, Inbound.SourceFailure -> fail()
        }
    }

    private fun onText(capture: Capture, inbound: Inbound.Text): SpeechInputEvent? {
        val index = inbound.index
        val text = inbound.text
        val next = capture.finals.size
        // Count duplicates too, so replays cannot bypass the work limit.
        if (++capture.updates > maxUpdates || index !in 0 until maxIndices ||
            index > next || text.length > MAX_TEXT_UNITS
        ) return fail()

        return when (inbound) {
            is Inbound.Partial -> when {
                index < next -> fail()
                text == capture.partial -> null
                else -> {
                    capture.partial = text
                    SpeechInputEvent.Partial(index, text, route)
                }
            }
            is Inbound.Final -> when {
                index < next -> if (text == capture.finals[index]) null else fail()
                text.isBlank() || capture.finalUnits + text.length > maxFinalUnits -> fail()
                else -> {
                    capture.finals.add(text)
                    capture.finalUnits += text.length
                    capture.partial = null
                    SpeechInputEvent.Final(index, text, route)
                }
            }
        }
    }

    private fun fail(): SpeechInputEvent.Failed {
        current = null
        return SpeechInputEvent.Failed("realtime_dictation_result_invalid")
    }

    private companion object {
        const val MAX_INDICES = 32
        const val MAX_TEXT_UNITS = 1_024
        const val MAX_FINAL_UNITS = 4_096
        const val MAX_UPDATES = 256
    }
}
