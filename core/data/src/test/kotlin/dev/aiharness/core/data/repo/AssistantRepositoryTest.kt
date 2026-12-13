package dev.aiharness.core.data.repo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.AssistantEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantRepositoryTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var repo: AssistantRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AssistantRepository(db.assistantDao())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `seed inserts presets only when empty`() = runBlocking {
        val presets = listOf(
            AssistantEntity("preset-a", "A", "prompt A", defaultModelRef = null, presetId = "preset-a"),
            AssistantEntity("preset-b", "B", "prompt B", defaultModelRef = null, presetId = "preset-b"),
        )
        assertTrue(repo.seedIfEmpty(presets))
        assertEquals(listOf("A", "B"), repo.observeAll().first().map { it.name })
        assertTrue(!repo.seedIfEmpty(presets))
        assertEquals(2, repo.observeAll().first().size)
    }

    @Test
    fun `save creates then updates assistant`() = runBlocking {
        val created = repo.save(
            name = "写作助手",
            systemPrompt = "你是写作助手",
            thinkingLevel = "low",
            toolSetJson = """["read_url"]""",
            contextLimit = 8192,
        )
        assertEquals("写作助手", repo.byId(created.id)?.name)

        val updated = repo.save(
            id = created.id,
            name = "写作助手 2",
            systemPrompt = "新提示词",
            thinkingLevel = "high",
            toolSetJson = """["doc_read","doc_write"]""",
            contextLimit = 16384,
        )
        assertEquals(created.id, updated.id)
        assertEquals("写作助手 2", repo.byId(created.id)?.name)
        assertEquals("high", repo.byId(created.id)?.thinkingLevel)
        assertEquals(16384, repo.byId(created.id)?.contextLimit)
    }

    @Test
    fun `validation rejects blank name or prompt`() = runBlocking {
        val failures = listOf(
            runCatching { repo.save(name = "", systemPrompt = "x") },
            runCatching { repo.save(name = "A", systemPrompt = "  ") },
        )
        assertTrue(failures.all { it.isFailure })
        assertTrue(repo.observeAll().first().isEmpty())
    }

    @Test
    fun `delete removes assistant`() = runBlocking {
        val created = repo.save(name = "A", systemPrompt = "p")
        assertNotNull(repo.byId(created.id))
        repo.delete(created.id)
        assertNull(repo.byId(created.id))
    }
}
