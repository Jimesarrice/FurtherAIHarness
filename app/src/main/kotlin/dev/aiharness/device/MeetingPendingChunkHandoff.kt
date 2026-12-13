package dev.aiharness.device

/**
 * One process-local generation of capture receipts. Callers serialize lifecycle ownership (who may
 * start a generation), and carry its handle to capture and worker operations, never reconstructing
 * one from the session ID. Starting a generation replaces the previous one even for the same ID.
 *
 * Capture must register the original receipt before writing, skip publication if admission fails,
 * and report success only after publishing those exact bytes for that reservation. Report failure
 * or abort with `succeeded = false`. Writes, rollback, and coordination with external effects live
 * outside this helper; a rejected completion does not undo a write.
 *
 * The worker selects the session and key independently and acquires at most once. It must still
 * verify the WAV against the receipt before decoding. Invalidation fences future handoff calls;
 * a receipt already returned cannot be recalled and is not proof of later liveness.
 */
internal class MeetingPendingChunkHandoff(private val capacity: Int = 4_096) {
    init {
        require(capacity > 0)
    }

    sealed interface Generation
    sealed interface Reservation

    private class GenerationToken : Generation
    private class ReservationToken(val key: String) : Reservation
    private class Slot(
        val reservation: ReservationToken,
        val receipt: MeetingPendingChunkReceipt,
        var published: Boolean = false,
    )
    private class Active(val generation: Generation, val sessionId: String) {
        // Null is a spent key, not an unused key. Never evict within a generation.
        val slots = mutableMapOf<String, Slot?>()
    }

    private var active: Active? = null

    @Synchronized
    fun beginGeneration(recordingSessionId: String): Generation = GenerationToken().also {
        active = Active(it, recordingSessionId)
    }

    @Synchronized
    fun invalidate(generation: Generation): Boolean {
        if (active?.generation !== generation) return false
        active = null
        return true
    }

    /** Null means no reservation: stale generation, wrong session, duplicate key, or full. */
    @Synchronized
    fun register(generation: Generation, receipt: MeetingPendingChunkReceipt): Reservation? {
        val current = active ?: return null
        if (current.generation !== generation || current.sessionId != receipt.recordingSessionId) return null
        val key = receipt.pendingChunkKey
        if (current.slots.size >= capacity || key in current.slots) return null
        return ReservationToken(key).also { current.slots[key] = Slot(it, receipt) }
    }

    /** Returns whether this was the first completion of the current generation's reservation. */
    @Synchronized
    fun completePublication(reservation: Reservation, succeeded: Boolean): Boolean {
        val token = reservation as? ReservationToken ?: return false
        val current = active ?: return false
        val slot = current.slots[token.key] ?: return false
        if (slot.reservation !== token || slot.published) return false
        if (succeeded) slot.published = true else current.slots[token.key] = null
        return true
    }

    @Synchronized
    fun acquire(
        generation: Generation,
        selectedRecordingSessionId: String,
        selectedPendingChunkKey: String,
    ): MeetingPendingChunkReceipt? {
        val current = active ?: return null
        if (current.generation !== generation || current.sessionId != selectedRecordingSessionId) return null
        val slot = current.slots[selectedPendingChunkKey] ?: return null
        if (!slot.published) return null
        current.slots[selectedPendingChunkKey] = null
        return slot.receipt
    }
}
