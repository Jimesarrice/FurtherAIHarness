package dev.aiharness.core.data.workspace

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.DocVersionEntity
import dev.aiharness.core.data.db.DocumentEntity
import dev.aiharness.core.data.db.MeetingEntity
import dev.aiharness.core.workspace.LibraryHit
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceDoc
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.coroutines.flow.first
import java.util.UUID

/**
 * WorkspaceStore 的 Room 实现（B16）。
 *
 * 文档写入与版本快照在同一事务内完成：文档正文与 doc_versions 不能出现「正文更新了、版本没记」的半状态。
 * 资料库检索先按条目标题 + 分块文本做关键词打分（B17 再接嵌入/重排）；会议读取直接映射既有 meetings 行。
 */
class RoomWorkspaceStore(
    private val db: AiHarnessDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : WorkspaceStore {

    override suspend fun listDocs(): List<WorkspaceDoc> =
        db.documentDao().observeAll().first().map { it.toDoc(version = 0) }

    override suspend fun readDoc(idOrTitle: String): WorkspaceDoc? {
        val doc = findDoc(idOrTitle) ?: return null
        return doc.toDoc(version = db.documentDao().maxVersion(doc.id))
    }

    override suspend fun writeDoc(title: String, content: String): WorkspaceDoc = writeDoc(title, content, newOnly = false)

    suspend fun createAutomationDoc(title: String, content: String): WorkspaceDoc = writeDoc(title, content, newOnly = true)

    /** New-only document with the existing workspace recording provenance (including doc_read). */
    suspend fun createRecordingDoc(title: String, content: String): WorkspaceDoc =
        writeDoc(title, content, newOnly = true, idPrefix = "meeting-")

    private suspend fun writeDoc(title: String, content: String, newOnly: Boolean, idPrefix: String = ""): WorkspaceDoc {
        require(title.isNotBlank()) { "标题不能为空" }
        require(content.isNotBlank()) { "内容不能为空" }
        return db.withTransaction {
            val now = clock()
            val existing = db.documentDao().observeAll().first()
                .firstOrNull { it.title == title.trim() }
            check(!newOnly || existing == null) { "标题已存在，不会覆盖文档" }
            val doc = if (existing == null) {
                DocumentEntity(
                    id = idPrefix + UUID.randomUUID().toString(),
                    folderId = null,
                    title = title.trim(),
                    contentMd = content,
                    createdAt = now,
                    updatedAt = now,
                ).also { db.documentDao().insert(it) }
            } else {
                ensureSnapshot(existing)
                existing.copy(contentMd = content, updatedAt = now).also { db.documentDao().update(it) }
            }
            val version = db.documentDao().maxVersion(doc.id) + 1
            val undoToken=UUID.randomUUID().toString()
            db.documentDao().insertVersion(
                DocVersionEntity(
                    id = undoToken,
                    docId = doc.id,
                    version = version,
                    contentMd = content,
                    createdAt = now,
                )
            )
            doc.toDoc(version).copy(undoToken=undoToken)
        }
    }

    override suspend fun editDoc(idOrTitle: String, content: String): WorkspaceDoc? {
        if (content.isBlank()) return null
        return db.withTransaction {
            val existing = findDoc(idOrTitle) ?: return@withTransaction null
            val now = clock()
            ensureSnapshot(existing)
            val updated = existing.copy(contentMd = content, updatedAt = now)
            db.documentDao().update(updated)
            val version = db.documentDao().maxVersion(updated.id) + 1
            val undoToken=UUID.randomUUID().toString()
            db.documentDao().insertVersion(
                DocVersionEntity(
                    id = undoToken,
                    docId = updated.id,
                    version = version,
                    contentMd = content,
                    createdAt = now,
                )
            )
            updated.toDoc(version).copy(undoToken=undoToken)
        }
    }

    private suspend fun ensureSnapshot(doc:DocumentEntity){
        val version=db.documentDao().maxVersion(doc.id)
        val snapshot=db.documentDao().versionNumber(doc.id,version)
        if(snapshot==null || snapshot.contentMd!=doc.contentMd)db.documentDao().insertVersion(DocVersionEntity(UUID.randomUUID().toString(),doc.id,version+1,doc.contentMd,doc.updatedAt))
    }
    override suspend fun hasDocUndo(token:String):Boolean=db.documentDao().versionById(token)!=null
    override suspend fun undoDoc(token:String):String=db.withTransaction {
        val version=db.documentDao().versionById(token)?:error("文档撤销token不存在或已消费")
        val current=db.documentDao().byId(version.docId)?:error("文档不存在")
        require(db.documentDao().maxVersion(current.id)==version.version && current.contentMd==version.contentMd && current.updatedAt==version.createdAt){"文档已变化，拒绝撤销覆盖"}
        val old=db.documentDao().versionNumber(current.id,version.version-1)
        if(old==null){db.documentDao().delete(current);"已撤销新建文档"}
        else {
            val now=clock();db.documentDao().update(current.copy(contentMd=old.contentMd,updatedAt=now))
            db.documentDao().insertVersion(DocVersionEntity(UUID.randomUUID().toString(),current.id,version.version+1,old.contentMd,now))
            "已恢复文档先前正文；保留版本历史"
        }
    }

    override suspend fun deleteDoc(id: String) {
        db.documentDao().byId(id)?.let { db.documentDao().delete(it) }
    }

    override suspend fun searchLibrary(query: String, topK: Int): List<LibraryHit> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val limit = topK.coerceIn(1, 50)
        val items = db.libraryDao().observeAll().first()
        val hits = ArrayList<LibraryHit>()
        for (item in items) {
            val titleHit = item.title.lowercase().contains(q)
            val chunks = db.libraryDao().chunks(item.id)
            val matchingChunk = chunks.firstOrNull { it.text.lowercase().contains(q) }
            if (!titleHit && matchingChunk == null) continue
            val occurrences = chunks.sumOf { chunk ->
                countOccurrences(chunk.text.lowercase(), q)
            } + if (titleHit) 1 else 0
            val score = (if (titleHit) 10.0 else 0.0) + occurrences * 0.5 +
                (if (matchingChunk != null) 2.0 else 0.0) +
                (if (item.tagsJson.lowercase().contains(q)) 1.0 else 0.0)
            hits += LibraryHit(
                itemId = item.id,
                title = item.title,
                snippet = matchingChunk?.let { snippet(it.text, it.text.lowercase().indexOf(q)) }
                    ?: "标题命中：${item.title}",
                score = score,
            )
        }
        return hits.sortedWith(compareByDescending<LibraryHit> { it.score }.thenBy { it.title })
            .take(limit)
    }

    override suspend fun listMeetings(): List<MeetingView> =
        db.meetingDao().observeAll().first().map { it.toView() }

    override suspend fun readMeeting(idOrTitle: String?): MeetingView? {
        val meetings = db.meetingDao().observeAll().first()
        if (idOrTitle.isNullOrBlank()) return meetings.maxByOrNull { it.createdAt }?.toView()
        return meetings.firstOrNull { it.id == idOrTitle || it.title == idOrTitle }?.toView()
    }

    override suspend fun createMeeting(title: String, transcript: String): MeetingView {
        require(title.isNotBlank()) { "会议标题不能为空" }
        require(transcript.isNotBlank()) { "会议转写不能为空" }
        val meeting = MeetingEntity(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            audioPath = null,
            transcriptJson = transcript,
            summaryMd = "",
            status = "done",
            createdAt = clock(),
        )
        db.meetingDao().insert(meeting)
        return meeting.toView()
    }

    override suspend fun updateMeetingSummary(id: String, summary: String): MeetingView? = db.withTransaction {
        val existing = db.meetingDao().byId(id) ?: return@withTransaction null
        val updated = existing.copy(summaryMd = summary)
        db.meetingDao().update(updated)
        updated.toView()
    }

    override suspend fun deleteMeeting(id: String) {
        db.meetingDao().byId(id)?.let { db.meetingDao().delete(it) }
    }

    private suspend fun findDoc(idOrTitle: String): DocumentEntity? =
        db.documentDao().byId(idOrTitle)
            ?: db.documentDao().observeAll().first().firstOrNull { it.title == idOrTitle }

    private fun DocumentEntity.toDoc(version: Int) = WorkspaceDoc(
        id = id,
        title = title,
        content = contentMd,
        updatedAt = updatedAt,
        version = version,
    )

    private fun MeetingEntity.toView() = MeetingView(
        id = id,
        title = title,
        transcript = transcriptJson,
        summary = summaryMd,
        createdAt = createdAt,
    )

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
        if (index < 0) return content.take(200)
        val start = (index - 60).coerceAtLeast(0)
        val end = (index + 180).coerceAtMost(content.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < content.length) "…" else ""
        return prefix + content.substring(start, end) + suffix
    }
}
