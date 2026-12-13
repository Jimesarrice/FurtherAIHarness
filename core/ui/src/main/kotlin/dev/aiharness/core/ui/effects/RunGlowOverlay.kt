package dev.aiharness.core.ui.effects

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalGlowPalette
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.PI
import kotlin.math.cos

private const val FADE_MS = 500
private const val RETARGET_MS = 600
private const val ERROR_FLASH_MS = 400
private const val ERROR_FADE_MS = 180
// 32 ms also spans two frames on clocks that report 16 ms frame steps.
private const val LOCAL_FRAME_INTERVAL_MS = 32L
private const val CLOUD_FRAME_INTERVAL_MS = 16L
private const val LOCAL_STEADY_STATIC = false

/** Place above app content in a root Box. Neither the border nor the engine label handles input. */
@Composable
fun RunGlowOverlay(
    state: GlowState?,
    error: Boolean = false,
    intensity: GlowIntensity = GlowIntensity.MEDIUM,
    modifier: Modifier = Modifier,
) = RunGlowOverlayContent(state, error, intensity, modifier)

/**
 * [animateWhileRunning] controls steady-state breathing and rotation. When false the glow holds
 * still with no steady frame loop; visibility fades, phase/intensity retargets and error flashes
 * still run. Set [LOCAL_STEADY_STATIC] to opt only the local engine out of steady motion.
 */
@Composable
internal fun RunGlowOverlayContent(
    state: GlowState?,
    error: Boolean = false,
    intensity: GlowIntensity = GlowIntensity.MEDIUM,
    modifier: Modifier = Modifier,
    animateWhileRunning: Boolean = state?.engine != GlowEngine.LOCAL || !LOCAL_STEADY_STATIC,
    onMotionFrameWritten: (() -> Unit)? = null,
) {
    val motionFrameObserver by rememberUpdatedState(onMotionFrameWritten)
    val reduced = LocalReducedMotion.current
    val palette = LocalGlowPalette.current
    val animation = remember { RunGlowAnimation() }
    val errorProgress = remember(error, reduced) { mutableFloatStateOf(0f) }
    var errorFinished by remember(error) { mutableStateOf(false) }
    var lastState by remember { mutableStateOf<GlowState?>(null) }
    val visualState = state?.let { GlowState(it.engine, it.phase, thin = it.thin) }
    val running = visualState != null
    if (visualState != null) SideEffect { lastState = visualState }

    // Clearing the run while the red flash is playing must not restart the flash.
    LaunchedEffect(error, reduced) {
        if (error && !errorFinished) {
            if (reduced) delay(ERROR_FLASH_MS.toLong())
            else animateGlow(ERROR_FLASH_MS + ERROR_FADE_MS) { errorProgress.floatValue = it }
            errorFinished = true
        }
    }
    LaunchedEffect(running, error, reduced, errorFinished) {
        if (error && !errorFinished) return@LaunchedEffect
        val start = animation.visibility
        if (running) {
            if (reduced) animation.visibility = 1f
            else if (start < 1f) animateGlow(FADE_MS) {
                animation.visibility = lerp(start, 1f, LinearOutSlowInEasing.transform(it))
            }
        } else {
            if (!error && !reduced && start > 0f) animateGlow(FADE_MS) {
                animation.visibility = lerp(start, 0f, FastOutSlowInEasing.transform(it))
            }
            lastState = null
            animation.reset()
        }
    }

    val displayed = visualState ?: lastState
    if (error && errorFinished || !error && (displayed == null || reduced && !running)) return
    val params = remember(displayed, intensity, reduced, palette) {
        displayed?.let { glowParams(it, intensity, reduced, palette) }
    }
    val target = remember(params) { params?.let(::RunGlowValues) }
    LaunchedEffect(target, running, error, reduced) {
        if (target == null || !running || error) return@LaunchedEffect
        val start = animation.values
        if (start == null || reduced) animation.values = target
        else if (start != target) animateGlow(RETARGET_MS) {
            animation.values = start.toward(target, FastOutSlowInEasing.transform(it))
        }
    }
    val frameIntervalMs = if (visualState?.engine == GlowEngine.LOCAL) LOCAL_FRAME_INTERVAL_MS else CLOUD_FRAME_INTERVAL_MS
    LaunchedEffect(running, error, reduced, animateWhileRunning, frameIntervalMs) {
        if (!running || error || reduced || !animateWhileRunning) return@LaunchedEffect
        // Keep integrating the angle while slowing down. A still glow needs no frame loop.
        snapshotFlow { animation.values?.moving == true }.collectLatest { moving ->
            if (!moving) return@collectLatest
            var lastWriteMs = -1L
            val publishFrame: (Long) -> Unit = frame@{ now ->
                if (lastWriteMs < 0L) {
                    lastWriteMs = now
                    return@frame
                }
                val elapsedMs = now - lastWriteMs
                if (elapsedMs < frameIntervalMs) return@frame
                val values = animation.values ?: return@frame
                if (!values.moving) return@frame
                // Advance by real elapsed time, including all skipped vsyncs. Publish both
                // uniforms together so a sampled frame has only one steady-state write.
                val motion = animation.motion
                animation.motion = RunGlowMotion(
                    elapsed = if (values.breathDepth > 0f) motion.elapsed + elapsedMs else motion.elapsed,
                    turns = (motion.turns + elapsedMs * values.turnsPerMs) % 1f,
                )
                lastWriteMs = now
                motionFrameObserver?.invoke()
            }
            while (true) withInfiniteAnimationFrameMillis(publishFrame)
        }
    }

    val view = LocalView.current
    val preview = LocalInspectionMode.current
    val corners = remember(view) { mutableStateOf(view.glowCorners()) }
    val colors = if (error) List(3) { palette.error } else checkNotNull(params).colors
    val useShader = !preview && Build.VERSION.SDK_INT >= 33 && view.isHardwareAccelerated
    val render = rememberUpdatedState(
        RunGlowRenderState(error, reduced, params, errorProgress, palette.localBreathingPeriodMillis),
    )
    // Keep the cache builder stable. Read animated uniforms only in the draw pass.
    val glow = remember(colors, corners, useShader, render, animation) {
        Modifier.drawWithCache {
            val radii = (corners.value ?: GlowCorners.uniform(24.dp.toPx())).clamp(size.minDimension / 2f)
            val fallback = StrokedRunGlow(size, radii, colors)
            val shader = if (useShader) RunGlowShader(size, radii, colors) else null
            onDrawBehind {
                val frame = render.value
                val visibility = frame.visibility(animation)
                val band: Float
                val alpha: Float
                val angle: Float
                if (frame.error) {
                    band = if (frame.reduced) 2f else 34f
                    val progress = frame.errorProgress.floatValue * (ERROR_FLASH_MS + ERROR_FADE_MS) / ERROR_FLASH_MS
                    alpha = if (frame.reduced) 1f else 1f - 0.25f * progress.coerceIn(0f, 1f)
                    angle = 0f
                } else if (frame.reduced) {
                    val still = checkNotNull(frame.params)
                    band = still.bandWidthDp
                    alpha = still.alpha
                    angle = 0f
                } else {
                    val values = animation.values ?: return@onDrawBehind
                    val motion = animation.motion
                    val period = frame.breathPeriodMs
                    val breath = if (values.breathDepth > 0f) {
                        val wave = cos(motion.elapsed % period * (2.0 * PI) / period).toFloat()
                        1f - values.breathDepth * (1f - wave) / 2f
                    } else 1f
                    band = values.bandWidthDp
                    alpha = values.alpha * breath
                    angle = motion.turns
                }
                val strength = alpha * visibility
                if (strength > 0f) {
                    val width = band.dp.toPx() * lerp(0.15f, 1f, visibility)
                    val scope = this
                    drawIntoCanvas { canvas ->
                        if (shader != null && Build.VERSION.SDK_INT >= 33 && canvas.nativeCanvas.isHardwareAccelerated) {
                            shader.draw(scope, width, strength, angle)
                        } else fallback.draw(canvas.nativeCanvas, width, strength, angle)
                    }
                }
            }
        }
    }
    Box(modifier.fillMaxSize().onGloballyPositioned { corners.value = view.glowCorners() }) {
        // Isolate the border's draw invalidations from the app and from the pill.
        Box(Modifier.matchParentSize().graphicsLayer().then(glow))
        if (params != null) {
            EnginePill(
                params.chipLabel,
                Modifier.align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .padding(bottom = 12.dp)
                    .graphicsLayer { alpha = render.value.visibility(animation) },
            )
        }
    }
}

private class RunGlowAnimation {
    var visibility by mutableFloatStateOf(0f)
    var values by mutableStateOf<RunGlowValues?>(null)
    var motion by mutableStateOf(RunGlowMotion())

    fun reset() {
        visibility = 0f
        values = null
        motion = RunGlowMotion()
    }
}

private data class RunGlowMotion(val elapsed: Long = 0L, val turns: Float = 0f)

private data class RunGlowValues(val alpha: Float, val bandWidthDp: Float, val turnsPerMs: Float, val breathDepth: Float) {
    constructor(params: GlowParams) : this(
        params.alpha,
        params.bandWidthDp,
        params.flowSpeedMultiplier / (params.rotationPeriodMs ?: 1),
        if (params.breathPeriodMs == null) 0f else 0.12f,
    )

    val moving: Boolean get() = turnsPerMs > 0f || breathDepth > 0f

    fun toward(target: RunGlowValues, fraction: Float) = RunGlowValues(
        lerp(alpha, target.alpha, fraction),
        lerp(bandWidthDp, target.bandWidthDp, fraction),
        lerp(turnsPerMs, target.turnsPerMs, fraction),
        lerp(breathDepth, target.breathDepth, fraction),
    )
}

private data class RunGlowRenderState(
    val error: Boolean,
    val reduced: Boolean,
    val params: GlowParams?,
    val errorProgress: FloatState,
    val breathPeriodMs: Int,
) {
    fun visibility(animation: RunGlowAnimation): Float = when {
        reduced -> 1f
        error -> 1f - ((errorProgress.floatValue * (ERROR_FLASH_MS + ERROR_FADE_MS) - ERROR_FLASH_MS) / ERROR_FADE_MS)
            .coerceIn(0f, 1f)
        else -> animation.visibility
    }
}

/** Finite frame animation; unlike an infinite loop, Compose tests can advance it to idle. */
internal suspend fun animateGlow(durationMs: Int, update: (Float) -> Unit) {
    val start = withFrameMillis { it }
    var progress = 0f
    while (progress < 1f) {
        update(progress)
        progress = withFrameMillis { ((it - start).toFloat() / durationMs).coerceIn(0f, 1f) }
    }
    update(1f)
}

internal data class GlowCorners(val topLeft: Float, val topRight: Float, val bottomRight: Float, val bottomLeft: Float) {
    fun clamp(max: Float) = GlowCorners(
        topLeft.coerceIn(0f, max), topRight.coerceIn(0f, max), bottomRight.coerceIn(0f, max), bottomLeft.coerceIn(0f, max),
    )

    companion object {
        fun uniform(radius: Float) = GlowCorners(radius, radius, radius, radius)
    }
}

@RequiresApi(31)
private fun View.glowCornersOnS(): GlowCorners? {
    val insets = rootWindowInsets ?: return null
    val fallback = 24f * resources.displayMetrics.density
    fun radius(position: Int) = insets.getRoundedCorner(position)?.radius?.toFloat() ?: fallback
    return GlowCorners(
        radius(RoundedCorner.POSITION_TOP_LEFT), radius(RoundedCorner.POSITION_TOP_RIGHT),
        radius(RoundedCorner.POSITION_BOTTOM_RIGHT), radius(RoundedCorner.POSITION_BOTTOM_LEFT),
    )
}

private fun View.glowCorners(): GlowCorners? = if (Build.VERSION.SDK_INT >= 31) glowCornersOnS() else null

@Composable
private fun EnginePill(engine: GlowEngine, modifier: Modifier) {
    val local = engine == GlowEngine.LOCAL
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier.background(scheme.surfaceContainerHigh.copy(alpha = 0.92f), CircleShape)
            .height(26.dp).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (local) AppIcons.Memory else AppIcons.Cloud, null, Modifier.size(12.dp), tint = scheme.onSurface)
        Text(
            stringResource(if (local) R.string.glow_engine_local else R.string.glow_engine_cloud),
            color = scheme.onSurface,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Preview(widthDp = 300, heightDp = 180, locale = "zh-rCN")
@Preview(widthDp = 300, heightDp = 180, locale = "zh-rCN", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun RunGlowOverlayPreview() = AiHarnessTheme {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        RunGlowOverlay(GlowState(GlowEngine.LOCAL, GlowPhase.STREAMING))
    }
}
