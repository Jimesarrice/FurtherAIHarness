package dev.aiharness.device

import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScanGeometryTest {
    @Test fun ordersClockwiseAndRejectsCrossedSmallAndOutOfBoundsCorners() {
        val tl = ScanPoint(15f, 10f); val tr = ScanPoint(85f, 12f)
        val br = ScanPoint(88f, 180f); val bl = ScanPoint(10f, 170f)
        assertEquals(listOf(tl, tr, br, bl), ScanQuad.sorted(listOf(br, tl, bl, tr)).points)
        assertTrue(ScanQuad(listOf(tl, tr, br, bl)).valid(100, 200, .20))
        assertFalse(ScanQuad(listOf(tl, br, tr, bl)).valid(100, 200))
        assertFalse(ScanQuad(listOf(tl, tr, ScanPoint(101f, 180f), bl)).valid(100, 200))
        val small = ScanQuad.inset(10, 20)
        assertFalse(small.valid(100, 200, .20))
        assertTrue(ScanQuad.inset(100, 200).valid(100, 200, .20))
    }

    @Test fun transformsPreviewCoordinatesAndClampsLetterboxing() {
        val preview = ScanPreviewTransform(100, 200, 300f, 400f)
        val image = ScanPoint(20f, 50f)
        assertEquals(ScanPoint(90f, 100f), preview.toScreen(image))
        assertEquals(image, preview.toImage(preview.toScreen(image)))
        assertEquals(ScanPoint(0f, 200f), preview.toImage(ScanPoint(20f, 450f)))
    }

    @Test fun warpsTrapezoidToA4WithoutUpsamplingLongestEdge() {
        val portrait = ScanQuad(listOf(ScanPoint(100f, 20f), ScanPoint(610f, 20f),
            ScanPoint(780f, 990f), ScanPoint(20f, 990f)))
        val (w, h) = a4WarpSize(portrait)
        assertTrue(h >= 970 && h < 1000)
        assertEquals(595f / 842f, w.toFloat() / h, .001f)
        assertEquals(3000 to 2120, a4WarpSize(ScanQuad.inset(5000, 2500)))
        assertEquals(2 to 3, a4WarpSize(ScanQuad.inset(2, 3)))
    }

    @Test fun choosesA4InBothOrientationsOrKeepsAspectRatio() {
        assertEquals(595f to 842f, scanPageSize(100, 145))
        assertEquals(842f to 595f, scanPageSize(140, 100))
        assertEquals(421f to 842f, scanPageSize(100, 200))
        assertEquals(842f to 421f, scanPageSize(200, 100))
    }
}
