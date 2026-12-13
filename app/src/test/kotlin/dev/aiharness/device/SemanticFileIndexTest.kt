package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SemanticFileIndexTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun paragraphsRetainPositionAndFilterPrivatePaths() {
        val chunks = semanticChunks("one\ncontinued\r\n \r\nsecond\n\n" + "x".repeat(600))
        assertEquals(listOf(1, 2, 3, 3), chunks.map { it.paragraph })
        assertEquals("one\ncontinued", chunks[0].text)
        for (name in listOf("/a/.tool-state/data.md", "/a/mail/archive.txt", "/a/message.EML", "/a/.private/a.txt")) {
            assertFalse(isSemanticDocument(name), name)
        }
        assertTrue(isSemanticDocument("/a/meeting-123.md"))
    }

    @Test fun reciprocalRanksPreferAgreement() {
        assertEquals(listOf("both", "vector", "lexical"),
            reciprocalRanks(listOf("vector", "both"), listOf("lexical", "both")).take(3))
    }

    @Test fun outputAndTokenizerHaveExplicitBounds() {
        val hits = (1..20).map { SemanticHit("/sample/meeting-$it.md", it, 1, "x".repeat(384)) }
        val result = renderSemanticHits(hits)
        assertTrue(result.content.length <= 6000)
        assertContains(result.content, "已截断")
        assertEquals(setOf(LocalContentSource.RECORDING), result.localSources)
        val tokenizer = BgeWordPiece(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "汉", "cafe", "##s", "!"))
        assertEquals(listOf(2L, 4L, 5L, 6L, 7L, 3L), tokenizer.encode("汉 Cafés!"))
        assertEquals(512, tokenizer.encode("汉".repeat(999)).size)
    }

    @Test fun incrementalSearchAndCleanupUseOnlyCurrentPermittedFiles() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val meeting = root.resolve("meeting-123.md").apply { writeText("banana\n\napple") }
        val other = root.resolve("note.txt").apply { writeText("banana") }
        root.resolve("mail").mkdir()
        root.resolve("mail/private.txt").writeText("apple mail-secret")
        root.resolve(".tool-state").mkdir()
        root.resolve(".tool-state/private.txt").writeText("apple hidden-secret")
        val fts = LocalFileIndex(context)
        val fake = FakeEmbedder()
        val index = SemanticFileIndex(context, fts, fake)
        try {
            val tool = index.definition(fs).executor
            val args = """{"query":"apple","top_k":1}"""
            assertTrue(tool.execute(args).content.contains("下载"))
            assertEquals(SemanticFileIndex.BuildResult.ModelRequired, index.build(fs))
            fake.ready = true
            assertTrue(tool.execute(args).content.contains("构建"))
            fun scan() = fts.buildWithParser(fs, root) { it.readText() }
            scan()
            index.build(fs)
            val first = tool.execute(args)
            assertContains(first.content, "[1]")
            assertContains(first.content, meeting.path)
            assertContains(first.content, "段落 2")
            assertEquals(setOf(LocalContentSource.RECORDING), first.localSources)
            assertFalse(first.content.contains("secret"))
            assertEquals(3, fake.documents)
            index.build(fs)
            assertEquals(3, fake.documents)
            meeting.delete()
            other.writeText("apple and updated")
            assertFalse(tool.execute(args).content.contains(meeting.path))
            scan()
            index.build(fs)
            assertEquals(4, fake.documents)
            val result = tool.execute(args)
            assertContains(result.content, "apple and updated")
            assertTrue(result.localSources.isEmpty())
            assertEquals(1, index.chunkCount())
        } finally {
            index.close()
            fts.close()
            context.deleteDatabase("semantic-index.db")
            context.deleteDatabase("file-index.db")
        }
    }

    private class FakeEmbedder : TextEmbedder {
        var ready = false
        var documents = 0
        override val dimensions = 2
        override val modelKey = "fixture"
        override suspend fun isReady() = ready
        override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> {
            if (!query) documents += texts.size
            return texts.map { if ("apple" in it) floatArrayOf(4f, 0f) else floatArrayOf(0f, 1f) }
        }
    }
}
