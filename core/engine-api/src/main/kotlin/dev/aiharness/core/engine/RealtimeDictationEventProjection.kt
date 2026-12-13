package dev.aiharness.core.engine

import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.engine.SpeechInputSession.Snapshot

/**
 * Projects one synchronous delivery operation, not a snapshot stream. Pass the ID retained
 * from that capture's begin and sample immediately before and after the operation on the same
 * serialized owner. Advance the cursor after every call, even when there is no event. This
 * function is stateless: it neither detects skipped snapshots with the same net change nor
 * deduplicates a replayed pair. It supplies no history, async delivery or authorization.
 *
 * Cancel and replacement emit nothing; the caller owns invalidating any downstream draft.
 * Delivery Stop maps its actual failure, not the drain semantics of [SpeechInputEngine.Capture].
 */
internal object RealtimeDictationEventProjection {
    fun project(id: SpeechInputSession.Id, before: Snapshot, after: Snapshot): SpeechInputEvent? {
        if (before.id !== id || after.id !== id || !before.phase.active || before.failure != null) return null

        if (!after.phase.active) {
            // A terminal event clears previews but cannot add, replace or remove finals.
            if (after.finals != before.finals || after.partials.isNotEmpty()) return null
            return when (after.phase) {
                Phase.COMPLETED -> SpeechInputEvent.Completed.takeIf { after.failure == null }
                Phase.FAILED -> after.failure
                else -> null
            }
        }
        if (after.phase != before.phase || after.failure != null) return null

        if (after.finals != before.finals) {
            if (after.finals.size != before.finals.size + 1) return null
            val (index, final) = after.finals.entries.singleOrNull { it.key !in before.finals } ?: return null
            return final.takeIf {
                it.sentenceIndex == index && after.finals - index == before.finals &&
                    after.partials == before.partials - index
            }
        }

        val index = (before.partials.keys + after.partials.keys)
            .singleOrNull { before.partials[it] != after.partials[it] } ?: return null
        if (index in before.finals) return null
        val preview = after.partials[index]
        return if (preview != null) {
            preview.takeIf { it.sentenceIndex == index && it.text.isNotEmpty() }
        } else {
            // A cleared hypothesis isn't stored in the snapshot. Keep the actual route it had.
            before.partials.getValue(index).copy(text = "").takeIf { it.sentenceIndex == index }
        }
    }
}
