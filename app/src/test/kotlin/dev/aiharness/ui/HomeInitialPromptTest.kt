package dev.aiharness.ui

import dev.aiharness.core.session.SessionDraft
import dev.aiharness.feature.chat.ChatAttachment
import dev.aiharness.feature.chat.SessionsUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HomeInitialPromptTest {
    @Test fun `app binds attachment to the newly created session and its exact durable draft`() {
        val exact = SessionDraft("same text", revision = "new-revision")
        val state = SessionsUiState(draftSnapshots = mapOf("other" to exact.copy(revision = "old-revision"), "new" to exact))
        val file = ChatAttachment("fixture.pdf", "/cache/fixture.pdf", 12, "12 B", "application/pdf")
        val pending = requireNotNull(state.pendingPromptForNewChat("new", file))
        assertNull(pending.forSession("other"))
        assertNull(state.pendingPromptForNewChat("missing", file))
        assertSame(pending, pending.forSession("new"))
        assertEquals(exact, pending.draft)
        assertSame(file, pending.attachment)
    }

    @Test fun `empty draft carries either kind of attachment to the new chat`() {
        val draft = SessionDraft(revision = "new-revision")
        val state = SessionsUiState(draftSnapshots = mapOf("new" to draft))
        val file = ChatAttachment("fixture.pdf", "/cache/fixture.pdf", 12, "12 B", "application/pdf")
        val image = file.copy(name = "fixture.png", path = "/files/fixture.png", mimeType = "image/png")
        assertNull(state.pendingPromptForNewChat("new", null))
        val pending = requireNotNull(state.pendingPromptForNewChat("new", file))
        assertSame(file, pending.attachment)
        assertEquals(draft, pending.draft)
        assertEquals(true, pending.autoSend)
        assertSame(image, state.pendingPromptForNewChat("new", image)?.attachment)
    }
}
