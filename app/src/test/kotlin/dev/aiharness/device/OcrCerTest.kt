package dev.aiharness.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

class OcrCerTest {
    @Test fun unicodeCodePointsAndNfcAvoidSurrogateAndNormalizationArtifacts() {
        assertEquals(0.0, ocrCer("中é𠀀", "中é𠀀"))
        assertEquals(1.0 / 3, ocrCer("中é𠀀", "中é"))
        assertNull(ocrCer("", ""))
        assertNull(ocrCer("", "inserted"))
        assertEquals(2.0, ocrCer("中", "甲乙"))
    }

    @Test fun measuresTwoRoutesSeparatelyAndDoesNotCountFailureOrEmptyReferenceAsZero() = runBlocking {
        var clock = 0L
        val pages = listOf(OcrCerPage("a", "中文", 1), OcrCerPage("b", "", 2), OcrCerPage("c", "字", 3))
        val report = evaluateOcrCer(pages, mapOf<String, suspend (Int) -> OcrRecognition>(
            "paddle" to { n ->
                clock += 4
                if (n == 3) throw OcrEngineException("OCR_MODEL_NOT_READY")
                OcrRecognition(emptyList(), text = "中")
            },
            "mlkit" to { n -> clock += 2; OcrRecognition(emptyList(), route = "mlkit", text = pages[n - 1].reference) },
        )) { clock }
        val paddle = report.getValue("paddle")
        assertEquals(0.5, paddle.averageCer)
        assertEquals(listOf(4L, 4L, 4L), paddle.pages.map { it.elapsedMs })
        assertEquals(listOf(null, "OCR_EMPTY_REFERENCE", "OCR_MODEL_NOT_READY"), paddle.pages.map { it.code })
        assertEquals(0.0, report.getValue("mlkit").averageCer)
        assertEquals("mlkit", report.getValue("mlkit").pages.first().route)
    }

    @Test fun cancellationPropagates() = runBlocking {
        assertFailsWith<CancellationException> {
            evaluateOcrCer(listOf(OcrCerPage("a", "字", Unit)), mapOf("paddle" to { throw CancellationException() }))
        }
        Unit
    }
}
