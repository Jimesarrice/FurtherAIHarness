package dev.aiharness.engine.local

import dev.aiharness.core.engine.FinishReason

/** Optional diagnostics callback. Implementations should return promptly and keep samples private. */
fun interface MalformedCallSink {
    fun onDropped(sample: DroppedCallSample)
}

/** The untrimmed parser buffer inside the tool wrapper, after reasoning has been split off. */
data class DroppedCallSample(
    val rawText: String,
    val reason: DroppedCallReason,
    val format: DroppedCallFormat,
    val explicitCloseSeen: Boolean,
    /** Null if the drop happened during streaming, before the terminal reason was known. */
    val finishReason: FinishReason?,
    /** Original length in Kotlin String units (UTF-16 code units). */
    val totalCharLength: Int,
    val truncated: Boolean,
)

enum class DroppedCallReason {
    PARSE_FAILED,
    CAPTURE_INTERRUPTED_BY_THINKING,
    UNTERMINATED_AT_STOP,
    UNTERMINATED_NOT_STOPPED,
    EMPTY_OR_PARTIAL_TAIL,
}

enum class DroppedCallFormat { JSON, XML, OTHER, UNKNOWN }
