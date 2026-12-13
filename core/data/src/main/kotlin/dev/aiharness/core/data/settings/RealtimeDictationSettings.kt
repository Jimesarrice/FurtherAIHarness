package dev.aiharness.core.data.settings

data class RealtimeDictationSettings(
    val billingAccepted: Boolean = false,
    val workspace: String = "",
    val keyRef: String? = null,
    val usedMs: Long = 0,
) {
    val configured: Boolean get() = billingAccepted && workspace.isNotBlank() && keyRef != null

    fun sameRecipient(other: RealtimeDictationSettings): Boolean =
        billingAccepted == other.billingAccepted && workspace == other.workspace && keyRef == other.keyRef
}

data class RealtimeDictationLimits(val sessionMs: Long = 600_000, val totalMs: Long = 1_800_000) {
    init { require(sessionMs > 0 && totalMs > 0) }
}

class RealtimeReservation internal constructor(val ms: Long, internal val generation: Long) {
    private val settled = java.util.concurrent.atomic.AtomicBoolean()
    internal fun claimSettlement(): Boolean = settled.compareAndSet(false, true)
}

internal val DictationRoutePreference.isLocal get() =
    this != DictationRoutePreference.CLOUD_SENTENCES && this != DictationRoutePreference.CLOUD_REALTIME
