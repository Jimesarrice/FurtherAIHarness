package dev.aiharness.core.ui.theme

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode

/** 2.0 动效参数；时长单位为毫秒。 */
object Motion {
    fun <T> springDefault(): SpringSpec<T> = spring(dampingRatio = 0.92f, stiffness = 450f)
    fun <T> springBouncy(): SpringSpec<T> = spring(dampingRatio = 0.76f, stiffness = 460f)

    const val durationShort = 200
    const val durationMedium = 350
    const val durationLong = 500
}

/** 动画已关闭或倍率无效时，采用减少动效模式。 */
fun isReducedMotion(animatorDurationScale: Float): Boolean =
    !animatorDurationScale.isFinite() || animatorDurationScale <= 0f

/** 系统减少动效偏好，由应用主题提供。 */
val LocalReducedMotion = compositionLocalOf { false }

/** 读取并监听系统动画倍率；离开组合时注销监听。 */
@Composable
fun rememberReducedMotion(): Boolean {
    if (LocalInspectionMode.current) return false
    val resolver = LocalContext.current.contentResolver
    val setting = Settings.Global.ANIMATOR_DURATION_SCALE
    fun readReducedMotion() = isReducedMotion(Settings.Global.getFloat(resolver, setting, 1f))

    var reducedMotion by remember(resolver) { mutableStateOf(readReducedMotion()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reducedMotion = readReducedMotion()
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(setting), false, observer)
        // 注册后再读取，避免漏掉首次读取与注册间的变化。
        reducedMotion = readReducedMotion()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reducedMotion
}
