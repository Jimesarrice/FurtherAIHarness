package dev.aiharness.ui.interpret

import dev.aiharness.core.ui.R
import dev.aiharness.feature.interpret.CloudProposal
import dev.aiharness.feature.interpret.CloudRoute
import dev.aiharness.feature.interpret.InterpretRoute
import dev.aiharness.feature.interpret.InterruptReason
import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.feature.interpret.SessionState
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class RouteChoice { LOCAL, LIVE_CLOUD, ALTERNATE_CLOUD }
internal data class SessionOptions(
    val pair: InterpretationPair = InterpretationPair.ZH_EN,
    val route: RouteChoice = RouteChoice.LOCAL,
    val facing: Boolean = false,
    val maxMinutes: Int = 30,
)

internal class PinnedCloudRoutes(
    val live: ((InterpretationPair) -> CloudRoute?)? = null,
    val alternate: ((InterpretationPair) -> CloudRoute?)? = null,
) {
    fun resolve(choice: RouteChoice, pair: InterpretationPair): CloudRoute? = when (choice) {
        RouteChoice.LOCAL -> null
        RouteChoice.LIVE_CLOUD -> live?.invoke(pair)
        RouteChoice.ALTERNATE_CLOUD -> alternate?.invoke(pair)
    }?.takeIf { it.direction.source in pair && it.direction.target in pair }
}

internal enum class ListeningAvailability { READY, CHECKING, SENSEVOICE_MISSING, UNSUPPORTED }

internal data class InterpretUiState(
    val session: SessionState = SessionState(),
    val options: SessionOptions = SessionOptions(),
    val listening: ListeningAvailability = ListeningAvailability.READY,
    val busy: Boolean = false,
    val liveAvailable: Boolean = false,
    val alternateAvailable: Boolean = false,
    val proposal: CloudProposal? = null,
    val startFailed: Boolean = false,
    val canReset: Boolean = false,
    /** Measured when the page opens and again at each start. */
    val memory: InterpretMemoryPlan? = null,
) {
    val routeAvailable: Boolean get() = when (options.route) {
        RouteChoice.LOCAL -> true
        RouteChoice.LIVE_CLOUD -> liveAvailable
        RouteChoice.ALTERNATE_CLOUD -> alternateAvailable
    }
    val canAdmit: Boolean get() = !busy && proposal == null && listening == ListeningAvailability.READY && session.phase in RESUMABLE
    val canStart: Boolean get() = canAdmit && (session.route == InterpretRoute.LOCAL || routeAvailable)
}

internal sealed interface RunChoice {
    data object Local : RunChoice
    class Cloud(val route: CloudRoute, val proposal: CloudProposal) : RunChoice
}

internal interface InterpretSessionPort {
    val state: StateFlow<SessionState>
    suspend fun propose(route: CloudRoute): CloudProposal?
    suspend fun dismiss(proposal: CloudProposal)
    suspend fun start(choice: RunChoice, translate: Boolean): Boolean
    suspend fun pause()
    suspend fun edit(sequence: Int, text: String): Boolean
    fun end()
}

/** Notification assembly accepts only a phase, never a SessionState or a caption. */
internal fun interpretNotificationStatus(phase: Phase): Int? = when (phase) {
    Phase.PREPARING -> R.string.interpret_preparing
    Phase.LISTENING -> R.string.interpret_listening
    else -> null
}

internal data class ForegroundRun(val token: String, val phase: Phase)
private val RESUMABLE = setOf(Phase.IDLE, Phase.PAUSED, Phase.INTERRUPTED)

/** Process owner. All commands and collectors are Main-confined in production. */
internal class InterpretHost(
    private val scope: CoroutineScope,
    private val create: (CoroutineScope, SessionOptions) -> InterpretSessionPort,
    private val clouds: PinnedCloudRoutes,
    private val startForeground: (String) -> Unit,
    private val memory: (InterpretationPair) -> InterpretMemoryPlan = { InterpretMemoryPlan.UNCHECKED },
    private val senseVoiceReady: suspend () -> Boolean = { false },
    private val speech: CaptionSpeech,
) {
    private val _state = MutableStateFlow(InterpretUiState())
    val state = _state.asStateFlow()
    private val _foreground = MutableStateFlow<ForegroundRun?>(null)
    val foreground = _foreground.asStateFlow()
    val captionSpeech = speech.state

    private class Owner(val port: InterpretSessionPort, val job: Job) {
        var observed: Job? = null
        var translate = false
        var lastPreviousSequence = -1
    }
    private class Proposal(val cloud: CloudRoute, val proposal: CloudProposal)
    private class Start(val token: String, val choice: RunChoice) {
        var claimed = false
    }

    private var page: Any? = null
    private var owner: Owner? = null
    private var readiness: Job? = null
    private var command: Job? = null
    private var proposal: Proposal? = null
    private var pending: Start? = null
    private var activeToken: String? = null

    fun attach(id: Any): Boolean {
        if (page != null) return page === id
        page = id
        if (state.value.canReset) reset(id)
        val pair = state.value.options.pair
        refreshReadiness(pair)
        measureMemory(pair)
        return true
    }

    fun leave(id: Any) {
        if (page !== id) return
        speech.stop()
        stop(id)
        page = null
        readiness?.cancel()
        readiness = null
    }

    fun configure(id: Any, options: SessionOptions, useAvailableDefault: Boolean = false) {
        if (page !== id || pending != null || state.value.session.phase != Phase.IDLE || state.value.busy || proposal != null) return
        val live = clouds.resolve(RouteChoice.LIVE_CLOUD, options.pair) != null
        val alternate = clouds.resolve(RouteChoice.ALTERNATE_CLOUD, options.pair) != null
        val supported = when (options.route) {
            RouteChoice.LOCAL -> true
            RouteChoice.LIVE_CLOUD -> live
            RouteChoice.ALTERNATE_CLOUD -> alternate
        }
        val selected = if (useAvailableDefault && !supported) options.copy(route = RouteChoice.LOCAL) else options
        // A dismissed proposal may have constructed a not-yet-started session with old settings.
        if (selected != state.value.options) owner?.let {
            it.observed?.cancel()
            it.job.cancel()
            owner = null
        }
        val oldPair = state.value.options.pair
        update { copy(options = selected, liveAvailable = live, alternateAvailable = alternate) }
        if (oldPair != selected.pair) {
            refreshReadiness(selected.pair)
            measureMemory(selected.pair)
        }
    }

    private fun refreshReadiness(pair: InterpretationPair) {
        readiness?.cancel()
        update { copy(listening = when (pair.recognition) {
            null -> ListeningAvailability.UNSUPPORTED
            SpeechInputRoute.LOCAL_SENSEVOICE -> ListeningAvailability.CHECKING
            else -> ListeningAvailability.READY
        }) }
        if (pair.recognition == SpeechInputRoute.LOCAL_SENSEVOICE) readiness = scope.launch {
            val status = checkListening(pair)
            if (state.value.options.pair == pair) update { copy(listening = status) }
        }
    }

    private suspend fun checkListening(pair: InterpretationPair): ListeningAvailability = when (pair.recognition) {
        null -> ListeningAvailability.UNSUPPORTED
        SpeechInputRoute.LOCAL_SENSEVOICE -> {
            val installed = try { senseVoiceReady() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: RuntimeException) { false }
            if (installed) ListeningAvailability.READY else ListeningAvailability.SENSEVOICE_MISSING
        }
        else -> ListeningAvailability.READY
    }

    fun start(id: Any, localFallback: Boolean = false) {
        val ui = state.value
        if (page !== id || !ui.canAdmit || pending != null || ui.session.interruption == InterruptReason.CAPTION_LIMIT) return
        if (localFallback && ui.session.interruption != InterruptReason.CONNECTION_LOST) return
        if (!localFallback && !ui.canStart) return
        val useLocal = localFallback || ui.session.route == InterpretRoute.LOCAL || ui.options.route == RouteChoice.LOCAL
        val cloud = if (useLocal) null else clouds.resolve(ui.options.route, ui.options.pair) ?: return
        speech.stop()
        update { copy(busy = true, startFailed = false) }
        command = scope.launch {
            val listening = checkListening(ui.options.pair)
            if (page !== id) return@launch
            if (listening != ListeningAvailability.READY) {
                update { copy(busy = false, listening = listening) }
                return@launch
            }
            val session = session(ui.options)
            if (cloud == null) request(RunChoice.Local)
            else {
                val consent = session.port.propose(cloud)
                if (page !== id || consent == null) {
                    if (consent != null) session.port.dismiss(consent)
                    failedStart(); return@launch
                }
                proposal = Proposal(cloud, consent)
                update { copy(busy = false, proposal = consent) }
            }
        }
    }

    fun confirmCloud(id: Any, consent: CloudProposal) {
        val current = proposal ?: return
        if (page !== id || current.proposal !== consent) return
        proposal = null
        update { copy(proposal = null, busy = true) }
        request(RunChoice.Cloud(current.cloud, consent))
    }

    fun cancelCloud(id: Any) {
        if (page === id) dismissProposal()
    }

    private fun dismissProposal() {
        val current = proposal ?: return
        val session = owner
        proposal = null
        update { copy(proposal = null) }
        scope.launch { session?.port?.dismiss(current.proposal) }
    }

    private fun request(choice: RunChoice) {
        val start = Start(UUID.randomUUID().toString(), choice)
        pending = start
        _foreground.value = ForegroundRun(start.token, Phase.PREPARING)
        try { startForeground(start.token) } catch (_: RuntimeException) {
            failedStart(); return
        }
        scope.launch {
            delay(10_000)
            if (pending === start && activeToken != start.token) failedStart()
        }
    }

    fun accepts(token: String): Boolean = pending?.let { it.token == token && !it.claimed } == true

    /** Called only after Android has promoted the service. Delayed/stale intents cannot run capture. */
    suspend fun promote(token: String): Boolean {
        val start = pending?.takeIf { it.token == token && !it.claimed } ?: return false
        val session = owner ?: return false
        start.claimed = true
        if (page == null) {
            failedStart(); return false
        }
        activeToken = token
        session.lastPreviousSequence = session.port.state.value.captions.lastOrNull()?.sequence ?: -1
        session.translate = start.choice == RunChoice.Local && measureMemory(state.value.options.pair).translate
        val started = session.port.start(start.choice, session.translate)
        if (pending !== start) return false
        pending = null
        if (!started) {
            failedStart(start); return false
        }
        update { copy(busy = false) }
        project(session, session.port.state.value)
        return true
    }

    fun foregroundLost(token: String) {
        when {
            activeToken == token -> stop(page)
            pending?.token == token -> failedStart()
        }
    }

    fun stopFromNotification(token: String) {
        if (activeToken == token || pending?.token == token) stop(page)
    }

    fun pause(id: Any) {
        if (page !== id || state.value.busy || state.value.session.phase != Phase.LISTENING) return
        val session = owner ?: return
        scope.launch { session.port.pause() }
    }

    fun stop(id: Any?) {
        if (page == null || page !== id) return
        command?.cancel()
        dismissProposal()
        discardPending()
        activeToken = null
        _foreground.value = null
        val session = owner
        update { copy(busy = session != null, startFailed = false) }
        session?.port?.end()
    }

    fun reset(id: Any) {
        if (page !== id || !state.value.canReset) return
        speech.stop()
        update { copy(session = SessionState(), busy = false, canReset = false, startFailed = false) }
        refreshReadiness(state.value.options.pair)
    }

    fun edit(id: Any, sequence: Int, text: String) {
        if (page !== id) return
        val session = owner ?: return
        scope.launch {
            if (page !== id || owner !== session) return@launch
            if (session.port.edit(sequence, text) && speech.state.value.sequence == sequence) speech.stop()
        }
    }

    fun speak(id: Any, sequence: Int) {
        if (page !== id) return
        val ui = state.value
        val current = owner
        val session = current?.port?.state?.value ?: ui.session
        if (session.phase == Phase.PREPARING || (ui.busy && session.phase != Phase.ENDED)) return
        val line = session.captions.firstOrNull { it.sequence == sequence && it.final && !it.translated.isNullOrBlank() }
            ?: return
        val localListening = session.route == InterpretRoute.LOCAL && session.phase == Phase.LISTENING
        val translationMayLoad = localListening && current?.translate == true
        // A caption from this run proves the recognizer has already loaded. Until then (e.g.
        // immediately after resume), a tap on an older caption must leave room for warm-up.
        val warmingRecognizer = ui.options.pair.takeIf {
            localListening && current != null && session.captions.last().sequence <= current.lastPreviousSequence
        }
        speech.toggle(line, session.phase, translationMayLoad, warmingRecognizer)
    }

    private fun measureMemory(pair: InterpretationPair): InterpretMemoryPlan {
        val plan = try { memory(pair) } catch (_: RuntimeException) { InterpretMemoryPlan(0, translate = false) }
        update { copy(memory = plan) }
        return plan
    }

    private fun discardPending(start: Start? = pending) {
        pending = null
        val choice = start?.choice as? RunChoice.Cloud ?: return
        val session = owner
        scope.launch { session?.port?.dismiss(choice.proposal) }
    }

    private fun failedStart(start: Start? = pending) {
        discardPending(start)
        activeToken = null
        _foreground.value = null
        update { copy(busy = false, startFailed = true) }
    }

    private fun session(options: SessionOptions): Owner {
        owner?.let { return it }
        val job = Job(scope.coroutineContext[Job])
        val port = create(CoroutineScope(scope.coroutineContext + job), options)
        val next = Owner(port, job)
        owner = next
        next.observed = scope.launch {
            port.state.collect { project(next, it) }
        }
        return next
    }

    private fun project(session: Owner, value: SessionState) {
        if (owner !== session) return
        val previous = state.value.session.phase
        val newPhase = value.phase != previous
        val terminal = value.phase in setOf(Phase.INTERRUPTED, Phase.PAUSED, Phase.ENDED)
        val revoked = terminal && (newPhase || activeToken != null)
        update { copy(session = value) }
        when (value.phase) {
            Phase.PREPARING, Phase.LISTENING -> activeToken?.let { _foreground.value = ForegroundRun(it, value.phase) }
            Phase.PAUSED, Phase.INTERRUPTED, Phase.ENDED -> {
                // A terminal callback from the old run must not revoke a new, not-yet-promoted request.
                if (revoked) {
                    val stopping = activeToken
                    activeToken = null
                    _foreground.value = pending?.takeUnless { it.token == stopping }?.let { ForegroundRun(it.token, Phase.PREPARING) }
                }
            }
            Phase.IDLE -> Unit
        }
        if (value.phase == Phase.ENDED && newPhase) scope.launch {
            // Do not allow a second logical session until S9-a has released native capture and saved the record.
            for (child in session.job.children.toList()) child.join()
            if (owner === session) {
                val result = session.port.state.value
                owner = null
                session.observed?.cancel()
                session.job.cancel()
                update { copy(session = result, busy = false, canReset = true) }
                if (page != null && state.value.session.route == null) reset(checkNotNull(page))
            }
        }
    }

    private inline fun update(transform: InterpretUiState.() -> InterpretUiState) {
        _state.value = _state.value.transform()
    }
}
