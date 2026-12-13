package dev.aiharness.device

import android.graphics.Bitmap
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.roundToInt

internal interface DocumentImageProcessor {
    fun detect(bitmap: Bitmap): ScanQuad?
    /** Caller owns both the input and the returned bitmap. */
    fun process(bitmap: Bitmap, quad: ScanQuad, enhance: ScanEnhance): Bitmap
}

internal class OpenCvDocumentImageProcessor : DocumentImageProcessor {
    private val ready by lazy {
        try { OpenCVLoader.initLocal() } catch (_: LinkageError) { false } catch (_: RuntimeException) { false }
    }

    private fun checkReady() = check(ready) { "OPENCV_INIT_FAILED：设备无法加载 OpenCV，扫描未保存" }

    override fun detect(bitmap: Bitmap): ScanQuad? {
        checkReady()
        val scale = minOf(1f, 1200f / maxOf(bitmap.width, bitmap.height))
        val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
        try {
            return withMats {
                val src = own(Mat()); val gray = own(Mat()); val edges = own(Mat()); val hierarchy = own(Mat())
                val kernel = own(Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
                Utils.bitmapToMat(small, src)
                Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
                Imgproc.Canny(gray, edges, 50.0, 150.0)
                Imgproc.dilate(edges, edges, kernel)
                val contours = mutableListOf<MatOfPoint>()
                try {
                    Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
                    val curve = own(MatOfPoint2f()); val approx = own(MatOfPoint2f())
                    var best: ScanQuad? = null
                    var bestArea = 0.0
                    for (contour in contours) {
                        if (Imgproc.contourArea(contour) < small.width.toDouble() * small.height * .15) continue
                        curve.fromArray(*contour.toArray())
                        Imgproc.approxPolyDP(curve, approx, .02 * Imgproc.arcLength(curve, true), true)
                        val points = approx.toArray()
                        if (points.size != 4) continue
                        val area = Imgproc.contourArea(approx)
                        if (area <= bestArea) continue
                        val quad = ScanQuad.sorted(points.map {
                            ScanPoint((it.x * bitmap.width / small.width).toFloat(), (it.y * bitmap.height / small.height).toFloat())
                        })
                        if (quad.valid(bitmap.width, bitmap.height, .20)) {
                            best = quad; bestArea = area
                        }
                    }
                    best
                } finally { contours.forEach(Mat::release) }
            }
        } finally { if (small !== bitmap) small.recycle() }
    }

    override fun process(bitmap: Bitmap, quad: ScanQuad, enhance: ScanEnhance): Bitmap {
        checkReady()
        require(quad.valid(bitmap.width, bitmap.height)) { "SCAN_INVALID_CORNERS：请调整扫描四角" }
        val (width, height) = a4WarpSize(quad)
        return withMats {
            val from = own(MatOfPoint2f(*quad.points.map { Point(it.x.toDouble(), it.y.toDouble()) }.toTypedArray()))
            val x = width - 1.0; val y = height - 1.0
            val to = own(MatOfPoint2f(Point(0.0, 0.0), Point(x, 0.0), Point(x, y), Point(0.0, y)))
            val perspective = own(Imgproc.getPerspectiveTransform(from, to))
            val original = own(Mat()); val warped = own(Mat()); val page = own(Mat()); val background = own(Mat())
            Utils.bitmapToMat(bitmap, original)
            Imgproc.warpPerspective(original, warped, perspective, Size(width.toDouble(), height.toDouble()),
                Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            if (enhance == ScanEnhance.ORIGINAL) return@withMats warped.toScanBitmap(width, height)
            Imgproc.cvtColor(warped, page, if (enhance == ScanEnhance.COLOR) Imgproc.COLOR_RGBA2RGB else Imgproc.COLOR_RGBA2GRAY)
            // A small median pass removes isolated speckles without averaging text strokes.
            Imgproc.medianBlur(page, page, 3)
            // Estimate illumination at reduced resolution, where a large closing kernel stays inexpensive.
            val ratio = minOf(1.0, 480.0 / maxOf(width, height))
            val reduced = own(Mat())
            Imgproc.resize(page, reduced, Size(maxOf(1.0, width * ratio), maxOf(1.0, height * ratio)), 0.0, 0.0, Imgproc.INTER_AREA)
            val kernel = own(Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(25.0, 25.0)))
            Imgproc.morphologyEx(reduced, reduced, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.resize(reduced, background, page.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
            Core.max(background, Scalar.all(1.0), background)
            Core.divide(page, background, page, 255.0)
            when (enhance) {
                ScanEnhance.ORIGINAL -> error("Original mode is handled before enhancement")
                ScanEnhance.COLOR -> Imgproc.cvtColor(page, page, Imgproc.COLOR_RGB2RGBA)
                ScanEnhance.GRAY -> {
                    val range = Core.minMaxLoc(page)
                    if (range.minVal < range.maxVal) Core.normalize(page, page, 0.0, 255.0, Core.NORM_MINMAX)
                }
                ScanEnhance.BW -> Imgproc.adaptiveThreshold(page, page, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                    Imgproc.THRESH_BINARY, 31, 12.0)
            }
            page.toScanBitmap(width, height)
        }
    }

    private fun Mat.toScanBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            try { Utils.matToBitmap(this, it) } catch (t: Throwable) { it.recycle(); throw t }
        }

    private class Mats {
        private val mats = mutableListOf<Mat>()
        fun <T : Mat> own(mat: T): T = mat.also { mats += it }
        fun release() = mats.asReversed().forEach(Mat::release)
    }

    private inline fun <T> withMats(block: Mats.() -> T): T = Mats().run {
        try { block() } finally { release() }
    }
}
