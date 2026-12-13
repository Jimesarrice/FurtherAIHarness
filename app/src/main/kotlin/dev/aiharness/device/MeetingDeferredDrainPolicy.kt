package dev.aiharness.device

/**
 * Advisory classification of one host-supplied pending drain, not permission to start work.
 * The host must independently establish a deferred offer and explicit opt-in for the exact
 * session and pending source; [Snapshot.armedFor] reports that binding, not proof of consent.
 * Do not infer either from persisted meeting status or the presence of legacy cached chunks.
 * The host remains responsible for authoritative eligibility, revalidation and exclusive
 * admission at dispatch. Charging and idle are abstract observations, not Android states.
 * A Wait describes this snapshot only; it does not ask anyone to poll, wake or retry.
 */
internal object MeetingDeferredDrainPolicy {
    enum class Mode { ManualOnly, ChargingOrIdle }
    enum class Route { LocalOnly, Online, Unknown }
    enum class Origin { DeferredOffer, NotOffered, LegacyFailedOrInterrupted, Unknown }
    enum class Capture { Inactive, Active, Paused, Unknown }
    enum class Observation { Yes, No, Unknown }

    data class Source(val sessionId: String, val sourceId: String)

    data class Snapshot(
        val pendingSource: Source,
        val route: Route,
        val origin: Origin,
        val armedFor: Source?,
        val uncommittedWork: Observation,
        val capture: Capture,
        val workerInFlight: Observation,
        val localAssetsReady: Observation,
        val admissionFree: Observation,
        val charging: Observation,
        val idle: Observation,
        val mode: Mode = Mode.ChargingOrIdle,
    )

    sealed interface Decision {
        data object Eligible : Decision

        enum class Wait : Decision {
            CaptureNotClear,
            WorkerNotClear,
            LocalAssetsNotReady,
            AdmissionNotKnownFree,
            ChargingOrIdleNotObserved,
        }

        enum class Ineligible : Decision {
            ManualOnly,
            RouteNotKnownLocalOnly,
            NotADeferredOffer,
            LegacyRecovery,
            NotArmedForSource,
            NoUncommittedWork,
            UncommittedWorkUnknown,
        }
    }

    // Reject unsuitable candidates before reporting any transient blocker.
    fun classify(snapshot: Snapshot): Decision = with(snapshot) {
        when {
            mode == Mode.ManualOnly -> Decision.Ineligible.ManualOnly
            route != Route.LocalOnly -> Decision.Ineligible.RouteNotKnownLocalOnly
            origin == Origin.LegacyFailedOrInterrupted -> Decision.Ineligible.LegacyRecovery
            origin != Origin.DeferredOffer -> Decision.Ineligible.NotADeferredOffer
            pendingSource.sessionId.isBlank() || pendingSource.sourceId.isBlank() || armedFor != pendingSource ->
                Decision.Ineligible.NotArmedForSource
            uncommittedWork == Observation.No -> Decision.Ineligible.NoUncommittedWork
            uncommittedWork != Observation.Yes -> Decision.Ineligible.UncommittedWorkUnknown
            capture != Capture.Inactive -> Decision.Wait.CaptureNotClear
            workerInFlight != Observation.No -> Decision.Wait.WorkerNotClear
            localAssetsReady != Observation.Yes -> Decision.Wait.LocalAssetsNotReady
            admissionFree != Observation.Yes -> Decision.Wait.AdmissionNotKnownFree
            charging != Observation.Yes && idle != Observation.Yes -> Decision.Wait.ChargingOrIdleNotObserved
            else -> Decision.Eligible
        }
    }
}
