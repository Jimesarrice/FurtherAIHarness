package dev.aiharness.navigation

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.unit.IntOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NavTransitionsTest {
    @Test
    fun `进入详情页用推进动画`() {
        assertEquals(NavMotion.PUSH, transitionFor(Destination.PROVIDERS, Destination.MODELS))
        assertEquals(NavMotion.PUSH, transitionFor(Destination.SETTINGS, Destination.SETTINGS_CATEGORY))
    }

    @Test
    fun `返回父页面用退出动画`() {
        assertEquals(NavMotion.POP, transitionFor(Destination.MODELS, Destination.PROVIDERS))
        assertEquals(NavMotion.POP, transitionFor(Destination.fromRoute("settings/voice"), Destination.SETTINGS))
    }

    @Test
    fun `顶层切换用淡入与缩放`() {
        assertEquals(NavMotion.FADE_SCALE, transitionFor(Destination.SESSIONS, Destination.WORKSPACE))
        assertEquals(NavMotion.FADE_SCALE, transitionFor(Destination.CHAT, Destination.SETTINGS))
        assertEquals(NavMotion.FADE_SCALE, transitionFor(Destination.MODELS, Destination.SETTINGS))
    }

    @Test
    fun `跳转到另一详情页仍是推进而实际回退播放反向动画`() {
        assertEquals(NavMotion.PUSH, transitionFor(Destination.DOCUMENT, Destination.MEETING))
        assertEquals(NavMotion.PUSH, transitionFor(Destination.SETTINGS_CATEGORY, Destination.COMPONENT_GALLERY))
        assertEquals(NavMotion.POP, popTransitionFor(Destination.COMPONENT_GALLERY, Destination.SETTINGS_CATEGORY))
        // 开始使用跳到另一个分类：路由模式相同，回退方向仍需反转。
        assertEquals(NavMotion.PUSH, transitionFor(Destination.SETTINGS_CATEGORY, Destination.SETTINGS_CATEGORY))
        assertEquals(NavMotion.POP, popTransitionFor(Destination.SETTINGS_CATEGORY, Destination.SETTINGS_CATEGORY))
        assertEquals(NavMotion.FADE_SCALE, popTransitionFor(Destination.WORKSPACE, Destination.SESSIONS))
    }

    @Test
    fun `没有起点时按目标是否是详情页选择动画`() {
        assertEquals(NavMotion.PUSH, transitionFor(null, Destination.MODELS))
        assertEquals(NavMotion.FADE_SCALE, transitionFor(null, Destination.SESSIONS))
    }

    @Test
    fun `转场参数的推进与返回互为反向`() {
        assertEquals(
            NavSpec.Slide(1f, -0.3f, 350, FastOutSlowInEasing, exitAlpha = 0.9f),
            navSpecFor(NavMotion.PUSH, reducedMotion = false, pop = false),
        )
        assertEquals(
            NavSpec.Slide(-0.3f, 1f, 350, LinearEasing, enterAlpha = 0.9f),
            navSpecFor(NavMotion.POP, reducedMotion = false, pop = true),
        )
        assertEquals(NavSpec.Fade(200, scale = 0.96f), navSpecFor(NavMotion.FADE_SCALE, false, pop = false))
    }

    @Test
    fun `实际弹栈的滑动和透明度在线性进度中同步`() {
        // 弹出一次「详情 → 父页」导航时方向为 PUSH，出场页使用 0.9 alpha。
        val motion = popTransitionFor(Destination.PROVIDERS, Destination.MODELS)
        assertEquals(NavMotion.PUSH, motion)
        val slide = assertIs<NavSpec.Slide>(navSpecFor(motion, reducedMotion = false, pop = true))
        val offset = TargetBasedAnimation(
            slide.animationSpec(), IntOffset.VectorConverter, IntOffset.Zero, IntOffset(-300, 0),
        )
        val alpha = TargetBasedAnimation(slide.animationSpec(), Float.VectorConverter, 1f, slide.exitAlpha)
        assertEquals(350_000_000L, offset.durationNanos)
        assertEquals(offset.durationNanos, alpha.durationNanos)
        assertEquals(IntOffset(-150, 0), offset.getValueFromNanos(175_000_000L))
        assertEquals(0.95f, alpha.getValueFromNanos(175_000_000L), absoluteTolerance = 0.0001f)
    }

    @Test
    fun `settings entry and child navigation use a short reversible parallax over an opaque page`() {
        val pairs = listOf(
            Destination.SESSIONS to Destination.SETTINGS,
            Destination.SETTINGS to Destination.SETTINGS_CATEGORY,
            Destination.SETTINGS_CATEGORY to Destination.SETTINGS_CHOICE,
            Destination.SETTINGS_CATEGORY to Destination.SETTINGS_CATEGORY,
            Destination.SETTINGS to Destination.MODEL_DOWNLOADS,
            Destination.CHAT to Destination.SETTINGS_CATEGORY,
        )
        for ((parent, child) in pairs) {
            val push = assertIs<NavSpec.Slide>(destinationNavSpec(parent, child, reducedMotion = false, pop = false))
            val pop = assertIs<NavSpec.Slide>(destinationNavSpec(child, parent, reducedMotion = false, pop = true))
            assertEquals(NavSpec.Slide(0.08f, -0.025f, 300, FastOutSlowInEasing, enterAlpha = 0f), push)
            assertEquals(NavSpec.Slide(push.exitOffset, push.enterOffset, 300, LinearEasing, exitAlpha = 0f), pop)
            assertEquals(push.copy(enterOffset = -push.enterOffset, exitOffset = -push.exitOffset),
                destinationNavSpec(parent, child, reducedMotion = false, pop = false, rtl = true))
            assertEquals(pop.copy(enterOffset = -pop.enterOffset, exitOffset = -pop.exitOffset),
                destinationNavSpec(child, parent, reducedMotion = false, pop = true, rtl = true))
        }
    }

    @Test
    fun `reduced settings motion only fades the upper page`() {
        val push = assertIs<NavSpec.Slide>(destinationNavSpec(Destination.SETTINGS, Destination.SETTINGS_CATEGORY, true, false))
        val pop = assertIs<NavSpec.Slide>(destinationNavSpec(Destination.SETTINGS_CATEGORY, Destination.SETTINGS, true, true))
        assertEquals(NavSpec.Slide(0f, 0f, 100, FastOutSlowInEasing, enterAlpha = 0f), push)
        assertEquals(NavSpec.Slide(0f, 0f, 100, LinearEasing, exitAlpha = 0f), pop)
        assertEquals(androidx.compose.animation.ExitTransition.None, push.exitTransition())
        assertEquals(androidx.compose.animation.EnterTransition.None, pop.enterTransition())
    }

    @Test
    fun `navigation outside settings keeps its existing transitions`() {
        assertEquals(navSpecFor(NavMotion.PUSH, false, false),
            destinationNavSpec(Destination.PROVIDERS, Destination.MODELS, false, false, rtl = true))
        assertEquals(navSpecFor(NavMotion.POP, false, true),
            destinationNavSpec(Destination.MODELS, Destination.PROVIDERS, false, true))
        assertEquals(navSpecFor(NavMotion.FADE_SCALE, false, false),
            destinationNavSpec(Destination.SESSIONS, Destination.WORKSPACE, false, false))
        assertEquals(navSpecFor(NavMotion.PUSH, true, false),
            destinationNavSpec(Destination.CHAT, Destination.MODEL_DOWNLOADS, true, false))
    }

    @Test
    fun `减少动效下所有转场只有短淡入淡出`() {
        NavMotion.entries.forEach { motion ->
            assertEquals(NavSpec.Fade(100), navSpecFor(motion, reducedMotion = true, pop = false))
            assertEquals(NavSpec.Fade(100), navSpecFor(motion, reducedMotion = true, pop = true))
        }
    }
}
