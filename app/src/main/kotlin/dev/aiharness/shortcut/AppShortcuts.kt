package dev.aiharness.shortcut

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.aiharness.MainActivity
import dev.aiharness.R

/**
 * 桌面长按应用图标时的动态快捷方式：新对话、记会议。
 *
 * 只打开应用内已有入口，不带会话 ID 或用户数据；记会议只新建会议会话，录音仍需用户在会话里点「开始录音」。
 * 「扫描」入口等有扫描功能后再加，不做空入口。
 */
internal object AppShortcuts {
    const val ACTION_NEW_CHAT = "dev.aiharness.shortcut.NEW_CHAT"
    const val ACTION_NEW_MEETING = "dev.aiharness.shortcut.NEW_MEETING"

    private val actions = setOf(ACTION_NEW_CHAT, ACTION_NEW_MEETING)

    /** 每次进程启动重设一次；应用内切换语言后，标签到下次进程启动才更新。失败只记日志，不影响启动。 */
    fun install(context: Context) {
        runCatching {
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts(context))
        }.onFailure { Log.w("AIH-SHORTCUT", "Dynamic shortcuts not installed", it) }
    }

    internal fun shortcuts(context: Context): List<ShortcutInfoCompat> = listOf(
        build(context, "new_chat", ACTION_NEW_CHAT, R.string.shortcut_new_chat,
            R.string.shortcut_new_chat_long, R.drawable.shortcut_chat, rank = 0),
        build(context, "new_meeting", ACTION_NEW_MEETING, R.string.shortcut_record_meeting,
            R.string.shortcut_record_meeting_long, R.drawable.shortcut_meeting, rank = 1),
    )

    fun intent(context: Context, action: String): Intent =
        Intent(context, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun actionFrom(intent: Intent?): String? = intent?.action?.takeIf { it in actions }

    private fun build(context: Context, id: String, action: String, label: Int, longLabel: Int, icon: Int, rank: Int) =
        ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(context.getString(label))
            .setLongLabel(context.getString(longLabel))
            .setIcon(IconCompat.createWithResource(context, icon))
            .setRank(rank)
            .setIntent(intent(context, action))
            .build()
}
