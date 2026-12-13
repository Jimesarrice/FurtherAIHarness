package dev.aiharness.core.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * DAO 集合。
 *
 * 设计要点：
 * - [EventDao] **只有 insert 与查询**，没有 update/delete —— append-only 是架构铁律
 *   （计划书 §3.4），在 API 层面就不给改写历史留入口，而不是靠调用方自觉。
 * - 列表查询一律返回 Flow，UI 直接 collectAsState，不做手工刷新。
 * - 冲突策略：业务表用 ABORT（暴露重复插入的 bug），不用 REPLACE 静默覆盖。
 */

@Dao
interface ProviderDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(provider: ProviderEntity)

    @Update
    suspend fun update(provider: ProviderEntity)

    @Delete
    suspend fun delete(provider: ProviderEntity)

    @Query("SELECT * FROM providers ORDER BY created_at ASC")
    fun observeAll(): Flow<List<ProviderEntity>>

    @Query("SELECT * FROM providers WHERE id = :id")
    suspend fun byId(id: String): ProviderEntity?
}

@Dao
interface ModelDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(model: ModelEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(models: List<ModelEntity>)

    @Update
    suspend fun update(model: ModelEntity)

    @Delete
    suspend fun delete(model: ModelEntity)

    @Query("SELECT * FROM models WHERE provider_id = :providerId ORDER BY added_at ASC")
    fun observeByProvider(providerId: String): Flow<List<ModelEntity>>

    @Query("SELECT * FROM models WHERE enabled = 1 ORDER BY added_at ASC")
    fun observeEnabled(): Flow<List<ModelEntity>>

    @Query("SELECT * FROM models WHERE id = :id")
    suspend fun byId(id: String): ModelEntity?
}

@Dao
interface AssistantDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(assistant: AssistantEntity)

    @Update
    suspend fun update(assistant: AssistantEntity)

    @Delete
    suspend fun delete(assistant: AssistantEntity)

    @Query("SELECT * FROM assistants ORDER BY name ASC")
    fun observeAll(): Flow<List<AssistantEntity>>

    @Query("SELECT * FROM assistants WHERE id = :id")
    suspend fun byId(id: String): AssistantEntity?

    @Query("SELECT COUNT(*) FROM assistants")
    suspend fun count(): Int
}

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(session: SessionEntity)

    @Update
    suspend fun update(session: SessionEntity)

    @Delete
    suspend fun delete(session: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY pinned DESC, updated_at DESC, id ASC")
    fun observeAll(): Flow<List<SessionEntity>>

    // Older chats store message edits in the event log without updating the session row.
    @Query("""
        SELECT s.id, s.assistant_id, s.title, s.model_ref, s.settings_json, s.pinned,
            s.created_at, s.draft_text, s.temporary, s.group_id, s.manual_position, s.last_used_at,
            MAX(s.updated_at, COALESCE((
                SELECT e.created_at FROM events e
                WHERE e.session_id = s.id AND e.type IN (
                    'user/message', 'assistant/step', 'history/rewind', 'inbox/put', 'inbox/remove'
                )
                ORDER BY e.seq DESC LIMIT 1
            ), s.updated_at)) AS updated_at
        FROM sessions s
    """)
    fun observeHistory(): Flow<List<SessionEntity>>

    @Query("SELECT id FROM sessions")
    suspend fun ids(): List<String>

    @Query("UPDATE sessions SET group_id = :groupId WHERE id = :id")
    suspend fun setGroup(id: String, groupId: String?): Int

    @Query("SELECT EXISTS(SELECT 1 FROM events WHERE session_id = :id AND type IN ('user/message', 'inbox/put'))")
    fun observeHasUserInput(id: String): Flow<Boolean>

    @Query("""UPDATE sessions SET group_id = :groupId WHERE id = :id AND NOT EXISTS(
        SELECT 1 FROM events WHERE session_id = :id AND type IN ('user/message', 'inbox/put'))""")
    suspend fun setGroupBeforeFirstInput(id: String, groupId: String?): Int

    @Query("UPDATE sessions SET manual_position = :position WHERE id = :id")
    suspend fun setManualPosition(id: String, position: Int)

    @Query("UPDATE sessions SET last_used_at = :now WHERE id = :id AND last_used_at < :now")
    suspend fun markUsed(id: String, now: Long)

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun byId(id: String): SessionEntity?

    @Query("UPDATE sessions SET title = :title, updated_at = :now WHERE id = :id")
    suspend fun rename(id: String, title: String, now: Long)

    @Query("UPDATE sessions SET title = :title, updated_at = :now WHERE id = :id AND title = :expected")
    suspend fun renameIf(id: String, expected: String, title: String, now: Long): Int

    @Query("UPDATE sessions SET model_ref = :modelRef, updated_at = :now WHERE id = :id")
    suspend fun setModel(id: String, modelRef: String?, now: Long)

    @Query("UPDATE sessions SET assistant_id = :assistantId, updated_at = :now WHERE id = :id")
    suspend fun setAssistant(id: String, assistantId: String?, now: Long)

    @Query("UPDATE sessions SET draft_text = :text, updated_at = :now WHERE id = :id")
    suspend fun setDraft(id: String, text: String, now: Long)

    @Query("UPDATE sessions SET temporary = 0 WHERE id = :id")
    suspend fun markPermanent(id: String)

    @Query("UPDATE sessions SET draft_text = '', temporary = 0 WHERE id = :id")
    suspend fun commitDraft(id: String)

    @Query("DELETE FROM sessions WHERE id = :id AND temporary = 1 AND TRIM(draft_text, char(9) || char(10) || char(13) || ' ') = '' AND NOT EXISTS (SELECT 1 FROM events WHERE session_id = :id AND type != 'draft/sources')")
    suspend fun deleteEmptyTemporary(id: String)

    @Query("UPDATE sessions SET updated_at = :now WHERE id = :id")
    suspend fun touch(id: String, now: Long)
}

@Dao
interface SessionGroupDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(group: SessionGroupEntity)

    @Query("SELECT * FROM session_groups ORDER BY manual_position IS NULL, manual_position, created_at, id")
    fun observeAll(): Flow<List<SessionGroupEntity>>

    @Query("SELECT id FROM session_groups")
    suspend fun ids(): List<String>

    @Query("UPDATE session_groups SET name = :name WHERE id = :id")
    suspend fun rename(id: String, name: String): Int

    @Query("UPDATE session_groups SET manual_position = :position WHERE id = :id")
    suspend fun setManualPosition(id: String, position: Int)

    @Query("DELETE FROM session_groups WHERE id = :id")
    suspend fun delete(id: String): Int
}

/** Compose index writes with active-row changes in the same Room transaction. */
@Dao
interface SessionArchiveDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(archive: SessionArchiveEntity)

    @Query("SELECT * FROM session_archives WHERE session_id = :sessionId")
    suspend fun bySessionId(sessionId: String): SessionArchiveEntity?

    @Query("SELECT * FROM session_archives ORDER BY archived_at DESC, session_id ASC")
    fun observeAll(): Flow<List<SessionArchiveEntity>>

    @Delete
    suspend fun delete(archive: SessionArchiveEntity): Int
}

/** append-only：刻意不提供 update/delete。seq 分配见 EventLog（事务内取 max+1）。 */
@Dao
interface EventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: EventEntity): Long

    @Query("SELECT * FROM events WHERE session_id = :sessionId ORDER BY seq ASC")
    fun observe(sessionId: String): Flow<List<EventEntity>>

    @Query("SELECT * FROM events WHERE session_id = :sessionId ORDER BY seq ASC")
    suspend fun list(sessionId: String): List<EventEntity>

    @Query("SELECT COALESCE(MAX(seq), -1) FROM events WHERE session_id = :sessionId")
    suspend fun maxSeq(sessionId: String): Int

    @Query("SELECT * FROM events WHERE session_id = :sessionId AND type = :type ORDER BY seq DESC LIMIT 1")
    suspend fun latestByType(sessionId: String, type: String): EventEntity?

    @Query("SELECT COUNT(*) FROM events WHERE session_id = :sessionId")
    suspend fun count(sessionId: String): Int

    /** 崩溃恢复用：找出有未闭合 turn 的会话（投影层判定闭合，这里只给原始事件）。 */
    @Query("SELECT DISTINCT session_id FROM events")
    suspend fun sessionIds(): List<String>
}

@Dao
interface DocumentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(document: DocumentEntity)

    @Update
    suspend fun update(document: DocumentEntity)

    @Delete
    suspend fun delete(document: DocumentEntity)

    @Query("SELECT * FROM documents ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun byId(id: String): DocumentEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertVersion(version: DocVersionEntity)

    @Query("SELECT * FROM doc_versions WHERE doc_id = :docId ORDER BY version DESC")
    fun observeVersions(docId: String): Flow<List<DocVersionEntity>>

    @Query("SELECT * FROM doc_versions WHERE doc_id = :docId ORDER BY version ASC")
    suspend fun listVersions(docId: String): List<DocVersionEntity>

    @Query("SELECT * FROM doc_versions WHERE id = :id")
    suspend fun versionById(id: String): DocVersionEntity?

    @Query("SELECT * FROM doc_versions WHERE doc_id = :docId AND version = :version")
    suspend fun versionNumber(docId: String, version: Int): DocVersionEntity?

    @Query("SELECT COALESCE(MAX(version), 0) FROM doc_versions WHERE doc_id = :docId")
    suspend fun maxVersion(docId: String): Int
}

@Dao
interface MeetingDao {
    @Query("SELECT id, title, created_at FROM meetings WHERE status IN ('done', 'stopped') AND created_at >= :fromAt AND created_at < :toAt ORDER BY created_at LIMIT 100")
    suspend fun automationMeetings(fromAt: Long, toAt: Long): List<MeetingReviewRow>

    @Query("SELECT title, length(trim(summary_md)) > 0 AS hasMinutes FROM meetings WHERE status IN ('done', 'stopped') AND created_at < :beforeAt ORDER BY created_at DESC LIMIT 1")
    suspend fun latestAutomationMeeting(beforeAt: Long): AutomationMeetingMetadata?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(meeting: MeetingEntity)

    @Update
    suspend fun update(meeting: MeetingEntity)

    @Delete
    suspend fun delete(meeting: MeetingEntity)

    @Query("SELECT * FROM meetings ORDER BY created_at DESC")
    fun observeAll(): Flow<List<MeetingEntity>>

    @Query("SELECT * FROM meetings WHERE id = :id")
    suspend fun byId(id: String): MeetingEntity?

    @Query("SELECT id, title, created_at FROM meetings ORDER BY created_at DESC, id ASC LIMIT 50")
    suspend fun listForActionReview(): List<MeetingReviewRow>

    @Query("SELECT id, transcript_json FROM meetings WHERE id = :id")
    suspend fun readActionReviewTranscript(id: String): MeetingReviewTranscript?

    @Query("SELECT id, transcript_json FROM meetings WHERE id = :id")
    fun observeActionReviewTranscript(id: String): Flow<MeetingReviewTranscript?>
}

@Dao
interface LibraryDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(item: LibraryItemEntity)

    @Update
    suspend fun update(item: LibraryItemEntity)

    @Delete
    suspend fun delete(item: LibraryItemEntity)

    @Query("SELECT * FROM library_items ORDER BY created_at DESC")
    fun observeAll(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE id = :id")
    suspend fun byId(id: String): LibraryItemEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertChunks(chunks: List<ChunkEntity>)

    @Query("SELECT * FROM chunks WHERE item_id = :itemId ORDER BY seq ASC")
    suspend fun chunks(itemId: String): List<ChunkEntity>

    @Query("SELECT COUNT(*) FROM chunks")
    suspend fun chunkCount(): Int
}

@Dao
interface DownloadDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(download: DownloadEntity)

    @Update
    suspend fun update(download: DownloadEntity)

    @Query("SELECT * FROM downloads ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE id = :id")
    suspend fun byId(id: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE status IN ('pending', 'running', 'paused')")
    suspend fun resumable(): List<DownloadEntity>

    @Query("UPDATE downloads SET offset = :offset, updated_at = :now WHERE id = :id")
    suspend fun updateOffset(id: String, offset: Long, now: Long)
}