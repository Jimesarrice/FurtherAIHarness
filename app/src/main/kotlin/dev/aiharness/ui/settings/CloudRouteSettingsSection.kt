package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.AndroidHostTools
import kotlinx.serialization.json.*

@Composable
internal fun CloudRouteSettingsSection(host: AndroidHostTools, choose: (SettingsChoice) -> Unit){
    var revision by remember{mutableIntStateOf(0)};var editing by remember{mutableStateOf(false)};var enableAfterSave by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")};var budget by remember{mutableStateOf("")};var reserve by remember{mutableStateOf("")};var calls by remember{mutableStateOf("")};var single by remember{mutableStateOf("")};var daily by remember{mutableStateOf("")}
    val owner=LocalLifecycleOwner.current
    DisposableEffect(owner){val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME)revision++};owner.lifecycle.addObserver(observer);onDispose{owner.lifecycle.removeObserver(observer)}}
    val status=remember(revision){Json.parseToJsonElement(host.cloudQuota.status()).jsonObject}
    val quota=host.cloudQuota
    fun edit(enable:Boolean){budget=quota.budgetCents.takeIf{it>0}?.toString().orEmpty();reserve=quota.reserveCents.takeIf{it>0}?.toString().orEmpty();calls=quota.dailyCalls.toString();single=(quota.singleBytes/1024).toString();daily=(quota.dailyBytes/1024).toString();enableAfterSave=enable;error="";editing=true}
    GroupedSection("默认解析路由") {
        row { NavRow("默认解析路由", ParsingRouteLabels.getValue(host.route)) { choose(SettingsChoice.PARSE_ROUTE) } }
    }
    val footer = listOfNotNull(
        if (!quota.configurationConsistent) "预算不足以覆盖每日次数，请调整。" else null,
        if (host.route == "cloud_allowed" && !quota.enabled) "要自动使用云端解析，请先开启下面的云解析配额。" else null,
    ).joinToString("\n")
    GroupedSection("云解析配额", footer.ifEmpty { null }) {
        row { GroupedSwitchRow("允许云解析请求", quota.enabled, { if (it) edit(true) else { quota.enabled = false; revision++ } }) }
        row { InfoRow("今日实际剩余 ${quota.remainingCalls} 次", "已用 ${status["used_calls"]?.jsonPrimitive?.content ?: "0"} / ${quota.dailyCalls} 次 · 剩余 ${status["remaining_bytes"]?.jsonPrimitive?.content ?: "0"} B。单次实际可用量仍受字节上限限制。") }
        row { NavRow(if (quota.budgetConfigured) "预算与上传限制" else "配置预算与上传限制") { edit(quota.enabled) } }
        if (quota.budgetConfigured) {
            row { dev.aiharness.core.ui.components.InfoRow("预算与上传限制", "每日预算 ${quota.budgetCents} 分 · 单次预留 ${quota.reserveCents} 分\n单次 ${quota.singleBytes/1024} KiB · 每日 ${quota.dailyBytes/1024} KiB / ${quota.dailyCalls} 次") }
        }
    }
    if (editing) AppSheet(onDismissRequest = { editing = false }, title = "云配额与预算") {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        Text("每日预算 ≥ 单次预留 × 每日次数。调整次数或预留可降低预算要求；不会自动抬高预算。",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=budget,onValueChange={budget=it},label={Text("每日预算（分，1..100000）")},modifier=Modifier.fillMaxWidth(),singleLine=true)
        OutlinedTextField(value=reserve,onValueChange={reserve=it},label={Text("单次费用预留（分）")},modifier=Modifier.fillMaxWidth(),singleLine=true)
        OutlinedTextField(value=calls,onValueChange={calls=it},label={Text("每日次数（1..100）")},modifier=Modifier.fillMaxWidth(),singleLine=true)
        OutlinedTextField(value=single,onValueChange={single=it},label={Text("单次上传（KiB，1..20480）")},modifier=Modifier.fillMaxWidth(),singleLine=true)
        OutlinedTextField(value=daily,onValueChange={daily=it},label={Text("每日上传（KiB，最多102400）")},modifier=Modifier.fillMaxWidth(),singleLine=true)
        if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }
        Row {
        TextButton(onClick={runCatching{quota.configureAll(single.toLong()*1024,daily.toLong()*1024,calls.toInt(),budget.toLong(),reserve.toLong());if(enableAfterSave)quota.enabled=true}.onSuccess{revision++;editing=false}.onFailure{error=it.message?:"请检查输入"}}){Text(if(enableAfterSave)"保存并开启" else "保存")}
        TextButton(onClick = { editing = false }) { Text("取消") }
        }
    }
}
