package dev.aiharness.device

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import dev.aiharness.BuildConfig

/** No notification events, text or history are stored. Only an explicit query counts active items. */
class OfficeNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification) {
        val access = OfficeNotificationAccess(this)
        val pkg = sbn.packageName
        if (connected !== this || !access.systemGranted() || pkg !in access.packages()) return
        // Never inspect extras, text, or the notification key.
        dev.aiharness.automation.enqueue(this, "notice", pkg, sbn.postTime)
    }
    override fun onListenerConnected() { connected = this }
    override fun onListenerDisconnected() { if (connected === this) connected = null }
    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    companion object {
        @Volatile internal var connected: OfficeNotificationListener? = null
            private set
    }
}

internal class OfficeNotificationAccess(private val context: Context) {
    private val prefs = context.getSharedPreferences("office-notifications", Context.MODE_PRIVATE)
    private val component = ComponentName(context, OfficeNotificationListener::class.java)

    fun systemGranted(): Boolean = BuildConfig.SIDELOAD && if (Build.VERSION.SDK_INT >= 27) {
        context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true
    } else {
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true
    }

    fun settingsIntent() = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    fun packages(): Set<String> = if (BuildConfig.SIDELOAD) prefs.getStringSet("packages", emptySet()).orEmpty().toSet() else emptySet()

    // Called only by the settings UI. An empty list is the app-level off switch.
    fun setPackages(raw: String) {
        check(BuildConfig.SIDELOAD)
        val packages = raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        require(packages.size <= 30 && packages.all(::validPackage))
        check(prefs.edit().putStringSet("packages", packages).commit())
    }

    fun unavailableReason(): String? = when {
        !BuildConfig.SIDELOAD -> "Play 版不提供第三方通知监听"
        packages().isEmpty() -> "第三方通知查询默认关闭；请在设备权限设置中手动配置白名单"
        !systemGranted() -> "需要用户在系统设置中手动授予通知使用权"
        else -> null
    }

    fun activeCount(pkg: String): Int {
        require(validPackage(pkg)) { "无效的应用包名" }
        unavailableReason()?.let { error(it) }
        require(pkg in packages()) { "应用不在用户设置的通知白名单中" }
        val listener = OfficeNotificationListener.connected ?: error("系统通知监听尚未连接")
        val count = listener.activeNotifications?.count { it.packageName == pkg } ?: error("系统通知监听不可用")
        check(systemGranted() && pkg in packages() && OfficeNotificationListener.connected === listener) { "通知授权已变化" }
        return count
    }

    private fun validPackage(pkg: String) = pkg.length <= 255 && pkg != context.packageName &&
        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(pkg)
}
