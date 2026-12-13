package dev.aiharness.feature.interpret

import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.feature.interpret.Subtitle.Companion.MAX_CHARS
import dev.aiharness.feature.interpret.Subtitle.Companion.MAX_EDIT_CHARS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One logical session. Each start/resume owns a fresh, independently revocable run. */
class InterpretSession(
    private val scope: CoroutineScope,
    private val input: (isCurrent: () -> Boolean, translationEnabled: Boolean) -> SpeechInputEngine,
    private val translator: Translator,
    private val recordSink: RecordSink,
    private val limitMs: Long = 30 * 60 * 1000L,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val pair: InterpretationPair = InterpretationPair.ZH_EN,
) {
    init { require(limitMs > 0) }

    private val lock = Mutex()
    private val _events = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 64)
    val events = _events.asSharedFlow()
    private val _state = MutableStateFlow(SessionState())
    val state = _state.asStateFlow()
    private var active: Run? = null
    private var retiring: Job? = null
    private var deadline: Job? = null
    private var pending: Pair<CloudRoute, CloudProposal>? = null
    private var startedAt: Long? = null
    private var nextSequence = 0
    private val captions = sortedMapOf<Int, Subtitle>()
    private val editRevisions = mutableMapOf<Int, Long>()
    private val path = mutableListOf<InterpretRoute>()
    private val selectedPairs = linkedSetOf<TranslationDirection>()

    private class Run(val route: InterpretRoute, val translate: Boolean) {
        @Volatile var current = true
        var job: Job? = null
        var link: LiveTranslateTransport.Connection? = null
        val indices = mutableMapOf<Int, Int>()
        val finalized = mutableSetOf<Int>()
        val work = if (translate) LocalWork() else null
    }

    private class TranslationWork(val sequence: Int, val edit: Boolean)

    // All queue bookkeeping is under the session lock. Live finals keep their existing backpressure;
    // edits coalesce by sequence, so accepting an edit neither drops it nor grows an unbounded backlog.
    private class LocalWork {
        val queue = Channel<TranslationWork>(Channel.UNLIMITED)
        private val queuedEdits = mutableSetOf<Int>()
        private var queuedLive = 0

        fun enqueueLive(sequence: Int): Boolean {
            if (queuedLive >= 16 || !queue.trySend(TranslationWork(sequence, edit = false)).isSuccess) return false
            queuedLive++
            return true
        }

        fun enqueueEdit(sequence: Int) {
            if (queuedEdits.add(sequence)) queue.trySend(TranslationWork(sequence, edit = true))
        }

        fun dequeued(work: TranslationWork) {
            if (work.edit) queuedEdits.remove(work.sequence) else queuedLive--
        }
    }

    /** Display this exact proposal; pass it to startCloud only on explicit positive user action. */
    suspend fun proposeCloud(route: CloudRoute): CloudProposal? = lock.withLock {
        if (!canStart()) return null
        CloudProposal(route.service).also { pending = route to it }
    }

    suspend fun dismissCloudProposal(proposal: CloudProposal) = lock.withLock {
        if (pending?.second === proposal) pending = null
    }

    /** Set [translate] false when memory permits recognition only; checked again on each resume. */
    suspend fun startLocal(translate: Boolean = true): Boolean = start(null, null, translate)

    suspend fun startCloud(route: CloudRoute, confirmed: CloudProposal?): Boolean =
        start(route, confirmed, translate = false)

    private suspend fun start(cloud: CloudRoute?, confirmed: CloudProposal?, translate: Boolean): Boolean = lock.withLock {
        if (!canStart() || pair.recognition == null) return false
        if (cloud != null && (confirmed == null || pending?.first !== cloud || pending?.second !== confirmed)) return false
        pending = null // Consume before the run is installed; never persist or reuse on rebuild.
        val run = Run(if (cloud == null) InterpretRoute.LOCAL else InterpretRoute.CLOUD, translate)
        val previous = retiring
        active = run
        if (path.lastOrNull() != run.route) path += run.route
        selectedPairs += cloud?.direction ?: pair.defaultDirection
        publish(Phase.PREPARING, run.route)
        if (startedAt == null) {
            startedAt = wallMillis()
            deadline = scope.launch { delay(limitMs); finish(timedOut = true) }
        }
        run.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                previous?.join()
                if (cloud == null) local(run) else remote(run, cloud)
                finishRun(run, if (cloud == null) InterruptReason.INPUT_FAILED else InterruptReason.CONNECTION_LOST)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finishRun(run, if (cloud == null) InterruptReason.INPUT_FAILED else InterruptReason.CONNECTION_LOST)
            } catch (_: LinkageError) {
                finishRun(run, InterruptReason.INPUT_FAILED)
            } finally {
                withContext(NonCancellable) {
                    previous?.join() // Even a run revoked during PREPARING carries older cleanup forward.
                    lock.withLock {
                        if (active === run) {
                            revokeLocked(run, cancelJob = false)
                            publish(Phase.INTERRUPTED, run.route, InterruptReason.INPUT_FAILED)
                        }
                    }
                }
            }
        }
        true
    }

    suspend fun pause() = lock.withLock {
        val run = active ?: return
        revokeLocked(run)
        publish(Phase.PAUSED, run.route)
    }

    private fun canStart() = state.value.phase in setOf(Phase.IDLE, Phase.PAUSED, Phase.INTERRUPTED)

    fun end() { scope.launch { finish(timedOut = false) } }

    suspend fun editOriginal(sequence: Int, text: String): Boolean = lock.withLock {
        val original = text.trim()
        val line = captions[sequence] ?: return false
        if (!state.value.canEditOriginal(line) || original.isBlank() || original.length > MAX_EDIT_CHARS ||
            original == line.original) return false
        val run = active
        val work = run?.work
        editRevisions[sequence] = (editRevisions[sequence] ?: 0L) + 1
        publishCaption(line.copy(original = original, translated = null, translationFailed = false, edited = true,
            awaitingRetranslation = run == null || work != null || line.awaitingRetranslation, retranslating = false))
        work?.enqueueEdit(sequence)
        true
    }

    private fun translationRequestLocked(line: Subtitle) = TranslationRequest(line.original, line.direction,
        captions.headMap(line.sequence).values.filter { it.final }.takeLast(3))

    private suspend fun translate(request: TranslationRequest): String? =
        nonFatal { translator.translate(request) }?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_CHARS }

    private suspend fun translateLocal(run: Run, work: LocalWork) {
        for (item in work.queue) {
            val (revision, request) = lock.withLock {
                if (!verifyLocked(run)) return
                work.dequeued(item)
                val line = captions.getValue(item.sequence)
                val revision = editRevisions[item.sequence]
                if (item.edit) {
                    if (!line.awaitingRetranslation) return@withLock null
                    publishCaption(line.copy(awaitingRetranslation = false, retranslating = true))
                } else if (revision != null) return@withLock null
                revision to translationRequestLocked(line)
            } ?: continue
            val result = translate(request)
            lock.withLock {
                if (!verifyLocked(run)) return
                if (editRevisions[item.sequence] != revision) return@withLock
                val line = captions.getValue(item.sequence)
                publishCaption(line.copy(translated = result, translationFailed = result == null, retranslating = false))
            }
        }
    }

    private suspend fun local(run: Run) = coroutineScope {
        val work = run.work
        val translations = work?.let { launch { translateLocal(run, it) } }
        try {
            val capture = lock.withLock {
                if (!verifyLocked(run)) return@coroutineScope
                input({ run.current }, run.translate).start().also {
                    // Seed the run from the ordered caption map before any live final can enqueue.
                    if (work != null) captions.values.forEach { line ->
                        if (line.awaitingRetranslation) work.enqueueEdit(line.sequence)
                    }
                    publish(Phase.LISTENING, run.route)
                }
            }
            try {
                capture.events.collect { event ->
                    lock.withLock {
                        if (!verifyLocked(run)) return@withLock
                        when (event) {
                            is SpeechInputEvent.Partial -> if (checkLocalRoute(run, event.route)) {
                                if (event.text.isEmpty() && !event.decoding) clearDraft(run, event.sentenceIndex)
                                else caption(run, event.sentenceIndex, event.text, null, false, pair.direction(event.text), decoding = event.decoding)
                            }
                            is SpeechInputEvent.Final -> if (checkLocalRoute(run, event.route)) {
                                val line = caption(run, event.sentenceIndex, event.text, null, true, pair.direction(event.text, event.languageTag))
                                if (line != null && work != null && !work.enqueueLive(line.sequence)) publishCaption(line.copy(translationFailed = true))
                            }
                            SpeechInputEvent.Completed -> Unit
                            is SpeechInputEvent.Failed -> interruptLocked(run, InterruptReason.INPUT_FAILED, event.code)
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) { nonFatal { capture.cancel() } }
            }
        } finally {
            translations?.cancel()
        }
    }

    private fun checkLocalRoute(run: Run, route: SpeechInputRoute): Boolean {
        if (route == pair.recognition) return true
        interruptLocked(run, InterruptReason.INPUT_FAILED)
        return false
    }

    private suspend fun remote(run: Run, cloud: CloudRoute) = coroutineScope {
        val link = lock.withLock {
            if (!verifyLocked(run)) return@coroutineScope
            cloud.transport.open { run.current }.also { run.link = it }
        }
        var sender: Job? = null
        try {
            link.events.collect { event ->
                when (event) {
                    is CloudEvent.Audio -> event.pcm.samples.fill(0)
                    else -> lock.withLock {
                        if (!verifyLocked(run)) return@withLock
                        when (event) {
                            CloudEvent.Ready -> if (sender == null) {
                                publish(Phase.LISTENING, run.route)
                                sender = launch { sendAudio(run, cloud, link) }
                            }
                            CloudEvent.Disconnected -> interruptLocked(run, InterruptReason.CONNECTION_LOST)
                            CloudEvent.InputFailed -> interruptLocked(run, InterruptReason.INPUT_FAILED)
                            is CloudEvent.Caption -> if (sender != null) {
                                caption(run, event.index, event.source, event.translation, event.final, event.direction ?: cloud.direction, event.translationFailed)
                            }
                            is CloudEvent.Audio -> Unit
                        }
                    }
                }
            }
        } finally { sender?.cancel() }
    }

    private suspend fun sendAudio(run: Run, cloud: CloudRoute, link: LiveTranslateTransport.Connection) {
        try {
            if (!lock.withLock { verifyLocked(run) }) return
            cloud.audio.frames { run.current }.collect { bytes ->
                try {
                    lock.withLock {
                        if (verifyLocked(run) && !link.trySend(bytes)) interruptLocked(run, InterruptReason.CONNECTION_LOST)
                    }
                } finally { bytes.fill(0) }
            }
            finishRun(run, InterruptReason.INPUT_FAILED)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { finishRun(run, InterruptReason.INPUT_FAILED) }
    }

    private fun clearDraft(run: Run, index: Int) {
        if (index in run.finalized) return
        val sequence = run.indices.remove(index) ?: return
        captions.remove(sequence)
        _state.value = state.value.copy(captions = captions.values.toList())
    }

    private fun caption(run: Run, index: Int, original: String, translated: String?, final: Boolean,
        direction: TranslationDirection, failed: Boolean = false, decoding: Boolean = false): Subtitle? {
        if (index < 0 || index in run.finalized) return null
        if (original.length > MAX_CHARS || (translated?.length ?: 0) > MAX_CHARS ||
            (index !in run.indices && nextSequence >= MAX_CAPTIONS)) {
            interruptLocked(run, InterruptReason.CAPTION_LIMIT)
            return null
        }
        val sequence = run.indices.getOrPut(index) { nextSequence++ }
        if (final) run.finalized += index
        return Subtitle(sequence, original, translated, final, wallMillis(), run.route, direction, failed, decoding).also(::publishCaption)
    }

    private fun publishCaption(line: Subtitle) {
        if (line.final) selectedPairs += line.direction
        captions[line.sequence] = line
        _state.value = state.value.copy(captions = captions.values.toList())
        _events.tryEmit(SessionEvent.Caption(line)) // State retains the latest complete projection even if a reader falls behind.
    }

    private fun verifyLocked(run: Run): Boolean = active === run && run.current

    private suspend fun finishRun(run: Run, reason: InterruptReason) = lock.withLock {
        if (active === run) interruptLocked(run, reason)
    }

    private fun interruptLocked(run: Run, reason: InterruptReason, inputFailureCode: String? = null) {
        revokeLocked(run)
        publish(Phase.INTERRUPTED, run.route, reason, inputFailureCode)
        if (reason == InterruptReason.CONNECTION_LOST) _events.tryEmit(SessionEvent.ConnectionLost)
    }

    private fun revokeLocked(run: Run, cancelJob: Boolean = true) {
        captions.entries.removeAll { it.value.decoding }
        captions.entries.forEach { entry ->
            val line = entry.value
            if (line.retranslating) entry.setValue(line.copy(awaitingRetranslation = true, retranslating = false))
        }
        run.current = false
        run.work?.queue?.cancel()
        active = null
        pending = null
        retiring = run.job
        cleanup { run.link?.abort() }
        if (cancelJob) run.job?.cancel()
    }

    private suspend fun finish(timedOut: Boolean) {
        val record = lock.withLock {
            if (state.value.phase == Phase.ENDED) return
            active?.let(::revokeLocked)
            captions.entries.forEach { entry ->
                if (entry.value.awaitingRetranslation) entry.setValue(entry.value.copy(awaitingRetranslation = false))
            }
            // Do not cancel the timer from within the timer itself.
            if (!timedOut) deadline?.cancel()
            pending = null
            publish(Phase.ENDED, state.value.route)
            if (timedOut) _events.tryEmit(SessionEvent.DeadlineReached)
            val started = startedAt ?: return
            val lines = captions.values.toList()
            val pairs = selectedPairs.toList()
            InterpretRecord(started, wallMillis(), path.toList(), pairs, lines)
        }
        withContext(NonCancellable) {
            val saved = nonFatal { recordSink.save(record) }
            lock.withLock { _state.value = state.value.copy(recordId = saved, saveFailed = saved == null) }
        }
    }

    private fun publish(phase: Phase, route: InterpretRoute?, reason: InterruptReason? = null, inputFailureCode: String? = null) {
        _state.value = SessionState(phase, route, reason, captions.values.toList(), inputFailureCode = inputFailureCode)
    }

    private inline fun cleanup(block: () -> Unit) {
        try { block() } catch (_: Exception) { } catch (_: LinkageError) { }
    }

    private inline fun <T> nonFatal(block: () -> T): T? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        catch (_: LinkageError) { null }

    private companion object {
        const val MAX_CAPTIONS = 2_000
    }
}
