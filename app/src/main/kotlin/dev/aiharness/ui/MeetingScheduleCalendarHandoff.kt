package dev.aiharness.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.device.buildMeetingScheduleCalendarIntent
import dev.aiharness.feature.workspace.MeetingScheduleCalendarHandoff
import dev.aiharness.feature.workspace.MeetingScheduleCalendarLaunchResult

internal fun meetingScheduleCalendarHandoff(
    navController: NavController,
    entry: NavBackStackEntry,
    hostLifecycle: Lifecycle,
    startActivity: (Intent) -> Unit,
): MeetingScheduleCalendarHandoff {
    fun isCurrentPage(): Boolean = Looper.myLooper() == Looper.getMainLooper() &&
        navController.currentBackStackEntry === entry && entry.lifecycle.currentState == Lifecycle.State.RESUMED &&
        hostLifecycle.currentState == Lifecycle.State.RESUMED

    return MeetingScheduleCalendarHandoff(
        isCurrentPage = ::isCurrentPage,
        observeInactive = { onInactive ->
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) onInactive()
            }
            val destinationListener = NavController.OnDestinationChangedListener { controller, _, _ ->
                if (controller.currentBackStackEntry !== entry) onInactive()
            }
            entry.lifecycle.addObserver(observer)
            hostLifecycle.addObserver(observer)
            navController.addOnDestinationChangedListener(destinationListener)
            val unregister: () -> Unit = {
                navController.removeOnDestinationChangedListener(destinationListener)
                hostLifecycle.removeObserver(observer)
                entry.lifecycle.removeObserver(observer)
            }
            unregister
        },
        launch = { review ->
            if (isCurrentPage()) launchMeetingScheduleCalendarChooser(review, startActivity) else null
        },
    )
}

internal fun launchMeetingScheduleCalendarChooser(
    review: MeetingScheduleDraft.Validated,
    startActivity: (Intent) -> Unit,
): MeetingScheduleCalendarLaunchResult? = try {
    // A package-visibility-filtered preflight could falsely report no editor. The system chooser
    // can see its eligible targets and provides its own feedback when none are available.
    startActivity(Intent.createChooser(buildMeetingScheduleCalendarIntent(review), null))
    null
} catch (_: ActivityNotFoundException) {
    MeetingScheduleCalendarLaunchResult.NO_HANDLER
} catch (_: RuntimeException) {
    MeetingScheduleCalendarLaunchResult.FAILED
}
