package dev.aiharness.feature.assistants

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.repo.AssistantRepository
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantsViewModelTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var repo: AssistantRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AssistantRepository(db.assistantDao())
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `list observes assistants`() = runBlocking {
        repo.save(id = "a1", name = "A", systemPrompt = "p1")
        repo.save(id = "a2", name = "B", systemPrompt = "p2")
        val vm = AssistantsViewModel(repo)
        val loaded = withTimeout(5_000) { vm.state.first { it.assistants.size == 2 } }
        assertEquals(listOf("A", "B"), loaded.assistants.map { it.name })
    }

    @Test
    fun `delete removes assistant`() = runBlocking {
        repo.save(id = "a1", name = "A", systemPrompt = "p1")
        val vm = AssistantsViewModel(repo)
        withTimeout(5_000) { vm.state.first { it.assistants.size == 1 } }
        vm.delete("a1")
        withTimeout(5_000) { vm.state.first { it.assistants.isEmpty() } }
        assertTrue(vm.state.value.assistants.isEmpty())
    }

    @Test
    fun `seed presets only once`() = runBlocking {
        val presets = listOf(
            AssistantEntity("preset-a", "A", "p", defaultModelRef = null, presetId = "preset-a"),
            AssistantEntity("preset-b", "B", "p", defaultModelRef = null, presetId = "preset-b"),
        )
        assertTrue(repo.seedIfEmpty(presets))
        assertTrue(!repo.seedIfEmpty(presets))
        assertEquals(2, repo.observeAll().first().size)
    }
}
