package dev.aiharness.core.data.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RealtimeDictationSettingsStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun persistsConfigurationLocalFallbackAndUsageAcrossReopen() = runBlocking {
        val file = File(directory.root, "preferences.preferences_pb")
        withStore(file) { store ->
            assertFalse(store.readRealtimeDictation().billingAccepted)
            store.setDefaultDictationRoute(DictationRoutePreference.QWEN)
            configure(store)
            store.setDefaultDictationRoute(DictationRoutePreference.CLOUD_REALTIME)
            val lease = assertNotNull(store.reserveRealtime(store.readRealtimeDictation(), RealtimeDictationLimits(100, 300)))
            store.settleRealtime(lease, 70)
            store.settleRealtime(lease, 0)
        }
        withStore(file) { store ->
            val before = store.settings.first()
            assertEquals(70L, before.realtimeDictation.usedMs)
            assertEquals(DictationRoutePreference.CLOUD_REALTIME, before.defaultDictationRoute)
            assertEquals(DictationRoutePreference.QWEN, before.localDictationRoute)
            store.setRealtimeBillingAccepted(false)
            assertNull(store.reserveRealtime(before.realtimeDictation, RealtimeDictationLimits(100, 300)))
            assertEquals(DictationRoutePreference.QWEN, store.settings.first().defaultDictationRoute)
            store.setRealtimeBillingAccepted(true)
            assertEquals(DictationRoutePreference.QWEN, store.settings.first().defaultDictationRoute)
        }
    }

    @Test fun resetGenerationProtectsNewUsageAndRemainingBudgetIsClamped() = runBlocking {
        val file = File(directory.root, "preferences.preferences_pb")
        withStore(file) { store ->
            configure(store)
            val limits = RealtimeDictationLimits(100, 150)
            suspend fun reserve() = store.reserveRealtime(store.readRealtimeDictation(), limits)
            val old = assertNotNull(reserve())
            store.resetRealtimeUsage()
            val next = assertNotNull(reserve())
            store.settleRealtime(old, 0)
            assertEquals(100L, store.readRealtimeDictation().usedMs)
            val last = assertNotNull(reserve())
            assertEquals(50L, last.ms)
            assertNull(reserve())
            store.settleRealtime(next, 100)
            store.settleRealtime(last, 25)
            assertEquals(125L, store.readRealtimeDictation().usedMs)
        }
    }

    private suspend fun configure(store: SettingsStore) {
        store.setRealtimeBillingAccepted(true)
        store.setRealtimeWorkspace("fixture")
        store.replaceRealtimeKeyRef("opaque-fixture-ref")
    }

    private suspend fun withStore(file: File, test: suspend (SettingsStore) -> Unit) {
        val job = SupervisorJob()
        val raw = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        try { test(SettingsStore(raw)) } finally { job.cancelAndJoin() }
    }
}
