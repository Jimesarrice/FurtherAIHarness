package dev.aiharness.core.ui.effects

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope

internal class TouchSpots {
    // x, y, hue (turns), alpha; the last entry is always the head, drawn over the trail.
    val values = FloatArray((TRAIL_SLOTS + 1) * 4)
    private var lastFrame: Int? = null

    fun beginFrame(frame: Int): Boolean {
        if (lastFrame == frame) return false
        lastFrame = frame
        return true
    }

    fun put(index: Int, position: Offset, hue: Float, alpha: Float) {
        val offset = index * 4
        values[offset] = position.x
        values[offset + 1] = position.y
        values[offset + 2] = hue
        values[offset + 3] = alpha
    }

    fun clear(index: Int) { values[index * 4 + 3] = 0f }
}

internal fun DrawScope.drawRadialSpots(spots: TouchSpots, radius: Float, saturation: Float, dark: Boolean) {
    val blend = if (dark) BlendMode.Plus else BlendMode.SrcOver
    val data = spots.values
    for (i in 0..TRAIL_SLOTS) {
        val offset = i * 4
        val alpha = data[offset + 3]
        if (alpha <= 0f) continue
        val center = Offset(data[offset], data[offset + 1])
        val spotRadius = if (i == TRAIL_SLOTS) radius else radius * 0.72f
        fun color(shift: Float, weight: Float): Color {
            val degrees = ((data[offset + 2] + shift) * 360f % 360f + 360f) % 360f
            return Color.hsv(degrees, saturation, 1f, alpha * weight)
        }
        val brush = Brush.radialGradient(
            0f to color(0f, 1f),
            0.38f to color(0.16f, 0.55f),
            0.72f to color(0.30f, 0.18f),
            1f to color(0.42f, 0f),
            center = center,
            radius = spotRadius,
        )
        drawCircle(brush, spotRadius, center, blendMode = blend)
    }
}

@RequiresApi(33)
internal class TouchGlowShader(private val dark: Boolean, saturation: Float) {
    private val shader = RuntimeShader(TOUCH_AGSL).apply {
        setFloatUniform("style", saturation, if (dark) 1f else 0f)
    }
    private val brush = ShaderBrush(shader)

    fun draw(scope: DrawScope, spots: TouchSpots, radius: Float) = with(scope) {
        val data = spots.values
        var left = size.width
        var top = size.height
        var right = 0f
        var bottom = 0f
        for (i in 0..TRAIL_SLOTS) {
            val offset = i * 4
            if (data[offset + 3] <= 0f) continue
            val r = if (i == TRAIL_SLOTS) radius else radius * 0.72f
            left = minOf(left, data[offset] - r)
            top = minOf(top, data[offset + 1] - r)
            right = maxOf(right, data[offset] + r)
            bottom = maxOf(bottom, data[offset + 1] + r)
        }
        left = left.coerceAtLeast(0f)
        top = top.coerceAtLeast(0f)
        right = right.coerceAtMost(size.width)
        bottom = bottom.coerceAtMost(size.height)
        if (right > left && bottom > top) {
            shader.setFloatUniform("spots", data)
            shader.setFloatUniform("radius", radius)
            drawRect(
                brush, Offset(left, top), Size(right - left, bottom - top),
                blendMode = if (dark) BlendMode.Plus else BlendMode.SrcOver,
            )
        }
    }
}

private val TOUCH_AGSL = """
    uniform float4 spots[${TRAIL_SLOTS + 1}];
    uniform float radius;
    uniform float2 style;

    half3 rainbow(float hue) {
        float3 rgb = clamp(abs(fract(hue + float3(0.0, 0.666667, 0.333333)) * 6.0 - 3.0) - 1.0, 0.0, 1.0);
        return half3(mix(float3(1.0), rgb, style.x));
    }

    half4 main(float2 p) {
        half4 result = half4(0.0);
        for (int i = 0; i < ${TRAIL_SLOTS + 1}; ++i) {
            float4 spot = spots[i];
            if (spot.w > 0.0) {
                float r = radius * (i == $TRAIL_SLOTS ? 1.0 : 0.72);
                float d = length(p - spot.xy) / r;
                if (d < 1.0) {
                    half a = half(spot.w * (1.0 - d) * (1.0 - d));
                    half4 color = half4(rainbow(spot.z + d * 0.42) * a, a);
                    result = style.y > 0.5 ? min(result + color, half4(1.0)) : color + result * (1.0 - a);
                }
            }
        }
        return result;
    }
"""
