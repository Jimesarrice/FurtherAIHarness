package dev.aiharness.agent

/** Process-local cleanup confirmations, independent of wall-clock changes and the retention clock. */
object TrashConfirmation {
    const val VALID_FOR_NANOS = 2L * 60L * 1_000_000_000L

    fun requireFresh(issuedAt: Long, now: Long) {
        require(now - issuedAt in 0 until VALID_FOR_NANOS) {
            "TRASH_SNAPSHOT_CHANGED: 清理预览已过期，请重新预览并确认"
        }
    }
}
