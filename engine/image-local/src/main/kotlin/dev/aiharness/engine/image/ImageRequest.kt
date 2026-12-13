package dev.aiharness.engine.image

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

@Serializable
enum class ImageRatio(val wire: String, val w: Int, val h: Int) {
    SQUARE("1:1", 1, 1), LANDSCAPE_4_3("4:3", 4, 3), PORTRAIT_3_4("3:4", 3, 4),
    LANDSCAPE_3_2("3:2", 3, 2), PORTRAIT_2_3("2:3", 2, 3), LANDSCAPE_16_9("16:9", 16, 9),
    PORTRAIT_9_16("9:16", 9, 16), REFERENCE("reference", 0, 0),
}

@Serializable
enum class ImageTier(val side: Int) { STANDARD(512), FAST(384), TINY(320), PICO(128) }

@Serializable
data class ImageDimensions(val width: Int, val height: Int)

data class ImageRequest(
    val prompt: String, val ratio: ImageRatio, val tier: ImageTier, val steps: Int, val seed: Int,
    val turbo: Boolean, val references: List<String> = emptyList(),
) {
    init {
        require(prompt.isNotBlank() && prompt.length <= 4000)
        require(steps in 1..50 && (!turbo || steps == 6))
        require(seed >= 0)
        require(references.size <= 2 && references.none(String::isBlank))
        require((ratio == ImageRatio.REFERENCE) == references.isNotEmpty())
        require(references.isEmpty() || tier != ImageTier.PICO)
    }

    // Align image latents to 16px blocks, keeping approximately the tier's pixel area.
    fun dimensions(): ImageDimensions {
        require(ratio != ImageRatio.REFERENCE)
        val aspect = sqrt(ratio.w.toDouble() / ratio.h)
        fun align(value: Double) = (value / 16).roundToInt() * 16
        return ImageDimensions(align(tier.side * aspect), align(tier.side / aspect))
    }

    companion object {
        fun parse(prompt: String, ratio: String, tier: String, steps: Int?, seed: Int?, turbo: Boolean,
                  references: List<String> = emptyList()): ImageRequest = ImageRequest(
            prompt.trim(), ImageRatio.entries.firstOrNull { it.wire == ratio } ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS),
            ImageTier.entries.firstOrNull { it.name.equals(tier, true) } ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS),
            steps ?: if (turbo) 6 else 20, seed ?: Random.nextInt(Int.MAX_VALUE), turbo, references.toList(),
        )
    }
}

@Serializable
enum class ImageError {
    INVALID_ARGUMENTS, WORKSPACE_IMAGE_REQUIRED, LICENSE_REQUIRED, MODEL_MISSING, BUSY,
    OUT_OF_MEMORY, SERVICE_UNAVAILABLE, SERVICE_BACKGROUND_START_DENIED, SERVICE_FOREGROUND_PROMOTION_FAILED, SERVICE_START_FAILED,
    INFERENCE_FAILED, CANCELLED, INTERRUPTED,
}
class ImageFailure(val code: ImageError) : RuntimeException(code.name)

data class MemorySnapshot(val availableBytes: Long, val lowMemory: Boolean)
class ImageMemoryCheck(private val snapshot: () -> MemorySnapshot, private val evict: suspend () -> Unit) {
    suspend fun admit(request: ImageRequest): Boolean {
        // Conservative provisional thresholds; these are not device compatibility guarantees.
        val required = (if (request.references.isNotEmpty()) 7L else 6L) * 1024 * 1024 * 1024 +
            (if (request.tier == ImageTier.STANDARD) 1024L * 1024 * 1024 else 0L)
        fun enough() = snapshot().let { !it.lowMemory && it.availableBytes >= required }
        if (enough()) return true
        evict()
        return enough()
    }
}
