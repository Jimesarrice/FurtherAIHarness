package dev.aiharness.core.ui.effects

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import kotlin.math.max
import kotlin.math.min

/** API 26+ approximation: successively inset, independently faded contours. */
internal class StrokedRunGlow(size: Size, corners: GlowCorners, colors: List<Color>) {
    private val width = size.width
    private val height = size.height
    private val centerX = width / 2f
    private val centerY = height / 2f
    private val shader = (Brush.sweepGradient(colors + colors.first()) as ShaderBrush).createShader(size)
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val bounds = RectF()
    private val outerRadii = floatArrayOf(
        corners.topLeft, corners.topLeft, corners.topRight, corners.topRight,
        corners.bottomRight, corners.bottomRight, corners.bottomLeft, corners.bottomLeft,
    )
    private val radii = FloatArray(8)

    fun draw(canvas: Canvas, band: Float, strength: Float, turns: Float) {
        val step = min(band, min(width, height) / 2f) / 8f
        if (step <= 0f) return
        matrix.setRotate(turns * 360f, centerX, centerY)
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        paint.strokeWidth = step + 0.35f // Slight overlap avoids unlit seams at rounded corners.
        for (index in 0 until 8) {
            val inset = (index + 0.5f) * step
            val falloff = 1f - (index + 0.5f) / 8f
            paint.alpha = (255 * strength * falloff * falloff).toInt()
            bounds.set(inset, inset, width - inset, height - inset)
            for (i in radii.indices) radii[i] = max(0f, outerRadii[i] - inset)
            path.rewind()
            path.addRoundRect(bounds, radii, Path.Direction.CW)
            canvas.drawPath(path, paint)
        }
    }
}

@RequiresApi(33)
internal class RunGlowShader(size: Size, radii: GlowCorners, colors: List<Color>) {
    private val shader = RuntimeShader(EDGE_AGSL).apply {
        setFloatUniform("viewport", size.width, size.height)
        setFloatUniform("corners", radii.topLeft, radii.topRight, radii.bottomRight, radii.bottomLeft)
        colors.forEachIndexed { index, color -> setColorUniform("color$index", color.toArgb()) }
    }
    private val brush = ShaderBrush(shader)
    private val maxRadius = maxOf(radii.topLeft, radii.topRight, radii.bottomRight, radii.bottomLeft)

    fun draw(scope: DrawScope, band: Float, strength: Float, turns: Float) = with(scope) {
        shader.setFloatUniform("effect", band, strength, turns)
        // The middle of the screen is transparent; avoid running the shader there on every frame.
        val edge = band + maxRadius + 1f
        val middle = size.height - 2f * edge
        if (middle <= 0f || edge * 2f >= size.width) {
            drawRect(brush)
        } else {
            drawRect(brush, size = Size(size.width, edge))
            drawRect(brush, Offset(0f, size.height - edge), Size(size.width, edge))
            drawRect(brush, Offset(0f, edge), Size(edge, middle))
            drawRect(brush, Offset(size.width - edge, edge), Size(edge, middle))
        }
    }
}

private const val EDGE_AGSL = """
    uniform float2 viewport;
    uniform float4 corners;
    uniform float3 effect;
    layout(color) uniform half4 color0;
    layout(color) uniform half4 color1;
    layout(color) uniform half4 color2;

    half4 main(float2 position) {
        float2 halfSize = viewport * 0.5;
        float2 p = position - halfSize;
        float radius = p.y < 0.0
            ? (p.x < 0.0 ? corners.x : corners.y)
            : (p.x < 0.0 ? corners.w : corners.z);
        float2 q = abs(p) - halfSize + radius;
        float inward = radius - length(max(q, 0.0)) - min(max(q.x, q.y), 0.0);
        float falloff = 1.0 - clamp(inward / max(effect.x, 0.001), 0.0, 1.0);
        half alpha = half(effect.y * falloff * falloff * smoothstep(-0.5, 0.5, inward));
        float hue = fract(atan(p.y, p.x) / 6.2831853 - effect.z) * 3.0;
        half3 rgb = hue < 1.0 ? mix(color0.rgb, color1.rgb, half(hue))
            : hue < 2.0 ? mix(color1.rgb, color2.rgb, half(hue - 1.0))
            : mix(color2.rgb, color0.rgb, half(hue - 2.0));
        return half4(rgb * alpha, alpha);
    }
"""
