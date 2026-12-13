package dev.aiharness.core.data.archive

import androidx.room.withTransaction
import dev.aiharness.core.data.db.*
import dev.aiharness.core.data.session.SessionEventTypes
import kotlinx.serialization.Serializable

@Serializable
data class SessionArchiveRows(
    val session: SessionEntity,
    val events: List<EventEntity>,
    val meeting: MeetingEntity?,
    val document: DocumentEntity?,
    val versions: List<DocVersionEntity>,
    val lastSeq: Int = events.lastOrNull()?.seq ?: -1,
) {
    // Approval history is intentionally not transported. A trailing approval can reserve
    // its sequence number without supplying the original type, timestamp, or payload.
    internal fun forArchive() = copy(events = events.filterNot { it.type == SessionEventTypes.TOOL_APPROVAL }
        .map { it.copy(id = 0) })

    internal fun validate(id: String, hasMeeting: Boolean) {
        val docId = "meeting-$id"
        require(session.id == id && events.size <= 50_000 && versions.size <= 4_096)
        require(events.all { it.sessionId == id && it.id == 0L && it.seq in 0 until Int.MAX_VALUE &&
            it.type.isNotBlank() && it.type != SessionEventTypes.TOOL_APPROVAL })
        require(events.zipWithNext().all { (a, b) -> a.seq < b.seq })
        require(lastSeq in (events.lastOrNull()?.seq ?: -1) until Int.MAX_VALUE)
        require(hasMeeting || meeting == null && document == null && versions.isEmpty())
        require(meeting == null || meeting.id == docId && meeting.audioPath == null)
        require(document == null || document.id == docId)
        require(document != null || versions.isEmpty())
        require(versions.all { it.docId == docId && it.version > 0 } &&
            versions.map { it.id }.toSet().size == versions.size &&
            versions.zipWithNext().all { (a, b) -> a.version < b.version })
    }
}

/** Evidence from the managed recorder manifest and rendered transcript, not an ID prefix alone. */
data class ArchiveMeetingOrigin(val createdAt: Long, val transcript: String, val documentHidden: Boolean, val workspaceHidden: Boolean)

class RoomSessionArchives(private val db: AiHarnessDatabase) {
    fun observe() = db.sessionArchiveDao().observeAll()
    suspend fun index(id: String) = db.sessionArchiveDao().bySessionId(id)

    suspend fun snapshot(id: String, origin: ArchiveMeetingOrigin?): SessionArchiveRows = db.withTransaction {
        readSnapshot(id, origin)
    }

    private suspend fun readSnapshot(id: String, origin: ArchiveMeetingOrigin?): SessionArchiveRows {
        val session = checkNotNull(db.sessionDao().byId(id)) { "会话不在活跃列表" }
        check(index(id) == null) { "已有同 ID 的会话归档" }
        val docId = "meeting-$id"
        val meeting = origin?.let { db.meetingDao().byId(docId) }
        val doc = origin?.let { db.documentDao().byId(docId) }
        val versions = doc?.let { db.documentDao().listVersions(docId) }.orEmpty()
        if (origin != null) {
            check(meeting == null || !origin.workspaceHidden && meeting.createdAt == origin.createdAt &&
                meeting.audioPath == null && meeting.transcriptJson == origin.transcript) { "同 ID 会议不属于此会话或投影已变化" }
            check(doc == null || !origin.documentHidden && doc.createdAt >= origin.createdAt &&
                (doc.contentMd == origin.transcript || versions.any { it.contentMd == origin.transcript })) {
                "同 ID 文档不属于此会话或投影已变化"
            }
        }
        return SessionArchiveRows(session, db.eventDao().list(id), meeting, doc, versions)
    }

    suspend fun commitArchive(index: SessionArchiveEntity, expected: SessionArchiveRows, origin: ArchiveMeetingOrigin?) =
        db.withTransaction {
            check(readSnapshot(index.sessionId, origin) == expected) { "会话或关联记录已变化，未归档" }
            db.sessionArchiveDao().insert(index)
            expected.document?.let { db.documentDao().delete(it) }
            expected.meeting?.let { db.meetingDao().delete(it) }
            db.sessionDao().delete(expected.session)
        }

    suspend fun checkRestore(index: SessionArchiveEntity, rows: SessionArchiveRows, hasMeeting: Boolean) = db.withTransaction {
        checkRestoreLocked(index, rows, hasMeeting)
    }

    private suspend fun checkRestoreLocked(index: SessionArchiveEntity, rows: SessionArchiveRows, hasMeeting: Boolean) {
        rows.validate(index.sessionId, hasMeeting)
        check(index(index.sessionId) == index) { "归档索引已变化" }
        check(db.sessionDao().byId(index.sessionId) == null) { "已有同 ID 的活跃会话" }
        if (hasMeeting) {
            val docId = "meeting-${index.sessionId}"
            check(db.meetingDao().byId(docId) == null && db.documentDao().byId(docId) == null &&
                rows.versions.none { db.documentDao().versionById(it.id) != null }) { "已有同 ID 的会议、文档或文档版本" }
        }
    }

    suspend fun commitRestore(index: SessionArchiveEntity, rows: SessionArchiveRows, hasMeeting: Boolean) = db.withTransaction {
        checkRestoreLocked(index, rows, hasMeeting)
        val session = rows.session
        db.sessionDao().insert(session.copy(
            assistantId = session.assistantId?.takeIf { db.assistantDao().byId(it) != null },
            groupId = session.groupId?.takeIf { it in db.sessionGroupDao().ids() },
        ))
        rows.events.forEach { db.eventDao().insert(it.copy(id = 0)) }
        if (rows.lastSeq > (rows.events.lastOrNull()?.seq ?: -1)) {
            db.eventDao().insert(EventEntity(sessionId = session.id, seq = rows.lastSeq,
                type = "archive/sequence-watermark", payloadJson = "{}", createdAt = index.archivedAt))
        }
        rows.meeting?.let { db.meetingDao().insert(it) }
        rows.document?.let { db.documentDao().insert(it) }
        rows.versions.forEach { db.documentDao().insertVersion(it) }
        check(db.sessionArchiveDao().delete(index) == 1)
    }
}
