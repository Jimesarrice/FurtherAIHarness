package dev.aiharness.core.ui.effects

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.os.Build
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Motion
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

internal const val TRAIL_SLOTS = 12
private const val SAMPLE_MS = 33L
private const val TRAIL_MS = 400L
private const val RELEASE_MS = 600

/** A non-consuming pointer observer and background glow. Children keep their own gestures. */
@Composable
fun HomeTouchGlow(
    enabled: Boolean,
    dimmed: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val effect = if (enabled) touchGlowModifier(dimmed) else Modifier
    Box(modifier.then(effect)) { content() }
}

@Composable
private fun touchGlowModifier(dimmed: Boolean): Modifier {
    val reduced = LocalReducedMotion.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val view = LocalView.current
    val preview = LocalInspectionMode.current
    val motion = remember(reduced) { TouchGlowMotion() }
    val phase = motion.phase
    val saturation = if (dark) 0.9f else 0.48f
    val renderer = remember(dark, preview, view) {
        lazy {
            if (!preview && Build.VERSION.SDK_INT >= 33 && view.isHardwareAccelerated) {
                TouchGlowShader(dark, saturation)
            } else null
        }
    }
    LaunchedEffect(motion, phase) {
        if (reduced) return@LaunchedEffect
        when (phase) {
            TouchPhase.IDLE -> Unit
            TouchPhase.HELD -> {
                var previous = -1L
                while (true) {
                    withInfiniteAnimationFrameMillis { now ->
                        if (previous >= 0L) motion.follow((now - previous).coerceAtLeast(0L))
                        previous = now
                    }
                }
            }
            TouchPhase.RELEASED -> {
                val start = motion.elapsed
                animateGlow(RELEASE_MS) { motion.spread(start, it) }
                motion.clear()
            }
        }
    }

    return Modifier
        .pointerInput(motion) {
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    motion.press(down.position)
                    // Track only the first pointer and leave every change untouched for descendants.
                    do {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        if (change?.pressed == true && !reduced) motion.target = change.position
                    } while (change?.pressed == true)
                    if (reduced) motion.clear() else motion.phase = TouchPhase.RELEASED
                }
            } finally {
                motion.clear()
            }
        }
        .drawWithCache {
            val radius = 110.dp.toPx()
            val strength = (if (dark) 0.52f else 0.43f) * (if (dimmed) 0.5f else 1f)
            val spots = TouchSpots()
            onDrawBehind {
                if (phase != TouchPhase.IDLE) {
                    motion.writeSpots(spots, strength)
                    val expanded = radius * (1f + 0.48f * motion.release)
                    clipRect {
                        val scope = this
                        drawIntoCanvas { canvas ->
                            val shader = if (canvas.nativeCanvas.isHardwareAccelerated) renderer.value else null
                            if (shader != null && Build.VERSION.SDK_INT >= 33) shader.draw(scope, spots, expanded)
                            else drawRadialSpots(spots, expanded, saturation, dark)
                        }
                    }
                }
            }
        }
}

private enum class TouchPhase { IDLE, HELD, RELEASED }

private class TouchGlowMotion {
    var phase by mutableStateOf(TouchPhase.IDLE)
    var target = Offset.Zero
    var elapsed = 0L
        private set
    var release = 0f
        private set
    private var frame by mutableIntStateOf(0)
    private var center = Offset.Zero
    private var velocity = Offset.Zero
    private var direction = 0f
    private val spring = Motion.springDefault<Float>()
    private val drag = 2f * spring.dampingRatio * sqrt(spring.stiffness)
    private val trail = Array(TRAIL_SLOTS) { TrailSample() }
    private var nextSample = 0
    private var lastSample = 0L
    private var lastPosition = Offset.Zero

    fun press(position: Offset) {
        center = position
        target = position
        velocity = Offset.Zero
        elapsed = 0L
        release = 0f
        direction = 0f
        nextSample = 0
        lastSample = 0L
        lastPosition = position
        trail.forEach { it.time = -1L }
        phase = TouchPhase.HELD
        frame++
    }

    fun follow(deltaMs: Long) {
        if (phase != TouchPhase.HELD) return
        elapsed += deltaMs
        // Sub-step the damped spring to remain stable even after a dropped frame.
        val seconds = deltaMs.coerceAtMost(50L) / 1000f
        val steps = (seconds * 120f).toInt() + 1
        val dt = seconds / steps
        val old = center
        repeat(steps) {
            velocity += ((target - center) * spring.stiffness - velocity * drag) * dt
            center += velocity * dt
        }
        val movement = center - old
        if (movement.getDistanceSquared() > 0.25f) {
            direction = (atan2(movement.y, movement.x) / (2.0 * PI)).toFloat()
        }
        if (elapsed - lastSample >= SAMPLE_MS && (center - lastPosition).getDistanceSquared() > 4f) {
            trail[nextSample].apply { position = center; hue = hue(); time = elapsed }
            nextSample = (nextSample + 1) % TRAIL_SLOTS
            lastSample = elapsed
            lastPosition = center
        }
        frame++
    }

    fun spread(start: Long, fraction: Float) {
        release = 1f - (1f - fraction) * (1f - fraction)
        elapsed = start + (fraction * RELEASE_MS).toLong()
        frame++
    }

    fun clear() {
        phase = TouchPhase.IDLE
    }

    private fun hue(): Float = (elapsed % 2_800L) / 2_800f + direction + 0.62f

    fun writeSpots(spots: TouchSpots, strength: Float) {
        // This snapshot read is draw-only; the mutable spring/trail data lives on the UI thread.
        if (!spots.beginFrame(frame)) return
        val fade = (1f - release) * strength
        for (index in trail.indices) {
            val sample = trail[(nextSample + index) % TRAIL_SLOTS]
            val age = elapsed - sample.time
            if (sample.time >= 0L && age < TRAIL_MS) {
                val weight = 1f - age.toFloat() / TRAIL_MS
                spots.put(index, sample.position, sample.hue, fade * weight * weight * 0.14f)
            } else spots.clear(index)
        }
        spots.put(TRAIL_SLOTS, center, hue(), fade)
    }
}

private class TrailSample(var position: Offset = Offset.Zero, var hue: Float = 0f, var time: Long = -1L)

@Preview(widthDp = 300, heightDp = 180, locale = "zh-rCN")
@Preview(widthDp = 300, heightDp = 180, locale = "zh-rCN", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun HomeTouchGlowPreview() = AiHarnessTheme {
    HomeTouchGlow(true, modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text(stringResource(R.string.ds_glow_touch_hint), color = MaterialTheme.colorScheme.onBackground)
        }
    }
}
