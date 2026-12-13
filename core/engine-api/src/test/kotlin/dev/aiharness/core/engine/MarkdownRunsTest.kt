package dev.aiharness.core.engine

import dev.aiharness.core.markdown.*
import kotlin.test.*

class MarkdownRunsTest {
    @Test fun `export preserves identifiers and Windows paths while rendering emphasis`() {
        val source="END_OF_DOCUMENT a__b__c C:\\Data\\file.md _italic_ **重点**"
        val runs=markdownRuns(source)
        assertEquals("END_OF_DOCUMENT a__b__c C:\\Data\\file.md italic 重点",runs.joinToString(""){it.text})
        assertTrue(runs.any{it.italic && it.text=="italic"})
        assertTrue(runs.any{it.bold && it.text=="重点"})
    }
    @Test fun `escaped punctuation stays visible and code content is never formatted`() {
        assertEquals("*literal*",markdownRuns("\\*literal\\*").joinToString(""){it.text})
        val code=markdownRuns("`END_OF_DOCUMENT **literal**`").single()
        assertTrue(code.code);assertEquals("END_OF_DOCUMENT **literal**",code.text)
    }
}
