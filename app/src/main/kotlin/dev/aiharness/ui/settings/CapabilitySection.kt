package dev.aiharness.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.components.performLightHaptic
import dev.aiharness.device.OfficeNotificationAccess
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.BuildConfig
import dev.aiharness.device.CapabilityBroker
import kotlinx.coroutines.launch

@Composable
fun CapabilityRequestHost(broker:CapabilityBroker, capture:dev.aiharness.device.ScreenCaptureBroker) {
    val captureRequest by capture.request.collectAsState()
    var captureId by remember { mutableLongStateOf(0L) }
    val captureLauncher=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){capture.consent(captureId,it.resultCode,it.data)}
    val context=LocalContext.current
    val view = LocalView.current
    LaunchedEffect(captureRequest?.id) {
        val request = captureRequest ?: return@LaunchedEffect
        captureId = request.id
        try {
            val intent = context.getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .createScreenCaptureIntent()
            performLightHaptic(view)
            captureLauncher.launch(intent)
        } catch (_: Exception) {
            capture.consent(request.id, android.app.Activity.RESULT_CANCELED, null)
        }
    }
    var showBootstrap by rememberSaveable { mutableStateOf(false) }
    val bootstrapScope=rememberCoroutineScope()
    val bootstrapOwner=LocalLifecycleOwner.current
    DisposableEffect(bootstrapOwner){
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME && dev.aiharness.BuildConfig.SIDELOAD && !broker.granted("files") && !context.getSharedPreferences("tool-policy",android.content.Context.MODE_PRIVATE).getBoolean("bootstrap_seen",false))showBootstrap=true}
        bootstrapOwner.lifecycle.addObserver(observer)
        if(bootstrapOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && dev.aiharness.BuildConfig.SIDELOAD && !broker.granted("files") && !context.getSharedPreferences("tool-policy",android.content.Context.MODE_PRIVATE).getBoolean("bootstrap_seen",false))showBootstrap=true
        onDispose{bootstrapOwner.lifecycle.removeObserver(observer)}
    }
    fun dismissBootstrap(){context.getSharedPreferences("tool-policy",android.content.Context.MODE_PRIVATE).edit().putBoolean("bootstrap_seen",true).apply();showBootstrap=false}
    if (showBootstrap) {
        ConfirmationHapticEffect(Unit)
        AlertDialog(
            onDismissRequest = ::dismissBootstrap,
            title = { Text("先选择文件访问范围") },
            text = { Text("当前仅能操作应用工作目录。要整理 Download 等共享目录，请前往系统设置手动开启所有文件访问。Android/data 与 obb 仍不作为归档来源。也可继续使用私有目录，并在设置中导入/导出文件。") },
            confirmButton = { TextButton(onClick = { dismissBootstrap(); bootstrapScope.launch { broker.ask("files") } }) { Text("前往授权") } },
            dismissButton = { TextButton(onClick = ::dismissBootstrap) { Text("继续使用私有目录") } },
        )
    }
    val pending by broker.request.collectAsState()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { broker.complete() }
    val special = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { broker.complete() }
    LaunchedEffect(pending?.id) {
        val request = pending ?: return@LaunchedEffect
        try {
            val intent = broker.specialIntent(request.capability)
            if (intent != null) {
                special.launch(intent)
            } else {
                performLightHaptic(view)
                permissions.launch(broker.permissions(request.capability))
            }
        } catch (_: Exception) {
            broker.complete()
        }
    }

}

@Composable
fun CapabilitySection(broker:CapabilityBroker){
    val scope=rememberCoroutineScope();var refresh by remember { mutableIntStateOf(0) }
    val owner=LocalLifecycleOwner.current
    DisposableEffect(owner){val o=LifecycleEventObserver{_,e->if(e==Lifecycle.Event.ON_RESUME)refresh++};owner.lifecycle.addObserver(o);onDispose{owner.lifecycle.removeObserver(o)}}
    val locationLabel = stringResource(R.string.settings_office_location)
    GroupedSection(
        header = "权限与设备能力 · ${if (BuildConfig.SIDELOAD) "侧载版" else "Play版"}",
    ) {
        val permissions = listOf("files" to "所有文件访问", "photos" to "照片与视频（可部分授权）", "audio" to "音频文件", "media_location" to "照片位置", "location" to locationLabel, "notifications" to "通知", "calendar" to "日历", "contacts" to "联系人", "exact_alarm" to "精确定时", "overlay" to "悬浮窗（默认关闭）", "call_log" to "通话记录", "sms" to "短信")
        permissions.forEach { (id, label) ->
            val indexed = SettingsIndex.items.first { it.categoryId == "permissions" && it.id == id }
            if (indexed.visibility.allows(BuildConfig.SIDELOAD, false)) row {
                val granted = remember(refresh, id) { broker.granted(id) }
                NavRow(label, if (granted) "已授权；执行工具时仍现查" else "未授权；点击按需申请") {
                    scope.launch { broker.ask(id); refresh++ }
                }
            }
        }
    }
    if (BuildConfig.SIDELOAD) OfficeNotificationSettings(refresh)
}

@Composable
private fun OfficeNotificationSettings(refresh: Int) {
    val context = LocalContext.current
    val access = remember(context) { OfficeNotificationAccess(context.applicationContext) }
    var packages by remember(access) { mutableStateOf(access.packages()) }
    val granted = remember(access, refresh) { access.systemGranted() }
    var edit by remember { mutableStateOf<String?>(null) }
    var invalid by remember { mutableStateOf(false) }
    var launchFailed by remember { mutableStateOf(false) }
    GroupedSection(footer = stringResource(R.string.settings_office_notification_hint)) {
        row {
            NavRow(
                title = stringResource(R.string.settings_office_notification_access),
                value = stringResource(if (granted) R.string.settings_office_notification_granted else R.string.settings_office_notification_denied),
                subtitle = if (launchFailed) stringResource(R.string.settings_office_notification_unavailable) else null,
            ) {
                launchFailed = runCatching { context.startActivity(access.settingsIntent()) }.isFailure
            }
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_office_notification_allowlist),
                value = if (packages.isEmpty()) stringResource(R.string.settings_office_notification_off)
                    else stringResource(R.string.settings_office_notification_count, packages.size),
            ) {
                invalid = false
                edit = packages.sorted().joinToString("\n")
            }
        }
    }
    edit?.let { value ->
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text(stringResource(R.string.settings_office_notification_allowlist)) },
            text = {
                OutlinedTextField(value, { if (it.length <= 7680) edit = it; invalid = false },
                    minLines = 3, maxLines = 6, isError = invalid,
                    supportingText = { Text(stringResource(if (invalid) R.string.settings_office_notification_invalid else R.string.settings_office_notification_hint)) })
            },
            confirmButton = { TextButton(onClick = {
                if (runCatching { access.setPackages(value) }.isSuccess) { packages = access.packages(); edit = null }
                else invalid = true
            }) { Text(stringResource(R.string.settings_office_save)) } },
            dismissButton = { TextButton(onClick = { edit = null }) { Text(stringResource(R.string.settings_office_cancel)) } },
        )
    }
}
