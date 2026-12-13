package dev.aiharness.device

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class ScanPoint(val x: Float, val y: Float) {
    fun distance(other: ScanPoint) = hypot(x - other.x, y - other.y)
}

/** Corners in clockwise image order, starting at the top-left. */
internal data class ScanQuad(val points: List<ScanPoint>) {
    init { require(points.size == 4) }

    fun valid(width: Int, height: Int, minArea: Double = 0.01): Boolean {
        if (points.any { it.x !in 0f..width.toFloat() || it.y !in 0f..height.toFloat() }) return false
        var twiceArea = 0.0
        for (i in points.indices) {
            val a = points[i]; val b = points[(i + 1) % 4]; val c = points[(i + 2) % 4]
            if (a.distance(b) < 2f || (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) <= 0f) return false
            twiceArea += a.x.toDouble() * b.y - b.x.toDouble() * a.y
        }
        return twiceArea / 2 >= width.toDouble() * height * minArea
    }

    companion object {
        fun sorted(points: List<ScanPoint>): ScanQuad {
            require(points.size == 4)
            val cx = points.map { it.x }.average()
            val cy = points.map { it.y }.average()
            val clockwise = points.sortedBy { atan2(it.y - cy, it.x - cx) }
            val start = clockwise.indices.minWith(compareBy({ clockwise[it].x + clockwise[it].y }, { clockwise[it].y }))
            return ScanQuad(List(4) { clockwise[(start + it) % 4] })
        }

        fun inset(width: Int, height: Int) = ScanQuad(listOf(
            ScanPoint(width * .05f, height * .05f), ScanPoint(width * .95f, height * .05f),
            ScanPoint(width * .95f, height * .95f), ScanPoint(width * .05f, height * .95f),
        ))
    }
}

internal enum class ScanEnhance { ORIGINAL, COLOR, GRAY, BW }

/** Warp into A4 at the captured resolution, without upsampling the longest edge. */
internal fun a4WarpSize(quad: ScanQuad): Pair<Int, Int> {
    val (tl, tr, br, bl) = quad.points
    val width = maxOf(tl.distance(tr), bl.distance(br))
    val height = maxOf(tl.distance(bl), tr.distance(br))
    val long = maxOf(width, height).roundToInt().coerceIn(3, 3000)
    val short = (long * 595f / 842f).roundToInt().coerceAtLeast(2)
    return if (height >= width) short to long else long to short
}

internal fun scanPageSize(width: Int, height: Int): Pair<Float, Float> {
    val portrait = height >= width
    val ratio = maxOf(width, height).toFloat() / minOf(width, height)
    val short = if (abs(ratio / (842f / 595f) - 1f) <= .05f) 595f else 842f / ratio
    return if (portrait) short to 842f else 842f to short
}

/** Shared by the overlay and hit testing; accounts for ContentScale.Fit letterboxing. */
internal class ScanPreviewTransform(val imageWidth: Int, val imageHeight: Int, width: Float, height: Float) {
    val scale = minOf(width / imageWidth, height / imageHeight)
    private val left = (width - imageWidth * scale) / 2
    private val top = (height - imageHeight * scale) / 2
    fun toScreen(p: ScanPoint) = ScanPoint(left + p.x * scale, top + p.y * scale)
    fun toImage(p: ScanPoint) = ScanPoint(
        ((p.x - left) / scale).coerceIn(0f, imageWidth.toFloat()),
        ((p.y - top) / scale).coerceIn(0f, imageHeight.toFloat()),
    )
}
