package dev.aiharness.device

import dev.aiharness.device.MeetingDeferredDrainPolicy.Capture
import dev.aiharness.device.MeetingDeferredDrainPolicy.Decision
import dev.aiharness.device.MeetingDeferredDrainPolicy.Mode
import dev.aiharness.device.MeetingDeferredDrainPolicy.Observation
import dev.aiharness.device.MeetingDeferredDrainPolicy.Observation.No
import dev.aiharness.device.MeetingDeferredDrainPolicy.Observation.Unknown
import dev.aiharness.device.MeetingDeferredDrainPolicy.Observation.Yes
import dev.aiharness.device.MeetingDeferredDrainPolicy.Origin
import dev.aiharness.device.MeetingDeferredDrainPolicy.Route
import dev.aiharness.device.MeetingDeferredDrainPolicy.Snapshot
import dev.aiharness.device.MeetingDeferredDrainPolicy.Source
import dev.aiharness.device.MeetingDeferredDrainPolicy.classify
import kotlin.test.assertEquals
import org.junit.Test

class MeetingDeferredDrainPolicyTest {
    private val source = Source("synthetic-session", "synthetic-pending-source")
    private val ready = Snapshot(
        pendingSource = source,
        route = Route.LocalOnly,
        origin = Origin.DeferredOffer,
        armedFor = source.copy(),
        uncommittedWork = Yes,
        capture = Capture.Inactive,
        workerInFlight = No,
        localAssetsReady = Yes,
        admissionFree = Yes,
        charging = Yes,
        idle = No,
    )

    @Test fun `default charging or idle truth table requires at least one yes`() {
        val table = mapOf(
            (Yes to Yes) to Decision.Eligible,
            (Yes to No) to Decision.Eligible,
            (Yes to Unknown) to Decision.Eligible,
            (No to Yes) to Decision.Eligible,
            (No to No) to Decision.Wait.ChargingOrIdleNotObserved,
            (No to Unknown) to Decision.Wait.ChargingOrIdleNotObserved,
            (Unknown to Yes) to Decision.Eligible,
            (Unknown to No) to Decision.Wait.ChargingOrIdleNotObserved,
            (Unknown to Unknown) to Decision.Wait.ChargingOrIdleNotObserved,
        )
        for ((observations, expected) in table) {
            val (charging, idle) = observations
            assertEquals(expected, classify(ready.copy(charging = charging, idle = idle)), "$observations")
        }
    }

    @Test fun `manual only and absent opt-in both deny automatic action regardless of power state`() {
        for (charging in Observation.entries) {
            for (idle in Observation.entries) {
                val snapshot = ready.copy(charging = charging, idle = idle)
                assertEquals(Decision.Ineligible.ManualOnly, classify(snapshot.copy(mode = Mode.ManualOnly)))
                assertEquals(Decision.Ineligible.NotArmedForSource, classify(snapshot.copy(armedFor = null)))
            }
        }
    }

    @Test fun `arming must identify both the session and the exact source`() {
        assertEquals(Decision.Eligible, classify(ready))
        for (arm in listOf(source.copy(sessionId = "other-session"), source.copy(sourceId = "other-source"))) {
            assertEquals(Decision.Ineligible.NotArmedForSource, classify(ready.copy(armedFor = arm)))
        }
        for (invalid in listOf(source.copy(sessionId = ""), source.copy(sourceId = " "))) {
            assertEquals(
                Decision.Ineligible.NotArmedForSource,
                classify(ready.copy(pendingSource = invalid, armedFor = invalid)),
            )
        }
    }

    @Test fun `online and unknown routes are never deferred local work`() {
        for (route in listOf(Route.Online, Route.Unknown)) {
            assertEquals(Decision.Ineligible.RouteNotKnownLocalOnly, classify(ready.copy(route = route)))
        }
    }

    @Test fun `only offered work qualifies and a matching arm cannot turn legacy recovery into a job`() {
        for (origin in listOf(Origin.NotOffered, Origin.Unknown)) {
            assertEquals(Decision.Ineligible.NotADeferredOffer, classify(ready.copy(origin = origin)))
        }
        assertEquals(
            Decision.Ineligible.LegacyRecovery,
            classify(ready.copy(origin = Origin.LegacyFailedOrInterrupted)),
        )
    }

    @Test fun `only known uncommitted work is a candidate`() {
        assertEquals(Decision.Ineligible.NoUncommittedWork, classify(ready.copy(uncommittedWork = No)))
        assertEquals(Decision.Ineligible.UncommittedWorkUnknown, classify(ready.copy(uncommittedWork = Unknown)))
    }

    @Test fun `active paused or unknown capture must wait`() {
        for (capture in listOf(Capture.Active, Capture.Paused, Capture.Unknown)) {
            assertEquals(Decision.Wait.CaptureNotClear, classify(ready.copy(capture = capture)), "$capture")
        }
    }

    @Test fun `busy or unknown worker or admission and missing or unknown assets must wait`() {
        for (blocked in listOf(Yes, Unknown)) {
            assertEquals(Decision.Wait.WorkerNotClear, classify(ready.copy(workerInFlight = blocked)))
        }
        for (notReady in listOf(No, Unknown)) {
            assertEquals(Decision.Wait.LocalAssetsNotReady, classify(ready.copy(localAssetsReady = notReady)))
            assertEquals(Decision.Wait.AdmissionNotKnownFree, classify(ready.copy(admissionFree = notReady)))
        }
    }

    @Test fun `ineligible jobs are not reported as merely waiting`() {
        val waiting = ready.copy(capture = Capture.Paused, workerInFlight = Yes, charging = No)
        val cases = listOf(
            waiting.copy(mode = Mode.ManualOnly) to Decision.Ineligible.ManualOnly,
            waiting.copy(route = Route.Online) to Decision.Ineligible.RouteNotKnownLocalOnly,
            waiting.copy(origin = Origin.LegacyFailedOrInterrupted) to Decision.Ineligible.LegacyRecovery,
            waiting.copy(origin = Origin.NotOffered) to Decision.Ineligible.NotADeferredOffer,
            waiting.copy(armedFor = null) to Decision.Ineligible.NotArmedForSource,
            waiting.copy(uncommittedWork = No) to Decision.Ineligible.NoUncommittedWork,
            waiting.copy(uncommittedWork = Unknown) to Decision.Ineligible.UncommittedWorkUnknown,
        )
        for ((snapshot, expected) in cases) assertEquals(expected, classify(snapshot))
    }
}
