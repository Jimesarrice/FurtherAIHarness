package dev.aiharness

import android.os.Process
import android.os.SystemClock

/** 冷启动到首帧耗时（相对进程启动），由 MainActivity 首次组合时标记。 */
object AppStartup {
    @Volatile
    private var marked = false

    @Volatile
    var toFirstFrameMs: Long = 0L
        private set

    fun markFirstFrame() {
        if (marked) return
        marked = true
        toFirstFrameMs = (SystemClock.uptimeMillis() - Process.getStartUptimeMillis()).coerceAtLeast(0L)
    }
}
