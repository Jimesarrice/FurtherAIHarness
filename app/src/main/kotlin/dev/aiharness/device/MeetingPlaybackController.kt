package dev.aiharness.device

import dev.aiharness.feature.workspace.MeetingPlaybackPage
import dev.aiharness.feature.workspace.MeetingPlaybackProblem
import dev.aiharness.feature.workspace.MeetingPlaybackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.coroutineContext

/** Serializes output ownership, navigation invalidation and microphone leases. No archive I/O here. */
internal class MeetingPlaybackGate {
    private var recording: Any? = null
    private val pages = mutableSetOf<MeetingPlaybackController>()

    @Synchronized fun attach(page: MeetingPlaybackController) { pages += page }
    @Synchronized fun detach(page: MeetingPlaybackController) { pages -= page }
    @Synchronized fun invalidate(sessionId: String) {
        pages.filter { it.sessionId == sessionId }.forEach { it.close() }
    }

    @Synchronized fun reserveMic(): AutoCloseable {
        check(recording == null)
        val token = Any()
        recording = token
        pages.forEach { it.interrupt(MeetingPlaybackProblem.RECORDING) }
        return AutoCloseable { synchronized(this) { if (recording === token) recording = null } }
    }

    // Call only under this monitor. Selecting in another page also supersedes unfinished verification.
    fun select(page: MeetingPlaybackController): Boolean {
        if (recording != null) return false
        pages.filter { it !== page }.forEach { it.interrupt(null) }
        return true
    }
}

internal sealed interface MeetingPlaybackCheck {
    class Verified(val samples: ShortArray) : MeetingPlaybackCheck
    class Rejected(val problem: MeetingPlaybackProblem, val archiveRows: Set<Int> = emptySet()) : MeetingPlaybackCheck
}

internal interface MeetingPlaybackOutput : AutoCloseable {
    val frame: Int
    fun start(onFocusLost: () -> Unit): Boolean
    fun pause()
    fun seek(frame: Int)
}

internal class MeetingPlaybackController(
    val sessionId: String,
    override val blocks: List<String>,
    override val playableBlocks: Set<Int>,
    private val gate: MeetingPlaybackGate,
    private val selectCheck: (Int) -> (suspend () -> MeetingPlaybackCheck)?,
    private val isCurrent: () -> Boolean,
    private val disposeSource: () -> Unit,
    private val openOutput: (ShortArray, () -> Unit) -> MeetingPlaybackOutput,
) : MeetingPlaybackPage {
    private val mutable = MutableStateFlow(MeetingPlaybackState())
    override val state = mutable.asStateFlow()
    private var selected: Any? = null
    private var focus: Any? = null
    private var output: MeetingPlaybackOutput? = null

    init { gate.attach(this) }

    override suspend fun playBlock(index: Int) {
        val token = Any()
        val check = synchronized(gate) {
            if (mutable.value.closed || index !in playableBlocks || index in mutable.value.missingBlocks) return
            if (!gate.select(this)) {
                interrupt(MeetingPlaybackProblem.RECORDING)
                return
            }
            interrupt(null)
            val candidate = selectCheck(index)
            if (candidate == null) {
                interrupt(MeetingPlaybackProblem.EXPIRED)
                return
            }
            selected = token
            mutable.value = mutable.value.copy(checking = true)
            candidate
        }
        try {
            val checked = check()
            coroutineContext.ensureActive()
            synchronized(gate) {
                if (selected !== token) return
                if (!isCurrent()) {
                    interrupt(MeetingPlaybackProblem.EXPIRED)
                    return
                }
                when (checked) {
                    is MeetingPlaybackCheck.Rejected -> {
                        interrupt(checked.problem)
                        if (checked.problem == MeetingPlaybackProblem.MISSING) {
                            mutable.value = mutable.value.copy(missingBlocks = mutable.value.missingBlocks + index + checked.archiveRows)
                        }
                    }
                    is MeetingPlaybackCheck.Verified -> guarded {
                        output = openOutput(checked.samples) { tick(token) }
                        mutable.value = mutable.value.copy(
                            block = index, durationMs = checked.samples.size / FRAMES_PER_MS, checking = false,
                        )
                        start()
                    }
                }
            }
        } catch (e: CancellationException) {
            synchronized(gate) { if (selected === token) interrupt(null) }
            throw e
        } catch (_: Exception) {
            synchronized(gate) { if (selected === token) interrupt(MeetingPlaybackProblem.OUTPUT) }
        }
    }

    override fun toggle() = synchronized(gate) {
        if (!canControl()) return@synchronized
        guarded {
            if (mutable.value.playing) pause()
            else {
                if (mutable.value.positionMs == mutable.value.durationMs) seekTo(0)
                start()
            }
        }
    }

    override fun seek(positionMs: Int) = synchronized(gate) {
        if (canControl()) guarded { seekTo(positionMs.toLong()) }
    }

    override fun skip(deltaMs: Int) = synchronized(gate) {
        if (canControl()) guarded {
            val current = if (mutable.value.playing) checkNotNull(output).frame / FRAMES_PER_MS else mutable.value.positionMs
            seekTo(current.toLong() + deltaMs)
        }
    }

    private fun canControl(): Boolean {
        if (output == null) return false
        if (isCurrent()) return true
        interrupt(MeetingPlaybackProblem.EXPIRED)
        return false
    }

    private fun start() {
        val current = checkNotNull(output)
        val generation = Any()
        focus = generation
        if (!current.start { loseFocus(generation) }) {
            focus = null
            mutable.value = mutable.value.copy(problem = MeetingPlaybackProblem.FOCUS)
        } else mutable.value = mutable.value.copy(playing = true, problem = null)
    }

    private fun pause() {
        val current = checkNotNull(output)
        focus = null
        current.pause()
        val position = (current.frame / FRAMES_PER_MS).coerceIn(0, mutable.value.durationMs)
        mutable.value = mutable.value.copy(playing = false, positionMs = position)
    }

    private fun seekTo(request: Long) {
        val current = checkNotNull(output)
        val before = mutable.value
        val target = request.coerceIn(0, before.durationMs.toLong()).toInt()
        if (before.playing) pause()
        // The end is a stopped UI position, not a playable sample.
        if (target < before.durationMs) current.seek(target * FRAMES_PER_MS)
        mutable.value = mutable.value.copy(positionMs = target)
        if (before.playing && target < before.durationMs) start()
    }

    private fun tick(token: Any) = synchronized(gate) {
        if (selected !== token || !mutable.value.playing || !canControl()) return@synchronized
        guarded {
            val previous = mutable.value
            val position = (checkNotNull(output).frame / FRAMES_PER_MS).coerceIn(0, previous.durationMs)
            if (position == previous.durationMs) pause()
            mutable.value = mutable.value.copy(positionMs = position)
        }
    }

    private fun loseFocus(generation: Any) = synchronized(gate) {
        if (focus === generation && mutable.value.playing) guarded {
            pause()
            mutable.value = mutable.value.copy(problem = MeetingPlaybackProblem.FOCUS)
        }
    }

    private inline fun guarded(action: () -> Unit) {
        try { action() } catch (_: Exception) { interrupt(MeetingPlaybackProblem.OUTPUT) }
    }

    /** Called under the gate; a stopped or stale callback can no longer affect newer output. */
    fun interrupt(problem: MeetingPlaybackProblem?) {
        val previous = mutable.value
        if (previous.closed) return
        selected = null
        focus = null
        val old = output
        output = null
        runCatching { old?.close() }
        mutable.value = MeetingPlaybackState(problem = problem, missingBlocks = previous.missingBlocks)
    }

    override fun close() = synchronized(gate) {
        if (mutable.value.closed) return@synchronized
        interrupt(null)
        mutable.value = mutable.value.copy(closed = true)
        gate.detach(this)
        disposeSource()
    }

    companion object { const val FRAMES_PER_MS = 16 }
}
