package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.archive.ArchiveFileKey
import dev.aiharness.core.data.archive.RoomSessionArchives
import dev.aiharness.core.data.archive.SessionArchiveZip
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionArchiveEntity
import dev.aiharness.feature.chat.ChatRuntimeRegistry
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** D3 calls these operations; neither one navigates, starts a runtime, or schedules work. */
@Singleton
class SessionArchiveService internal constructor(
    context: Context,
    db: AiHarnessDatabase,
    private val meetings: MeetingFiles,
    private val runtimeFence: RuntimeFence,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        db: AiHarnessDatabase,
        runtimes: ChatRuntimeRegistry,
        recorder: MeetingRecorder,
        meetings: MeetingFiles,
    ) : this(context, db, meetings, object : RuntimeFence {
        override suspend fun <T> withIdle(id: String, action: suspend () -> T): T =
            runtimes.removeWhenIdle(id) {
                withContext(Dispatchers.IO) { recorder.withArchiveIdle(action) }
            }
    })

    internal interface RuntimeFence {
        suspend fun <T> withIdle(id: String, action: suspend () -> T): T
    }

    private val rows = RoomSessionArchives(db)
    private val media = SessionMediaFiles(context, db)
    private val zip = SessionArchiveZip(File(context.noBackupFilesDir.canonicalFile, "session-archives"))

    fun observeArchives(): Flow<List<SessionArchiveEntity>> = rows.observe()

    suspend fun archive(sessionId: String): SessionArchiveEntity = underFence(sessionId) { checkActive ->
        val meetingFiles = meetings.archiveSources(sessionId)
        val origin = meetings.archiveOrigin(sessionId, meetingFiles)
        val snapshot = rows.snapshot(sessionId, origin)
        check(!snapshot.session.temporary || snapshot.session.draftText.isNotBlank() ||
            snapshot.events.any { it.type != "draft/sources" }) { "空白临时会话不需要归档" }
        val attachments = media.archiveSources(snapshot.events)
        val sources = (attachments + meetingFiles).toSortedMap(compareBy({ it.root }, { it.name }))
        val index = zip.publish(snapshot, sources, System.currentTimeMillis(), checkActive)
        var committed = false
        try {
            val verified = zip.verify(index, checkActive)
            if (origin != null) meetings.fenceArchiveMeeting(sessionId)
            check(meetings.archiveSources(sessionId) == meetingFiles)
            check(verified.all { entry ->
                SessionArchiveZip.digest(sources.getValue(entry.key), entry.digest.size, checkActive) == entry.digest
            }) { "归档原件已变化；活跃会话保留" }
            check(meetings.archiveOrigin(sessionId, meetingFiles) == origin)
            checkActive()
            rows.commitArchive(index, snapshot, origin)
            committed = true
            // No ownership proof for arbitrary workspace uses, other archives, or memory-only
            // references. Keep originals, including the indexed meeting directory, by default.
            index
        } finally {
            // An exception at the transaction boundary does not prove that Room rolled back.
            if (!committed && runCatching { rows.index(sessionId) == null }.getOrDefault(false)) {
                runCatching { zip.removeZip(index) }
            }
        }
    }

    /** Room restored the session. cleanupPending reports a failure cleaning this attempt's stage or ZIP. */
    data class RestoreResult(val sessionId: String, val cleanupPending: Boolean)

    suspend fun restore(sessionId: String): RestoreResult = underFence(sessionId) { checkActive ->
        val index = checkNotNull(rows.index(sessionId)) { "归档不在索引中" }
        val staged = zip.stage(index, checkActive)
        var committed = false
        var stageClean = false
        try {
            val attachments = media.archiveSources(staged.rows.events)
            check(staged.files.filter { it.key.root != "meeting" }.map { it.key }.toSet() == attachments.keys) {
                "归档附件与会话引用不一致"
            }
            if (staged.hasMeeting) {
                val saved = staged.files.filter { it.key.root == "meeting" }.associate { it.key to staged.file(it) }
                val origin = checkNotNull(meetings.archiveOrigin(sessionId, saved))
                val meeting = staged.rows.meeting
                check(meeting == null || !origin.workspaceHidden && meeting.createdAt == origin.createdAt &&
                    meeting.transcriptJson == origin.transcript)
                val doc = staged.rows.document
                check(doc == null || !origin.documentHidden && doc.createdAt >= origin.createdAt &&
                    (doc.contentMd == origin.transcript || staged.rows.versions.any { it.contentMd == origin.transcript }))
            }
            rows.checkRestore(index, staged.rows, staged.hasMeeting)
            if (staged.hasMeeting) meetings.fenceArchiveMeeting(sessionId)
            val targets = staged.files.associateWith { entry ->
                if (entry.key.root == "meeting") meetings.archiveTarget(sessionId, entry.key)
                else attachments.getValue(entry.key)
            }
            for ((entry, target) in targets) staged.install(entry, target, checkActive)
            if (staged.hasMeeting) {
                // Persistent, private projection fence, not a deletion generation or a playback
                // grant. The Room index fences projections even before the marker is installed.
                staged.installMarker("session-archive-restored-v1\n".encodeToByteArray(), meetings.restoredMarker(sessionId), checkActive)
                check(meetings.archiveSources(sessionId).keys == targets.keys.filter { it.key.root == "meeting" }.map { it.key }.toSet())
            }
            check(targets.all { (entry, target) -> SessionArchiveZip.digest(target, entry.digest.size, checkActive) == entry.digest }) {
                "还原目标已变化"
            }
            checkActive()
            rows.commitRestore(index, staged.rows, staged.hasMeeting)
            committed = true
        } finally {
            if (!committed && runCatching { rows.index(sessionId) == index }.getOrDefault(false)) staged.rollback()
            stageClean = runCatching { staged.close() }.isSuccess
        }
        // Retain interrupted witnesses on failure. After commit any equal reused destinations
        // now belong to the restored session, so only the private staging entries can go.
        // Historical stages are best-effort only. Their removal is not part of this attempt's status.
        runCatching { zip.reclaimStages(index) }
        val zipClean = runCatching { zip.removeZip(index) }.isSuccess
        RestoreResult(sessionId, !stageClean || !zipClean)
    }

    /** Keep the runtime fence through commit/release even if the requesting page disappears. */
    private suspend fun <T> underFence(id: String, action: suspend (() -> Unit) -> T): T {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        val caller = currentCoroutineContext()
        val checkActive = { caller.ensureActive() }
        return withContext(NonCancellable) {
            runtimeFence.withIdle(id) {
                meetings.withArchiveProjection {
                    checkActive()
                    action(checkActive)
                }
            }
        }
    }
}
