package dev.aiharness.engine.local

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 测试保活 Activity（只在 androidTest APK，不进产线包）。
 *
 * 背景（台账 §6.10/§6.11）：HyperOS/MIUI 对「无可见 Activity」的进程按后台
 * 反复冻结（logcat `frozen uid ... reason=check binder`，cgroup.freeze=1），
 * 即使亮屏也冻；息屏 + 高 CPU 时 SSRU 更是整进程冻住。instrument 进程没有
 * 任何界面，解码一跑就被冻，表现为测试「挂起」。
 *
 * 对策：test1 最先拉起本 Activity → 进程成为前台（oom_adj 0，MIUI 不冻前台
 * 应用）+ FLAG_KEEP_SCREEN_ON 保持亮屏。test5 收尾 finish()。纯代码视图，
 * 不引资源，避免给测试 APK 加主题依赖。
 *
 * 拉起通道（实测）：MIUI 连应用进程的 startActivity 都拦
 * （`MIUILOG- Permission Denied Activity` / `Abort background activity starts`），
 * startActivitySync 会 45s 超时。改经 UiAutomation.executeShellCommand 以
 * shell 身份 `am start`（shell 不受该拦截；exported=true 是 shell 启动的前提）。
 * onCreate 置 launched 标志供测试轮询确认。
 */
class KeepAliveActivity : Activity() {

    companion object {
        @Volatile
        var launched: Boolean = false

        @Volatile
        var instance: KeepAliveActivity? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val tv = TextView(this).apply {
            text = "AIH 端侧引擎真机测试进行中\n\n请保持亮屏，不要操作手机\n（尤其不要进「设置 / 开发者选项」）\n\n测试结束后本页自动关闭。"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(48, 48, 48, 48)
        }
        setContentView(tv)
        instance = this
        launched = true
    }

    override fun onDestroy() {
        instance = null
        launched = false
        super.onDestroy()
    }
}