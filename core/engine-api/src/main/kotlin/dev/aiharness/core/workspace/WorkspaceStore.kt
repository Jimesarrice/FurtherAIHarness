package dev.aiharness.core.workspace

/**
 * 工作区存储契约（M3 内核，B16 起由 core:data 的 RoomWorkspaceStore 实现）。
 *
 * 放在 core:engine-api（领域契约层）而不是 agent：agent 的工具、feature:workspace 的 UI、
 * core:data 的 Room 实现都消费同一套类型，避免 data → agent 的反向依赖。
 */
data class WorkspaceDoc(
    val id: String,
    val title: String,
    val content: String,
    val updatedAt: Long,
    val version: Int = 1,
    val undoToken: String? = null,
)

/** 资料库条目原文；分块/嵌入属 B17，这里先支持整篇/分块检索。 */
data class LibraryItem(
    val id: String,
    val title: String,
    val content: String,
    val tags: List<String> = emptyList(),
)

data class LibraryHit(
    val itemId: String,
    val title: String,
    val snippet: String,
    val score: Double,
)

data class MeetingView(
    val id: String,
    val title: String,
    val transcript: String,
    val summary: String,
    val createdAt: Long = 0,
)

interface WorkspaceStore {
    suspend fun listDocs(): List<WorkspaceDoc>
    suspend fun readDoc(idOrTitle: String): WorkspaceDoc?
    suspend fun writeDoc(title: String, content: String): WorkspaceDoc
    suspend fun editDoc(idOrTitle: String, content: String): WorkspaceDoc?
    suspend fun deleteDoc(id: String)
    suspend fun hasDocUndo(token: String): Boolean = false
    suspend fun undoDoc(token: String): String = error("该存储不支持文档撤销")

    suspend fun searchLibrary(query: String, topK: Int): List<LibraryHit>

    suspend fun listMeetings(): List<MeetingView>
    suspend fun readMeeting(idOrTitle: String?): MeetingView?
    suspend fun createMeeting(title: String, transcript: String): MeetingView
    suspend fun updateMeetingSummary(id: String, summary: String): MeetingView?
    suspend fun deleteMeeting(id: String)
}

/**
 * 内存实现：工具单测与无 Room 场景可用。写操作非线程安全（工具层写类不并发），读操作无副作用。
 * clock 可注入以便断言更新时间。
 */
class InMemoryWorkspaceStore(
    initialDocs: List<WorkspaceDoc> = emptyList(),
    libraryItems: List<LibraryItem> = emptyList(),
    meetings: List<MeetingView> = emptyList(),
    private val clock: () -> Long = System::currentTimeMillis,
) : WorkspaceStore {

    private val docs = LinkedHashMap<String, WorkspaceDoc>()
    private val undo=mutableMapOf<String,Pair<WorkspaceDoc?,WorkspaceDoc>>()
    override suspend fun hasDocUndo(token:String)=undo.containsKey(token)
    override suspend fun undoDoc(token:String):String {
        val (before,after)=undo[token]?:error("文档token不存在")
        require(docs[after.id]==after){"文档已变化，拒绝撤销"}
        if(before==null)docs.remove(after.id) else docs[after.id]=before
        undo.remove(token);return "文档已撤销"
    }
    private val library = libraryItems.toMutableList()
    private val meetings = meetings.toMutableList()
    private var nextDocId = 1

    init {
        initialDocs.forEach { docs[it.id] = it }
    }

    override suspend fun listDocs(): List<WorkspaceDoc> =
        docs.values.sortedByDescending { it.updatedAt }

    override suspend fun readDoc(idOrTitle: String): WorkspaceDoc? = findDoc(idOrTitle)

    override suspend fun writeDoc(title: String, content: String): WorkspaceDoc {
        require(title.isNotBlank()) { "标题不能为空" }
        require(content.isNotBlank()) { "内容不能为空" }
        val existing = docs.values.firstOrNull { it.title == title.trim() }
        val doc = if (existing == null) {
            WorkspaceDoc(
                id = "doc-${nextDocId++}",
                title = title.trim(),
                content = content,
                updatedAt = clock(),
                version = 1,
            )
        } else {
            existing.copy(content = content, updatedAt = clock(), version = existing.version + 1)
        }
        val result=doc.copy(undoToken=java.util.UUID.randomUUID().toString())
        docs[doc.id] = result;undo[result.undoToken!!]=existing to result
        return result
    }

    override suspend fun editDoc(idOrTitle: String, content: String): WorkspaceDoc? {
        if (content.isBlank()) return null
        val existing = findDoc(idOrTitle) ?: return null
        val updated = existing.copy(content = content, updatedAt = clock(), version = existing.version + 1,undoToken=java.util.UUID.randomUUID().toString())
        docs[updated.id] = updated;undo[updated.undoToken!!]=existing to updated
        return updated
    }

    override suspend fun deleteDoc(id: String) {
        docs.remove(id)
    }

    override suspend fun searchLibrary(query: String, topK: Int): List<LibraryHit> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val limit = topK.coerceIn(1, 50)
        return library.asSequence().mapNotNull { item ->
            val titleLower = item.title.lowercase()
            val contentLower = item.content.lowercase()
            val titleHit = titleLower.contains(q)
            val contentIndex = contentLower.indexOf(q)
            if (!titleHit && contentIndex < 0) return@mapNotNull null
            val occurrences = countOccurrences(contentLower, q)
            val score = (if (titleHit) 10.0 else 0.0) + occurrences * 0.5 +
                (if (contentIndex >= 0) 1.0 else 0.0) +
                (if (item.tags.any { it.lowercase().contains(q) }) 2.0 else 0.0)
            LibraryHit(
                itemId = item.id,
                title = item.title,
                snippet = if (contentIndex >= 0) {
                    snippet(item.content, contentIndex)
                } else {
                    "标题命中：${item.title}；${item.content.take(160)}"
                },
                score = score,
            )
        }.sortedWith(compareByDescending<LibraryHit> { it.score }.thenBy { it.title })
            .take(limit)
            .toList()
    }

    override suspend fun listMeetings(): List<MeetingView> =
        meetings.sortedByDescending { it.createdAt }

    override suspend fun readMeeting(idOrTitle: String?): MeetingView? {
        if (idOrTitle.isNullOrBlank()) return meetings.maxByOrNull { it.createdAt }
        return meetings.firstOrNull { it.id == idOrTitle || it.title == idOrTitle }
    }

    override suspend fun createMeeting(title: String, transcript: String): MeetingView {
        require(title.isNotBlank()) { "会议标题不能为空" }
        require(transcript.isNotBlank()) { "会议转写不能为空" }
        val meeting = MeetingView(
            id = "meeting-${meetings.size + 1}-${clock()}",
            title = title.trim(),
            transcript = transcript,
            summary = "",
            createdAt = clock(),
        )
        meetings += meeting
        return meeting
    }

    override suspend fun updateMeetingSummary(id: String, summary: String): MeetingView? {
        val index = meetings.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = meetings[index].copy(summary = summary)
        meetings[index] = updated
        return updated
    }

    override suspend fun deleteMeeting(id: String) {
        meetings.removeAll { it.id == id }
    }

    private fun findDoc(idOrTitle: String): WorkspaceDoc? =
        docs[idOrTitle] ?: docs.values.firstOrNull { it.title == idOrTitle }

    private fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun snippet(content: String, index: Int): String {
        if (index < 0) return content.take(200).let { if (content.length > 200) "$it…" else it }
        val start = (index - 60).coerceAtLeast(0)
        val end = (index + 180).coerceAtMost(content.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < content.length) "…" else ""
        return prefix + content.substring(start, end) + suffix
    }
}
