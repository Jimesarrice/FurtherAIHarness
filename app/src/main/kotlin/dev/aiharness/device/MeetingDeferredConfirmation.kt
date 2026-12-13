package dev.aiharness.device

/** One affirmative click. The page can close it while scheduler I/O is in flight. Only the
 * final, in-memory publication can win against close; neither releases an already published task. */
internal class MeetingDeferredConfirmation {
    private var open = true

    @Synchronized fun isOpen() = open
    @Synchronized fun close() { open = false }
    @Synchronized fun publish(action: () -> Boolean): Boolean {
        if (!open) return false
        return action().also { if (it) open = false }
    }
}
