package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.BuildConfig
import dev.aiharness.agent.media.MediaProtocol
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.AndroidHostTools
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.device.s
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray

internal enum class SetupStatus { READY, PENDING, UNAVAILABLE }

internal data class SetupRow(
    val title: String,
    val summary: String,
    val destination: String,
    val status: SetupStatus,
)

internal data class SetupChecklist(val rows: List<SetupRow>? = null, val failed: Boolean = false, val refresh: () -> Unit = {}) {
    @Composable
    fun pendingLabel(): String = when {
        failed -> stringResource(R.string.settings_p1_unavailable)
        rows == null -> stringResource(R.string.settings_p1_checking)
        else -> stringResource(R.string.settings_p1_pending, rows.count { it.status == SetupStatus.PENDING })
    }
}

@Composable
internal fun rememberSetupChecklist(host: AndroidHostTools, capabilities: CapabilityBroker?): SetupChecklist {
    var revision by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<SetupRow>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision, host, capabilities) {
        try {
            rows = withContext(Dispatchers.IO) { setupRows(host, capabilities) }
            failed = false
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    return SetupChecklist(rows, failed) { revision++ }
}

@Composable
internal fun SetupChecklistSection(host: AndroidHostTools, capabilities: CapabilityBroker?, open: (String) -> Unit) {
    SetupChecklistContent(rememberSetupChecklist(host, capabilities), open)
}

@Composable
internal fun SetupChecklistContent(checklist: SetupChecklist, open: (String) -> Unit) {
    GroupedSection(header = "能力状态", footer = "点选项目进入对应设置。") {
        if (checklist.failed || checklist.rows == null) {
            row { Text(checklist.pendingLabel(), Modifier.padding(Tokens.spaceLg)) }
        } else {
            checklist.rows.forEach { entry ->
                row {
                    NavRow(
                        title = entry.title,
                        subtitle = entry.summary,
                        leadingIcon = { SetupStatusIcon(entry.status) },
                    ) { open(settingsCategoryRoute(entry.destination)) }
                }
            }
        }
        row { ActionRow("刷新状态", onClick = checklist.refresh) }
    }
}

@Composable
private fun SetupStatusIcon(status: SetupStatus) {
    val colors = AppTheme.extendedColors
    val ready = status == SetupStatus.READY
    val icon = if (ready) AppIcons.Check else AppIcons.Warning
    Icon(
        imageVector = icon,
        contentDescription = null, // The row's status text is already available to accessibility services.
        modifier = Modifier.size(Tokens.iconMd).testTag("setup-status-${icon.name}"),
        tint = if (ready) colors.success else colors.warning,
    )
}

internal fun setupPermissionRow(title: String, granted: Boolean): SetupRow = if (granted) {
    SetupRow(title, "已授权", "permissions", SetupStatus.READY)
} else {
    SetupRow(title, "待授权", "permissions", SetupStatus.PENDING)
}

private suspend fun setupRows(host: AndroidHostTools, capabilities: CapabilityBroker?): List<SetupRow> = buildList {
    if (capabilities != null) {
        for ((id, label) in listOf("files" to "共享文件", "calendar" to "日历", "notifications" to "通知", "exact_alarm" to "精确闹钟")) {
            if (!BuildConfig.SIDELOAD && id in setOf("files", "exact_alarm")) continue
            add(setupPermissionRow(label, capabilities.granted(id)))
        }
    }
    val termux = host.termux
    val (termuxStatus, termuxDetail) = when {
        !termux.installed() -> SetupStatus.PENDING to "待安装"
        !termux.access.termuxAuthorized -> SetupStatus.PENDING to "待在 Harness 确认授权"
        !termux.permissionGranted() -> SetupStatus.PENDING to "待授权 RUN_COMMAND"
        else -> SetupStatus.READY to "已获得应用与系统授权，仍需在 Termux 核对 allow-external-apps"
    }
    add(SetupRow("Termux", termuxDetail, "development", termuxStatus))

    if (BuildConfig.SIDELOAD) {
        val toolchain = host.apkDevelopment.client
        val (toolchainStatus, toolchainDetail) = when {
            !toolchain.compatibility().compatible -> SetupStatus.UNAVAILABLE to "当前设备或发行版不兼容"
            !toolchain.enabled -> SetupStatus.PENDING to "待手动加载"
            toolchain.runtimeFailure() != null -> SetupStatus.PENDING to "运行时需检查"
            toolchain.runtimeVerified() -> SetupStatus.READY to "运行时已自检"
            else -> SetupStatus.PENDING to "已启用，待验证运行时"
        }
        add(SetupRow("内置 APK 工具链", toolchainDetail, "development", toolchainStatus))
    }

    val quota = host.cloudQuota
    val (quotaStatus, quotaDetail) = when {
        !quota.configurationConsistent -> SetupStatus.PENDING to "预算与次数待调整"
        !quota.budgetConfigured -> SetupStatus.PENDING to "待确认预算"
        !quota.enabled -> SetupStatus.READY to "已配置预算，云解析已关闭"
        else -> SetupStatus.READY to "已开启，今日可用 ${quota.remainingCalls} 次"
    }
    add(SetupRow("云解析配额", quotaDetail, "cloud", quotaStatus))
    val voice = host.voiceConfiguration()
    val voiceState = voice.s("configuration_state")
    val localFallback = voice.s("selection_source") == "local_fallback"
    val localBackend = voice.s("effective_backend") == "qwen3-local"
    val voiceDetail = when (voiceState) {
        "configured" -> when {
            localFallback -> "自动使用已就绪的端侧 Qwen3-TTS"
            localBackend -> "端侧音色模型已就绪"
            else -> "在线供应商已配置"
        }
        "local_model_required" -> "待下载所选音色的端侧模型"
        "selected_provider_unavailable" -> "请核对所选供应商与凭据"
        else -> "请选择语音供应商，或配置离线语音"
    }
    val voiceStatus = if (voiceState == "configured") SetupStatus.READY else SetupStatus.PENDING
    add(SetupRow("语音配音", voiceDetail, "voice", voiceStatus))

    val media = host.mediaConfiguration()
    val missingRoutes = media["route_setup_required"]?.jsonArray?.size ?: 0
    add(mediaSetupRow(media.s("configuration_state"), MediaProtocol.modes.size, missingRoutes))
}

internal fun mediaSetupRow(configurationState: String, modeCount: Int, missingRoutes: Int): SetupRow {
    val (status, detail) = when (configurationState) {
        "disabled" -> SetupStatus.UNAVAILABLE to "服务已关闭"
        "credential_required" -> SetupStatus.PENDING to "待配置服务凭据"
        "route_setup_required" -> SetupStatus.PENDING to "待配置生成接口"
        "configured" -> {
            val status = if (missingRoutes == 0) SetupStatus.READY else SetupStatus.PENDING
            status to "已配置 ${modeCount - missingRoutes} / $modeCount 种模式"
        }
        else -> SetupStatus.PENDING to "待检查服务配置"
    }
    return SetupRow("图片与视频生成", detail, "media", status)
}
