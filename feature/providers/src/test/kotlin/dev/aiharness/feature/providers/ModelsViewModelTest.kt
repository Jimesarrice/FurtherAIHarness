package dev.aiharness.feature.providers

import androidx.lifecycle.SavedStateHandle
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ModelCapabilitiesJson
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ModelsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: FakeProvidersStore
    private lateinit var discoverer: FakeModelDiscoverer

    private val provider = ProviderEntity(
        id = "p1",
        name = "Ollama",
        apiType = "openai",
        baseUrl = "http://127.0.0.1:11434/v1",
        keyRef = "k1",
        createdAt = 1,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = FakeProvidersStore()
        discoverer = FakeModelDiscoverer()
        store.seed(
            provider,
            listOf(
                ModelEntity("m1", "p1", "qwen", "Qwen", capabilitiesJson = ModelCapabilitiesJson.encode(
                    dev.aiharness.core.engine.ModelCapabilities(contextWindow = 8192, tools = true)
                ), addedAt = 1),
            ),
        )
        store.vault["k1"] = "secret"
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(
        id: String = "p1",
        providersStore: ProvidersStore = store,
        modelDiscoverer: ModelDiscoverer = discoverer,
    ) = ModelsViewModel(
        SavedStateHandle(mapOf("providerId" to id)),
        providersStore,
        modelDiscoverer,
        DeepSeekSyncService(providersStore, dev.aiharness.engine.cloud.DeepSeekApi(), modelDiscoverer),
    )

    @Test
    fun `loads provider and models`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        assertEquals("Ollama", vm.state.value.provider?.name)
        assertEquals(1, vm.state.value.models.size)
        assertEquals("qwen", vm.state.value.models.single().modelId)
    }

    @Test
    fun `opening add dialog discovers with stored key and adds selected`() = runTest(dispatcher) {
        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("qwen3-vl"), DiscoveredModel("qwen-audio")))
        val vm = vm()
        advanceUntilIdle()
        vm.openAdd()
        advanceUntilIdle()
        assertEquals("secret", discoverer.lastApiKey)
        assertEquals(2, vm.state.value.discovery.selected.size)
        vm.setAllDiscoveredModelsSelected(false)
        assertTrue(vm.state.value.discovery.selected.isEmpty())
        vm.setAllDiscoveredModelsSelected(true)
        assertEquals(setOf("qwen3-vl", "qwen-audio"), vm.state.value.discovery.selected)
        vm.addSelected()
        advanceUntilIdle()

        assertEquals(3, store.models.value.getValue("p1").size)
        assertTrue(vm.state.value.addOpen.not())
    }

    @Test
    fun `deselect all preserves explicitly typed ids even when listed`() = runTest(dispatcher) {
        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("manual"), DiscoveredModel("other")))
        val vm = vm()
        advanceUntilIdle()
        vm.openAdd()
        advanceUntilIdle()
        vm.updateManualInput("manual")
        vm.setAllDiscoveredModelsSelected(false)
        vm.addSelected()
        advanceUntilIdle()
        assertEquals(listOf("qwen", "manual"), store.models.value.getValue("p1").map { it.modelId })
    }

    @Test
    fun `manual model id is added without discovery`() = runTest(dispatcher) {
        discoverer.result = DiscoveryResult(manualFallback = true)
        val vm = vm()
        advanceUntilIdle()
        vm.openAdd()
        advanceUntilIdle()
        vm.updateManualInput("custom-model")
        vm.addSelected()
        advanceUntilIdle()

        assertEquals(
            listOf("qwen", "custom-model"),
            store.models.value.getValue("p1").map { it.modelId },
        )
    }

    @Test
    fun `toggle enabled updates model`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEnabled(vm.state.value.models.single())
        advanceUntilIdle()
        assertTrue(!store.models.value.getValue("p1").single().enabled)
    }

    @Test
    fun `delete model removes it`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.deleteModel(vm.state.value.models.single())
        advanceUntilIdle()
        assertTrue(store.models.value.getValue("p1").isEmpty())
    }

    @Test
    fun `capability editor saves manual overrides`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.editCapability(vm.state.value.models.single())
        vm.updateContextWindow("16384")
        vm.updateMaxOutput("2048")
        vm.setVision(true)
        vm.toggleLevel(ThinkingLevel.LOW)
        vm.saveCapability()
        advanceUntilIdle()

        val updated = store.models.value.getValue("p1").single()
        val caps = ModelCapabilitiesJson.decode(updated.capabilitiesJson)
        assertEquals(16384L, caps.contextWindow)
        assertEquals(2048L, caps.maxOutput)
        assertTrue(caps.vision)
        assertEquals(listOf(ThinkingLevel.LOW), caps.thinking.levels)
        assertEquals(dev.aiharness.core.engine.CapabilitySource.USER_MANUAL, caps.source)
        assertNull(vm.state.value.capability)
    }

    @Test
    fun `invalid capability number is rejected`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.editCapability(vm.state.value.models.single())
        vm.updateContextWindow("not-a-number")
        vm.saveCapability()
        advanceUntilIdle()
        assertEquals(ProviderFormError.INVALID_NUMBER, vm.state.value.capability?.error)
        assertEquals(8192L, ModelCapabilitiesJson.decode(store.models.value.getValue("p1").single().capabilitiesJson).contextWindow)
    }

    @Test
    fun `late discovery cannot repopulate a closed and reopened sheet`() = runTest(dispatcher) {
        val previous = CompletableDeferred<DiscoveryResult>()
        val latest = CompletableDeferred<DiscoveryResult>()
        var requests = 0
        val vm = vm(modelDiscoverer = object : ModelDiscoverer by discoverer {
            override suspend fun discover(baseUrl: String, apiType: String, apiKey: String?): DiscoveryResult {
                val pending = if (requests++ == 0) previous else latest
                // Model this as an adapter whose old request can finish even after cancellation.
                return withContext(NonCancellable) { pending.await() }
            }
        })
        advanceUntilIdle()
        vm.openAdd()
        advanceUntilIdle()
        vm.closeAdd()
        assertTrue(!vm.state.value.addOpen)
        vm.openAdd()
        advanceUntilIdle()
        vm.updateManualInput("manual-fixture")

        latest.complete(DiscoveryResult(models = listOf(DiscoveredModel("new-model"))))
        advanceUntilIdle()
        vm.toggleDiscovery("new-model")
        previous.complete(DiscoveryResult(models = listOf(DiscoveredModel("stale-model"))))
        advanceUntilIdle()

        val draft = vm.state.value.discovery
        assertEquals("new-model", draft.result?.models?.single()?.id)
        assertEquals(emptySet(), draft.selected)
        assertEquals("manual-fixture", draft.manualInput)
    }

    @Test
    fun `manual add can submit during discovery and cannot submit twice or close during write`() = runTest(dispatcher) {
        val pendingDiscovery = CompletableDeferred<DiscoveryResult>()
        val pendingWrite = CompletableDeferred<Unit>()
        var insertions = 0
        val vm = vm(
            providersStore = object : ProvidersStore by store {
                override suspend fun insertModels(models: List<ModelEntity>) {
                    insertions++
                    pendingWrite.await()
                    store.insertModels(models)
                }
            },
            modelDiscoverer = object : ModelDiscoverer by discoverer {
                override suspend fun discover(baseUrl: String, apiType: String, apiKey: String?) = pendingDiscovery.await()
            },
        )
        advanceUntilIdle()
        vm.openAdd()
        advanceUntilIdle()
        assertTrue(vm.state.value.discovery.discovering)
        vm.updateManualInput("qwen, fixture-manual, fixture-manual")
        vm.addSelected()
        vm.addSelected()
        vm.closeAdd()
        advanceUntilIdle()
        assertTrue(vm.state.value.discovery.saving)
        assertTrue(vm.state.value.addOpen)
        assertEquals(1, insertions)

        pendingWrite.complete(Unit)
        advanceUntilIdle()
        assertTrue(!vm.state.value.addOpen)
        pendingDiscovery.complete(DiscoveryResult(models = listOf(DiscoveredModel("too-late"))))
        advanceUntilIdle()
        assertEquals(DiscoveryUiState(), vm.state.value.discovery)
        assertEquals(listOf("qwen", "fixture-manual"), store.models.value.getValue("p1").map { it.modelId })
    }

    @Test
    fun `capability save rejects duplicate writes and close until write completes`() = runTest(dispatcher) {
        val pendingWrite = CompletableDeferred<Unit>()
        var writes = 0
        val vm = vm(providersStore = object : ProvidersStore by store {
            override suspend fun updateModel(model: ModelEntity) {
                writes++
                pendingWrite.await()
                store.updateModel(model)
            }
        })
        advanceUntilIdle()
        vm.editCapability(vm.state.value.models.single())
        vm.updateContextWindow(" 32768 ")
        vm.updateMaxOutput("")
        vm.saveCapability()
        vm.saveCapability()
        vm.cancelCapability()
        advanceUntilIdle()
        assertTrue(vm.state.value.capability?.saving == true)
        assertEquals(1, writes)

        pendingWrite.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.state.value.capability)
        val saved = ModelCapabilitiesJson.decode(store.models.value.getValue("p1").single().capabilitiesJson)
        assertEquals(32768L, saved.contextWindow)
        assertNull(saved.maxOutput)
        assertEquals(dev.aiharness.core.engine.CapabilitySource.USER_MANUAL, saved.source)
    }

    @Test
    fun `cancel capability discards edits without a write`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        val original = vm.state.value.models.single()
        vm.editCapability(original)
        vm.updateContextWindow("16384")
        vm.setVision(true)
        vm.cancelCapability()
        advanceUntilIdle()
        assertNull(vm.state.value.capability)
        assertEquals(original, store.models.value.getValue("p1").single())
    }

    @Test
    fun `DeepSeek sync refreshes derived capabilities but preserves manual ones`() = runTest(dispatcher) {
        val seededProvider = provider.copy(baseUrl = "https://api.deepseek.com")
        val original = store.models.value.getValue(provider.id).single()
        val manual = ModelCapabilitiesJson.decode(original.capabilitiesJson)
            .copy(contextWindow = 32768, source = CapabilitySource.USER_MANUAL)
        store.providers.value = listOf(seededProvider)
        store.models.value = mapOf(provider.id to listOf(
            original.copy(modelId = "fixture-manual", enabled = false, capabilitiesJson = ModelCapabilitiesJson.encode(manual)),
            original.copy(id = "m2", modelId = "fixture-derived"),
        ))
        val api = DeepSeekApi(OkHttpClient.Builder().addInterceptor { chain ->
            check(chain.request().url.encodedPath == "/models")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[{"id":"fixture-manual","name":"Renamed model","context_window":65536},
                    {"id":"fixture-derived","context_window":65536,"max_output_tokens":4096}]}""".toResponseBody())
                .build()
        }.build())
        val sync = DeepSeekSyncService(store, api, CloudModelDiscoverer())
        assertEquals(DeepSeekSyncService.Outcome(remote = 2, added = 0, updated = 2), sync.sync(seededProvider))
        val models = store.models.value.getValue(provider.id).associateBy { it.modelId }
        val refreshedManual = models.getValue("fixture-manual")
        assertEquals("Renamed model", refreshedManual.displayName)
        assertTrue(!refreshedManual.enabled)
        assertEquals(manual, ModelCapabilitiesJson.decode(refreshedManual.capabilitiesJson))
        val derived = ModelCapabilitiesJson.decode(models.getValue("fixture-derived").capabilitiesJson)
        assertEquals(CapabilitySource.BUILTIN_RULE, derived.source)
        assertEquals(65536L, derived.contextWindow)
        assertEquals(4096L, derived.maxOutput)
    }

    @Test
    fun `blank provider id stays empty without crashing`() = runTest(dispatcher) {
        val vm = vm(id = "")
        advanceUntilIdle()
        assertNull(vm.state.value.provider)
        assertNotNull(vm.state.value.models)
        assertTrue(vm.state.value.models.isEmpty())
    }
}
