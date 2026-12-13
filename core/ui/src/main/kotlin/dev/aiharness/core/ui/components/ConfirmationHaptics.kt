package dev.aiharness.core.ui.components

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.flow.first

/** Uses Android's haptic setting and requires no vibration permission. */
fun performLightHaptic(view: View) {
    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

/** Call from the visible confirmation branch with a stable request identity. */
@Composable
fun ConfirmationHapticEffect(requestId: Any) {
    val view = LocalView.current
    LaunchedEffect(view, requestId) {
        val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle ?: return@LaunchedEffect
        val foreground = lifecycle.currentStateFlow.first {
            it == Lifecycle.State.DESTROYED || it.isAtLeast(Lifecycle.State.STARTED)
        }
        if (foreground.isAtLeast(Lifecycle.State.STARTED)) performLightHaptic(view)
    }
}
