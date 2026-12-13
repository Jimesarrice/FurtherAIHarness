package dev.aiharness.ui.mail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.feature.chat.ApprovalKind
import dev.aiharness.feature.chat.ApprovalPrompt
import dev.aiharness.feature.chat.BiometricApprovalEffect
import dev.aiharness.engine.mail.MailAccount
import dev.aiharness.engine.mail.MailAttachment
import dev.aiharness.engine.mail.MailError
import dev.aiharness.engine.mail.MailKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MailInboxScreen(
    settings: () -> Unit,
    read: (MailAccount, MailKey) -> Unit,
    compose: (MailAccount) -> Unit,
    route: MailRouteViewModel = hiltViewModel(),
) {
    val model = route.inbox
    val state by model.state.collectAsStateWithLifecycle()
    val account = state.account
    val scope = rememberCoroutineScope()
    var query by remember(state.account?.id) { mutableStateOf(state.query) }
    LaunchedEffect(model) { model.load() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(Tokens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
    ) {
        if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        state.error?.let { item { MailErrorText(it) } }
        state.syncResult?.let { item { MailSyncText(it) } }
        if (account == null) {
            item {
                if (!state.busy && state.error == null) Text(stringResource(R.string.mail_empty_accounts))
                TextButton(onClick = settings) { Text(stringResource(R.string.mail_accounts)) }
            }
        } else {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        MailPicker(account.alias, state.accounts, !state.busy, { it.alias }) { scope.launch { model.selectAccount(it.id) } }
                    }
                    TextButton(onClick = settings) { Text(stringResource(R.string.mail_accounts)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        MailPicker(folderLabel(account, state.folder), listOf(null) + state.folders, !state.busy, { folderLabel(account, it) }) {
                            scope.launch { model.selectFolder(it) }
                        }
                    }
                    TextButton(enabled = !state.busy, onClick = { scope.launch { model.discoverFolders() } }) {
                        Text(stringResource(R.string.mail_discover_folders))
                    }
                }
                MailField(query, { query = it.take(200) }, R.string.mail_search)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = !state.busy, onClick = { scope.launch { model.search(query) } }) {
                        Text(stringResource(R.string.mail_search))
                    }
                    TextButton(enabled = !state.busy, onClick = { scope.launch { model.sync() } }) {
                        Text(stringResource(if (state.folder == null) R.string.mail_sync_inbox else R.string.mail_sync_now))
                    }
                    TextButton(onClick = { compose(account) }) { Text(stringResource(R.string.mail_compose)) }
                }
            }
            if (!state.busy && state.messages.isEmpty() && state.error == null) item {
                Text(stringResource(if (state.query.isBlank()) R.string.mail_empty_inbox else R.string.mail_empty_search))
            }
            // Avoid placing any message body, including search matches, in a route or saved state.
            items(state.messages) { mail ->
                Column(Modifier.fillMaxWidth().clickable { read(account, mail.key) }.padding(vertical = 8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(mail.subject.ifBlank { stringResource(R.string.mail_no_subject) }, Modifier.weight(1f),
                            fontWeight = if (mail.isRead) FontWeight.Normal else FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!mail.isRead) Text(stringResource(R.string.mail_unread), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    Text(mail.from, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    if (mail.receivedAt > 0L) Text(formatMailDate(mail.receivedAt), style = MaterialTheme.typography.labelSmall)
                }
                HorizontalDivider()
            }
            if (state.hasMore) item {
                TextButton(enabled = !state.busy, onClick = { scope.launch { model.nextPage() } }) { Text(stringResource(R.string.mail_more)) }
            }
        }
    }
}

@Composable
private fun folderLabel(account: MailAccount, folder: String?) = when (folder) {
    null -> stringResource(R.string.mail_all_folders)
    account.inboxFolder -> stringResource(R.string.mail_inbox_folder)
    else -> folder
}

@Composable
internal fun MailReaderScreen(accountId: String, key: MailKey, reply: () -> Unit, route: MailRouteViewModel = hiltViewModel()) {
    val model = route.reader
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf<MailAttachment?>(null) }
    LaunchedEffect(accountId, key) { model.open(accountId, key) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Tokens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.error?.let { MailErrorText(it) }
        state.message?.let { mail ->
            Text(mail.subject.ifBlank { stringResource(R.string.mail_no_subject) }, style = MaterialTheme.typography.headlineSmall)
            Text(mail.sender, style = MaterialTheme.typography.titleSmall)
            if (mail.receivedAt > 0L) Text(formatMailDate(mail.receivedAt), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = reply) { Text(stringResource(R.string.mail_reply)) }
                if (!mail.isRead) TextButton(enabled = !state.busy, onClick = { scope.launch { model.markRead() } }) {
                    Text(stringResource(R.string.mail_mark_local_read))
                }
            }
            HorizontalDivider()
            // Render untrusted message content as inert text, never as HTML, links, or image requests.
            SelectionContainer { Text(mail.plainBody, style = MaterialTheme.typography.bodyLarge) }
            HorizontalDivider()
            Text(stringResource(R.string.mail_attachments), style = MaterialTheme.typography.titleSmall)
            val attachments = state.attachments
            if (attachments == null) TextButton(enabled = !state.busy, onClick = { scope.launch { model.attachments() } }) {
                Text(stringResource(R.string.mail_load_attachments))
            } else if (attachments.isEmpty()) Text(stringResource(R.string.mail_no_attachments))
            else attachments.forEach { attachment ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(attachment.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(enabled = !state.busy, onClick = { saving = attachment }) { Text(stringResource(R.string.mail_save_attachment)) }
                }
            }
            if (state.saved) Text(stringResource(R.string.mail_attachment_saved))
        }
    }
    saving?.let { attachment ->
        var path by remember(attachment.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { saving = null }, title = { Text(stringResource(R.string.mail_save_attachment)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(attachment.name)
                    MailField(path, { path = it.take(512) }, R.string.mail_attachment_path)
                    Text(stringResource(R.string.mail_attachment_hint))
                }
            },
            dismissButton = { TextButton(onClick = { saving = null }) { Text(stringResource(R.string.common_cancel)) } },
            confirmButton = { TextButton(enabled = path.isNotBlank(), onClick = {
                val destination = path.trim()
                saving = null
                scope.launch { model.save(attachment.id, destination) }
            }) { Text(stringResource(R.string.common_save)) } },
        )
    }
}

@Composable
internal fun MailDraftScreen(accountId: String, reply: MailKey?, route: MailRouteViewModel = hiltViewModel()) {
    val model = route.draft
    val state by model.state.collectAsStateWithLifecycle()
    var loadError by remember { mutableStateOf<MailError?>(null) }
    var loading by remember { mutableStateOf(true) }
    var selecting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(accountId, reply) {
        try { model.open(accountId, reply) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { loadError = e.mailError() }
        finally { loading = false }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Tokens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        val account = state.account
        if (!loading && account == null) MailErrorText(loadError ?: MailError.NOT_FOUND)
        if (account != null) {
            Text(account.alias)
            MailField(state.recipient, model::editTo, R.string.mail_draft_to, keyboard = KeyboardType.Email, readOnly = reply != null)
            MailField(state.subject, model::editSubject, R.string.mail_draft_subject, readOnly = reply != null)
            MailField(state.body, model::editBody, R.string.mail_draft_body, minLines = 5)
            state.replyQuote?.let {
                Text(stringResource(R.string.mail_draft_quote), style = MaterialTheme.typography.titleSmall)
                Text(it)
            }
            state.attachments.forEach { selected ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(selected.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { model.removeAttachment(selected.path) }) { Text(stringResource(R.string.mail_remove_attachment)) }
                }
            }
            TextButton(enabled = state.attachments.size < 5, onClick = { selecting = true }) {
                Text(stringResource(R.string.mail_choose_attachment))
            }
            val sendArguments = remember(state) { model.arguments(reply) }
            Button(
                enabled = sendArguments != null,
                onClick = { scope.launch { route.send.begin(reply != null, checkNotNull(sendArguments)) } },
            ) { Text(stringResource(R.string.mail_send)) }
            Text(stringResource(R.string.mail_draft_unavailable), style = MaterialTheme.typography.bodySmall)
        }
    }
    if (selecting) MailWorkspacePicker(model, dismiss = { selecting = false }, choose = { model.addAttachment(it); selecting = false })
    MailSendFlow(route.send)
}

/** Preview, two confirmations, strong biometrics, then one send. Cancelling at any stage sends nothing. */
@Composable
private fun MailSendFlow(model: MailSendModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val prompt = remember { ApprovalPrompt("mail-ui-send", "mail_send", "确认发送邮件", ApprovalKind.BIOMETRIC) }
    val cancel: () -> Unit = { scope.launch { model.cancel() } }
    when (val current = state) {
        MailSendState.Idle -> Unit
        MailSendState.Preparing -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.mail_send)) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
        is MailSendState.Preview -> {
            ConfirmationHapticEffect(current.round)
            AlertDialog(
                onDismissRequest = cancel,
                title = { Text(stringResource(R.string.mail_send_confirm_title, current.round, 2)) },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(current.summary) } },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.common_cancel)) } },
                confirmButton = { TextButton(onClick = model::confirm) { Text(stringResource(R.string.mail_send_confirm)) } },
            )
        }
        MailSendState.Authenticating -> {
            BiometricApprovalEffect(prompt) { verified -> scope.launch { model.biometricResult(verified) } }
            AlertDialog(
                onDismissRequest = cancel,
                title = { Text(stringResource(R.string.mail_send)) },
                text = { Text(stringResource(R.string.mail_send_authenticating)) },
                confirmButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.common_cancel)) } },
            )
        }
        is MailSendState.Done -> AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(R.string.mail_send)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(current.message)
                    if (current.uncertain) Text(stringResource(R.string.mail_error_uncertain), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.mail_send_close)) } },
        )
    }
}

@Composable
private fun MailWorkspacePicker(model: MailDraftModel, dismiss: () -> Unit, choose: (MailWorkspaceEntry) -> Unit) {
    var directory by remember { mutableStateOf(".") }
    var entries by remember { mutableStateOf<List<MailWorkspaceEntry>?>(null) }
    var error by remember { mutableStateOf<MailError?>(null) }
    LaunchedEffect(directory) {
        entries = null
        error = null
        try { entries = model.filesAt(directory) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.mailError() }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.mail_choose_attachment)) },
        text = {
            Column {
                if (directory != ".") {
                    Text(directory)
                    TextButton(onClick = { directory = directory.substringBeforeLast('/', ".") }) { Text(stringResource(R.string.common_back)) }
                }
                error?.let { MailErrorText(it) }
                val files = entries
                if (files == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (files?.isEmpty() == true) Text(stringResource(R.string.mail_empty_directory))
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(files.orEmpty(), key = { it.path }) { entry ->
                        TextButton(onClick = { if (entry.isDirectory) directory = entry.path else choose(entry) }) {
                            Text(if (entry.isDirectory) "${entry.name}/" else entry.name)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
