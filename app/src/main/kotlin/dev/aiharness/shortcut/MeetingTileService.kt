package dev.aiharness.shortcut

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 快捷设置「记会议」磁贴：收起通知栏并打开应用新建会议会话，与桌面快捷方式同一路径。
 *
 * 磁贴不直接开始录音：后台启动麦克风前台服务受系统限制，录音仍由用户在会话里点「开始录音」。
 * 磁贴不读录音状态，也不注入依赖。
 */
class MeetingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = getString(dev.aiharness.R.string.tile_record_meeting)
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val intent = AppShortcuts.intent(this, AppShortcuts.ACTION_NEW_MEETING)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
