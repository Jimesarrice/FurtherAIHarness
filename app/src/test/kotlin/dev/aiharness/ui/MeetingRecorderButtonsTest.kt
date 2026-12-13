package dev.aiharness.ui

import dev.aiharness.core.ui.R as CoreR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeetingRecorderButtonsTest {
    @Test fun `record and resume require a ready route but pause and stop do not`() {
        val start = meetingRecorderButtons("stopped", 0, false, true, false)
        assertEquals(MeetingRecordAction.START, start.primary)
        assertNull(start.primaryReason)
        assertFalse(start.canStop)
        assertTrue(start.canChangeRoute)

        val recording = meetingRecorderButtons("recording", 1, false, false, true)
        assertEquals(MeetingRecordAction.PAUSE, recording.primary)
        assertNull(recording.primaryReason)
        assertTrue(recording.canStop)
        assertFalse(recording.canChangeRoute)
        assertFalse(recording.showQueue)

        val paused = meetingRecorderButtons("paused", 0, false, false, true)
        assertEquals(MeetingRecordAction.RESUME, paused.primary)
        assertEquals(CoreR.string.s7_meeting_model_missing, paused.primaryReason)
        assertTrue(paused.canStop)
        assertNull(meetingRecorderButtons("paused", 0, false, true, true).primaryReason)
    }

    @Test fun `draining and another capture block starts while pending clips pin the route`() {
        val draining = meetingRecorderButtons("draining", 2, false, true, false)
        assertEquals(CoreR.string.s7_meeting_draining, draining.primaryReason)
        assertFalse(draining.canStop)
        assertFalse(draining.canChangeRoute)
        assertFalse(draining.showQueue)

        val queued = meetingRecorderButtons("failed", 2, true, true, false)
        assertEquals(CoreR.string.s7_meeting_other_active, queued.primaryReason)
        assertFalse(queued.canChangeRoute)
        assertTrue(queued.showQueue)
    }
}
