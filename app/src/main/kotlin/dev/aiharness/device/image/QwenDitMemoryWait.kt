package dev.aiharness.device.image

import com.scsonic.qwenimage21.QwenImage21
import dev.aiharness.engine.image.ImageDimensions
import dev.aiharness.engine.image.ImageRequest
import dev.aiharness.engine.image.ImageTier
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun qwenTextImageSize(request: ImageRequest): ImageDimensions {
    if (request.tier == ImageTier.PICO) return request.dimensions()
    val size = QwenImage21.Size.of(
        QwenImage21.Size.Ratio.valueOf(request.ratio.name), QwenImage21.Size.Tier.valueOf(request.tier.name),
    )
    return ImageDimensions(size.width, size.height)
}

internal fun qwenDitWaitHintKb(size: ImageDimensions): Long {
    // Pinned MNN 0.4.0: setImageSize floors each axis to a multiple of 32, min 256.
    fun grid(axis: Int) = (axis / 32 * 32).coerceAtLeast(256) / 16
    val imageTokens = grid(size.width).toLong() * grid(size.height)
    // Native gate = 5000 + (imageTokens + embedding shape[1]) / 2 + 400 MiB.
    // The callback receives no embedding shape. Reserve 16 MiB as a wait hint:
    // more than the 7 MiB observed on short-prompt PICO/TINY, not a length bound
    // or an admission decision. The native gate always checks current memory itself.
    return (5000 + 400 + imageTokens / 2 + 16) * 1024
}

internal fun qwenEditDitWaitHintKb(request: ImageRequest, references: List<ImageDimensions>): Long? {
    if (references.size !in 1..2 || references.size != request.references.size || request.tier == ImageTier.PICO) return null
    if (references.any { (w, h) -> w !in 1..8192 || h !in 1..8192 || w.toLong() * h > 16_000_000 }) return null

    val side = QwenImage21.Size.Tier.valueOf(request.tier.name).side.toDouble()
    val targetArea = side * side
    val referenceGrids = references.map { (w, h) ->
        val ratio = w.toDouble() / h
        val width = sqrt(targetArea * ratio)
        // Native divides by 32, rounds positive ties away from zero, then clamps to 256.
        fun grid(axis: Double) = (axis / 32).roundToInt().coerceAtLeast(8) * 2L
        grid(width) * grid(width / ratio)
    }
    // RefSize.FULL is 1.0, so the output uses exactly the last reference's grid.
    // 16 MiB approximates the unseen text positions; only native decides admission.
    return (5400 + (referenceGrids.last() + referenceGrids.sum()) / 2 + 16) * 1024
}

/** Wait at most once per render; returning always leaves control with native. */
internal class QwenDitMemoryWait(
    private val hintKb: Long?,
    private val cancelled: () -> Boolean,
    private val nowMs: () -> Long,
    private val availableKb: () -> Long? = ::readAvailableKb,
    private val pauseMs: (Long) -> Unit = Thread::sleep,
) {
    private var consumed = false

    fun onProgress(percent: Int) {
        if (percent != 5 || consumed) return
        val hint = hintKb ?: return
        consumed = true
        runCatching { waitUntilReady(hint) }.onFailure {
            if (it is InterruptedException) Thread.currentThread().interrupt()
        }
    }

    private fun waitUntilReady(hint: Long) {
        val started = nowMs()
        val deadline = started + 35_000
        var nextSample = started
        while (!cancelled() && !Thread.currentThread().isInterrupted) {
            val now = nowMs()
            if (now >= deadline) return
            if (now >= nextSample) {
                val available = availableKb()?.takeIf { it >= 0 } ?: return
                if (available >= hint) return
                nextSample = nowMs() + 1_000
            } else {
                // Memory reads at most once per second; cancellation is checked every 100 ms.
                pauseMs(minOf(100, deadline - now, nextSample - now))
            }
        }
    }
}

private fun readAvailableKb(): Long? = File("/proc/meminfo").useLines { lines ->
    lines.firstOrNull { it.startsWith("MemAvailable:") }?.let(::parseMemAvailableKb)
}

internal fun parseMemAvailableKb(line: String): Long? {
    if (!line.startsWith("MemAvailable:") || !line.endsWith("kB")) return null
    return line.removePrefix("MemAvailable:").removeSuffix("kB").trim().toLongOrNull()?.takeIf { it >= 0 }
}
