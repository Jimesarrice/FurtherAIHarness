package dev.aiharness.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import dev.aiharness.core.ui.theme.Motion
import kotlin.math.roundToInt

enum class NavMotion { PUSH, POP, FADE_SCALE }

fun transitionFor(from: Destination?, to: Destination): NavMotion {
    var parent = Destination.fromRoute(from?.parentTab)
    while (parent != null) {
        if (parent == to) return NavMotion.POP
        parent = Destination.fromRoute(parent.parentTab)
    }
    return if (to.isDetail) NavMotion.PUSH else NavMotion.FADE_SCALE
}

// 回退已发生的导航，包括「开始使用 → 语音与播报」这样的同级详情跳转。
internal fun popTransitionFor(from: Destination, to: Destination): NavMotion =
    when (transitionFor(to, from)) {
        NavMotion.PUSH -> NavMotion.POP
        NavMotion.POP -> NavMotion.PUSH
        NavMotion.FADE_SCALE -> NavMotion.FADE_SCALE
    }

private const val SLIDE_DURATION_MILLIS = 350

internal sealed interface NavSpec {
    data class Slide(
        val enterOffset: Float,
        val exitOffset: Float,
        val durationMillis: Int,
        val easing: Easing,
        val enterAlpha: Float = 1f,
        val exitAlpha: Float = 1f,
    ) : NavSpec {
        fun <T> animationSpec(): TweenSpec<T> = tween(durationMillis, easing = easing)
    }

    data class Fade(val durationMillis: Int, val scale: Float = 1f) : NavSpec
}

internal fun navSpecFor(motion: NavMotion, reducedMotion: Boolean, pop: Boolean): NavSpec {
    if (reducedMotion) return NavSpec.Fade(100)
    // NavHost 按手势进度定位动画时间；返回时让位移和透明度线性跟随系统进度。
    val easing = if (pop) LinearEasing else FastOutSlowInEasing
    return when (motion) {
        NavMotion.PUSH -> NavSpec.Slide(1f, -0.3f, SLIDE_DURATION_MILLIS, easing, exitAlpha = 0.9f)
        NavMotion.POP -> NavSpec.Slide(-0.3f, 1f, SLIDE_DURATION_MILLIS, easing, enterAlpha = 0.9f)
        NavMotion.FADE_SCALE -> NavSpec.Fade(Motion.durationShort, scale = 0.96f)
    }
}

private val SettingsDestinations = setOf(
    Destination.SETTINGS, Destination.SETTINGS_CATEGORY, Destination.SETTINGS_CHOICE,
)

internal fun destinationNavSpec(
    from: Destination?,
    to: Destination,
    reducedMotion: Boolean,
    pop: Boolean,
    rtl: Boolean = false,
): NavSpec {
    if (from !in SettingsDestinations && to !in SettingsDestinations) {
        val motion = if (pop && from != null) popTransitionFor(from, to) else transitionFor(from, to)
        return navSpecFor(motion, reducedMotion, pop)
    }

    val direction = if (rtl) -1f else 1f
    val travel = if (reducedMotion) 0f else 0.08f * direction
    val parallax = if (reducedMotion) 0f else -0.025f * direction
    val duration = if (reducedMotion) 100 else 300
    val easing = if (pop) LinearEasing else FastOutSlowInEasing

    // Keep the lower page opaque throughout the transition, including predictive back.
    return if (pop) {
        NavSpec.Slide(parallax, travel, duration, easing, exitAlpha = 0f)
    } else {
        NavSpec.Slide(travel, parallax, duration, easing, enterAlpha = 0f)
    }
}

internal fun NavSpec.enterTransition(): EnterTransition = when (this) {
    is NavSpec.Slide -> {
        val slide = if (enterOffset == 0f) EnterTransition.None
            else slideInHorizontally(animationSpec()) { (it * enterOffset).roundToInt() }
        slide + if (enterAlpha == 1f) EnterTransition.None else fadeIn(animationSpec(), initialAlpha = enterAlpha)
    }
    is NavSpec.Fade -> fadeIn(tween(durationMillis)) +
        if (scale == 1f) EnterTransition.None else scaleIn(tween(durationMillis), initialScale = scale)
}

internal fun NavSpec.exitTransition(): ExitTransition = when (this) {
    is NavSpec.Slide -> {
        val slide = if (exitOffset == 0f) ExitTransition.None
            else slideOutHorizontally(animationSpec()) { (it * exitOffset).roundToInt() }
        slide + if (exitAlpha == 1f) ExitTransition.None else fadeOut(animationSpec(), targetAlpha = exitAlpha)
    }
    is NavSpec.Fade -> fadeOut(tween(durationMillis)) +
        if (scale == 1f) ExitTransition.None else scaleOut(tween(durationMillis), targetScale = scale)
}
