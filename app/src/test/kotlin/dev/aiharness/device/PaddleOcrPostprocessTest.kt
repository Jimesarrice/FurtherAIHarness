package dev.aiharness.device

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaddleOcrPostprocessTest {
    @Test fun ctcCollapsesRepeatsButPreservesLettersSeparatedByBlank() {
        val scores = intArrayOf(1, 1, 0, 1, 2).flatMap { label -> List(3) { if (it == label) .9f else .05f } }.toFloatArray()
        assertEquals("中中文" to .9f, PaddleOcrPostprocess.ctcDecode(scores, 5, 3, listOf("中", "文")))
    }

    @Test fun ctcRejectsMismatchedOutputInsteadOfSilentlyDroppingSymbols() {
        assertFailsWith<IllegalArgumentException> {
            PaddleOcrPostprocess.ctcDecode(floatArrayOf(0f, 0f, 1f, 0f), 1, 3, listOf("中"))
        }
    }

    @Test fun orientationRequiresStrongEvidence() {
        assertFalse(PaddleOcrPostprocess.shouldRotate180(floatArrayOf(.2f, .8f), threshold = .9f))
        assertTrue(PaddleOcrPostprocess.shouldRotate180(floatArrayOf(.02f, .98f), threshold = .9f))
    }
}
