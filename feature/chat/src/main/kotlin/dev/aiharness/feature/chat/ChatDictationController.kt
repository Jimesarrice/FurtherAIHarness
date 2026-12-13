package dev.aiharness.feature.chat

import androidx.annotation.MainThread
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD_REALTIME
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Preparation
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Update
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_SENSEVOICE
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Host capture sources. Only system capture needs this controller to wrap its microphone. */
class ChatDictationSource(
    internal val systemEngine: SpeechInputEngine,
    internal val qwenEngine: SpeechInputEngine? = null,
    internal val streamingSource: ChatStreamingDictationSource? = null,
    internal val cloudSource: ChatCloudDictationSource? = null,
    internal val localLevel: kotlinx.coroutines.flow.StateFlow<Float> = MutableStateFlow(0f),
    internal val cloudLevel: kotlinx.coroutines.flow.StateFlow<Float> = MutableStateFlow(0f),
    internal val streamingOnlySource: ChatStreamingDictationSource? = null,
    internal val senseVoiceEngine: SpeechInputEngine? = null,
    internal val realtimeSource: ChatRealtimeDictationSource? = null,
    internal val realtimeLevel: kotlinx.coroutines.flow.StateFlow<Float> = MutableStateFlow(0f),
    internal val isFallbackReady: suspend (SpeechInputRoute, Boolean) -> Boolean = { _, _ -> true },
    internal val withIdleMicrophone: suspend (suspend () -> Unit) -> Boolean,
)

enum class RecordingDraftResult { SAVED, CONFLICT, FAILED }

internal data class ChatDictationState(
    val route: SpeechInputRoute = SYSTEM_ON_DEVICE,
    val phase: Phase = Phase.IDLE,
    val partial: String = "",
    val final: String = "",
    val failure: String? = null,
    val autoSendArmed: Boolean = false,
    val cloudProposal: ChatCloudDictationSource.Proposal? = null,
    val cloudAwaitingConsent: Boolean = false,
    val realtimeConsent: Preparation.Consent? = null,
    val elapsedMs: Long = 0,
    val realtimeFinal: String = "",
    val fallbackRoute: SpeechInputRoute? = null,
    val fallbackReason: String? = null,
    val fallbackStreamingOnly: Boolean = false,
    val fallbackPreferredUnavailable: Boolean = false,
    val saving: Boolean = false,
    val draftResult: RecordingDraftResult? = null,
    /** True from the click until the capture reports that the microphone is really recording. */
    val preparing: Boolean = false,
) {
    val canAdd: Boolean get() = !saving && final.isNotBlank() &&
        (phase == Phase.COMPLETED || ((route in setOf(SYSTEM_ON_DEVICE, CLOUD, CLOUD_REALTIME) || fallbackRoute != null) && phase == Phase.FAILED))
}

/** One foreground, main-thread controller per visible chat composer. No draft or send dependency. */
@MainThread
internal class ChatDictationController(
    private val source: ChatDictationSource,
    private val scope: CoroutineScope,
    initialDefault: SpeechInputRoute = SYSTEM_ON_DEVICE,
) {
    private companion object {
        // Chat admission only, not a microphone lock. Survives page and Activity recreation.
        // Keep it through structured stop/capture cleanup, even after the UI drops the old result.
        val captureInUse = MutableStateFlow(false)
    }

    private var defaultRoute = initialDefault
    private var temporaryRoute = false
    private val mutableState = MutableStateFlow(ChatDictationState(route = initialDefault))

    fun updateDefault(route: SpeechInputRoute) {
        defaultRoute = route
        if (!temporaryRoute && state.value.phase == Phase.IDLE) {
            mutableState.value = state.value.copy(route = route)
        }
    }

    fun selectSystem() = select(SYSTEM_ON_DEVICE)
    val state = mutableState.asStateFlow()
    val captureBusy = captureInUse.asStateFlow()
    private var session = SpeechInputSession()
    private var current: SpeechInputSession.Id? = null
    private var currentPage: (() -> Boolean)? = null
    private var stopCapture: (() -> Unit)? = null
    private var collection: Job? = null
    private class CloudApproval(val attempt: ChatCloudDictationSource.Attempt) {
        val capture = CompletableDeferred<Flow<SpeechInputEvent>>()
    }
    private var cloudApproval: CloudApproval? = null
    private class RealtimeApproval(val attempt: ChatRealtimeDictationSource.Attempt) {
        val events = CompletableDeferred<Flow<Update>>()
    }
    private var realtimeApproval: RealtimeApproval? = null
    private var fallbackNotice: CompletableDeferred<Unit>? = null

    fun selectRealtime() { if (source.realtimeSource != null) select(CLOUD_REALTIME) }

    fun confirmRealtime(consent: Preparation.Consent) {
        val id = current ?: return
        val approval = realtimeApproval ?: return
        if (state.value.realtimeConsent !== consent || !checkCurrentPage(id)) return
        val events = approval.attempt.confirm(consent)
        if (events == null) {
            approval.attempt.revoke()
            fail(id, "realtime_recipient_changed")
            collection?.cancel()
        } else {
            mutableState.value = state.value.copy(realtimeConsent = null, cloudAwaitingConsent = false)
            approval.events.complete(events)
        }
    }

    fun declineRealtime(consent: Preparation.Consent) {
        val id = current ?: return
        if (state.value.realtimeConsent !== consent) return
        realtimeApproval?.attempt?.revoke()
        fail(id, "realtime_consent_declined")
        collection?.cancel()
    }

    fun realtimeNoticeShown(route: SpeechInputRoute, reason: String) {
        if (state.value.fallbackRoute == route && state.value.fallbackReason == reason) fallbackNotice?.complete(Unit)
    }

    fun selectCloud() {
        if (source.cloudSource?.enabled?.value == true) select(CLOUD)
    }

    fun invalidateSentenceCloud() {
        if (state.value.route == CLOUD) invalidateCloud()
    }

    fun invalidateCloud() {
        if ((state.value.route == CLOUD || state.value.route == CLOUD_REALTIME || state.value.fallbackRoute != null) &&
            (state.value.phase != Phase.IDLE || temporaryRoute)) cancel()
    }

    fun selectQwen() {
        if (source.qwenEngine != null) select(LOCAL_QWEN)
    }

    // Selection is inert until a separate explicit start.
    fun selectStreaming() {
        if (source.streamingSource != null || source.streamingOnlySource != null) select(LOCAL_STREAMING)
    }

    fun selectSenseVoice() {
        if (source.senseVoiceEngine != null) select(LOCAL_SENSEVOICE)
    }

    private fun select(route: SpeechInputRoute) {
        val before = state.value
        if (before.saving ||
            (before.phase != Phase.IDLE && (before.phase != Phase.FAILED || before.final.isNotBlank()))
        ) return
        cancel()
        temporaryRoute = true
        mutableState.value = ChatDictationState(route = route)
    }

    fun start(route: SpeechInputRoute = SYSTEM_ON_DEVICE, chatId: String = "", autoSend: Boolean = false, streamingOnly: Boolean = false, fallback: SpeechInputRoute = SYSTEM_ON_DEVICE, isCurrentPage: () -> Boolean = { true }) {
        if (route == CLOUD && source.cloudSource?.enabled?.value != true) return
        if (route == CLOUD_REALTIME && source.realtimeSource == null) return
        if (route == LOCAL_QWEN && source.qwenEngine == null) return
        if (route == LOCAL_SENSEVOICE && source.senseVoiceEngine == null) return
        val streaming = if (streamingOnly) source.streamingOnlySource else source.streamingSource
        if (route == LOCAL_STREAMING && streaming == null) return
        if (state.value.phase != Phase.IDLE || state.value.route != route || !isCurrentPage()) return
        if (!captureInUse.compareAndSet(expect = false, update = true)) return
        val id = checkNotNull(session.begin())
        current = id
        currentPage = { isCurrentPage() && (route != CLOUD || source.cloudSource?.enabled?.value == true) }
        mutableState.value = state.value.copy(autoSendArmed = autoSend && route != CLOUD_REALTIME)
        publish(id)
        if (route == CLOUD || route == CLOUD_REALTIME) mutableState.value = state.value.copy(cloudAwaitingConsent = true)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!checkCurrentPage(id)) return@launch
                when (route) {
                    SYSTEM_ON_DEVICE -> if (!source.withIdleMicrophone {
                        if (checkCurrentPage(id)) collectSentences(id, route, source.systemEngine)
                    }) fail(id, "microphone_busy")
                    // Local engines own their own microphone reservation.
                    LOCAL_QWEN -> collectSentences(id, route, checkNotNull(source.qwenEngine))
                    LOCAL_SENSEVOICE -> collectSentences(id, route, checkNotNull(source.senseVoiceEngine))
                    LOCAL_STREAMING -> collectStreaming(id, checkNotNull(streaming), if (streamingOnly) LOCAL_STREAMING else LOCAL_QWEN)
                    CLOUD -> collectCloud(id, chatId, checkNotNull(source.cloudSource))
                    CLOUD_REALTIME -> collectRealtime(id, checkNotNull(source.realtimeSource), fallback, streamingOnly)
                }
            } catch (e: CancellationException) {
                if ((current === id || route == CLOUD_REALTIME && state.value.fallbackRoute != null) && isCapturing()) cancel()
                throw e
            } catch (_: Exception) {
                (if (route == CLOUD_REALTIME) current else id)?.let { fail(it, "recognition_failed") }
            }
        }
        collection = job
        job.invokeOnCompletion { captureInUse.value = false }
        job.start()
    }

    private var heldCapture: SpeechInputSession.Id? = null

    fun startHold(route: SpeechInputRoute, autoSend: Boolean = false, streamingOnly: Boolean = false, isCurrentPage: () -> Boolean): Boolean {
        // Releasing the button is the Stop action, so SenseVoice works too; cloud routes are not held.
        if (route == CLOUD || route == CLOUD_REALTIME || state.value.phase != Phase.IDLE) return false
        start(route, autoSend = autoSend, streamingOnly = streamingOnly, isCurrentPage = isCurrentPage)
        heldCapture = current
        return heldCapture != null
    }

    fun finishHold(discard: Boolean) {
        val held = heldCapture ?: return
        heldCapture = null
        if (held !== current) return
        if (discard) cancel() else stop()
    }

    fun confirmCloud(proposal: ChatCloudDictationSource.Proposal) {
        val id = current ?: return
        val approval = cloudApproval ?: return
        if (state.value.cloudProposal !== proposal || !checkCurrentPage(id)) return
        val capture = approval.attempt.confirm(proposal)
        if (capture == null) {
            approval.attempt.revoke()
            fail(id, "cloud_recipient_unavailable")
            collection?.cancel()
            return
        }
        mutableState.value = state.value.copy(cloudProposal = null, cloudAwaitingConsent = false)
        approval.capture.complete(capture)
    }

    fun dismissCloud(proposal: ChatCloudDictationSource.Proposal) {
        if (state.value.cloudProposal === proposal) cancel()
    }

    private suspend fun collectCloud(id: SpeechInputSession.Id, chatId: String, source: ChatCloudDictationSource) {
        // Bind the original page and attempt. Do not consult a newer session to resume an old capture.
        val isThisCapture = { current === id && currentPage?.invoke() == true }
        val attempt = source.begin(chatId, isThisCapture) ?: return fail(id, "cloud_recipient_unavailable")
        val approval = CloudApproval(attempt)
        cloudApproval = approval
        try {
            val proposal = attempt.propose()
            if (!checkCurrentPage(id)) return
            if (proposal == null) return fail(id, "cloud_recipient_unavailable")
            mutableState.value = state.value.copy(cloudProposal = proposal)
            val events = approval.capture.await()
            if (!checkCurrentPage(id)) return
            var ordinal = 0
            var textLength = 0
            var completed = false
            events.collect { event ->
                if (!isCapturing() || !checkCurrentPage(id)) return@collect
                if (completed) reject(id, "cloud_result_invalid")
                when (event) {
                    SpeechInputEvent.Completed -> completed = true
                    is SpeechInputEvent.Final -> {
                        if (event.route != CLOUD || event.sentenceIndex != ordinal || event.text.isBlank() ||
                            ordinal >= 12 || event.text.length > 16_384 - textLength
                        ) {
                            fail(id, "cloud_result_invalid")
                            throw InvalidCapture()
                        }
                        ordinal++
                        textLength += event.text.length
                        session.onEvent(id, event)
                        // Keep accepted text only in the reducer until the microphone/upload is terminal.
                    }
                    is SpeechInputEvent.Partial -> {
                        fail(id, "cloud_result_invalid")
                        throw InvalidCapture()
                    }
                    else -> {
                        session.onEvent(id, event)
                        publish(id)
                    }
                }
            }
            if (checkCurrentPage(id) && isCapturing()) {
                if (completed) {
                    session.onEvent(id, SpeechInputEvent.Completed)
                    publish(id)
                } else fail(id, "recognition_failed")
            }
        } finally {
            attempt.revoke()
            if (cloudApproval === approval) cloudApproval = null
        }
    }

    private suspend fun collectRealtime(
        id: SpeechInputSession.Id, realtime: ChatRealtimeDictationSource, fallback: SpeechInputRoute, streamingOnly: Boolean,
    ) {
        val approval = RealtimeApproval(realtime.begin { current === id && currentPage?.invoke() == true })
        realtimeApproval = approval
        var failure = "realtime_capture_failed"
        try {
            val prepared = approval.attempt.prepare()
            if (!checkCurrentPage(id)) return
            if (prepared is Preparation.Unavailable) return fail(id, prepared.code)
            mutableState.value = state.value.copy(realtimeConsent = prepared as Preparation.Consent)
            approval.events.await().collect { update ->
                if (!isCapturing() || !checkCurrentPage(id)) return@collect
                when (update) {
                    is Update.Elapsed -> mutableState.value = state.value.copy(elapsedMs = update.ms)
                    is Update.Speech -> when (val event = update.event) {
                        is SpeechInputEvent.Failed -> failure = event.code
                        SpeechInputEvent.Completed -> Unit
                        is SpeechInputEvent.Partial -> if (event.route == CLOUD_REALTIME) {
                            session.onEvent(id, event)
                            publish(id)
                        }
                        is SpeechInputEvent.Final -> if (event.route == CLOUD_REALTIME) {
                            session.onEvent(id, event)
                            publish(id)
                        }
                    }
                }
            }
        } finally {
            approval.attempt.revoke()
            if (realtimeApproval === approval) realtimeApproval = null
        }
        if (!checkCurrentPage(id) || !isCapturing()) return
        if (failure !in setOf("realtime_network_error", "realtime_service_error")) return fail(id, failure)
        val streaming = if (streamingOnly) source.streamingOnlySource else source.streamingSource
        val preferred = when (fallback) {
            LOCAL_QWEN -> fallback.takeIf { source.qwenEngine != null }
            LOCAL_SENSEVOICE -> fallback.takeIf { source.senseVoiceEngine != null }
            LOCAL_STREAMING -> fallback.takeIf { streaming != null }
            else -> null
        }
        val preferredReady = preferred != null && source.isFallbackReady(preferred, streamingOnly)
        if (!checkCurrentPage(id) || !isCapturing()) return
        val local = if (preferredReady) preferred else {
            SYSTEM_ON_DEVICE.takeIf { source.isFallbackReady(it, false) }
        }
        if (!checkCurrentPage(id) || !isCapturing()) return
        fun publishNotice(route: SpeechInputRoute?) {
            mutableState.value = state.value.copy(
                fallbackRoute = route, fallbackReason = failure, failure = null,
                fallbackStreamingOnly = route == LOCAL_STREAMING && streamingOnly,
                fallbackPreferredUnavailable = fallback != SYSTEM_ON_DEVICE && !preferredReady,
                realtimeFinal = state.value.final,
            )
        }
        if (local == null) {
            publishNotice(null)
            return fail(id, "realtime_fallback_unavailable")
        }
        val notice = CompletableDeferred<Unit>()
        fallbackNotice = notice
        try {
            publishNotice(local)
            notice.await() // Present the reason and route before opening a new microphone.
        } finally {
            if (fallbackNotice === notice) fallbackNotice = null
        }
        if (!checkCurrentPage(id) || !isCapturing()) return
        session = SpeechInputSession()
        val localId = checkNotNull(session.begin())
        current = localId
        mutableState.value = state.value.copy(route = local)
        publish(localId)
        when (local) {
            LOCAL_QWEN -> collectSentences(localId, local, checkNotNull(source.qwenEngine))
            LOCAL_SENSEVOICE -> collectSentences(localId, local, checkNotNull(source.senseVoiceEngine))
            LOCAL_STREAMING -> collectStreaming(localId, checkNotNull(streaming), if (streamingOnly) LOCAL_STREAMING else LOCAL_QWEN)
            else -> if (!source.withIdleMicrophone {
                if (checkCurrentPage(localId)) collectSentences(localId, local, source.systemEngine)
            }) fail(localId, "microphone_busy")
        }
    }

    private suspend fun collectSentences(
        id: SpeechInputSession.Id,
        route: SpeechInputRoute,
        engine: SpeechInputEngine,
    ) {
        val wholeCapture = route == LOCAL_QWEN || route == LOCAL_SENSEVOICE
        val requireCleanClosure = wholeCapture || state.value.autoSendArmed
        var completed = false
        val active = engine.start()
        collectCapture(id, active.events, active::stop, active::cancel) { event ->
            if (!event.matches(route)) reject(id, "recognition_route_invalid")
            if (completed) reject(id, "recognition_failed")
            if (requireCleanClosure && event == SpeechInputEvent.Completed) {
                completed = true
                return@collectCapture
            }
            if (wholeCapture) {
                // Stage the one short-utterance final. Nothing becomes reviewable until
                // a clean Completed + flow closure; failure/extra events discard it.
                when (event) {
                    is SpeechInputEvent.Partial -> reject(id, "recognition_failed")
                    is SpeechInputEvent.Final -> {
                        if (route == LOCAL_SENSEVOICE && state.value.phase != Phase.STOPPING) reject(id, "recognition_failed")
                        if (event.text.isBlank()) reject(id, "empty_recognition_result")
                        if (session.state.value.finals.isNotEmpty()) reject(id, "recognition_failed")
                    }
                    SpeechInputEvent.Completed -> error("Already staged")
                    is SpeechInputEvent.Failed -> Unit
                }
            }
            session.onEvent(id, event)
            publish(id)
        }
        if (!checkCurrentPage(id)) return
        if (completed && isCapturing()) {
            session.onEvent(id, SpeechInputEvent.Completed)
            publish(id)
        } else {
            // A stream closed without a terminal event cannot promote a partial or whole-capture final.
            fail(id, "recognition_failed")
        }
    }

    private suspend fun collectStreaming(
        id: SpeechInputSession.Id,
        source: ChatStreamingDictationSource,
        finalRoute: SpeechInputRoute,
    ) {
        var batch: List<SpeechInputEvent.Final>? = null
        val active = source.start { checkCurrentPage(id) }
        // A capture that reports readiness shows "preparing" until the microphone is really recording.
        val started = active.recordingStarted?.takeUnless { it.isCompleted }
        if (started != null) mutableState.value = state.value.copy(preparing = true)
        collectCapture(id, active.events, active::stop, active::cancel, started) { event ->
            if (batch != null) reject(id, "recognition_failed")
            when (event) {
                is ChatStreamingDictationSource.Event.SessionDraft -> {
                    mutableState.value = state.value.copy(partial = event.text)
                }
                is ChatStreamingDictationSource.Event.Completed -> {
                    val finals = event.sentences.toList()
                    if ((finalRoute == LOCAL_STREAMING && finals.size > 1) ||
                        finals.withIndex().any { (index, final) -> final.route != finalRoute || final.sentenceIndex != index }
                    ) {
                        reject(id, "recognition_route_invalid")
                    }
                    if (finals.any { it.text.isBlank() }) reject(id, "empty_recognition_result")
                    batch = finals
                    mutableState.value = state.value.copy(partial = "")
                }
                is ChatStreamingDictationSource.Event.Failed -> fail(id, event.code)
            }
        }
        currentCoroutineContext().ensureActive()
        if (!checkCurrentPage(id) || !isCapturing()) return
        val finals = batch ?: return fail(id, "recognition_failed")
        // Only the complete batch survives a normal close and capture cleanup. The preview
        // never entered the sentence reducer, so it cannot replace or promote any final.
        finals.forEach { session.onEvent(id, it) }
        session.onEvent(id, SpeechInputEvent.Completed)
        publish(id)
    }

    private suspend fun <T> collectCapture(
        id: SpeechInputSession.Id,
        events: Flow<T>,
        stop: suspend () -> Unit,
        cancelCapture: suspend () -> Unit,
        started: kotlinx.coroutines.Deferred<Unit>? = null,
        onEvent: (T) -> Unit,
    ) = coroutineScope {
        val watcher = started?.let { ready ->
            launch {
                ready.join()
                if (current === id && state.value.preparing) mutableState.value = state.value.copy(preparing = false)
            }
        }
        try {
            stopCapture = {
                launch {
                    if (current === id && isCapturing()) {
                        try {
                            stop()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            fail(id, "recognition_failed")
                            if (current === id) collection?.cancel()
                        }
                    }
                }
            }
            if (state.value.phase == Phase.STOPPING) stop()
            events.collect { event ->
                if (isCapturing() && checkCurrentPage(id)) onEvent(event)
            }
        } finally {
            stopCapture = null
            watcher?.cancel()
            withContext(NonCancellable) { cancelCapture() }
        }
    }

    private fun checkCurrentPage(id: SpeechInputSession.Id): Boolean {
        if (current !== id) return false
        if (currentPage?.invoke() == true) return true
        cancel()
        return false
    }

    fun stop() {
        val id = current ?: return
        if (state.value.route == CLOUD_REALTIME) {
            if (state.value.cloudAwaitingConsent || !checkCurrentPage(id) || !session.requestStop(id)) return
            realtimeApproval?.attempt?.revoke()
            fail(id, "realtime_stopped")
            collection?.cancel()
            return
        }
        if (state.value.route == CLOUD) {
            if (state.value.cloudAwaitingConsent || !checkCurrentPage(id) || !session.requestStop(id)) return
            cloudApproval?.attempt?.revoke()
            fail(id, "cloud_stopped")
            collection?.cancel()
            return
        }
        if (!session.requestStop(id)) return
        publish(id)
        stopCapture?.invoke()
    }

    fun cancel() {
        val id = current
        heldCapture = null
        current = null // Invalidate first, including a queued result or save callback.
        currentPage = null
        cloudApproval?.attempt?.revoke()
        cloudApproval = null
        realtimeApproval?.attempt?.revoke()
        realtimeApproval = null
        if (id != null) session.cancel(id)
        session = SpeechInputSession()
        temporaryRoute = false
        mutableState.value = ChatDictationState(route = defaultRoute)
        collection?.cancel()
    }

    fun autoSendToDraft(append: (String, () -> Boolean, (RecordingDraftResult) -> Unit) -> Unit) {
        val review = state.value
        if (!review.autoSendArmed || captureBusy.value || heldCapture != null ||
            review.phase != Phase.COMPLETED || review.failure != null || !review.canAdd
        ) return
        // Consume once. Conflicts stay available for manual review, never an automatic retry.
        mutableState.value = review.copy(autoSendArmed = false)
        addToDraft(append)
    }

    fun addToDraft(append: (String, () -> Boolean, (RecordingDraftResult) -> Unit) -> Unit) {
        val id = current ?: return
        val review = state.value
        if (heldCapture != null || !review.canAdd || !checkCurrentPage(id)) return
        val saving = review.copy(saving = true, draftResult = null)
        mutableState.value = saving
        fun isThisAppend() = current === id && state.value === saving && currentPage?.invoke() == true
        append(review.final, ::isThisAppend) { result ->
            if (isThisAppend()) {
                if (result == RecordingDraftResult.SAVED) cancel()
                else mutableState.value = review.copy(draftResult = result)
            }
        }
    }

    private fun isCapturing() = state.value.phase == Phase.LISTENING || state.value.phase == Phase.STOPPING

    private fun reject(id: SpeechInputSession.Id, code: String): Nothing {
        fail(id, code, discard = true)
        throw InvalidCapture()
    }

    private fun fail(id: SpeechInputSession.Id, code: String, discard: Boolean = false) {
        if (current !== id || !isCapturing()) return
        session.onEvent(id, SpeechInputEvent.Failed(code))
        publish(id, discard)
    }

    private fun publish(id: SpeechInputSession.Id, discard: Boolean = false) {
        if (current !== id) return
        val snapshot = session.state.value
        val route = state.value.route
        val localFinal = when {
            discard -> ""
            route == CLOUD_REALTIME -> snapshot.finals.toSortedMap().values.joinToString("\n") { it.text.trim() }
            (route == LOCAL_STREAMING && snapshot.phase == Phase.COMPLETED) ||
                (route == CLOUD && snapshot.phase in setOf(Phase.COMPLETED, Phase.FAILED)) ->
                snapshot.finals.toSortedMap().values.joinToString("\n") { it.text.trim() }
            route == SYSTEM_ON_DEVICE || snapshot.phase == Phase.COMPLETED -> snapshot.finals[0]?.text?.trim().orEmpty()
            else -> ""
        }
        val final = if (route == CLOUD_REALTIME) localFinal else
            listOf(state.value.realtimeFinal, localFinal).filter { it.isNotBlank() }.joinToString("\n")
        val partial = if (route == CLOUD_REALTIME) snapshot.partials.toSortedMap().values.lastOrNull()?.text.orEmpty()
        else if (route == LOCAL_STREAMING) {
            if (snapshot.phase == Phase.LISTENING || snapshot.phase == Phase.STOPPING) state.value.partial else ""
        } else snapshot.partials[0]?.text.orEmpty()
        mutableState.value = ChatDictationState(
            route = route,
            autoSendArmed = state.value.autoSendArmed,
            elapsedMs = state.value.elapsedMs,
            realtimeFinal = state.value.realtimeFinal,
            fallbackRoute = state.value.fallbackRoute,
            fallbackReason = state.value.fallbackReason,
            fallbackStreamingOnly = state.value.fallbackStreamingOnly,
            fallbackPreferredUnavailable = state.value.fallbackPreferredUnavailable,
            phase = snapshot.phase,
            partial = partial,
            final = final,
            failure = snapshot.failure?.code ?: if (snapshot.phase == Phase.COMPLETED && final.isEmpty()) "empty_recognition_result" else null,
        )
    }

    private class InvalidCapture : RuntimeException()

    private fun SpeechInputEvent.matches(expected: SpeechInputRoute): Boolean = when (this) {
        is SpeechInputEvent.Partial -> sentenceIndex == 0 && route == expected
        is SpeechInputEvent.Final -> sentenceIndex == 0 && route == expected
        else -> true
    }
}
