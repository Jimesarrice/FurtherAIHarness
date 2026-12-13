package dev.aiharness.feature.workspace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkspacePdfPreviewTest {
    @Test
    fun renderOutOfMemoryClosesRendererAndReturnsLimit() {
        var closed = false
        val failure = assertFailsWith<PreviewException> {
            guardedPdfRender(closeRenderer = { closed = true }) {
                throw OutOfMemoryError("synthetic render allocation failure")
            }
        }
        assertEquals(PreviewFailure.LIMIT, failure.reason)
        assertTrue(closed)
    }
}
