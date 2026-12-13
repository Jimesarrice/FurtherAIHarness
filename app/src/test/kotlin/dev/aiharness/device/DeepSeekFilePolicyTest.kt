package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekFilePolicyTest {

    @Test
    fun `documents use recognition purposes`() {
        assertEquals(DeepSeekFilePolicy.PURPOSE_TEXT, DeepSeekFilePolicy.purposeForAnalyze("a.PDF", false))
        assertEquals(DeepSeekFilePolicy.PURPOSE_RICH, DeepSeekFilePolicy.purposeForAnalyze("a.docx", true))
        assertEquals(DeepSeekFilePolicy.PURPOSE_TEXT, DeepSeekFilePolicy.purposeForOcr("a.pptx", false))
        assertEquals(DeepSeekFilePolicy.PURPOSE_RICH, DeepSeekFilePolicy.purposeForOcr("a.png", true))
    }

    @Test
    fun `text and images use user data for analysis`() {
        assertEquals(DeepSeekFilePolicy.PURPOSE_USER_DATA, DeepSeekFilePolicy.purposeForAnalyze("note.txt", false))
        assertEquals(DeepSeekFilePolicy.PURPOSE_USER_DATA, DeepSeekFilePolicy.purposeForAnalyze("photo.jpg", false))
        assertEquals(DeepSeekFilePolicy.PURPOSE_USER_DATA, DeepSeekFilePolicy.purposeForAnalyze("data.csv", false))
    }

    @Test
    fun `unsupported type is rejected`() {
        val error = runCatching { DeepSeekFilePolicy.purposeForAnalyze("a.zip", false) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        val ocrError = runCatching { DeepSeekFilePolicy.purposeForOcr("a.txt", false) }.exceptionOrNull()
        assertTrue(ocrError is IllegalArgumentException)
    }

    @Test
    fun `limits follow file class`() {
        assertEquals(100L * 1024 * 1024, DeepSeekFilePolicy.maxBytes("a.pdf"))
        assertEquals(64L * 1024 * 1024, DeepSeekFilePolicy.maxBytes("a.png"))
        assertEquals(32L * 1024 * 1024, DeepSeekFilePolicy.maxBytes("a.txt"))
        assertTrue(DeepSeekFilePolicy.isDocument("x.DOCX"))
        assertFalse(DeepSeekFilePolicy.isDocument("x.txt"))
    }
}
