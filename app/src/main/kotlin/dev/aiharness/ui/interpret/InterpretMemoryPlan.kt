package dev.aiharness.ui.interpret

/**
 * What free memory allows when interpretation opens or starts. Recognition always runs;
 * [translate] keeps the 2B model loaded beside it; [speak] adds Qwen3-TTS on top.
 */
internal data class InterpretMemoryPlan(
    val availableMb: Long,
    val translate: Boolean,
    val translateNeedMb: Long = 0,
) {
    companion object {
        /** Tests and callers that do not measure. */
        val UNCHECKED = InterpretMemoryPlan(-1, translate = true)
    }
}
