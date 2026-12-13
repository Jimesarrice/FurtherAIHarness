package dev.aiharness.core.ui.effects

import androidx.compose.ui.graphics.Color
import dev.aiharness.core.ui.theme.DefaultGlowPalette
import dev.aiharness.core.ui.theme.GlowPalette

enum class GlowEngine { LOCAL, CLOUD }
enum class GlowPhase { PREPARING, STREAMING, TOOL, AWAITING_APPROVAL }
enum class GlowIntensity { LOW, MEDIUM, HIGH }

/** [tokenPulse] is retained for API compatibility and ignored by the overlay. [thin] is used for local TTS. */
data class GlowState(
    val engine: GlowEngine,
    val phase: GlowPhase,
    val tokenPulse: Long = 0,
    val thin: Boolean = false,
)

internal data class GlowParams(
    val colors: List<Color>,
    val alpha: Float,
    val breathPeriodMs: Int?,
    val rotationPeriodMs: Int?,
    val flowSpeedMultiplier: Float,
    val flowing: Boolean,
    val bandWidthDp: Float,
    val chipLabel: GlowEngine,
)

internal fun glowParams(state: GlowState, intensity: GlowIntensity, reducedMotion: Boolean): GlowParams =
    glowParams(state, intensity, reducedMotion, DefaultGlowPalette)

internal fun glowParams(
    state: GlowState,
    intensity: GlowIntensity,
    reducedMotion: Boolean,
    palette: GlowPalette,
): GlowParams {
    val local = state.engine == GlowEngine.LOCAL
    val thin = state.thin
    val awaiting = state.phase == GlowPhase.AWAITING_APPROVAL
    val flowing = !reducedMotion && !thin && !awaiting
    val scale = when (intensity) {
        GlowIntensity.LOW -> 0.6f
        GlowIntensity.MEDIUM -> 1f
        GlowIntensity.HIGH -> 1.3f
    }
    return GlowParams(
        colors = if (local) palette.local else palette.cloud,
        alpha = (0.72f * scale * (if (thin) 1f / 3f else 1f) * (if (awaiting) 0.4f else 1f))
            .coerceAtMost(1f),
        breathPeriodMs = palette.localBreathingPeriodMillis.takeIf { !reducedMotion && (thin || local) },
        rotationPeriodMs = if (!flowing) null else if (local) palette.localRotationPeriodMillis else palette.cloudFlowPeriodMillis,
        flowSpeedMultiplier = if (flowing) 1f else 0f,
        flowing = flowing,
        bandWidthDp = if (reducedMotion) 2f else if (thin) 24f else 34f,
        chipLabel = state.engine,
    )
}
