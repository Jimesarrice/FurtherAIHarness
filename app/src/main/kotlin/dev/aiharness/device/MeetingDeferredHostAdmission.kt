package dev.aiharness.device

import javax.inject.Inject

/** Recorder admission runs after the shared inference lease. Qwen4 is bound only during that lease. */
internal class MeetingDeferredHostAdmission @Inject constructor(
    private val recorder: MeetingRecorder,
) : MeetingDeferredExecutor.Admission {
    override fun tryAcquire(): AutoCloseable? = recorder.tryReserveIdleRecorder()
}
