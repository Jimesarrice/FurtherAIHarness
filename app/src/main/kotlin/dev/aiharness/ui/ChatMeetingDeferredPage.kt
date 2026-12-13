package dev.aiharness.ui

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.device.MeetingDeferredConfirmation
import dev.aiharness.device.MeetingDeferredDelivery
import dev.aiharness.device.MeetingDeferredStop
import dev.aiharness.device.MeetingDeferredTickets.ArmResult
import dev.aiharness.device.MeetingDeferredTickets.Reconciliation
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.MeetingRecordingForeground.Command
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
internal class ChatMeetingDeferredDependencies @Inject constructor(
    val recorder: MeetingRecorder,
    val delivery: MeetingDeferredDelivery,
) : ViewModel() {
    fun page(sessionId: String, scope: CoroutineScope, isForeground: () -> Boolean) = ChatMeetingDeferredPage(
        sessionId, scope, isForeground, { recorder.foregroundCapture.value },
        stop = { command ->
            // Finite, same-process authorization. This is not a scheduler deadline or an ETA.
            when (val result = recorder.stopForDeferredOffer(command, SystemClock.elapsedRealtime() + OFFER_LIFETIME_MS)) {
                MeetingDeferredStop.NotStopped -> ChatMeetingDeferredPage.StopResult.NotStopped
                MeetingDeferredStop.StoppedWithoutOffer -> ChatMeetingDeferredPage.StopResult.StoppedWithoutOffer
                is MeetingDeferredStop.Offer -> with(result.source) {
                    ChatMeetingDeferredPage.Offer(offer.chunks.size, {
                        isPinned() && SystemClock.elapsedRealtime() < offer.expiresAtElapsedMs
                    }) { delivery.confirmAndArm(this, it) }
                }
            }
        },
        reconcile = delivery::reconcile,
    )

    private companion object { const val OFFER_LIFETIME_MS = 24 * 60 * 60 * 1000L }
}

/** Main-thread controller. Only the short confirmation fence crosses onto the IO thread. */
internal class ChatMeetingDeferredPage(
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val isForeground: () -> Boolean,
    private val capture: () -> Command?,
    private val stop: suspend (Command) -> StopResult,
    private val reconcile: suspend (() -> Boolean) -> Reconciliation,
) {
    sealed interface StopResult {
        data object NotStopped : StopResult
        data object StoppedWithoutOffer : StopResult
    }
    class Offer(val count: Int, val isPinned: () -> Boolean, val arm: suspend (MeetingDeferredConfirmation) -> ArmResult) : StopResult
    class Prepared(val offer: Offer, internal val owner: Command) {
        internal var confirmation: MeetingDeferredConfirmation? = null
    }
    enum class Feedback {
        NotStopped, StoppedWithoutOffer, StopUnconfirmed, OfferExpired, Active, DurableUnconfirmed,
        CancellationUnconfirmed, UnknownRegistration, NotArmed, ArmUnconfirmed, RevokeUnconfirmed,
        RollbackCancelUnconfirmed, Registered, Cancelled, CancelUnconfirmed,
    }
    private var activation: Any? = null
    private var stoppingJob: Job? = null
    private var stoppingOwner: Command? = null
    var foreground by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    var arming by mutableStateOf(false)
        private set
    var cancelling by mutableStateOf(false)
        private set
    var prepared: Prepared? by mutableStateOf(null)
        private set
    var feedback: Feedback? by mutableStateOf(null)
        private set

    fun refresh() {
        foreground = isForeground()
        if (!foreground) {
            activation = null
            stoppingJob?.cancel()
            stoppingJob = null
            stoppingOwner = null
            stopping = false
            cancelling = false
            prepared?.let(::dismiss)
            feedback = null
        } else {
            if (activation == null) activation = Any()
            val current = capture()
            if (current != null) {
                stoppingOwner?.takeIf { it !== current }?.let {
                    stoppingJob?.cancel()
                    stoppingJob = null
                    stoppingOwner = null
                    stopping = false
                }
                prepared?.takeIf { it.owner !== current }?.let(::dismiss)
            }
        }
    }

    fun prepare(expected: Command) {
        val epoch = activation ?: return
        if (!isForeground() || stopping || prepared != null || capture() !== expected ||
            expected.sessionId != sessionId || !expected.foreground.open || !expected.freshLocalCapture) return
        feedback = null
        stopping = true
        stoppingOwner = expected
        stoppingJob = scope.launch {
            try {
                val result = stop(expected)
                if (!isCurrent(epoch) || stoppingOwner !== expected || capture()?.let { it !== expected } == true) return@launch
                when (result) {
                    StopResult.NotStopped -> feedback = Feedback.NotStopped
                    StopResult.StoppedWithoutOffer -> feedback = Feedback.StoppedWithoutOffer
                    is Offer -> if (result.isPinned()) prepared = Prepared(result, expected) else feedback = Feedback.OfferExpired
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isCurrent(epoch) && stoppingOwner === expected) feedback = Feedback.StopUnconfirmed
            } finally {
                if (isCurrent(epoch) && stoppingOwner === expected) {
                    stoppingOwner = null
                    stopping = false
                }
            }
        }
    }

    fun dismiss(expected: Prepared) {
        if (prepared !== expected) return
        expected.confirmation?.close()
        prepared = null
        arming = false
    }

    fun confirm(expected: Prepared) {
        val epoch = activation ?: return
        if (!isCurrent(epoch) || prepared !== expected || expected.confirmation != null) return
        if (!expected.offer.isPinned() || capture() != null) {
            dismiss(expected)
            feedback = Feedback.OfferExpired
            return
        }
        val authorization = MeetingDeferredConfirmation()
        expected.confirmation = authorization
        arming = true
        scope.launch {
            // The close/publish fence, not coroutine cancellation, decides the outcome. Keep
            // observing settlement even if the composing page leaves after an affirmative click.
            withContext(NonCancellable) {
                try {
                    if (!isCurrent(epoch) || prepared !== expected) return@withContext
                    val previous = reconcile(authorization::isOpen)
                    if (!isCurrent(epoch) || prepared !== expected || !authorization.isOpen()) return@withContext
                    val outcome = when (previous) {
                        Reconciliation.Active -> Feedback.Active
                        Reconciliation.DurableRetirementUnconfirmed -> Feedback.DurableUnconfirmed
                        Reconciliation.CancellationUnconfirmed -> Feedback.CancellationUnconfirmed
                        Reconciliation.UnknownRegistration -> Feedback.UnknownRegistration
                        Reconciliation.NothingToRetire, Reconciliation.Retired -> {
                            if (!expected.offer.isPinned() || capture() != null) Feedback.OfferExpired else
                                when (val result = expected.offer.arm(authorization)) {
                                    is ArmResult.Armed -> Feedback.Registered
                                    ArmResult.NotArmed -> Feedback.NotArmed
                                    is ArmResult.CleanupFailed -> when {
                                        result.durableRevokeFailed && result.cancellationFailed -> Feedback.ArmUnconfirmed
                                        result.durableRevokeFailed -> Feedback.RevokeUnconfirmed
                                        else -> Feedback.RollbackCancelUnconfirmed
                                    }
                                }
                        }
                    }
                    if (isCurrent(epoch) && prepared === expected) feedback = outcome
                } catch (_: Exception) {
                    if (isCurrent(epoch) && prepared === expected) feedback = Feedback.ArmUnconfirmed
                } finally {
                    dismiss(expected)
                }
            }
        }
    }

    /** UI supplies only an exact observed handle, never a session lookup inside the action. */
    fun cancel(isExact: () -> Boolean, withdrawExact: suspend () -> Boolean) {
        val epoch = activation ?: return
        if (!isCurrent(epoch) || cancelling || !isExact()) return
        feedback = null
        cancelling = true
        scope.launch {
            withContext(NonCancellable) {
                val cancelled = try { withdrawExact() } catch (_: Exception) { false }
                if (isCurrent(epoch)) {
                    cancelling = false
                    feedback = if (cancelled) Feedback.Cancelled else Feedback.CancelUnconfirmed
                }
            }
        }
    }

    private fun isCurrent(epoch: Any) = activation === epoch && isForeground()
}

/** Use both lifecycle sources, plus the exact CHAT entry, just like the review page. */
internal class ChatMeetingDeferredRoute(
    private val nav: NavController,
    private val entry: NavBackStackEntry,
    private val hostLifecycle: Lifecycle,
    scope: CoroutineScope,
    capture: StateFlow<Command?>,
    createPage: (String, CoroutineScope, () -> Boolean) -> ChatMeetingDeferredPage,
) {
    constructor(nav: NavController, entry: NavBackStackEntry, hostLifecycle: Lifecycle,
        scope: CoroutineScope, dependencies: ChatMeetingDeferredDependencies,
    ) : this(nav, entry, hostLifecycle, scope, dependencies.recorder.foregroundCapture, dependencies::page)

    private var attached = false
    val page = createPage(entry.arguments?.getString("sessionId").orEmpty(), scope) {
        attached && nav.currentBackStackEntry === entry && entry.lifecycle.currentState == Lifecycle.State.RESUMED &&
            hostLifecycle.currentState == Lifecycle.State.RESUMED
    }
    private val observeCapture = { scope.launch { capture.collect { page.refresh() } } }

    fun attach(): () -> Unit {
        check(!attached)
        attached = true
        val observer = LifecycleEventObserver { _, _ -> page.refresh() }
        val destination = NavController.OnDestinationChangedListener { _, _, _ -> page.refresh() }
        entry.lifecycle.addObserver(observer)
        hostLifecycle.addObserver(observer)
        nav.addOnDestinationChangedListener(destination)
        val capture = observeCapture()
        page.refresh()
        return {
            attached = false
            page.refresh()
            capture.cancel()
            nav.removeOnDestinationChangedListener(destination)
            hostLifecycle.removeObserver(observer)
            entry.lifecycle.removeObserver(observer)
        }
    }
}
