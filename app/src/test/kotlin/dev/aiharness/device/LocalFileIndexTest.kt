package dev.aiharness.device

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalFileIndexTest {
    @Test fun caseInvariantTermsIncludeHanAndAsciiDigits() {
        listOf("汉字", "会议2026", "12345", "𠀀㐀﨎", "⼀⺀").forEach { term ->
            assertTrue(LocalFileIndex.isCaseInvariantTerm(term), term)
        }
    }

    @Test fun caseInvariantTermsExcludeLatinAndNonAsciiDigits() {
        listOf("English", "会议A2026", "１２３４", "会议２", "123-456", "").forEach { term ->
            assertFalse(LocalFileIndex.isCaseInvariantTerm(term), term)
        }
    }
}
