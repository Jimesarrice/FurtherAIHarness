package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.R
import dev.aiharness.device.DevelopmentDiagnostics
import dev.aiharness.device.s
import kotlinx.serialization.json.*

@Composable
internal fun DiagnosticRow(title: String, code: String, ok: Boolean, modifier: Modifier = Modifier) {
    val copy = DevelopmentDiagnostics.copy(LocalContext.current, code)
    DiagnosticRow(title, copy.message, copy.action, ok, modifier)
}

@Composable
private fun DiagnosticRow(title: String, message: String, action: String, ok: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ModelReadinessIcon(ok)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(message, style = MaterialTheme.typography.bodyMedium)
            if (action.isNotBlank()) Text(stringResource(R.string.diag_next_step, action), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun DiagnosticDetails(raw: String) {
    var expanded by remember(raw) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(stringResource(R.string.diag_details)) }
    if (expanded) Text(raw, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DevelopmentDiagnosticResult(raw: String, title: String) {
    val result = remember(raw) { runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() }
    val checks = (result?.get("checks") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    if (checks.isNotEmpty()) {
        checks.forEach { check ->
            val label = when (check.s("name")) {
                "installation" -> R.string.diag_termux_installed_title
                "authorization" -> R.string.diag_termux_authorized_title
                "permission" -> R.string.diag_termux_permission_title
                else -> R.string.diag_termux_bridge_title
            }
            DiagnosticRow(stringResource(label), check.s("code"), check["ok"]?.jsonPrimitive?.booleanOrNull == true)
        }
    } else {
        val code = result?.s("code").orEmpty().ifBlank { result?.s("state").orEmpty() }
        val ok = result?.get("ok")?.jsonPrimitive?.booleanOrNull ?: (code in setOf("READY", "DOWNLOADED", "INSTALL_REQUESTED", "INITIALIZATION_REQUESTED", "SYSTEM_SETTINGS_REQUESTED"))
        val resolved = if (ok && code != "READY") "RESULT_OK" else code.ifBlank { DevelopmentDiagnostics.codeIn(raw) ?: "UNKNOWN" }
        DiagnosticRow(title, resolved, ok)
        (result?.get("stages") as? JsonArray).orEmpty().forEach { item ->
            val stage = item as? JsonObject ?: return@forEach
            val name = stage.s("name")
            val exit = stage["exit"]?.jsonPrimitive?.intOrNull ?: return@forEach
            val stageCode = when {
                exit == 0 -> "RESULT_OK"
                exit == 124 -> "TOOLCHAIN_TIMEOUT"
                name == result?.s("stage") -> resolved
                else -> "APK_TOOLCHAIN_PROBE_FAILED"
            }
            DiagnosticRow(name, stageCode, exit == 0)
        }
    }
    DiagnosticDetails(raw)
}
