package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** Display-only. Returns exact blocks (including separators), or null when no proof is available. */
fun interface MeetingTranscriptSource {
    suspend fun read(meetingId: String, expectedTranscript: String): List<String>?
}

@Composable
internal fun rememberMeetingTranscriptBlocks(
    source: MeetingTranscriptSource?,
    selectedId: String,
    state: MeetingDetailUiState,
    isCurrentTranscript: (Any) -> Boolean,
): List<String>? {
    val transcript = state.meeting?.takeIf { it.id == selectedId }?.transcript
    val revision = state.transcriptRevision
    // Replacement gets a fresh empty slot, not an effect that clears the previous result later.
    var rows by remember(source, selectedId, revision, transcript) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(source, selectedId, revision, transcript) {
        if (source == null || transcript.isNullOrBlank() || !isCurrentTranscript(revision)) return@LaunchedEffect
        val blocks = try {
            source.read(selectedId, transcript)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        coroutineContext.ensureActive()
        if (isCurrentTranscript(revision)) rows = transcriptBodyBlocks(transcript, blocks)
    }
    return rows
}

// Keep one GroupedSection row and cap the number of Text layouts (not the text). Large projections
// retain the original single Text. Consume only MT9N's explicit LF separators; the Column supplies
// those line breaks without a separator node. Never split a multiline block into its lines.
private const val MAX_BODY_BLOCKS = 64

internal fun transcriptBodyBlocks(transcript: String, blocks: List<String>?): List<String>? {
    if (blocks == null || blocks.size !in 1..(2 * MAX_BODY_BLOCKS - 1) || blocks.size % 2 == 0) return null
    val body = ArrayList<String>((blocks.size + 1) / 2)
    var offset = 0
    blocks.forEachIndexed { index, text ->
        if (index % 2 == 1) {
            if (text != "\n") return null
        } else {
            if (text.isBlank()) return null
            body += text
        }
        if (!transcript.startsWith(text, offset)) return null
        offset += text.length
    }
    return body.takeIf { offset == transcript.length }
}

@Composable
internal fun MeetingTranscriptSection(heading: String, transcript: String, bodyBlocks: List<String>?) {
    GroupedSection(header = heading) {
        row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg)) {
                if (bodyBlocks == null) TranscriptBodyText(transcript)
                else bodyBlocks.forEach { TranscriptBodyText(it) }
            }
        }
    }
}

@Composable
internal fun PlaybackTranscriptGroup(
    heading: String?, blocks: List<String>, indices: List<Int>, available: Set<Int>, active: Int?, play: (Int) -> Unit,
) {
    GroupedSection(header = heading) {
        row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg)) {
                indices.forEach { index ->
                    val text = blocks[index]
                    val timestamp = if (index in available) transcriptTimestamp(text) else null
                    if (timestamp == null) TranscriptBodyText(text)
                    else Column(playbackHighlight(index == active)) {
                        PlaybackTimestamp(timestamp.value, index, index == active, "playback-utterance-$index", play)
                        TranscriptBodyText(text.substring(timestamp.range.last + 1))
                    }
                }
            }
        }
    }
}

@Composable
private fun TranscriptBodyText(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        style = AppType.Body,
        color = AppTheme.extendedColors.label,
        textAlign = TextAlign.Left,
    )
}
