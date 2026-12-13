package dev.aiharness.feature.workspace

import kotlinx.coroutines.flow.StateFlow

/** Optional capability on a navigation-bound transcript source. No paths or audio cross this boundary. */
interface MeetingPlaybackSource {
    suspend fun openPlayback(meetingId: String, transcript: String): MeetingPlaybackPage?
}

interface MeetingPlaybackPage : AutoCloseable {
    val blocks: List<String>
    /** Ordinals in [blocks], including separator slots; independent of duplicate display text. */
    val playableBlocks: Set<Int>
    val state: StateFlow<MeetingPlaybackState>
    suspend fun playBlock(index: Int)
    fun toggle()
    fun seek(positionMs: Int)
    fun skip(deltaMs: Int)
}

enum class MeetingPlaybackProblem { INTEGRITY, MISSING, RECORDING, FOCUS, OUTPUT, EXPIRED }

data class MeetingPlaybackState(
    val block: Int? = null,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val playing: Boolean = false,
    val checking: Boolean = false,
    val problem: MeetingPlaybackProblem? = null,
    val missingBlocks: Set<Int> = emptySet(),
    val closed: Boolean = false,
)

private const val CLOCK = "[\\p{Nd}]{2,}:[\\p{Nd}]{2}:[\\p{Nd}]{2}"
private val rowTimestamp = Regex("^\\[($CLOCK)–($CLOCK)](?= )")
private val minutesTimestamp = Regex("(?:^|[；;])\\s*(?:\\*\\*)?原音频时间戳[：:](?:\\*\\*)?\\s*(.+?)\\s*$")
private val citation = Regex("$CLOCK(?:–$CLOCK)?")

internal fun transcriptTimestamp(text: String): MatchResult? = rowTimestamp.find(text)

/** Exact, unique source citations only. Also count matching unplayable lines so they can't alias a playable row. */
internal class MeetingTimestampMap(blocks: List<String>) {
    private val labels = mutableMapOf<String, MutableList<Int?>>()

    init {
        blocks.forEachIndexed { index, block ->
            block.lineSequence().forEachIndexed lines@{ lineIndex, line ->
                val match = transcriptTimestamp(line) ?: return@lines
                val owner = index.takeIf { lineIndex == 0 }
                labels.getOrPut(match.groupValues[1]) { mutableListOf() }.add(owner)
                labels.getOrPut("${match.groupValues[1]}–${match.groupValues[2]}") { mutableListOf() }.add(owner)
            }
        }
    }

    data class Citation(val range: IntRange, val block: Int)

    fun resolve(line: String): Citation? {
        val field = minutesTimestamp.find(line)?.groups?.get(1) ?: return null
        val display = field.value.removeSurrounding("`").removeSurrounding("[", "]")
        if (!citation.matches(display)) return null
        val block = labels[display]?.singleOrNull() ?: return null
        return Citation(field.range, block)
    }
}
