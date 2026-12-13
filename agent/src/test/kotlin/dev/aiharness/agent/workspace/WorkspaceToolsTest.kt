package dev.aiharness.agent.workspace

import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import dev.aiharness.core.workspace.LibraryItem
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceDoc
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkspaceToolsTest {

    private var now = 100L

    private fun store(
        docs: List<WorkspaceDoc> = emptyList(),
        library: List<LibraryItem> = emptyList(),
        meetings: List<MeetingView> = emptyList(),
    ) = InMemoryWorkspaceStore(docs, library, meetings) { now }

    @Test
    fun `doc_write creates then doc_read finds by title and id`() = runBlocking {
        val s = store()
        val write = DocWriteTool(s)
        val read = DocReadTool(s)

        val created = write.run("""{"title":"周报","content":"本周完成 B15。"}""")
        assertFalse(created.isError)
        assertTrue(created.content.contains("v1"))

        val byTitle = read.run("""{"id_or_title":"周报"}""")
        assertFalse(byTitle.isError)
        assertTrue(byTitle.content.contains("本周完成 B15。"))

        val byId = read.run("""{"id_or_title":"doc-1"}""")
        assertFalse(byId.isError)
        assertTrue(byId.content.contains("周报"))
    }

    @Test
    fun `writing same title increments version`() = runBlocking {
        val s = store()
        val write = DocWriteTool(s)
        now = 100
        val first = s.writeDoc("周报", "v1")
        now = 200
        val second = s.writeDoc("周报", "v2")
        assertEquals(first.id, second.id)
        assertEquals(2, second.version)
        assertEquals(200L, second.updatedAt)
        assertTrue(write.run("""{"title":"周报","content":"v3"}""").content.contains("v3"))
        assertEquals("v3", s.readDoc("周报")?.content)
    }

    @Test
    fun `doc_edit updates existing and rejects unknown`() = runBlocking {
        val s = store(listOf(WorkspaceDoc("d1", "方案", "旧内容", 1)))
        val edit = DocEditTool(s)

        val ok = edit.run("""{"id_or_title":"方案","content":"新内容"}""")
        assertFalse(ok.isError)
        assertTrue(ok.content.contains("v2"))
        assertEquals("新内容", s.readDoc("d1")?.content)

        val missing = edit.run("""{"id_or_title":"不存在","content":"x"}""")
        assertTrue(missing.isError)
    }

    @Test
    fun `doc tools validate blank and missing parameters without throwing`() = runBlocking {
        val s = store()
        val write = DocWriteTool(s)
        assertTrue(write.run("""{"title":"","content":"x"}""").isError)
        assertTrue(write.run("""{"title":"a","content":"   "}""").isError)
        assertTrue(write.run("""{"title":"a"}""").isError)
        assertTrue(write.run("not-json").isError)
        assertTrue(DocReadTool(s).run("""{"id_or_title":"nope"}""").isError)
    }

    @Test
    fun `write tools are not read-only so approval gate asks`() {
        val s = store()
        assertFalse(DocWriteTool(s).definition.isReadOnly)
        assertFalse(DocEditTool(s).definition.isReadOnly)
        assertTrue(DocReadTool(s).definition.isReadOnly)
        assertTrue(LibrarySearchTool(s).definition.isReadOnly)
        assertTrue(MeetingReadTool(s).definition.isReadOnly)
    }

    @Test
    fun `library_search ranks title hits before body hits and keeps sources`() = runBlocking {
        val s = store(
            library = listOf(
                LibraryItem("i1", "会议纪要模板", "普通的模板内容"),
                LibraryItem("i2", "产品说明", "会议纪要应该包含决议和待办"),
                LibraryItem("i3", "无关", "完全不相关"),
            )
        )
        val hits = s.searchLibrary("会议纪要", topK = 5)
        assertEquals(listOf("i1", "i2"), hits.map { it.itemId })
        assertTrue(hits[0].score > hits[1].score)
        assertTrue(hits[0].snippet.contains("会议纪要"))
    }

    @Test
    fun `library_search honors top_k and returns empty for no match or blank query`() = runBlocking {
        val s = store(
            library = listOf(
                LibraryItem("i1", "A 报告", "关键词 内容"),
                LibraryItem("i2", "B 报告", "关键词 内容"),
                LibraryItem("i3", "C 报告", "关键词 内容"),
            )
        )
        assertEquals(2, s.searchLibrary("关键词", topK = 2).size)
        assertTrue(s.searchLibrary("不存在的词", 5).isEmpty())
        assertTrue(s.searchLibrary("   ", 5).isEmpty())
        val tool = LibrarySearchTool(s)
        assertTrue(tool.run("""{"query":"不存在的词"}""").content.contains("没有找到"))
    }

    @Test
    fun `library_search output is capped and numbered`() = runBlocking {
        val big = "关键词 " + "x".repeat(10_000)
        val s = store(library = List(5) { LibraryItem("i$it", "标题$it", big) })
        val result = LibrarySearchTool(s).run("""{"query":"关键词","top_k":5}""")
        assertFalse(result.isError)
        assertTrue(result.content.contains("[1]"))
        assertTrue(result.content.length < 7000)
    }

    @Test
    fun `meeting_read returns latest or specific meeting`() = runBlocking {
        val s = store(
            meetings = listOf(
                MeetingView("m1", "周会", "转写一", "纪要一", createdAt = 1),
                MeetingView("m2", "评审会", "转写二", "纪要二", createdAt = 2),
            )
        )
        val tool = MeetingReadTool(s)

        val latest = tool.run("{}")
        assertFalse(latest.isError)
        assertTrue(latest.content.contains("评审会"))
        assertTrue(latest.content.contains("纪要二"))
        assertTrue(latest.content.contains("转写二"))

        val byTitle = tool.run("""{"id_or_title":"周会"}""")
        assertTrue(byTitle.content.contains("纪要一"))

        val missing = tool.run("""{"id_or_title":"不存在"}""")
        assertTrue(missing.isError)
    }

    @Test
    fun `empty meeting store is a normal empty result not an error`() = runBlocking {
        val result = MeetingReadTool(store()).run("{}")
        assertFalse(result.isError)
        assertTrue(result.content.contains("还没有会议"))
    }

    @Test
    fun `docs list is ordered by updated time desc`() = runBlocking {
        val s = store()
        now = 10
        s.writeDoc("A", "1")
        now = 20
        s.writeDoc("B", "2")
        assertEquals(listOf("B", "A"), s.listDocs().map { it.title })
    }

    @Test
    fun `same id edit keeps id stable and changes version`() = runBlocking {
        val s = store()
        val first = s.writeDoc("X", "a")
        val second = s.editDoc(first.id, "b")
        assertNotNull(second)
        assertEquals(first.id, second.id)
        assertNotEquals(first.version, second.version)
    }
}
