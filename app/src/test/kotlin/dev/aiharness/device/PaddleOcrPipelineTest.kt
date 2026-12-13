package dev.aiharness.device

import android.app.Application
import android.graphics.Bitmap
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PaddleOcrPipelineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun models(classify: Boolean = true) = OcrModelFiles(
        File(temp.root, "det.onnx"), File(temp.root, "rec.onnx"),
        File(temp.root, "cls.onnx").takeIf { classify }, temp.newFile().apply { writeText("中\n文\n") },
    )

    private fun engine(events: MutableList<String>, classes: Int = 3) = PaddleOcrEngine { file ->
        events += "open:${file.name}"
        object : OcrTensorSession {
            override val inputShape = when (file.name) {
                "det.onnx" -> longArrayOf(1, 3, 32, 32)
                "cls.onnx" -> longArrayOf(1, 3, 80, 160)
                else -> longArrayOf(1, 3, 48, -1)
            }

            override fun run(input: OcrTensor): OcrTensor {
                assertEquals(3 * input.shape[2] * input.shape[3], input.values.size.toLong())
                return when (file.name) {
                    "det.onnx" -> OcrTensor(FloatArray(32 * 32) { i ->
                        if (i / 32 in 10..18 && i % 32 in 6..22) .9f else 0f
                    }, longArrayOf(1, 1, 32, 32))
                    "cls.onnx" -> OcrTensor(floatArrayOf(.05f, .95f), longArrayOf(1, 2))
                    else -> OcrTensor(FloatArray(2 * classes) { i -> if (i == 1 || i == classes + 2) .9f else .05f },
                        longArrayOf(1, 2, classes.toLong()))
                }
            }

            override fun close() { events += "close:${file.name}" }
        }
    }

    @Test fun syntheticLineFlowsThroughEachStageWithOneLiveSession() = runTest {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        val events = mutableListOf<String>()
        try {
            val line = engine(events).recognize(bitmap, models()).lines.single()
            assertEquals("中文", line.text)
            assertEquals(.9f, line.confidence)
            val box = assertNotNull(line.box)
            assertTrue(box.left in 0f..12f && box.right in 45f..64f)
            assertTrue(box.top in 0f..10f && box.bottom in 19f..32f)
            assertEquals(listOf("open:det.onnx", "close:det.onnx", "open:cls.onnx", "close:cls.onnx", "open:rec.onnx", "close:rec.onnx"), events)
        } finally { bitmap.recycle() }
    }

    @Test fun dictionaryMismatchKeepsStableCodeAndClosesSessionWithoutClassifier() = runTest {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val events = mutableListOf<String>()
        try {
            val failure = assertFailsWith<OcrEngineException> { engine(events, classes = 5).recognize(bitmap, models(classify = false)) }
            assertEquals(listOf("open:det.onnx", "close:det.onnx", "open:rec.onnx", "close:rec.onnx"), events)
            assertEquals("OCR_CTC_DICTIONARY_MISMATCH", failure.code)
        } finally { bitmap.recycle() }
    }
}
