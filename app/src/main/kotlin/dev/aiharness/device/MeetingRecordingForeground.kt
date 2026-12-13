package dev.aiharness.device

import java.util.UUID
import kotlinx.coroutines.Job

/** One real foreground service instance. Closing it fences pending starts as well as its current run. */
internal class MeetingRecordingForeground {
    @Volatile var open = true
        private set

    @Synchronized fun close() { open = false }

    /** Only for short, non-blocking signals, never for waiting on the recorder. */
    @Synchronized fun ifOpen(signal: () -> Unit) {
        if (open) signal()
    }

    class Command(
        val foreground: MeetingRecordingForeground,
        val start: Job,
        val sessionId: String,
        val freshLocalCapture: Boolean,
    ) {
        val notificationToken: String = UUID.randomUUID().toString()
    }

    fun owns(command: Command?) = command != null && command.foreground === this

    fun accepts(command: Command?, token: String?) =
        open && owns(command) && token != null && command?.notificationToken == token
}

internal sealed interface MeetingDeferredStop {
    data object NotStopped : MeetingDeferredStop
    data object StoppedWithoutOffer : MeetingDeferredStop
    class Offer(val source: MeetingFiles.DeferredSource) : MeetingDeferredStop
}
