package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.engine.cloud.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderPresetsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: FakeProvidersStore
    private lateinit var discoverer: FakeModelDiscoverer
    private val offlineApi = DeepSeekApi(OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("{\"data\":[]}".toResponseBody()).build()
    }.build())
    @Before fun setup() { Dispatchers.setMain(dispatcher); store = FakeProvidersStore(); discoverer = FakeModelDiscoverer() }
    @After fun cleanup() { Dispatchers.resetMain() }
    private fun vm(d: ModelDiscoverer = discoverer) = ProvidersViewModel(store, d, DeepSeekSyncService(store, offlineApi, d))

    @Test fun `official presets need only a key to persist usable selected models`() = runTest(dispatcher) {
        val vm = vm()
        for (preset in ProviderPresets.all) {
            vm.startAdd(); assertTrue(vm.editor.value!!.choosingPreset)
            vm.selectPreset(preset.id)
            assertFalse(vm.editor.value!!.advanced)
            assertEquals(preset.baseUrl, vm.editor.value!!.baseUrl)
            assertEquals(setOf(preset.modelIds.first()), vm.editor.value!!.selected)
            vm.updateApiKey("  fixture-${preset.id}  "); vm.save(); vm.save(); advanceUntilIdle()
            assertNull(vm.editor.value)
            val saved = store.providers.value.last()
            if (preset.id == "deepseek") vm.rows.first { rows -> rows.any { it.provider.id == saved.id && it.balance != null } }
            assertEquals(preset.displayName, saved.name)
            assertEquals(preset.apiType, saved.apiType)
            assertEquals(preset.baseUrl, saved.baseUrl)
            assertEquals("fixture-${preset.id}", store.apiKeyFor(saved))
            assertEquals(listOf(preset.modelIds.first()), store.models.value.getValue(saved.id).map { it.modelId })
        }
        assertEquals(ProviderPresets.all.size, store.providers.value.size)
        val gemini = store.providers.value.single { it.apiType == ProviderRepository.API_GEMINI }
        assertEquals("https://generativelanguage.googleapis.com/v1beta", gemini.baseUrl)
        assertNull(discoverer.lastBaseUrl, "Key-only setup needs no discovery request")
    }

    @Test fun `preset blank key and empty model cannot silently create provider`() = runTest(dispatcher) {
        val vm = vm(); vm.startAdd(); vm.selectPreset("huawei"); vm.save(); advanceUntilIdle()
        assertEquals(ProviderFormError.API_KEY_REQUIRED, vm.editor.value!!.error)
        assertTrue(store.providers.value.isEmpty())
        vm.updateApiKey("fixture"); vm.toggleModel("glm-5.3"); vm.save(); advanceUntilIdle()
        assertEquals(ProviderFormError.MODEL_REQUIRED, vm.editor.value!!.error)
        assertTrue(store.providers.value.isEmpty())
        vm.updateManualInput("glm-5.3"); vm.save(); advanceUntilIdle()
        assertEquals("glm-5.3", store.models.value.values.single().single().modelId)
    }

    @Test fun `switching preset never carries key or discovered models across vendors`() = runTest(dispatcher) {
        val vm = vm(); vm.startAdd(); vm.selectPreset("qianwen"); vm.updateApiKey("private-qwen-key")
        vm.updateManualInput("my-model"); vm.selectPreset("kimi")
        val state = vm.editor.value!!
        assertEquals("", state.apiKey); assertEquals("", state.manualInput)
        assertEquals(setOf("kimi-k3.1-pro"), state.selected)
        vm.choosePreset(); assertTrue(vm.editor.value!!.choosingPreset); assertEquals("", vm.editor.value!!.apiKey)
        vm.selectPreset(null); assertNull(vm.editor.value!!.presetId); assertTrue(vm.editor.value!!.advanced)
        assertEquals("", vm.editor.value!!.baseUrl)
    }

    @Test fun `failed discovery keeps official candidates available for saving`() = runTest(dispatcher) {
        val vm = vm(); vm.startAdd(); vm.selectPreset("ark"); vm.updateApiKey("fixture")
        discoverer.fail = true; vm.discover(); advanceUntilIdle()
        assertEquals(ProviderFormError.DISCOVERY_FAILED, vm.editor.value!!.error)
        assertEquals(setOf("doubao-seed-2-1-pro-260915"), vm.editor.value!!.selected)
        vm.save(); advanceUntilIdle(); assertEquals(1, store.providers.value.size)
    }

    @Test fun `refresh follows key and endpoint and chooses available model`() = runTest(dispatcher) {
        val vm = vm(); vm.startAdd(); vm.selectPreset("zhipu"); vm.updateApiKey(" fixture ")
        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("new-glm"), DiscoveredModel("other-glm")))
        vm.discover(); advanceUntilIdle()
        assertEquals("https://open.bigmodel.cn/api/paas/v4", discoverer.lastBaseUrl)
        assertEquals("fixture", discoverer.lastApiKey)
        assertEquals(setOf("new-glm"), vm.editor.value!!.selected)
        vm.save(); advanceUntilIdle(); assertEquals(listOf("new-glm"), store.models.value.values.single().map { it.modelId })
    }

    @Test fun `late discovery cannot overwrite another vendor`() = runTest(dispatcher) {
        val completion = CompletableDeferred<DiscoveryResult>()
        val d = object : ModelDiscoverer {
            override suspend fun discover(baseUrl: String, apiType: String, apiKey: String?) =
                withContext(NonCancellable) { completion.await() }
            override fun capabilitiesFor(model: DiscoveredModel) = ModelCapabilities()
        }
        val vm = vm(d); vm.startAdd(); vm.selectPreset("qianwen"); vm.updateApiKey("fixture"); vm.discover(); runCurrent()
        assertTrue(vm.editor.value!!.discovering)
        vm.selectPreset("kimi"); completion.complete(DiscoveryResult(models = listOf(DiscoveredModel("old-qwen"))))
        advanceUntilIdle()
        assertEquals("kimi", vm.editor.value!!.presetId)
        assertEquals(setOf("kimi-k3.1-pro"), vm.editor.value!!.selected)
        assertFalse(vm.editor.value!!.discovering)
    }

    @Test fun `custom anthropic interface and no key local services still work`() = runTest(dispatcher) {
        val vm = vm(); vm.startAdd(); vm.selectPreset(null)
        vm.updateName("Custom"); vm.updateApiType("anthropic"); vm.updateBaseUrl("https://custom.example/api")
        vm.updateManualInput("private-model"); vm.save(); advanceUntilIdle()
        val saved = store.providers.value.single(); assertEquals("anthropic", saved.apiType)
        assertNull(saved.keyRef); assertEquals("private-model", store.models.value.values.single().single().modelId)
    }

    @Test fun `editing an existing provider does not replace its key address or models with presets`() = runTest(dispatcher) {
        store.seed(ProviderEntity("existing", "My Qwen", "openai", "https://dashscope.aliyuncs.com/compatible-mode/v1", "ref", createdAt = 1))
        store.vault["ref"] = "old-key"
        val vm = vm(); advanceUntilIdle(); vm.startEdit(vm.rows.value.single()); advanceUntilIdle()
        assertTrue(vm.editor.value!!.advanced); assertNull(vm.editor.value!!.presetId)
        vm.selectPreset("kimi"); assertEquals("existing", vm.editor.value!!.id)
        vm.save(); advanceUntilIdle()
        assertEquals("old-key", store.vault["ref"])
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", store.providers.value.single().baseUrl)
        assertTrue(store.models.value.values.all { it.isEmpty() })
    }
}
