package dev.aiharness.ui.mail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.aiharness.core.data.mail.MailSyncResult
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.engine.mail.GraphOAuthConfig
import dev.aiharness.engine.mail.MailAccount
import dev.aiharness.engine.mail.MailError
import dev.aiharness.engine.mail.MailPreset
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MailSettingsSection(openMail: () -> Unit, route: MailRouteViewModel = hiltViewModel()) {
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf<List<MailAccountStatus>>(emptyList()) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<MailAccount?>(null) }
    var syncResult by remember { mutableStateOf<MailSyncResult?>(null) }
    var error by remember { mutableStateOf<MailError?>(null) }
    var busy by remember { mutableStateOf(true) }
    var outlookWaiting by remember { mutableStateOf(false) }
    var outlookFailure by remember { mutableStateOf<MailFormResult?>(null) }
    val uriHandler = LocalUriHandler.current
    suspend fun perform(action: suspend () -> Unit) {
        busy = true
        error = null
        try { action(); accounts = route.accounts.load() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.mailError() }
        finally { busy = false }
    }
    LaunchedEffect(Unit) { perform {} }
    // The browser returns through OutlookCallbackActivity; take the one waiting callback and let the model verify it.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (outlookWaiting) scope.launch {
            val callback = route.callbacks.take() ?: return@launch
            outlookWaiting = false
            val result = route.outlook.complete(callback.code, callback.state)
            if (result == MailFormResult.Success) perform {} else outlookFailure = result
        }
    }
    GroupedSection(stringResource(R.string.mail_accounts)) {
        row { NavRow(stringResource(R.string.mail_open), onClick = openMail) }
        row { NavRow(stringResource(R.string.mail_account_add)) { if (!busy) adding = true } }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    error?.let { MailErrorText(it) }
    syncResult?.let { MailSyncText(it) }
    if (outlookWaiting) {
        Text(stringResource(R.string.mail_outlook_waiting))
        TextButton(onClick = { route.outlook.cancel(); route.callbacks.clear(); outlookWaiting = false }) {
            Text(stringResource(R.string.mail_outlook_cancel_wait))
        }
    }
    when (val failure = outlookFailure) {
        is MailFormResult.Failed -> MailErrorText(failure.error)
        null -> Unit
        else -> Text(stringResource(R.string.mail_outlook_failed), color = MaterialTheme.colorScheme.error)
    }
    if (!busy && accounts.isEmpty() && error == null) Text(stringResource(R.string.mail_empty_accounts))
    accounts.forEach { (account, status) ->
        key(account.id) {
            GroupedSection(account.alias) {
                row {
                    Column(Modifier.fillMaxWidth().padding(Tokens.spaceMd), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(account.address)
                        Text(stringResource(account.preset.labelRes()), style = MaterialTheme.typography.bodySmall)
                        Text(if (status == null) stringResource(R.string.mail_sync_never) else
                            stringResource(R.string.mail_sync_latest, formatMailDate(status.updatedAt)), style = MaterialTheme.typography.bodySmall)
                        status?.error?.let { MailErrorText(it) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(enabled = !busy, onClick = {
                                scope.launch { perform { syncResult = route.accounts.syncInbox(account) } }
                            }) { Text(stringResource(R.string.mail_sync_now)) }
                            TextButton(enabled = !busy, onClick = { deleting = account }) { Text(stringResource(R.string.mail_account_delete)) }
                        }
                    }
                }
            }
        }
    }
    if (adding) {
        MailAddAccountDialog(route.form, authorize = { alias, address, clientId ->
            // The client ID comes from the user; the redirect is fixed. Nothing is persisted until the callback verifies.
            val config = try { GraphOAuthConfig(clientId.trim(), OutlookRedirect.URI) } catch (_: IllegalArgumentException) { null }
            val account = MailAccount(UUID.randomUUID().toString(), alias.trim(), address.trim(), MailPreset.OUTLOOK)
            val url = config?.let { route.outlook.begin(account, it) }
            if (url == null) false else {
                route.callbacks.clear()
                outlookFailure = null
                val opened = try { uriHandler.openUri(url); true } catch (_: Exception) { false }
                if (opened) outlookWaiting = true else route.outlook.cancel()
                opened
            }
        }, dismiss = { adding = false }, saved = {
            adding = false
            scope.launch { perform {} }
        })
    }
    deleting?.let { account ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.mail_account_delete_check, account.alias)) },
            text = { Text(stringResource(R.string.mail_account_delete_detail)) },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) } },
            confirmButton = { TextButton(onClick = {
                deleting = null
                scope.launch {
                    perform {
                        syncResult = null
                        when (val outcome = route.accounts.removeConfirmed(account.id)) {
                            is MailFormResult.Failed -> error = outcome.error
                            else -> Unit
                        }
                    }
                }
            }) { Text(stringResource(R.string.mail_account_delete), color = MaterialTheme.colorScheme.error) } },
        )
    }
}

@Composable
private fun MailAddAccountDialog(
    form: MailAccountFormModel,
    authorize: (alias: String, address: String, clientId: String) -> Boolean,
    dismiss: () -> Unit,
    saved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf(MailPreset.QQ) }
    var alias by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    // Never put the credential in rememberSaveable, ViewModel, or navigation arguments.
    var code by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<MailFormResult?>(null) }
    fun submit(test: Boolean) {
        if (busy || preset == MailPreset.OUTLOOK) return
        busy = true
        result = null
        form.preset = preset
        form.alias = alias
        form.address = address
        scope.launch {
            try {
                val outcome = form.submit(test) { code.also { code = "" } }
                if (!test && outcome == MailFormResult.Success) saved() else result = outcome
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) { code = ""; dismiss() } },
        title = { Text(stringResource(R.string.mail_account_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MailPicker(stringResource(preset.labelRes()), MailPreset.entries.toList(), enabled = !busy,
                    label = { stringResource(it.labelRes()) }) { preset = it; code = ""; result = null }
                if (preset == MailPreset.OUTLOOK) {
                    MailField(alias, { alias = it.take(120) }, R.string.mail_account_alias, enabled = !busy)
                    MailField(address, { address = it.take(254) }, R.string.mail_account_address, enabled = !busy, keyboard = KeyboardType.Email)
                    MailField(clientId, { clientId = it.take(128) }, R.string.mail_outlook_client_id, enabled = !busy)
                    Text(stringResource(R.string.mail_outlook_hint), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.mail_outlook_redirect, OutlookRedirect.URI), style = MaterialTheme.typography.bodySmall)
                } else {
                    MailField(alias, { alias = it.take(120) }, R.string.mail_account_alias, enabled = !busy)
                    MailField(address, { address = it.take(254) }, R.string.mail_account_address, enabled = !busy, keyboard = KeyboardType.Email)
                    OutlinedTextField(code, { code = it.take(512) }, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                        label = { Text(stringResource(R.string.mail_auth_code)) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    Text(stringResource(R.string.mail_auth_code_hint), style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy, onClick = { submit(true) }) { Text(stringResource(R.string.mail_test_connection)) }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                when (val outcome = result) {
                    MailFormResult.Success -> Text(stringResource(R.string.mail_test_success))
                    MailFormResult.Invalid -> Text(stringResource(R.string.mail_form_invalid), color = MaterialTheme.colorScheme.error)
                    is MailFormResult.Failed -> MailErrorText(outcome.error)
                    null -> Unit
                }
            }
        },
        confirmButton = {
            if (preset == MailPreset.OUTLOOK) {
                TextButton(enabled = !busy, onClick = {
                    if (authorize(alias, address, clientId)) dismiss() else result = MailFormResult.Invalid
                }) { Text(stringResource(R.string.mail_outlook_authorize)) }
            } else {
                TextButton(enabled = !busy, onClick = { submit(false) }) { Text(stringResource(R.string.common_save)) }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { code = ""; dismiss() }) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
internal fun <T> MailPicker(selected: String, options: List<T>, enabled: Boolean, label: @Composable (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled) { Text(selected, maxLines = 1) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { value -> DropdownMenuItem(text = { Text(label(value)) }, onClick = { open = false; choose(value) }) }
        }
    }
}

@Composable
internal fun MailField(value: String, change: (String) -> Unit, label: Int, enabled: Boolean = true,
    keyboard: KeyboardType = KeyboardType.Text, minLines: Int = 1, readOnly: Boolean = false) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), enabled = enabled, label = { Text(stringResource(label)) },
        singleLine = minLines == 1, minLines = minLines, keyboardOptions = KeyboardOptions(keyboardType = keyboard), readOnly = readOnly)
}

@Composable
internal fun MailSyncText(result: MailSyncResult) {
    val error = result.error
    if (error != null) MailErrorText(error)
    else Text(stringResource(if (result.complete) R.string.mail_sync_complete else R.string.mail_sync_more))
}

@Composable
internal fun MailErrorText(error: MailError) {
    Text(stringResource(error.labelRes()), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

internal fun MailError.labelRes() = when (this) {
    MailError.AUTH -> R.string.mail_error_auth
    MailError.NETWORK -> R.string.mail_error_network
    MailError.UNAVAILABLE -> R.string.mail_error_unavailable
    MailError.INVALID_RESPONSE -> R.string.mail_error_response
    MailError.NOT_FOUND -> R.string.mail_error_missing
    MailError.LIMIT -> R.string.mail_error_limit
    MailError.SEND_UNCERTAIN -> R.string.mail_error_uncertain
}

private fun MailPreset.labelRes() = when (this) {
    MailPreset.QQ -> R.string.mail_preset_qq
    MailPreset.NETEASE_163 -> R.string.mail_preset_163
    MailPreset.OUTLOOK -> R.string.mail_preset_outlook
}

internal fun formatMailDate(whenMillis: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(whenMillis))
