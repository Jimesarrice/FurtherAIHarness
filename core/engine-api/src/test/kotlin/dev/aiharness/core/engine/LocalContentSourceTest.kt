package dev.aiharness.core.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalContentSourceTest {
    @Test fun recordingReferencesHandleBothPathSeparators() {
        for (reference in listOf(
            """{"path":"meetings/demo/transcript.md"}""",
            """{"path":"/data/meetings/demo/transcript.md"}""",
            """{"path":"C:\\data\\meetings\\demo\\transcript.md"}""",
            """{"id_or_title":"meeting-demo"}""",
            """{"attachments":[{"path":"meetings/demo/audio.wav"}]}""",
            """{"text":"See meeting-12345678-1234-1234-1234-123456789abc"}""",
        )) {
            assertTrue(LocalContentSource.isRecordingReference(reference))
            assertEquals(setOf(LocalContentSource.RECORDING), LocalContentSource.forTool("file_read", reference))
        }
        for (ordinary in listOf(
            """{"path":"/docs/team-meetings.md"}""",
            """{"path":"/docs/team-meetings/notes.pdf"}""",
            """{"path":"C:\\docs\\meeting-notes.pdf"}""",
            """{"path":"meeting-123.md","text":"Send the meeting-notes"}""",
        )) {
            assertFalse(LocalContentSource.isRecordingReference(ordinary), ordinary)
            assertEquals(setOf(LocalContentSource.DOCUMENT), LocalContentSource.forTool("file_read", ordinary))
        }
    }

    @Test fun readSourcesAreDistinctFromComposeActions() {
        assertEquals(setOf(LocalContentSource.SMS), LocalContentSource.forTool("sms_query", "{}"))
        assertEquals(setOf(LocalContentSource.MAIL), LocalContentSource.forTool("mail_read", "{}"))
        assertEquals(setOf(LocalContentSource.NOTIFICATION), LocalContentSource.forTool("notification_listen_query", "{}"))
        assertEquals(emptySet(), LocalContentSource.forTool("mail_compose_intent", "{}"))
        assertEquals(emptySet(), LocalContentSource.forTool("sms_compose", "{}"))
    }
}
