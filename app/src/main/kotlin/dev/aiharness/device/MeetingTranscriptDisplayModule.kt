package dev.aiharness.device

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.feature.workspace.MeetingPlaybackSource
import dev.aiharness.feature.workspace.MeetingTranscriptSource

@Module
@InstallIn(SingletonComponent::class)
object MeetingTranscriptDisplayModule {
    @Provides
    fun provideMeetingTranscriptSource(files: MeetingFiles): MeetingTranscriptSource {
        val display = meetingTranscriptSource(files::projectTranscriptRows)
        return object : MeetingTranscriptSource by display, MeetingPlaybackSource {
            override suspend fun openPlayback(meetingId: String, transcript: String) = files.openPlayback(meetingId, transcript)
        }
    }
}

internal fun meetingTranscriptSource(
    project: suspend (String, String, MeetingTranscriptRowProjection, MeetingTranscriptRowProjection.Request) ->
        MeetingTranscriptRowProjection.Snapshot?,
): MeetingTranscriptSource = MeetingTranscriptSource { meetingId, transcript ->
    val projection = MeetingTranscriptRowProjection()
    // MT9N validates the full selected meeting ID and establishes source provenance itself.
    val page = projection.open(meetingId.removePrefix("meeting-"))
    try {
        val snapshot = project(meetingId, transcript, projection, checkNotNull(projection.begin(page)))
        if (snapshot?.transcript == transcript && snapshot.blocks.any { it is MeetingTranscriptRowProjection.Block.Utterance }) {
            snapshot.blocks.map { it.text }
        } else null
    } finally {
        projection.leave(page)
    }
}
