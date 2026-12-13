package dev.aiharness.core.data.repo

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.data.session.SessionEventCodec
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.data.db.SessionDao
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * 会话行的读写（事件仍走 append-only 的 core-session/RoomEventStore）。
 *
 * 标题由 UI 传入（数据层不做本地化）；首条用户消息后由聊天层负责把标题改成摘要式短句。
 */
class SessionRepository(
    private val dao: SessionDao,
    private val deletionHandler: SessionDeletionHandler? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var database: AiHarnessDatabase? = null

    constructor(
        database: AiHarnessDatabase,
        deletionHandler: SessionDeletionHandler? = null,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(database.sessionDao(), deletionHandler, clock) {
        this.database = database
    }

    fun observeAll(): Flow<List<SessionEntity>> = dao.observeAll()

    fun observeHistory(): Flow<List<SessionEntity>> = dao.observeHistory()

    suspend fun createGroup(name: String): SessionGroupEntity {
        val group = SessionGroupEntity(UUID.randomUUID().toString(), groupName(name), clock())
        checkNotNull(database) { "Group operations require the transactional session repository" }
            .sessionGroupDao().insert(group)
        return group
    }

    fun observeGroups(): Flow<List<SessionGroupEntity>> = checkNotNull(database).sessionGroupDao().observeAll()

    suspend fun renameGroup(id: String, name: String): Int =
        checkNotNull(database).sessionGroupDao().rename(id, groupName(name))

    suspend fun deleteGroup(id: String): Int = checkNotNull(database).sessionGroupDao().delete(id)

    suspend fun setGroup(id: String, groupId: String?): Int = dao.setGroup(id, groupId)

    fun observeHasUserInput(id: String): Flow<Boolean> = dao.observeHasUserInput(id)

    suspend fun setGroupBeforeFirstInput(id: String, groupId: String?): Int = dao.setGroupBeforeFirstInput(id, groupId)

    /** Reject search subsets, duplicates and stale membership without changing any ranks. */
    suspend fun saveSessionOrder(ids: List<String>): Boolean = saveCompleteOrder(ids, dao::ids, dao::setManualPosition)

    suspend fun saveGroupOrder(ids: List<String>): Boolean {
        val groups = checkNotNull(database).sessionGroupDao()
        return saveCompleteOrder(ids, groups::ids, groups::setManualPosition)
    }

    suspend fun markUsed(id: String) = dao.markUsed(id, clock())

    private suspend fun saveCompleteOrder(
        ids: List<String>,
        loadIds: suspend () -> List<String>,
        setPosition: suspend (String, Int) -> Unit,
    ): Boolean = checkNotNull(database).withTransaction {
        val current = loadIds()
        if (ids.size != current.size || ids.toSet() != current.toSet()) return@withTransaction false
        ids.forEachIndexed { position, id -> setPosition(id, position) }
        true
    }

    private fun groupName(name: String) = name.trim().take(120).also {
        require(it.isNotBlank()) { "Group name is blank" }
    }

    suspend fun byId(id: String): SessionEntity? = dao.byId(id)

    suspend fun create(
        title: String,
        assistantId: String? = null,
        modelRef: String? = null,
        temporary: Boolean = false,
        id: String = UUID.randomUUID().toString(),
    ): SessionEntity {
        val now = clock()
        val session = SessionEntity(
            id = id,
            assistantId = assistantId,
            title = title.ifBlank { "新会话" },
            modelRef = modelRef,
            temporary = temporary,
            createdAt = now,
            updatedAt = now,
        )
        dao.insert(session)
        return session
    }

    // Targeted updates avoid lost fields when rename/model/assistant writes overlap.
    suspend fun rename(id: String, title: String) = dao.rename(id, title, clock())

    suspend fun renameIf(id: String, expected: String, title: String): Int = dao.renameIf(id, expected, title, clock())

    suspend fun setModel(id: String, modelRef: String?) = dao.setModel(id, modelRef, clock())

    suspend fun setAssistant(id: String, assistantId: String?) = dao.setAssistant(id, assistantId, clock())

    suspend fun setDraft(id: String, text: String) {
        if (database == null) dao.setDraft(id, text, clock()) else saveDraft(id, text)
    }

    suspend fun commitDraft(id: String) {
        if (database == null) dao.commitDraft(id) else consumeDraft(id, draft(id))
    }

    /** Text and append-only host metadata commit together; a failed source write publishes neither. */
    suspend fun draft(id: String): SessionDraft {
        val db = checkNotNull(database) { "Draft provenance requires the transactional session repository" }
        return db.withTransaction { readDraft(id) }
    }

    suspend fun saveDraft(
        id: String,
        text: String,
        localSources: Set<LocalContentSource> = emptySet(),
        revision: String = UUID.randomUUID().toString(),
    ): SessionDraft {
        val db = checkNotNull(database) { "Draft provenance requires the transactional session repository" }
        return db.withTransaction {
            checkNotNull(dao.byId(id)) { "Session not found" }
            val previous = readDraft(id)
            writeDraft(db, id, SessionDraft(text, localSources, revision), previous)
        }
    }

    /** Do not overwrite a draft edited outside the caller's write queue. */
    suspend fun saveDraftIfUnchanged(id: String, expected: SessionDraft, draft: SessionDraft): SessionDraft? {
        val db = checkNotNull(database) { "Draft provenance requires the transactional session repository" }
        return db.withTransaction {
            if (dao.byId(id) == null || readDraft(id) != expected) return@withTransaction null
            writeDraft(db, id, draft, expected)
        }
    }

    private suspend fun writeDraft(
        db: AiHarnessDatabase,
        id: String,
        draft: SessionDraft,
        previous: SessionDraft,
    ): SessionDraft {
        val next = draft.copy(localSources = if (draft.text.isEmpty()) emptySet() else previous.localSources + draft.localSources)
        appendDraftSources(db, id, next)
        dao.setDraft(id, next.text, clock())
        return next
    }

    suspend fun consumeDraft(id: String, expected: SessionDraft): Boolean {
        val db = checkNotNull(database) { "Draft provenance requires the transactional session repository" }
        return db.withTransaction {
            if (dao.byId(id) == null) return@withTransaction false
            // A successful send makes the session permanent even if the user has since typed again.
            dao.markPermanent(id)
            if (readDraft(id) != expected) return@withTransaction false
            appendDraftSources(db, id, SessionDraft(revision = UUID.randomUUID().toString()))
            dao.commitDraft(id)
            true
        }
    }

    private suspend fun readDraft(id: String): SessionDraft {
        val db = checkNotNull(database)
        val text = dao.byId(id)?.draftText.orEmpty()
        val metadata = db.eventDao().latestByType(id, "draft/sources")?.let {
            checkNotNull(SessionEventCodec.decode(it.type, it.payloadJson) as? SessionEvent.DraftSources) {
                "Invalid draft provenance metadata"
            }
        }
        return SessionDraft(text, if (text.isEmpty()) emptySet() else metadata?.localSources.orEmpty(), metadata?.revision.orEmpty())
    }

    private suspend fun appendDraftSources(db: AiHarnessDatabase, id: String, draft: SessionDraft) {
        val encoded = SessionEventCodec.encode(SessionEvent.DraftSources(draft.revision, draft.localSources))
        db.eventDao().insert(EventEntity(sessionId = id, seq = db.eventDao().maxSeq(id) + 1,
            type = encoded.type, payloadJson = encoded.payloadJson, createdAt = clock()))
    }

    suspend fun deleteEmptyTemporary(id: String) = dao.deleteEmptyTemporary(id)

    suspend fun touch(id: String) = dao.touch(id, clock())

    suspend fun markPermanent(id: String) = dao.markPermanent(id)

    suspend fun previewDeletion(id:String):SessionDeletionPreview = deletionHandler?.preview(id) ?: SessionDeletionPreview()

    suspend fun delete(id: String, fingerprint:String?=null) {
        val handled=if(fingerprint==null)deletionHandler?.delete(id) else deletionHandler?.deleteConfirmed(id,fingerprint)
        if(handled==true)return
        val existing = dao.byId(id) ?: return
        dao.delete(existing)
    }
}
