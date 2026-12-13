package dev.aiharness.core.data.repo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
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
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryRepositoryTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var repo: LibraryRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = LibraryRepository(db) { 1L }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `import creates item and multiple chunks`() = runBlocking {
        val content = "第一段\n\n" + "x".repeat(2000) + "\n\n第三段"
        val result = repo.importText("长文", content, chunkSize = 800, overlap = 100)
        assertTrue(result.chunks >= 3, "2000 字符 + 800 窗口至少应切出 3 块")
        assertEquals(1, repo.observeAll().first().size)
        assertEquals(result.chunks, repo.chunkCount(result.itemId))
    }

    @Test
    fun `delete cascades chunks`() = runBlocking {
        val result = repo.importText("Note", "hello\n\nworld")
        assertTrue(repo.chunkCount(result.itemId) > 0)
        repo.delete(result.itemId)
        assertTrue(repo.observeAll().first().isEmpty())
        assertEquals(0, repo.chunkCount(result.itemId))
    }

    @Test
    fun `validation rejects blank title or content`() = runBlocking {
        val failures = listOf(
            runCatching { repo.importText("", "x") },
            runCatching { repo.importText("t", "  ") },
            runCatching { repo.importText("t", "x", chunkSize = 100) },
            runCatching { repo.importText("t", "x", chunkSize = 500, overlap = 500) },
        )
        assertTrue(failures.all { it.isFailure })
    }

    @Test
    fun `imported chunks are searchable through workspace store`() = runBlocking {
        repo.importText("会议", "会议纪要 决议 待办 负责人", chunkSize = 800, overlap = 100)
        val store = RoomWorkspaceStore(db) { 1L }
        val hits = store.searchLibrary("会议纪要", 5)
        assertEquals(1, hits.size)
        assertNotNull(hits.first().snippet)
        Unit
    }

    @Test
    fun `chunking prefers paragraph boundaries and keeps all text`() {
        val chunks = repo.chunk("A".repeat(500) + "\n\n" + "B".repeat(500), 800, 50)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.joinToString("").contains("A".repeat(100)))
        assertTrue(chunks.joinToString("").contains("B".repeat(100)))
    }
}
