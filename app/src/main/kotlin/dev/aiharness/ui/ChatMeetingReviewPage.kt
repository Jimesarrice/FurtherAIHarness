package dev.aiharness.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.db.MeetingReviewRow
import dev.aiharness.feature.workspace.ManualMeetingActionReview
import dev.aiharness.feature.workspace.ManualMeetingActionReviews
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** DI only; no selection, work, or preview outlives the composed page. */
@HiltViewModel
internal class ChatMeetingReviewDependencies @Inject constructor(
    val reader: ProjectedChatMeetingReader,
    val reviews: ManualMeetingActionReviews,
) : ViewModel()

/** Main-thread mediator for one exact CHAT entry and its foreground host. */
internal class ChatMeetingReviewPage(
    private val nav: NavController,
    private val entry: NavBackStackEntry,
    private val hostLifecycle: Lifecycle,
    private val scope: CoroutineScope,
    private val reader: ChatMeetingReader,
    private val reviews: ManualMeetingActionReviews,
) {
    class Activation internal constructor()
    sealed interface Panel
    class Picker internal constructor(internal val activation: Activation) : Panel {
        var rows: List<MeetingReviewRow>? by mutableStateOf(null)
            internal set
        var failed by mutableStateOf(false)
            internal set
        internal var load: Job? = null
    }
    class Attempt internal constructor(val meeting: MeetingReviewRow, val review: ManualMeetingActionReview) : Panel

    private var attached = false
    private val sessionId = entry.arguments?.getString("sessionId").orEmpty()
    var activation: Activation? by mutableStateOf(null)
        private set
    var panel: Panel? by mutableStateOf(null)
        private set

    fun attach(): () -> Unit {
        check(!attached)
        attached = true
        val lifecycleObserver = LifecycleEventObserver { _, _ -> refresh() }
        val destinationListener = NavController.OnDestinationChangedListener { _, _, _ -> refresh() }
        hostLifecycle.addObserver(lifecycleObserver)
        entry.lifecycle.addObserver(lifecycleObserver)
        nav.addOnDestinationChangedListener(destinationListener)
        refresh()
        return {
            attached = false
            refresh()
            nav.removeOnDestinationChangedListener(destinationListener)
            entry.lifecycle.removeObserver(lifecycleObserver)
            hostLifecycle.removeObserver(lifecycleObserver)
        }
    }

    private fun isForeground(): Boolean = attached && sessionId.isNotBlank() && nav.currentBackStackEntry === entry &&
        entry.lifecycle.currentState == Lifecycle.State.RESUMED && hostLifecycle.currentState == Lifecycle.State.RESUMED

    private fun isCurrent(expected: Activation) = activation === expected && isForeground()

    private fun refresh() {
        if (!isForeground()) {
            activation = null
            clearPanel()
        } else if (activation == null) activation = Activation()
    }

    fun open(expected: Activation) {
        if (!isCurrent(expected) || panel != null) return
        val picker = Picker(expected)
        panel = picker
        picker.load = scope.launch {
            try {
                val rows = reader.list()
                ensureActive()
                if (panel === picker && isCurrent(expected)) picker.rows = rows.toList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (panel === picker && isCurrent(expected)) picker.failed = true
            }
        }
    }

    fun select(picker: Picker, id: String) {
        if (panel !== picker || !isCurrent(picker.activation)) return
        val row = picker.rows?.singleOrNull { it.id == id && id.isNotBlank() } ?: return
        // A fresh identity even for the same exact meeting, title, and transcript.
        var attempt: Attempt? = null
        val review = reviews.create(row.id, reader::readExact, reader.observeExact(row.id), scope) {
            attempt != null && panel === attempt && isCurrent(picker.activation)
        }
        attempt = Attempt(row, review)
        clearPanel()
        panel = attempt
        review.prepare()
    }

    fun dismiss(expected: Panel) {
        if (panel === expected) clearPanel()
    }

    private fun clearPanel() {
        val previous = panel
        panel = null
        when (previous) {
            is Picker -> previous.load?.cancel()
            is Attempt -> previous.review.close()
            null -> Unit
        }
    }
}
