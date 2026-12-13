package dev.aiharness.ui.interpret

import dev.aiharness.core.workspace.WorkspaceDoc
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InterpretRecordPreviewTest {
    @Test fun `only an exact recording document with the S9 marker uses the local viewer`() {
        val doc = WorkspaceDoc("meeting-test", "同声传译 synthetic", "# 同声传译记录\n\n    synthetic", 0)
        assertTrue(isInterpretRecording(doc, doc.id))
        assertFalse(isInterpretRecording(doc, "meeting-other"))
        assertFalse(isInterpretRecording(doc.copy(id = "doc-test"), "doc-test"))
        assertFalse(isInterpretRecording(doc.copy(title = "synthetic meeting"), doc.id))
        assertFalse(isInterpretRecording(doc.copy(content = "# synthetic meeting"), doc.id))
    }
}
