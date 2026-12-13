package dev.aiharness.feature.assistants

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.AssistantDao
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.AssistantRepository
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.security.KeystoreSecretVault
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantEditorViewModelTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var repo: AssistantRepository
    private lateinit var providers: ProviderRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AssistantRepository(db.assistantDao())
        providers = ProviderRepository(db.providerDao(), db.modelDao(), KeystoreSecretVault(context))
        runBlocking {
            db.providerDao().insert(
                ProviderEntity("p1", "P", "openai", "https://x/v1", null, createdAt = 1)
            )
            db.modelDao().insert(
                ModelEntity("m1", "p1", "qwen", "Qwen", addedAt = 1)
            )
        }
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private fun vm(id: String = "new") = AssistantEditorViewModel(
        SavedStateHandle(mapOf("assistantId" to id)),
        repo,
        providers,
    )

    @Test
    fun `new editor loads models and default prompt estimate`() = runBlocking {
        val vm = vm()
        val loaded = withTimeout(5_000) { vm.state.first { it.models.isNotEmpty() } }
        assertEquals(null, loaded.id)
        assertTrue(loaded.systemPrompt.contains("{{assistant_name}}"))
        assertTrue(loaded.estimatedTokens > 0)
    }

    @Test
    fun `save new assistant persists fields and tools`() = runBlocking {
        val vm = vm()
        withTimeout(5_000) { vm.state.first { it.models.isNotEmpty() } }
        vm.updateName("写作助手")
        vm.updatePrompt("你是写作助手，请输出 Markdown。")
        vm.setThinkingLevel(ThinkingLevel.HIGH)
        vm.setDefaultModel("m1")
        vm.toggleTool("doc_read")
        vm.toggleTool("doc_write")
        vm.updateContextLimit("8192")
        var saved = false
        vm.save { saved = true }
        val entity = withTimeout(5_000) {
            repo.observeAll().first { list -> list.any { it.name == "写作助手" } }
                .single { it.name == "写作助手" }
        }
        assertTrue(saved)
        assertEquals("high", entity.thinkingLevel)
        assertEquals("m1", entity.defaultModelRef)
        assertEquals(8192, entity.contextLimit)
        assertTrue(entity.toolSetJson.contains("doc_read"))
        assertTrue(entity.toolSetJson.contains("doc_write"))
    }

    @Test
    fun `validation rejects blank fields and invalid context`() = runBlocking {
        val vm = vm()
        withTimeout(5_000) { vm.state.first { it.models.isNotEmpty() } }
        vm.save { }
        assertEquals(AssistantError.NAME_REQUIRED, vm.state.value.error)

        vm.updateName("A")
        vm.updatePrompt("  ")
        vm.save { }
        assertEquals(AssistantError.PROMPT_REQUIRED, vm.state.value.error)

        vm.updatePrompt("p")
        vm.updateContextLimit("0")
        vm.save { }
        assertEquals(AssistantError.CONTEXT_INVALID, vm.state.value.error)
    }

    @Test
    fun `editing existing assistant loads and updates`() = runBlocking {
        val existing = repo.save(
            id = "a1",
            name = "旧助手",
            systemPrompt = "旧提示词",
            thinkingLevel = "low",
            toolSetJson = """["read_url"]""",
            contextLimit = 4096,
        )
        val vm = vm(existing.id)
        val loaded = withTimeout(5_000) { vm.state.first { it.name == "旧助手" } }
        assertEquals("旧提示词", loaded.systemPrompt)
        assertEquals(setOf("read_url"), loaded.toolSet)
        assertEquals(ThinkingLevel.LOW, loaded.thinkingLevel)

        vm.updatePrompt("新提示词")
        vm.save { }
        val updated = withTimeout(5_000) {
            repo.observeAll().first { list -> list.any { it.systemPrompt == "新提示词" } }
        }
        assertTrue(updated.any { it.id == existing.id && it.systemPrompt == "新提示词" })
    }

    @Test
    fun `save does not enqueue a second write while the first is pending`() = runBlocking {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        val dao = object : AssistantDao by db.assistantDao() {
            override suspend fun insert(assistant: AssistantEntity) {
                writes.incrementAndGet()
                writeStarted.complete(Unit)
                releaseWrite.await()
                db.assistantDao().insert(assistant)
            }
        }
        val vm = AssistantEditorViewModel(SavedStateHandle(), AssistantRepository(dao), providers)
        withTimeout(5_000) { vm.state.first { it.models.isNotEmpty() } }
        vm.updateName("Fixture assistant")
        vm.save { saved.complete(Unit) }
        try {
            withTimeout(5_000) { writeStarted.await() }
            assertTrue(vm.state.value.saving)
            vm.save { error("Duplicate save completed") }
            assertEquals(1, writes.get())
        } finally {
            releaseWrite.complete(Unit)
        }
        withTimeout(5_000) { saved.await() }
        assertEquals(1, dao.count())
    }

    @Test
    fun `context input with non-number is rejected`() = runBlocking {
        val vm = vm()
        withTimeout(5_000) { vm.state.first { it.models.isNotEmpty() } }
        vm.updateName("A")
        vm.updatePrompt("p")
        vm.updateContextLimit("abc")
        vm.save { }
        assertEquals(AssistantError.CONTEXT_INVALID, vm.state.value.error)
    }
}
