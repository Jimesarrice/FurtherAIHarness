package dev.aiharness.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.*

class OcrRoutingTest {
    @Test fun explicitMlkitNeverTouchesPaddleAndAutoPrefersPaddle() = runBlocking {
        var paddleCalls = 0
        var mlkitCalls = 0
        val selector = OcrEngineSelector({ paddleCalls++; OcrRecognition(emptyList()) },
            { mlkitCalls++; OcrRecognition(emptyList(), route = "mlkit") })
        assertEquals("mlkit", selector.recognize("mlkit").route)
        assertEquals(0, paddleCalls)
        assertEquals("paddle", selector.recognize("auto").route)
        assertEquals(1, mlkitCalls)
    }

    @Test fun autoFallsBackWithReasonButForcedPaddleFailsClosed() = runBlocking {
        for (code in listOf("OCR_MODEL_NOT_READY", "OCR_MODEL_LOAD_FAILED", "OCR_INFERENCE_FAILED", "OCR_BUSY")) {
            val error = OcrEngineException(code)
            var calls = 0
            val selector = OcrEngineSelector({ throw error }, { calls++; OcrRecognition(emptyList(), route = "mlkit") })
            val result = selector.recognize("auto")
            assertEquals("mlkit", result.route)
            assertTrue(result.fallback)
            assertEquals(code, result.reasonCode)
            assertSame(error, assertFailsWith<OcrEngineException> { selector.recognize("paddle") })
            assertEquals(1, calls)
        }
    }

    @Test fun cancellationDoesNotStartFallback() = runBlocking {
        val selector = OcrEngineSelector({ throw CancellationException() }, { error("unexpected fallback") })
        assertFailsWith<CancellationException> { selector.recognize("auto") }
        Unit
    }

    @Test fun documentCanReportMixedRoutesAndFallbackPerPage() {
        val routes = DocumentOcrRoutes("auto")
        routes.page(2, OcrRecognition(emptyList()))
        routes.page(5, OcrRecognition(emptyList(), "mlkit", true, "OCR_MODEL_LOAD_FAILED"))
        assertEquals("mixed", routes.route())
        assertEquals("true", routes.metadata().getValue("ocr_fallback").jsonPrimitive.content)
        assertTrue("OCR_MODEL_LOAD_FAILED" in routes.metadata().toString())
    }

    @Test fun validatesEngineArgumentAndDefaultsToAuto() {
        fun parse(s: String) = Json.parseToJsonElement(s).jsonObject.ocrEngine()
        assertEquals("auto", parse("{}"))
        assertEquals("mlkit", parse("""{"ocr_engine":"mlkit"}"""))
        for (invalid in listOf("null", "2", "{}", "\"cloud\"")) {
            assertEquals("OCR_ENGINE_INVALID", assertFailsWith<OcrEngineException> {
                parse("""{"ocr_engine":$invalid}""")
            }.code)
        }
    }
}
