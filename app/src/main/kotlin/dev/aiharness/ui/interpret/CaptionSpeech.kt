package dev.aiharness.ui.interpret

import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.feature.interpret.SpeechPcm
import dev.aiharness.feature.interpret.Subtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class CaptionSpeechProblem { LOW_MEMORY, MODEL_MISSING, FAILED }
internal class CaptionSpeechException(val problem: CaptionSpeechProblem) : Exception()

internal data class CaptionSpeechState(
    val sequence: Int? = null,
    val loading: Boolean = false,
    val problem: CaptionSpeechProblem? = null,
)

/** Main-confined, page-owned playback; unrelated to the recognition/translation jobs. */
internal class CaptionSpeech(
    private val scope: CoroutineScope,
    private val synthesize: suspend (Subtitle, Phase, Boolean, InterpretationPair?) -> SpeechPcm,
    private val play: suspend (SpeechPcm) -> Unit,
) {
    private val _state = MutableStateFlow(CaptionSpeechState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private val playback = Mutex()
    private var request = 0L

    fun toggle(line: Subtitle, phase: Phase, translationEnabled: Boolean, warmingRecognizer: InterpretationPair?) {
        val stopOnly = line.sequence == state.value.sequence && state.value.problem == null
        stop()
        if (stopOnly || !line.final || line.translated.isNullOrBlank()) return
        val id = request
        _state.value = CaptionSpeechState(line.sequence, loading = true)
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                playback.withLock {
                    val audio = synthesize(line, phase, translationEnabled, warmingRecognizer)
                    try {
                        ensureActive()
                        _state.value = CaptionSpeechState(line.sequence)
                        play(audio)
                    } finally { audio.samples.fill(0) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: CaptionSpeechException) {
                if (request == id) _state.value = CaptionSpeechState(line.sequence, problem = e.problem)
            } catch (_: Exception) {
                if (request == id) _state.value = CaptionSpeechState(line.sequence, problem = CaptionSpeechProblem.FAILED)
            } catch (_: LinkageError) {
                if (request == id) _state.value = CaptionSpeechState(line.sequence, problem = CaptionSpeechProblem.FAILED)
            } finally {
                if (request == id && _state.value.problem == null) _state.value = CaptionSpeechState()
            }
        }.also { it.start() }
    }

    fun stop() {
        request++
        job?.cancel()
        job = null
        _state.value = CaptionSpeechState()
    }
}
