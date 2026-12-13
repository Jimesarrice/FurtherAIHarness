package dev.aiharness.ui

import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.MeetingReviewRow
import dev.aiharness.core.data.db.MeetingReviewTranscript
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** No file reconciliation, fallback lookup, or write API. Only already-projected Room rows. */
internal interface ChatMeetingReader {
    suspend fun list(): List<MeetingReviewRow>
    suspend fun readExact(id: String): MeetingTranscriptSnapshot?
    fun observeExact(id: String): Flow<MeetingTranscriptSnapshot?>
}

internal class ProjectedChatMeetingReader @Inject constructor(db: AiHarnessDatabase) : ChatMeetingReader {
    private val dao = db.meetingDao()

    override suspend fun list(): List<MeetingReviewRow> = dao.listForActionReview()

    override suspend fun readExact(id: String): MeetingTranscriptSnapshot? {
        val row = dao.readActionReviewTranscript(id)
        return withContext(Dispatchers.Default) { row.snapshot(id) }
    }

    override fun observeExact(id: String): Flow<MeetingTranscriptSnapshot?> = dao.observeActionReviewTranscript(id)
        .distinctUntilChanged() // Unrelated Room updates need not rehash an unchanged transcript.
        .map { it.snapshot(id) }
        .flowOn(Dispatchers.Default)

    private fun MeetingReviewTranscript?.snapshot(id: String): MeetingTranscriptSnapshot? =
        this?.takeIf { it.id == id }?.let { MeetingTranscriptSnapshot.capture(MeetingView(it.id, "", it.raw, "")) }
}
