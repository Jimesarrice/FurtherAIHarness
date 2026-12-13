package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository as Providers
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProvidersViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: FakeProvidersStore
    private lateinit var discoverer: FakeModelDiscoverer

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = FakeProvidersStore()
        discoverer = FakeModelDiscoverer()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = ProvidersViewModel(
        store,
        discoverer,
        DeepSeekSyncService(store, dev.aiharness.engine.cloud.DeepSeekApi(), discoverer),
    )

    private suspend fun TestScope.discoverThenSave(name: String = "Ollama"): ProvidersViewModel {
        val vm = vm()
        vm.startAdd()
        vm.updateName(name)
        vm.updateBaseUrl("http://127.0.0.1:11434/v1")
        vm.discover()
        advanceUntilIdle()
        vm.save()
        advanceUntilIdle()
        return vm
    }

    @Test
    fun `loads rows with model counts`() = runTest(dispatcher) {
        store.seed(
            ProviderEntity("p1", "Ollama", "openai", "http://127.0.0.1:11434/v1", null, createdAt = 1),
            listOf(
                ModelEntity("m1", "p1", "qwen", "qwen", addedAt = 1),
                ModelEntity("m2", "p1", "llama", "llama", addedAt = 1),
            ),
        )
        val vm = vm()
        advanceUntilIdle()
        assertEquals(1, vm.rows.value.size)
        assertEquals(2, vm.rows.value.single().modelCount)
    }

    @Test
    fun `discover selects all and save persists provider plus models`() = runTest(dispatcher) {
        discoverer.result = DiscoveryResult(
            models = listOf(DiscoveredModel("qwen3.5-9b"), DiscoveredModel("qwen3-vl")),
            baseUrlUsed = "http://127.0.0.1:11434/v1",
        )
        val vm = discoverThenSave()

        assertEquals(1, store.providers.value.size)
        assertEquals(
            listOf("qwen3.5-9b", "qwen3-vl"),
            store.models.value.values.single().map { it.modelId },
        )
        assertNull(vm.editor.value, "保存成功后编辑器应关闭")
    }

    @Test
    fun `bulk selection uses latest discovery and keeps saved and manual Gemini models`() = runTest(dispatcher) {
        val url = "https://generativelanguage.googleapis.com/v1beta"
        val provider = ProviderEntity("p1", "Google Gemini", Providers.API_GEMINI, url, "k1", createdAt = 1)
        val existing = ModelEntity("m1", provider.id, "saved-model", "Saved model", addedAt = 1)
        store.seed(provider, listOf(existing))
        store.vault["k1"] = "fixture-key"
        val vm = vm()
        advanceUntilIdle()
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateManualInput("manual-model")
        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("old-model")))
        vm.discover()
        advanceUntilIdle()
        vm.setAllDiscoveredModelsSelected(false)
        assertEquals(emptySet(), vm.editor.value?.selected)

        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("new-a"), DiscoveredModel("new-b")))
        vm.discover()
        advanceUntilIdle()
        vm.toggleModel("new-b")
        vm.setAllDiscoveredModelsSelected(true)
        assertEquals(setOf("new-a", "new-b"), vm.editor.value?.selected)
        vm.setAllDiscoveredModelsSelected(false)
        assertEquals(emptySet(), vm.editor.value?.selected)
        vm.save()
        advanceUntilIdle()

        assertEquals(Providers.API_GEMINI, discoverer.lastApiType)
        assertEquals(url, discoverer.lastBaseUrl)
        assertEquals("fixture-key", discoverer.lastApiKey)
        assertEquals(provider, store.providers.value.single())
        val saved = store.models.value.getValue(provider.id)
        assertEquals(existing, saved.first())
        assertEquals(listOf("saved-model", "manual-model"), saved.map { it.modelId })
    }

    @Test
    fun `manual fallback adds manual model ids`() = runTest(dispatcher) {
        discoverer.result = DiscoveryResult(manualFallback = true)
        val vm = vm()
        vm.startAdd()
        vm.updateName("自定义")
        vm.updateBaseUrl("https://gateway.example.com/v1")
        vm.discover()
        advanceUntilIdle()
        assertNotNull(vm.editor.value)
        vm.updateManualInput("model-a\nmodel-b")
        vm.save()
        advanceUntilIdle()

        assertEquals(
            listOf("model-a", "model-b"),
            store.models.value.values.single().map { it.modelId },
        )
    }

    @Test
    fun `blank name is rejected before touching storage`() = runTest(dispatcher) {
        val vm = vm()
        vm.startAdd()
        vm.updateBaseUrl("https://api.example.com/v1")
        vm.save()
        advanceUntilIdle()
        assertEquals(ProviderFormError.NAME_REQUIRED, vm.editor.value?.error)
        assertTrue(store.providers.value.isEmpty())
    }

    @Test
    fun `invalid base url is rejected`() = runTest(dispatcher) {
        val vm = vm()
        vm.startAdd()
        vm.updateName("X")
        vm.updateBaseUrl("ftp://example.com")
        vm.discover()
        assertEquals(ProviderFormError.BASE_URL_INVALID, vm.editor.value?.error)
    }

    @Test
    fun `custom LAN provider can discover save and edit without a key`() = runTest(dispatcher) {
        val vm = vm()
        val ipv4 = "http://192.168.1.2:8080/v1"
        val ipv6 = "http://[fd00::37]:8080/v1"
        discoverer.result = DiscoveryResult(models = listOf(DiscoveredModel("local-model")))
        vm.startAdd()
        vm.selectPreset(null)
        vm.updateName("LAN")
        vm.updateBaseUrl(ipv4)
        vm.discover()
        advanceUntilIdle()
        assertEquals(ipv4, discoverer.lastBaseUrl)
        assertEquals(setOf("local-model"), vm.editor.value?.selected)
        vm.save()
        advanceUntilIdle()
        assertEquals(ipv4, store.providers.value.single().baseUrl)
        assertNull(store.providers.value.single().keyRef)

        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateBaseUrl(ipv6)
        vm.discover()
        advanceUntilIdle()
        assertEquals(ipv6, discoverer.lastBaseUrl)
        vm.save()
        advanceUntilIdle()
        assertEquals(ipv6, store.providers.value.single().baseUrl)
        assertNull(store.providers.value.single().keyRef)
    }

    @Test
    fun `public HTTP and userinfo are rejected before discovery or save`() = runTest(dispatcher) {
        val vm = vm()
        vm.startAdd()
        vm.selectPreset(null)
        vm.updateName("Unsafe")
        for (url in listOf("http://8.8.8.8/v1", "http://user@192.168.1.2/v1")) {
            vm.updateBaseUrl(url)
            vm.discover()
            advanceUntilIdle()
            assertEquals(ProviderFormError.BASE_URL_INVALID, vm.editor.value?.error)
            assertNull(discoverer.lastBaseUrl)
            vm.save()
            advanceUntilIdle()
            assertEquals(ProviderFormError.BASE_URL_INVALID, vm.editor.value?.error)
            assertTrue(store.providers.value.isEmpty())
        }
    }

    @Test
    fun `discovery exception surfaces error and keeps editor open`() = runTest(dispatcher) {
        discoverer.fail = true
        val vm = vm()
        vm.startAdd()
        vm.updateName("X")
        vm.updateBaseUrl("https://api.example.com/v1")
        vm.discover()
        advanceUntilIdle()
        assertEquals(ProviderFormError.DISCOVERY_FAILED, vm.editor.value?.error)
        assertTrue(vm.editor.value?.discovering == false)
    }

    @Test
    fun `delete removes provider`() = runTest(dispatcher) {
        store.seed(ProviderEntity("p1", "P", "openai", "https://x/v1", null, createdAt = 1))
        val vm = vm()
        advanceUntilIdle()
        vm.delete(vm.rows.value.single())
        advanceUntilIdle()
        assertTrue(store.providers.value.isEmpty())
    }

    @Test
    fun `editing with blank api key keeps existing keyRef`() = runTest(dispatcher) {
        store.seed(ProviderEntity("p1", "P", "openai", "https://x/v1", "k1", createdAt = 1))
        store.vault["k1"] = "secret"
        val vm = vm()
        advanceUntilIdle()
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateName("P2")
        vm.save()
        advanceUntilIdle()

        assertEquals("k1", store.providers.value.single().keyRef)
        assertEquals("secret", store.vault["k1"])
        assertEquals("P2", store.providers.value.single().name)
    }

    @Test
    fun `protocol suggestions keep existing addresses and changing address drops the saved key from discovery`() = runTest(dispatcher) {
        val storedUrl = "https://gateway.example/v1"
        store.seed(ProviderEntity("p", "Gateway", Providers.API_OPENAI, storedUrl, "ref", createdAt = 0))
        store.vault["ref"] = "saved-key"
        val vm = vm()
        advanceUntilIdle()
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateApiType(Providers.API_GEMINI)
        assertEquals(storedUrl, vm.editor.value?.baseUrl)
        vm.discover()
        advanceUntilIdle()
        assertEquals("saved-key", discoverer.lastApiKey)

        vm.updateBaseUrl("https://generativelanguage.googleapis.com")
        assertTrue(vm.editor.value!!.addressChanged)
        vm.discover()
        advanceUntilIdle()
        assertEquals("https://generativelanguage.googleapis.com/v1beta", discoverer.lastBaseUrl)
        assertEquals(Providers.API_GEMINI, discoverer.lastApiType)
        assertNull(discoverer.lastApiKey)
        vm.save()
        advanceUntilIdle()
        assertNull(store.providers.value.single().keyRef)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", store.providers.value.single().baseUrl)

        vm.startAdd()
        vm.selectPreset(null)
        vm.updateApiType(Providers.API_ANTHROPIC)
        assertEquals("https://api.anthropic.com/v1", vm.editor.value?.baseUrl)
        vm.updateApiKey("draft-key")
        vm.updateApiType(Providers.API_GEMINI)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", vm.editor.value?.baseUrl)
        assertEquals("", vm.editor.value?.apiKey)
    }

    @Test
    fun `generation form rejects invalid numbers and can save explicit zeros then clear them`() = runTest(dispatcher) {
        val vm = vm()
        vm.startAdd()
        vm.selectPreset(null)
        vm.updateName("Gemini")
        vm.updateApiType(Providers.API_GEMINI)
        vm.updateGeneration(GenerationField.TEMPERATURE, "NaN")
        vm.updateGeneration(GenerationField.TOP_K, "0")
        vm.save()
        advanceUntilIdle()
        assertEquals(ProviderFormError.INVALID_GENERATION, vm.editor.value?.error)
        assertTrue(vm.editor.value!!.generationExpanded)
        assertTrue(store.providers.value.isEmpty())

        vm.updateGeneration(GenerationField.TEMPERATURE, "0")
        vm.updateGeneration(GenerationField.TOP_K, "")
        vm.updateGeneration(GenerationField.SEED, "0")
        vm.updateGeneration(GenerationField.FREQUENCY_PENALTY, "-0,5")
        vm.save()
        advanceUntilIdle()
        assertEquals(ProviderGenerationOptions(temperature = 0f, frequencyPenalty = -0.5f, seed = 0),
            store.providers.value.single().generationOptions)
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        assertEquals("0", vm.editor.value?.generation?.get(GenerationField.SEED))
        vm.updateGeneration(GenerationField.SEED, "")
        vm.updateGeneration(GenerationField.TEMPERATURE, " ")
        vm.updateGeneration(GenerationField.FREQUENCY_PENALTY, "")
        vm.save()
        advanceUntilIdle()
        assertNull(vm.editor.value)
        assertEquals(ProviderGenerationOptions(), store.providers.value.single().generationOptions)
    }

    @Test
    fun `saving Responses preserves hidden Chat settings and lets visible fields clear`() = runTest(dispatcher) {
        val options = ProviderGenerationOptions(temperature = 0.7f, presencePenalty = 0f, frequencyPenalty = -0.5f, seed = 0)
        store.seed(ProviderEntity("p", "OpenAI", Providers.API_OPENAI_CHAT_COMPLETIONS, "https://api.openai.com/v1",
            null, createdAt = 0, generationOptions = options))
        val vm = vm()
        advanceUntilIdle()
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateApiType(Providers.API_OPENAI_RESPONSES)
        vm.updateGeneration(GenerationField.TEMPERATURE, "")
        vm.save()
        advanceUntilIdle()
        assertNull(vm.editor.value)
        assertEquals(Providers.API_OPENAI_RESPONSES, store.providers.value.single().apiType)
        assertEquals(options.copy(temperature = null), store.providers.value.single().generationOptions)

        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateApiType(Providers.API_OPENAI_CHAT_COMPLETIONS)
        val draft = assertNotNull(vm.editor.value).generation
        assertEquals("0", draft[GenerationField.SEED])
        assertEquals("0.0", draft[GenerationField.PRESENCE_PENALTY])
        assertEquals("-0.5", draft[GenerationField.FREQUENCY_PENALTY])
        vm.updateGeneration(GenerationField.SEED, "")
        vm.save()
        advanceUntilIdle()
        assertEquals(options.copy(temperature = null, seed = null), store.providers.value.single().generationOptions)
    }

    @Test
    fun `output minimum follows automatic route and explicit protocol`() = runTest(dispatcher) {
        val vm = vm()
        vm.startAdd()
        vm.selectPreset(null)
        vm.updateName("Gateway")
        vm.updateGeneration(GenerationField.MAX_OUTPUT_TOKENS, "15")
        for (url in listOf("https://api.openai.com/v1", "https://gateway.example/v1")) {
            vm.updateBaseUrl(url)
            vm.save()
            advanceUntilIdle()
            assertEquals(ProviderFormError.INVALID_GENERATION, vm.editor.value?.error)
            assertTrue(store.providers.value.isEmpty())
        }

        vm.updateApiType(Providers.API_OPENAI_CHAT_COMPLETIONS)
        vm.updateGeneration(GenerationField.MAX_OUTPUT_TOKENS, "1")
        vm.save()
        advanceUntilIdle()
        assertNull(vm.editor.value)
        assertEquals(1, store.providers.value.single().generationOptions.maxOutputTokens)

        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateApiType(Providers.API_OPENAI)
        vm.updateBaseUrl("https://api.moonshot.cn/v1")
        vm.save()
        advanceUntilIdle()
        assertNull(vm.editor.value)
        assertEquals(1, store.providers.value.single().generationOptions.maxOutputTokens)

        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateApiType(Providers.API_OPENAI_RESPONSES)
        vm.save()
        advanceUntilIdle()
        assertEquals(ProviderFormError.INVALID_GENERATION, vm.editor.value?.error)
        vm.updateGeneration(GenerationField.MAX_OUTPUT_TOKENS, "16")
        vm.save()
        advanceUntilIdle()
        assertNull(vm.editor.value)
        assertEquals(16, store.providers.value.single().generationOptions.maxOutputTokens)
    }

    @Test
    fun `manual ids already added are skipped`() = runTest(dispatcher) {
        store.seed(
            ProviderEntity("p1", "P", "openai", "https://x/v1", null, createdAt = 1),
            listOf(ModelEntity("m1", "p1", "model-a", "model-a", addedAt = 1)),
        )
        val vm = vm()
        advanceUntilIdle()
        vm.startEdit(vm.rows.value.single())
        advanceUntilIdle()
        vm.updateManualInput("model-a, model-b")
        vm.save()
        advanceUntilIdle()

        assertEquals(
            listOf("model-a", "model-b"),
            store.models.value.getValue("p1").map { it.modelId },
        )
    }
}
