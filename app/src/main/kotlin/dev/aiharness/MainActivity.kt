package dev.aiharness

import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.core.data.settings.Language
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.core.ui.theme.resolveDark
import dev.aiharness.feature.workspace.MeetingTranscriptSource
import dev.aiharness.locale.LocaleController
import dev.aiharness.navigation.Destination
import dev.aiharness.shortcut.AppShortcuts
import dev.aiharness.ui.AiHarnessApp
import dev.aiharness.ui.settings.SettingsViewModel
import dev.aiharness.widget.TodoWidgetNavigation

/**
 * 唯一 Activity（单 Activity + Compose 导航）。
 *
 * 继承 AppCompatActivity 而不是 ComponentActivity，是为了 per-app 语言切换：
 * API 33 以下没有平台 LocaleManager，appcompat 1.7 的回移植是官方推荐路径。
 *
 * 主题/语言都从同一份 AppSettings 快照驱动，所以「设置页改完立刻生效」不需要任何广播或重启。
 */
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private val settingsViewModel: SettingsViewModel by viewModels()
    private var widgetDestination by mutableStateOf<Destination?>(null)
    // Pending shortcut action from long-press shortcuts (new chat / new meeting / scan).
    private var shortcutAction by mutableStateOf<String?>(null)
    @javax.inject.Inject lateinit var capabilities: dev.aiharness.device.CapabilityBroker
    @javax.inject.Inject lateinit var capture: dev.aiharness.device.ScreenCaptureBroker
    @javax.inject.Inject lateinit var meetingTranscriptSource: MeetingTranscriptSource

    override fun onResume() {
        super.onResume()
        capabilities.foreground = true
        capabilities.attach(this)
        val app = application as AiHarnessApplication
        app.todoReminders.onForeground()
        app.todoWidgetUpdates.refreshAsync()
        app.syncProvidersOnFirstForeground()
        app.automation.refresh()
    }
    override fun onPause() { capabilities.foreground=false; super.onPause() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        primaryDestination(intent)?.let { widgetDestination = it }
        AppShortcuts.actionFrom(intent)?.let { shortcutAction = it }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(OPEN_PRIMARY_PENDING, widgetDestination?.name)
        outState.putString(PENDING_SHORTCUT_ACTION, shortcutAction)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { capabilities.detach(this); super.onDestroy() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetDestination = if (savedInstanceState == null) primaryDestination(intent)
            else savedInstanceState.getString(OPEN_PRIMARY_PENDING)?.let(Destination::valueOf)
        shortcutAction = if (savedInstanceState == null) AppShortcuts.actionFrom(intent)
            else savedInstanceState.getString(PENDING_SHORTCUT_ACTION)
        enableEdgeToEdge()

        setContent {
            LaunchedEffect(Unit) { AppStartup.markFirstFrame() }
            val settings by settingsViewModel.settings.collectAsStateWithLifecycle()

            // 语言：把持久化选择交给 appcompat（相同值不会触发重建，见 LocaleController）。
            LaunchedEffect(settings.language) {
                LocaleController.apply(Language.fromStorage(settings.language))
            }

            val mode = ThemeMode.fromStorage(settings.themeMode)
            AiHarnessTheme(
                mode = mode,
                dynamicColor = settings.dynamicColor,
                liquidGlassEnabled = settings.liquidGlassEnabled,
            ) {
                val dark = resolveDark(mode, isSystemInDarkTheme())
                val background = MaterialTheme.colorScheme.background
                val view = LocalView.current

                // 窗口底色与状态栏图标色跟随「解析后的」主题，而不是系统 uiMode：
                // 否则用户强制浅色而系统是深色时，冷启动会闪一帧黑底、状态栏图标也会看不见。
                SideEffect {
                    window.setBackgroundDrawable(ColorDrawable(background.toArgb()))
                    WindowInsetsControllerCompat(window, view).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }

                val agreement by settingsViewModel.agreementVersion.collectAsStateWithLifecycle()
                val accepted = agreement ?: return@AiHarnessTheme // Still loading: keep the window background only.
                if (accepted < dev.aiharness.ui.USAGE_AGREEMENT_VERSION) {
                    dev.aiharness.ui.UsageAgreementScreen(onAccept = settingsViewModel::acceptAgreement, onDecline = ::finish)
                    return@AiHarnessTheme
                }
                dev.aiharness.ui.settings.CapabilityRequestHost(capabilities, capture)
                AiHarnessApp(
                    capabilities = capabilities,
                    widgetDestination = widgetDestination,
                    onWidgetDestinationHandled = { widgetDestination = null },
                    shortcutAction = shortcutAction,
                    onShortcutActionHandled = { shortcutAction = null },
                    meetingTranscriptSource = meetingTranscriptSource,
                )
            }
        }
    }

    private fun primaryDestination(intent: Intent): Destination? =
        if (intent.action == "dev.aiharness.automation.OPEN") Destination.AUTOMATION else TodoWidgetNavigation.destination(intent)

    private companion object {
        const val OPEN_PRIMARY_PENDING = "openPrimaryPending"
        const val PENDING_SHORTCUT_ACTION = "pendingShortcutAction"
    }
}