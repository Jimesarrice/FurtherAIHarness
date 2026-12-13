package dev.aiharness.feature.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import dev.aiharness.core.ui.components.AppCard as Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import dev.aiharness.core.ui.theme.GlowPalette
import dev.aiharness.core.ui.theme.LocalGlowPalette
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.feature.chat.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private suspend fun LazyListState.scrollToTranscriptEnd() {
    val lastIndex = layoutInfo.totalItemsCount - 1
    if (lastIndex < 0 || !canScrollForward) return
    scrollToItem(lastIndex)
    // A last reply taller than the viewport starts at the top after scrollToItem.
    if (canScrollForward) {
        layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }?.let { scrollBy(it.size.toFloat()) }
    }
}

internal fun draftAllowsSend(ready: Boolean, snapshotsEnabled: Boolean, text: String, snapshot: SessionDraft?): Boolean =
    ready && (!snapshotsEnabled || snapshot?.text == text)

/** The optional draft and dictation bindings are supplied by the app host. */
@Composable
fun ChatScreen(
    sessionId: String,
    initialPrompt: PendingChatPrompt? = null,
    onInitialPromptConsumed: () -> Unit = {},
    draftText: String = "",
    onDraftChanged: (String) -> Unit = {},
    onDraftSent: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: ChatViewModel = hiltViewModel<ChatRouteViewModel>().runtime,
    onForkCreated:(String)->Unit = {},
    draftSnapshot: SessionDraft? = null,
    draftReady: Boolean = true,
    onDraftSnapshotSent: ((SessionDraft) -> Unit)? = null,
    isDraftCurrent: ((SessionDraft) -> Boolean)? = null,
    dictation: ChatDictationBinding? = null,
    savingRecordingDraft: Boolean = false,
    onScanDocument: (((File) -> Unit) -> Unit)? = null,
    onDownloadModels: (() -> Unit)? = null,
    meetingActionHandoff: dev.aiharness.feature.workspace.MeetingScheduleCalendarHandoff? = null,
    aboveComposer: @Composable (() -> Unit)? = null,
    approvalHapticsEnabled: Boolean = true,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    androidx.compose.runtime.DisposableEffect(viewModel, meetingActionHandoff) {
        val detach = meetingActionHandoff?.let(viewModel::attachMeetingActionPage)
        onDispose { detach?.invoke() }
    }
    val scheduleReview by viewModel.scheduleReview.collectAsStateWithLifecycle()
    scheduleReview?.let { review ->
        androidx.compose.runtime.key(review) {
            dev.aiharness.feature.workspace.MeetingScheduleCandidateReview(
                review.snapshot, review.batch, review.index, review.readExact, review.handoff, review.finish,
            )
        }
    }

    val ttsViewModel: MessageTtsViewModel = hiltViewModel()
    val ttsState by ttsViewModel.state.collectAsStateWithLifecycle()
    val input = draftText
    var editingMessageIndex by remember(state.session?.id) { mutableStateOf<Int?>(null) }
    var editInput by remember(sessionId) { mutableStateOf("") }
    var editHadAttachment by remember(sessionId) { mutableStateOf(false) }
    val editFocusRequester = remember { FocusRequester() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attachError by remember(sessionId) { mutableStateOf<String?>(null) }
    val attachmentFailure = stringResource(R.string.s7_chat_attachment_error)
    val cameraFailure = stringResource(R.string.s7_chat_camera_error)
    fun attach(uri: Uri, temporary: File? = null) {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                viewModel.reserveAttachmentInput().use {
                    val attachment = copyAttachment(context, uri)
                    viewModel.setAttachment(attachment)
                    attachError = null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                attachError = attachmentFailure
            } finally { temporary?.delete() }
        }
    }
    val openDocument = rememberChatDocumentPicker { attach(it) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { attach(it) }
    }
    var pendingPhoto by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = pendingPhoto?.let(::File)
        pendingPhoto = null
        if (file != null) {
            if (ok && file.length() > 0L) {
                attach(FileProvider.getUriForFile(context, "${context.packageName}.files", file), file)
            } else {
                file.delete()
                if (ok) attachError = cameraFailure
            }
        }
    }
    var modelDialog by remember(sessionId) { mutableStateOf(false) }
    var levelDialog by remember(sessionId) { mutableStateOf(false) }
    var assistantDialog by remember(sessionId) { mutableStateOf(false) }
    var summaryDialog by remember(sessionId) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var autoFollow by remember(sessionId) { mutableStateOf(true) }

    val editingIndex = editingMessageIndex
    val visibleMessages = editingIndex
        ?.let { state.messages.take((it + 1).coerceAtMost(state.messages.size)) }
        ?: state.messages
    val historyRows = remember(visibleMessages, state.historyChanges) {
        visibleHistoryRows(historyTimeline(visibleMessages, state.historyChanges))
    }
    val lastAssistantIndex = state.messages.indexOfLast { it.role == Role.ASSISTANT }
    val liveParts = remember(state.transcript.parts) { visibleLiveParts(state.transcript.parts) }
    val live = editingIndex == null && (state.running || liveParts.isNotEmpty())
    val backToBottomLabel = stringResource(R.string.chat_scroll_to_bottom)
    val followScroll = remember(listState, sessionId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && listState.canScrollBackward) {
                    autoFollow = false
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y + available.y < 0f && !listState.canScrollForward) {
                    autoFollow = true
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (consumed.y < 0f && !listState.canScrollForward) autoFollow = true
                return Velocity.Zero
            }
        }
    }
    val followContent = remember(liveParts) { chatFollowContent(liveParts) }
    LaunchedEffect(historyRows.size, followContent, state.running, editingMessageIndex, sessionId) {
        if (editingMessageIndex != null) return@LaunchedEffect
        withFrameNanos { }
        // The IME and composer can resize the viewport without adding a message.
        snapshotFlow { with(listState.layoutInfo) { viewportSize.height to totalItemsCount } }.collect {
            if (autoFollow && !listState.isScrollInProgress) listState.scrollToTranscriptEnd()
        }
    }
    LaunchedEffect(editingMessageIndex) {
        val index = editingMessageIndex ?: return@LaunchedEffect
        runCatching { editFocusRequester.requestFocus() }
        withFrameNanos { }
        val rowIndex = historyRows.indexOfFirst { it is HistoryTimelineRow.Message && it.messageIndex == index }
        if (rowIndex >= 0) listState.scrollToItem(rowIndex)
        // 键盘展开会再次改变列表高度，等 IME inset 稳定后再校正一次。
        delay(350)
        if (rowIndex >= 0) listState.scrollToItem(rowIndex)
    }
    LaunchedEffect(ttsState.error) {
        if (ttsState.error != null) {
            delay(5_000)
            ttsViewModel.clearError()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { ttsViewModel.stop() }
    DisposableEffect(sessionId) {
        onDispose { ttsViewModel.stop() }
    }
    val snapshotsEnabled = draftSnapshot != null || onDraftSnapshotSent != null || isDraftCurrent != null
    val matchingDraft = draftSnapshot?.takeIf { it.text == input }
    val composerReady = draftAllowsSend(draftReady, snapshotsEnabled, input, draftSnapshot)
    fun exactDraftAtSend(): Boolean = composerReady && (!snapshotsEnabled ||
        matchingDraft != null && isDraftCurrent?.invoke(matchingDraft) != false)
    val initialDraftPending = initialPrompt?.let { it.sessionId == sessionId && it.draft == matchingDraft } == true
    val selectedModel = state.models.firstOrNull { it.modelEntityId == state.selectedModelEntityId }
    val canSend = composerReady && !initialDraftPending && state.historyLoaded && state.session?.id == sessionId &&
        selectedModel != null &&
        (input.isNotBlank() || state.attachment != null)
    fun submitComposer(text: String, sent: SessionDraft?) {
        autoFollow = true
        ttsViewModel.stop()
        viewModel.send(text, localSources = sent?.localSources.orEmpty(), onPersisted = {
            if (sent != null && onDraftSnapshotSent != null) onDraftSnapshotSent(sent) else onDraftSent(text)
        })
    }
    val sendMessage: () -> Unit = {
        if (canSend && exactDraftAtSend()) submitComposer(input, matchingDraft)
    }
    val canSendEdit = (editInput.isNotBlank() || editHadAttachment) && selectedModel != null && !state.running
    val sendEdit: () -> Unit = {
        val index = editingMessageIndex
        if (index != null && canSendEdit) {
            ttsViewModel.stop()
            viewModel.editMessage(index, editInput)
            editingMessageIndex = null
            editInput = ""
            editHadAttachment = false
            autoFollow = true
        }
    }
    val discardEdit: () -> Unit = {
        editingMessageIndex = null
        editInput = ""
        editHadAttachment = false
        autoFollow = true
    }

    LaunchedEffect(
        initialPrompt,
        state.session?.id,
        state.historyLoaded,
        selectedModel?.modelEntityId,
        state.messages.isEmpty(),
        state.running,
        state.attachment,
        composerReady,
        matchingDraft,
    ) {
        val prompt = initialPrompt?.takeIf { it.sessionId == sessionId } ?: return@LaunchedEffect
        if (!exactDraftAtSend() || !state.historyLoaded || state.session?.id != sessionId) return@LaunchedEffect
        if (!prompt.autoSend || matchingDraft != prompt.draft || state.messages.isNotEmpty() || state.attachment != null) {
            // Never send against an edited draft. Keep its attachment for explicit use.
            if (prompt.attachment != null && state.attachment != null) return@LaunchedEffect
            prompt.attachment?.let(viewModel::setAttachment)
            onInitialPromptConsumed()
            return@LaunchedEffect
        }
        if (selectedModel == null || state.running) return@LaunchedEffect
        if (viewModel.sendInitialPrompt(prompt) {
            if (onDraftSnapshotSent != null) onDraftSnapshotSent(prompt.draft) else onDraftSent(prompt.draft.text)
        }) {
            autoFollow = true
            onInitialPromptConsumed()
        }
    }

    // edge-to-edge 下 Scaffold 不会自动把内容抬到输入法之上；imePadding 是输入区的必需项。
    Column(modifier = modifier.fillMaxSize().background(chatColors().paper).imePadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            val palette = LocalGlowPalette.current
            ChatControlChip(
                text = selectedModel?.let { modelChipLabel(it) } ?: stringResource(R.string.chat_select_model),
                dotColor = chatModelDotColor(isLocalModel(selectedModel), palette),
                tag = "chat-chip-model",
                enabled = !state.running && !state.branching,
                onClick = { modelDialog = true },
            )
            ChatControlChip(
                text = stringResource(R.string.chat_thinking_level, thinkingLevelLabel(state.thinkingLevel)),
                onClick = { levelDialog = true },
            )
            state.assistantName?.let {
                ChatControlChip(
                    text = stringResource(R.string.chat_assistant_name, it),
                    onClick = { assistantDialog = true },
                )
            }
            if (state.contextCompacted) {
                ChatControlChip(
                    text = stringResource(R.string.chat_context_compacted),
                    onClick = { summaryDialog = true },
                )
            }
        }

        if (state.unavailableModelReason != null || state.models.isEmpty()) {
            Column(Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm)) {
                Text(
                    text = state.unavailableModelReason ?: stringResource(R.string.chat_no_model_hint),
                    color = MaterialTheme.colorScheme.error,
                )
                if (state.models.isEmpty() && onDownloadModels != null) {
                    TextButton(onClick = onDownloadModels) {
                        Text(stringResource(dev.aiharness.core.ui.R.string.s7_model_downloads))
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().nestedScroll(followScroll).testTag("chat-transcript"),
                state = listState,
                contentPadding = PaddingValues(start = Tokens.spaceLg, top = Tokens.spaceLg, end = Tokens.spaceLg),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.Top),
            ) {
                if (state.messages.isEmpty() && !live) {
                    item {
                        Text(
                            text = stringResource(R.string.chat_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(historyRows.size, key = { "history-$sessionId-$it" }) { rowIndex ->
                    when (val row = historyRows[rowIndex]) {
                        is HistoryTimelineRow.Tools -> TimelineToolGroup(row.cards, onInteraction = { autoFollow = false })
                        is HistoryTimelineRow.Message -> {
                            val index = row.messageIndex
                            val message = row.message
                            val documents = state.documentAttachments[index].orEmpty()
                            MessageBubble(
                                message = message,
                                documentPaths = documents,
                                showActions = row.showActions,
                                actionsContent = state.messages[index].content,
                                shownImagePaths = messageImagePaths(state.messages[index]),
                                onFork = { viewModel.forkReply(index, onForkCreated) },
                                canFork = !state.branching && editingMessageIndex == null,
                                canEdit = index in state.editableMessageIndices && !state.running && editingMessageIndex == null,
                                onEdit = {
                                    ttsViewModel.stop()
                                    editingMessageIndex = index
                                    editInput = message.content
                                    editHadAttachment = message.imagePaths.isNotEmpty() || message.media.isNotEmpty() || documents.isNotEmpty()
                                    autoFollow = false
                                },
                                ttsLoading = ttsState.loadingMessageIndex == index,
                                ttsPlaying = ttsState.playingMessageIndex == index,
                                onSpeak = { ttsViewModel.speak(index, state.messages[index].content) },
                                canRegenerate = index == lastAssistantIndex && !state.running && selectedModel != null &&
                                    editingMessageIndex == null,
                                onRegenerate = {
                                    ttsViewModel.stop()
                                    autoFollow = true
                                    viewModel.regenerateLast()
                                },
                                onDisclosure = { autoFollow = false },
                            )
                        }
                    }
                }
                if (live) {
                    if (state.running && liveParts.isEmpty()) item(key = "waiting") { ChatWaiting() }
                    val liveReasoningIndex = activeChatReasoningIndex(state.running, liveParts)
                    items(liveParts, key = { "live-$sessionId-${state.runCount}-${it.index}" }) { (partIndex, part) ->
                        LiveTimelinePart(
                            part = part,
                            activeReasoning = partIndex == liveReasoningIndex,
                            approval = state.approval,
                            onDisclosure = { autoFollow = false },
                        ) { text ->
                            val stageKey = -partIndex - 1
                            MessageActions(
                                text, ttsState.loadingMessageIndex == stageKey, ttsState.playingMessageIndex == stageKey,
                                { ttsViewModel.speak(stageKey, text) }, false, {},
                                onFork = { viewModel.forkLiveReply(partIndex, onForkCreated) }, canFork = !state.branching,
                            )
                        }
                    }
                }
            }
            // Keep the last reply's action buttons reachable beneath the overlay.
            Row(
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = Tokens.spaceLg, bottom = Tokens.minTouchTarget),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (editingMessageIndex == null && !autoFollow && listState.canScrollForward) {
                    SmallFloatingActionButton(
                        onClick = {
                            autoFollow = true
                            scope.launch { listState.scrollToTranscriptEnd() }
                        },
                        modifier = Modifier.semantics { contentDescription = backToBottomLabel },
                    ) {
                        Text("↓", style = MaterialTheme.typography.titleMedium)
                    }
                }
                aboveComposer?.invoke()
            }
        }

        if(state.pendingInputs.isNotEmpty())Column(Modifier.fillMaxWidth().heightIn(max=210.dp).verticalScroll(rememberScrollState()).padding(horizontal=Tokens.spaceLg)){
            Text(if(state.queuePaused)"待发送 · 已暂停" else "待发送 · ${state.pendingInputs.size}条",style=MaterialTheme.typography.labelLarge)
            state.pendingInputs.forEach{pending->
                val nextTurn = isLocalModel(selectedModel) && pending.hasAttachments
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                    Column(Modifier.weight(1f)){
                        Text(pending.text.ifBlank{"图片消息"},maxLines=3,style=MaterialTheme.typography.bodySmall)
                        if(pending.imagePaths.isNotEmpty())Text("${pending.imagePaths.size}张图片",style=MaterialTheme.typography.labelSmall)
                        DocumentAttachmentNames(pending.attachmentPaths)
                        if(pending.nextStep)Text(if (nextTurn) "下一轮发送" else "下一个模型步骤接入",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = { viewModel.steerPending(pending.id) },
                        enabled = state.unavailableModelReason == null,
                    ) { Text(if (!state.running) "发送" else if (nextTurn) "下一轮发送" else "立即插话") }
                    TextButton(onClick={viewModel.withdrawPending(pending.id)}){Text("撤回")}
                }
            }
        }
        state.taskBudget?.takeIf{it.exhausted().isNotEmpty()}?.let{budget ->
            val kinds = budget.exhausted().joinToString("、") { limit -> when(limit) {
                dev.aiharness.core.session.TaskLimit.TOOLS -> "工具轮次"
                dev.aiharness.core.session.TaskLimit.SEARCH -> "搜索"
                dev.aiharness.core.session.TaskLimit.READ -> "网页读取"
                dev.aiharness.core.session.TaskLimit.CONTENT -> "资料注入"
            } }
            Text("$kinds 已达限额，可发送「增加限额，继续」或指定数量。",
                modifier=Modifier.padding(horizontal=Tokens.spaceLg,vertical=Tokens.spaceXs),
                style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
        }
        UsageRow(state)
        ErrorBanner(state, viewModel)
        TtsErrorBanner(ttsState.error, ttsViewModel::clearError)

        if (editingMessageIndex == null) {
            state.taskList?.let { display ->
                ChatTaskListCard(display, active = state.liveTaskListTurn == display.snapshot.turnId && state.running)
            }
            state.attachment?.let { attachment ->
                if (attachment.isImage) {
                    ChatAttachmentImage(
                        alt = attachment.name,
                        path = attachment.path,
                        modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
                    )
                }
                ChatAttachmentRow(attachment, viewModel::clearAttachment,
                    modifier = Modifier.padding(horizontal = Tokens.spaceLg))
            }
            attachError?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = Tokens.spaceLg),
                )
            }

            ChatComposerSurface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg)
                    .padding(bottom = Tokens.spaceSm).testTag("chat-composer"),
                radius = 26.dp,
                elevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier.padding(
                        start = Tokens.spaceLg,
                        end = Tokens.spaceSm,
                        top = 2.dp,
                        bottom = Tokens.spaceSm,
                    ),
                ) {
                    // Press-and-hold voice input: the result lands in the text field, the user sends it.
                    val voice = dictation?.let { rememberChatVoiceInput(sessionId, it) }
                    if (voice != null) {
                        val latestInput by rememberUpdatedState(input)
                        ChatVoiceResults(voice) { spoken -> onDraftChanged(appendVoiceText(latestInput, spoken)) }
                        ChatVoicePanel(voice, onModelDownload = dictation?.onModelDownload)
                    }
                    TextField(
                        value = input,
                        onValueChange = onDraftChanged,
                        readOnly = savingRecordingDraft,
                        placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 1,
                        maxLines = 8,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                        textStyle = chatBodyStyle.copy(color = chatColors().text),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                            cursorColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChatAttachmentMenu(
                            enabled = pendingPhoto == null,
                            onFile = openDocument,
                            onImage = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                            onPhoto = {
                                var file: File? = null
                                try {
                                    val directory = File(context.cacheDir, "outgoing").apply { mkdirs() }
                                    file = File.createTempFile("chat-photo-", ".jpg", directory)
                                    pendingPhoto = file.absolutePath
                                    camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", file))
                                } catch (_: Exception) {
                                    file?.delete()
                                    pendingPhoto = null
                                    attachError = cameraFailure
                                }
                            },
                            onScan = onScanDocument?.let { scan ->
                                { scan { file ->
                                    try {
                                        attach(FileProvider.getUriForFile(context, "${context.packageName}.files", file))
                                    } catch (_: IllegalArgumentException) {
                                        attachError = attachmentFailure
                                    }
                                } }
                            },
                        )
                        Spacer(Modifier.weight(1f))
                        if (voice != null && dictation != null) {
                            ChatVoiceButton(voice, enabled = state.historyLoaded && !savingRecordingDraft,
                                isCurrentPage = dictation.isCurrentPage, modifier = Modifier.padding(end = Tokens.spaceSm))
                        }
                        if (state.running) {
                            Surface(
                                onClick = viewModel::stop,
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.chat_stop),
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }
                        ChatSendButton(enabled = canSend && state.models.isNotEmpty(), onClick = sendMessage) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.Send, stringResource(R.string.chat_send), Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        } else {
            EditComposer(
                value = editInput,
                onValueChange = { editInput = it },
                canSend = canSendEdit,
                onSend = sendEdit,
                onDiscard = discardEdit,
                focusRequester = editFocusRequester,
            )
        }
    }

    LaunchedEffect(state.running, state.branching) {
        if (state.running || state.branching) modelDialog = false
    }
    if (modelDialog && !state.running && !state.branching) {
        ModelSelectionSheet(
            models = state.models,
            selectedModelEntityId = state.selectedModelEntityId,
            onSelect = { viewModel.setModel(it); modelDialog = false },
            onDismiss = { modelDialog = false },
            onDownloadModels = onDownloadModels?.let { open -> { modelDialog = false; open() } },
        )
    }
    if (levelDialog) {
        ThinkingLevelSelectionSheet(
            currentLevel = state.thinkingLevel,
            onSelect = { level ->
                viewModel.setThinkingLevel(level)
                levelDialog = false
            },
            onDismiss = { levelDialog = false },
        )
    }
    if (assistantDialog) {
        AssistantSelectionSheet(
            assistants = state.assistants,
            selectedAssistantId = state.selectedAssistantId,
            onSelect = { id ->
                viewModel.setAssistant(id)
                assistantDialog = false
            },
            onDismiss = { assistantDialog = false },
        )
    }
    if (summaryDialog) {
        state.lastCompactionSummary?.let { summary ->
            AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
                onDismissRequest = { summaryDialog = false },
                title = { Text(stringResource(R.string.chat_compaction_title)) },
                text = {
                    Text(
                        text = summary,
                        modifier = Modifier.heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { summaryDialog = false }) {
                        Text(stringResource(R.string.chat_dismiss))
                    }
                },
            )
        }
    }

    state.approval?.let { prompt ->
        if (prompt.kind == ApprovalKind.BIOMETRIC) {
            BiometricApprovalEffect(prompt) { verified -> viewModel.completeBiometric(prompt, verified) }
        } else {
            if (approvalHapticsEnabled) dev.aiharness.core.ui.components.ConfirmationHapticEffect(prompt)
            ToolApprovalCard(
                prompt = prompt,
                onAllow = { viewModel.approve(prompt, true) },
                onDeny  = { viewModel.approve(prompt, false) },
            )
        }
    }

    // 保留参数语义：sessionId 与 Hilt VM 的 SavedStateHandle 一致；仅用于空态提示。
    if (state.session == null && sessionId.isNotBlank() && state.error == ChatError.NO_SESSION) {
        Text(
            text = stringResource(R.string.chat_error_no_session),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(Tokens.spaceLg),
        )
    }
}

@Composable
private fun EditComposer(
    value: String,
    onValueChange: (String) -> Unit,
    canSend: Boolean,
    onSend: () -> Unit,
    onDiscard: () -> Unit,
    focusRequester: FocusRequester,
) {
    ChatComposerSurface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg).padding(bottom = Tokens.spaceSm),
        radius = 26.dp,
        elevation = 8.dp,
        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
    ) {
        Column(
            modifier = Modifier.padding(
                start = Tokens.spaceLg,
                end = Tokens.spaceSm,
                top = Tokens.spaceXs,
                bottom = Tokens.spaceSm,
            ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = Tokens.spaceXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.chat_edit_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDiscard) {
                    Text(stringResource(R.string.chat_edit_discard))
                }
            }
            TextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                minLines = 1,
                maxLines = 8,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                textStyle = chatBodyStyle.copy(color = chatColors().text),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    cursorColor = MaterialTheme.colorScheme.primary,
                ),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                ChatSendButton(enabled = canSend, onClick = onSend) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(AppIcons.Send, stringResource(R.string.chat_send), Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TtsErrorBanner(error: MessageTtsError?, onDismiss: () -> Unit) {
    if (error == null) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(
                when (error) {
                    MessageTtsError.UNAVAILABLE -> R.string.chat_tts_unavailable
                    MessageTtsError.EMPTY -> R.string.chat_tts_empty
                    MessageTtsError.FAILED -> R.string.chat_tts_failed
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.chat_dismiss))
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    canEdit: Boolean,
    onEdit: () -> Unit,
    ttsLoading: Boolean,
    ttsPlaying: Boolean,
    onSpeak: () -> Unit,
    canRegenerate: Boolean,
    onRegenerate: () -> Unit,
    showActions: Boolean = true,
    actionsContent: String = message.content,
    onFork: (() -> Unit)? = null,
    canFork: Boolean = true,
    onDisclosure: () -> Unit = {},
    shownImagePaths: Set<String> = messageImagePaths(message),
    documentPaths: List<String> = emptyList(),
) {
    val isUser = message.role == Role.USER
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        when (message.role) {
            Role.USER -> BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
                Surface(
                    modifier = Modifier.widthIn(max = minOf(480.dp, maxWidth * 0.88f))
                        .then(if (canEdit) Modifier.clickable(onClick = onEdit) else Modifier),
                    shape = RoundedCornerShape(20.dp),
                    color = chatColors().user,
                    contentColor = chatColors().text,
                ) {
                    ChatMessageBody(message, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), onDisclosure,
                        shownImagePaths, documentPaths)
                }
            }
            Role.TOOL -> TimelineToolGroup(
                listOf(ToolCardUi(message.toolCallId.orEmpty(), "", "", message.content, message.toolResultIsError,
                    parseCitations(message.content), media = message.media, localSources = message.localSources)),
                onInteraction = onDisclosure,
            )
            else -> ChatMessageBody(message, Modifier.widthIn(max = 640.dp), onDisclosure, shownImagePaths)
        }
        if (showActions && message.role == Role.ASSISTANT && actionsContent.isNotBlank()) {
            MessageActions(
                content = actionsContent,
                ttsLoading = ttsLoading,
                ttsPlaying = ttsPlaying,
                onSpeak = onSpeak,
                canRegenerate = canRegenerate,
                onRegenerate = onRegenerate,
                onFork = onFork,
                canFork = canFork,
            )
        }
    }
}

@Composable
private fun ChatMessageBody(
    message: ChatMessage, modifier: Modifier, onDisclosure: () -> Unit, shownImagePaths: Set<String>,
    documentPaths: List<String> = emptyList(),
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DocumentAttachmentNames(documentPaths)
        message.imagePaths.filterNot { path -> message.media.any { it.path == path } }.forEach { path ->
            androidx.compose.runtime.key(path) {
                ChatImage(stringResource(R.string.chat_image), chatLocalPath(path)?.let { ChatImageSource.Local(it) })
            }
        }
        message.media.distinctBy { it.path }.forEach { media ->
            androidx.compose.runtime.key(media.path) { ChatMediaPreview(media) }
        }
        LocalSourceLabel(message.localSources)
        if (message.role == Role.ASSISTANT && message.reasoning.isNotBlank()) {
            androidx.compose.runtime.key(message.reasoning) {
                ChatReasoning(message.reasoning, onInteraction = onDisclosure)
            }
        }
        if (message.content.isNotBlank()) ChatReplyText(message.content, shownImagePaths)
    }
}

@Composable
private fun DocumentAttachmentNames(paths: List<String>) {
    paths.forEach { path ->
        Text(attachmentDisplayName(path), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary, maxLines = 2)
    }
}

@Composable
private fun MessageActions(
    content: String,
    ttsLoading: Boolean,
    ttsPlaying: Boolean,
    onSpeak: () -> Unit,
    canRegenerate: Boolean,
    onRegenerate: () -> Unit,
    onFork: (() -> Unit)? = null,
    canFork: Boolean = true,
) {
    val context = LocalContext.current
    val copiedText = stringResource(R.string.chat_copied)
    val stopReadingText = stringResource(R.string.chat_stop_reading)
    val shareTitle = stringResource(R.string.chat_share)
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, start = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MessageAction(
            icon = AppIcons.Copy,
            contentDescription = stringResource(R.string.chat_copy),
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("message", content))
                Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
            },
        )
        if (ttsLoading) {
            IconButton(onClick = onSpeak, modifier = Modifier.size(40.dp).semantics {
                contentDescription = stopReadingText
            }) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        } else {
            MessageAction(
                icon = AppIcons.VolumeUp,
                contentDescription = stringResource(
                    if (ttsPlaying) R.string.chat_stop_reading else R.string.chat_read_aloud
                ),
                tint = if (ttsPlaying) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = onSpeak,
            )
        }
        MessageAction(
            icon = AppIcons.Share,
            contentDescription = stringResource(R.string.chat_share),
            onClick = {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, content)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(send, shareTitle))
                }
            },
        )
        if (onFork != null) MessageAction(AppIcons.Branch,"从此回复创建分支",onFork,enabled=canFork)
        Spacer(Modifier.weight(1f))
        if (canRegenerate) {
            MessageAction(
                icon = AppIcons.Refresh,
                contentDescription = stringResource(R.string.chat_regenerate),
                onClick = onRegenerate,
            )
        }
    }
}

@Composable
private fun MessageAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(40.dp), enabled=enabled) {
        Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(19.dp), tint = tint)
    }
}

/** No network or filesystem operations; exercises the same live/history renderers as chat. */
@Composable
fun ToolTimelinePreview(){
    fun text(value:String)=dev.aiharness.agent.AgentEvent.ModelChunk(dev.aiharness.core.engine.StreamChunk.TextDelta(0,value))
    fun call(id:String,name:String)=dev.aiharness.agent.AgentEvent.ModelChunk(dev.aiharness.core.engine.StreamChunk.BlockEnd(1,dev.aiharness.core.engine.ContentBlock.ToolCall(id,name,"{}")))
    fun result(id:String,name:String)=dev.aiharness.agent.AgentEvent.ToolExecuted(dev.aiharness.core.engine.ToolCallRef(id,name,"{}"),dev.aiharness.agent.ToolResult("模拟结果：正常；未访问文件或网络"))
    fun initial()=LiveTranscript().reduce(dev.aiharness.agent.AgentEvent.AttemptStarted).reduce(text("先检查两个文件。")).reduce(call("demo-a","file_stat")).reduce(call("demo-b","file_stat")).reduce(dev.aiharness.agent.AgentEvent.StepCommitted)
    var transcript by remember{mutableStateOf(initial())};var stage by remember{mutableIntStateOf(0)}
    var history by remember{mutableStateOf(false)}
    Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(Tokens.spaceSm)){
        Text("演示数据 · 不调用模型、不访问文件、不联网",style=MaterialTheme.typography.labelSmall)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(Tokens.spaceSm)){
        if(history){
            val messages=listOf(
                ChatMessage(Role.ASSISTANT,"先检查两个文件。",toolCalls=listOf(dev.aiharness.core.engine.ToolCallRef("demo-a","file_stat","{}"),dev.aiharness.core.engine.ToolCallRef("demo-b","file_stat","{}"))),
                ChatMessage(Role.TOOL,"模拟结果：正常",toolCallId="demo-a"),ChatMessage(Role.TOOL,"模拟结果：正常",toolCallId="demo-b"),
                ChatMessage(Role.ASSISTANT,"文件检查完成，继续检查目录。",reasoning="核对刚才的文件结果。",toolCalls=listOf(dev.aiharness.core.engine.ToolCallRef("demo-c","file_list","{}"))),
                ChatMessage(Role.TOOL,"模拟结果：正常",toolCallId="demo-c"),ChatMessage(Role.ASSISTANT,"最终结论：三项检查完成。"))
            visibleHistoryRows(historyTimeline(messages)).forEach{row->when(row){
                is HistoryTimelineRow.Tools->TimelineToolGroup(row.cards)
                is HistoryTimelineRow.Message->MessageBubble(row.message,false,{},false,false,{},false,{})
            }}
        }else {
            val parts = visibleLiveParts(transcript.parts)
            val active = activeChatReasoningIndex(stage < 2, parts)
            parts.forEach { (index, part) ->
                androidx.compose.runtime.key(index) { LiveTimelinePart(part, activeReasoning = index == active) }
            }
        }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(Tokens.spaceSm)){
            TextButton(onClick={
                if(stage==0){
                    transcript=transcript.reduce(result("demo-a","file_stat")).reduce(result("demo-b","file_stat")).reduce(dev.aiharness.agent.AgentEvent.AttemptStarted)
                        .reduce(dev.aiharness.agent.AgentEvent.ModelChunk(dev.aiharness.core.engine.StreamChunk.ReasoningDelta(0,"核对刚才的文件结果。")))
                        .reduce(text("文件检查完成，继续检查目录。")).reduce(call("demo-c","file_list")).reduce(dev.aiharness.agent.AgentEvent.StepCommitted);stage=1
                }else if(stage==1){
                    transcript=transcript.reduce(result("demo-c","file_list")).reduce(dev.aiharness.agent.AgentEvent.AttemptStarted).reduce(text("最终结论：三项检查完成。")).reduce(dev.aiharness.agent.AgentEvent.StepCommitted);stage=2
                }else {transcript=initial();stage=0;history=false}
            }){Text(when(stage){0->"输出中间结论";1->"输出最终结论";else->"重新演示"})}
            if(stage==2)TextButton(onClick={history=!history}){Text(if(history)"查看流式顺序" else "查看历史回放")}
        }
    }
}

@Composable
internal fun LiveTimelinePart(
    part: TimelinePart,
    activeReasoning: Boolean = false,
    approval: ApprovalPrompt? = null,
    onDisclosure: () -> Unit = {},
    actions: @Composable (String) -> Unit = {},
) {
    when (part) {
        is TimelinePart.Text -> if (part.reasoning) {
            ChatReasoning(part.text, activeReasoning, onDisclosure)
        } else {
            Column(Modifier.widthIn(max = 640.dp)) {
                LocalSourceLabel(part.localSources)
                ChatReplyText(part.text)
            }
        }
        is TimelinePart.User -> MessageBubble(part.message, false, {}, false, false, {}, false, {})
        is TimelinePart.Tools -> TimelineToolGroup(part.cards, approval, onDisclosure)
        is TimelinePart.StageEnd -> actions(part.text)
    }
}

@Composable
private fun ChatWaiting() {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!dev.aiharness.core.ui.theme.LocalReducedMotion.current) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Text(stringResource(R.string.chat_waiting), style = MaterialTheme.typography.bodySmall, color = chatColors().secondary)
    }
}

@Composable
internal fun TimelineToolGroup(
    allCards: List<ToolCardUi>,
    approval: ApprovalPrompt? = null,
    onInteraction: () -> Unit = {},
) {
    val cards = visibleTimelineTools(allCards)
    if (cards.isEmpty()) return
    var expanded by rememberSaveable(cards.first().callId) { mutableStateOf(false) }
    val multiple = cards.size > 1
    val colors = chatColors()
    val accent = if (multiple) colors.toolGroup else colors.singleTool
    val background = if (multiple) colors.toolGroupSurface else colors.singleToolSurface
    val title = if (multiple) stringResource(R.string.chat_refine_tools, cards.size)
        else cards.single().name.ifBlank { stringResource(R.string.chat_tool_result) }
    val state = chatToolStatus(cards, approval?.callId)
    val toggleLabel = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_details)
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(color = background, shape = shape, border = BorderStroke(1.dp, accent.copy(alpha = 0.20f))) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = toggleLabel) {
                            onInteraction()
                            expanded = !expanded
                        }.padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolTimelineIcon(multiple, accent, background)
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.labelLarge, color = accent)
                        ToolStatusLine(state, accent)
                        LocalSourceLabel(cards.flatMapTo(linkedSetOf()) { it.localSources })
                    }
                    Icon(if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown, toggleLabel, Modifier.size(18.dp), tint = accent)
                }
                ChatDisclosure(expanded) {
                    Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (multiple) cards.forEach { card ->
                            androidx.compose.runtime.key(card.callId) { LiveToolCard(card, approval, accent, onInteraction) }
                        } else ToolDetails(cards.single())
                    }
                }
            }
        }
        val shownMedia = mutableSetOf<String>()
        cards.forEach { card ->
            card.media.filter { shownMedia.add(it.path) }.forEach { media ->
                androidx.compose.runtime.key(media.path) { ChatMediaPreview(media) }
            }
            if (card.changes.segments.isNotEmpty()) {
                androidx.compose.runtime.key(card.callId) { OfficeChangeCard(card, onInteraction) }
            }
        }
    }
}

@Composable
private fun OfficeChangeCard(card: ToolCardUi, onInteraction: () -> Unit) {
    var expanded by remember(card.callId) { mutableStateOf(false) }
    val changes = card.changes
    val colors = MaterialTheme.colorScheme
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = Tokens.spaceMd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("改动对比 · ${changes.total} 处", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            ToolExpandButton(expanded) { onInteraction(); expanded = !expanded }
        }
        if (expanded) {
            Column(
                Modifier.padding(start = Tokens.spaceMd, end = Tokens.spaceMd, bottom = Tokens.spaceMd),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                if (changes.total > changes.segments.size) {
                    Text("仅显示前 ${changes.segments.size} 处", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                for (segment in changes.segments) {
                    Text(segment.label, style = MaterialTheme.typography.labelMedium)
                    Text("修改前：${segment.before.ifEmpty { "（空）" }}", style = MaterialTheme.typography.bodySmall, color = colors.error)
                    Text("修改后：${segment.after.ifEmpty { "（空）" }}", style = MaterialTheme.typography.bodySmall, color = colors.primary)
                }
            }
        }
    }
}

@Composable
private fun ToolExpandButton(expanded:Boolean,onClick:()->Unit) {
    MessageAction(if(expanded)AppIcons.ChevronUp else AppIcons.ChevronDown,
        stringResource(if(expanded)R.string.chat_collapse else R.string.chat_details),onClick)
}

@Composable
private fun LocalSourceLabel(sources: Set<dev.aiharness.core.engine.LocalContentSource>) {
    if (sources.isNotEmpty()) Text(
        text = "本地 · ${sources.sortedBy { it.ordinal }.joinToString { it.label }}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LiveToolCard(card: ToolCardUi, approval: ApprovalPrompt?, accent: Color, onInteraction: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val detailsLabel = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_details)
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = detailsLabel) {
                    onInteraction()
                    expanded = !expanded
                }.padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(card.name.ifBlank { stringResource(R.string.chat_tool_result) }, style = MaterialTheme.typography.labelLarge,
                    color = chatColors().text)
                ToolStatusLine(chatToolStatus(listOf(card), approval?.callId), accent)
                LocalSourceLabel(card.localSources)
            }
            Icon(if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown, detailsLabel, Modifier.size(18.dp), tint = accent)
        }
        ChatDisclosure(expanded) { ToolDetails(card) }
    }
}

@Composable
private fun ToolDetails(card: ToolCardUi) {
    val uriHandler = LocalUriHandler.current
    val colors = chatColors()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (card.argumentsJson.isNotBlank()) {
            Text(stringResource(R.string.chat_tool_arguments), style = MaterialTheme.typography.labelSmall, color = colors.secondary)
            Text(card.argumentsJson.take(4_000), style = MaterialTheme.typography.bodySmall, color = colors.text)
        }
        card.result?.let { result ->
            Text(stringResource(R.string.chat_tool_output), style = MaterialTheme.typography.labelSmall, color = colors.secondary)
            MarkdownText(
                text = result.take(20_000),
                style = MaterialTheme.typography.bodySmall,
                color = if (card.isError) MaterialTheme.colorScheme.error else colors.text,
                shownImagePaths = remember(card.media) { card.media.filter { it.mimeType.startsWith("image/") }.mapTo(linkedSetOf()) { it.path } },
            )
        }
        if (card.citations.isNotEmpty()) {
            Text(stringResource(R.string.chat_citations), style = MaterialTheme.typography.labelSmall, color = colors.secondary)
            card.citations.forEach { citation ->
                TextButton(onClick = { runCatching { uriHandler.openUri(citation.url) } }) {
                    Text("↗ ${citation.title}", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ChatControlChip(
    text: String,
    onClick: () -> Unit,
    dotColor: Color? = null,
    tag: String? = null,
    enabled: Boolean = true,
) {
    val dot = dotColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            // 色点指示器：端侧模型冷色、在线模型暖色，与运行光效呼应。
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(color = dot, shape = CircleShape),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
        }
    }
}

/** 模型芯片色点：端侧取冷光首色，在线取暖光首色，与屏幕边缘运行光效同源。 */
internal fun chatModelDotColor(isLocal: Boolean, palette: GlowPalette): Color =
    if (isLocal) palette.local.first() else palette.cloud.first()

@Composable
private fun UsageRow(state: ChatUiState) {
    val usage = state.usage
    val finish = state.finishReason
    if (usage != null || finish != null) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
                usage?.let {
                    Text(
                        text = stringResource(R.string.chat_usage, it.inputTokens, it.outputTokens),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                finish?.let {
                    Text(
                        text = stringResource(R.string.chat_finish, finishReasonLabel(it)),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (state.searchesUsed > 0 || state.readsUsed > 0) {
                Text(
                    text = stringResource(
                        R.string.chat_search_budget,
                        state.searchesUsed,
                        state.maxSearches,
                        state.readsUsed,
                        state.maxReads,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ErrorBanner(state: ChatUiState, viewModel: ChatViewModel) {
    state.error?.let { error ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = buildString {
                    append(chatErrorText(error))
                    state.errorDetail?.takeIf { it.isNotBlank() }?.let { append("：").append(it.take(200)) }
                },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = viewModel::dismissError) {
                Text(stringResource(R.string.chat_dismiss))
            }
        }
    }
}

@Composable
internal fun SelectionDialog(
    title: String,
    options: List<Pair<String, String>>,
    selected: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (options.isEmpty()) Text(stringResource(R.string.chat_no_model_hint))
                options.forEach { (id, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(id) }
                            .heightIn(min = Tokens.minTouchTarget).padding(vertical = Tokens.spaceSm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                    ) {
                        RadioButton(selected = id == selected, onClick = null)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) }
        },
    )
}

@Composable
private fun thinkingLevelLabel(level: ThinkingLevel): String = stringResource(
    when (level) {
        ThinkingLevel.DEFAULT -> CoreR.string.settings_thinking_default
        ThinkingLevel.OFF -> CoreR.string.settings_thinking_off
        ThinkingLevel.LOW -> CoreR.string.settings_thinking_low
        ThinkingLevel.MEDIUM -> CoreR.string.settings_thinking_medium
        ThinkingLevel.HIGH -> CoreR.string.settings_thinking_high
        ThinkingLevel.VERY_HIGH -> CoreR.string.settings_thinking_xhigh
        ThinkingLevel.MAX -> CoreR.string.settings_thinking_max
    }
)

@Composable
private fun finishReasonLabel(reason: FinishReason): String = reason.name

/**
 * 思考级别选择 AppSheet。
 */
@Composable
private fun ThinkingLevelSelectionSheet(
    currentLevel: ThinkingLevel,
    onSelect: (ThinkingLevel) -> Unit,
    onDismiss: () -> Unit,
) {
    AppSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_select_thinking),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Tokens.spaceMd),
        ) {
            ThinkingLevel.entries.forEach { level ->
                val isSelected = level == currentLevel
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Tokens.spaceXs),
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected)
                        MaterialTheme.colorScheme.primaryContainer
                    else
                        MaterialTheme.colorScheme.surface,
                    contentColor = if (isSelected)
                        MaterialTheme.colorScheme.onPrimaryContainer
                    else
                        MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Tokens.spaceSm)
                            .clickable { onSelect(level) }
                            .padding(Tokens.spaceSm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                        )
                        Text(
                            text = thinkingLevelLabel(level),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(Tokens.spaceMd))
        }
    }
}

/**
 * 助手选择 AppSheet。
 */
@Composable
private fun AssistantSelectionSheet(
    assistants: List<dev.aiharness.core.data.db.AssistantEntity>,
    selectedAssistantId: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AppSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.chat_select_assistant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Tokens.spaceMd),
        ) {
            assistants.forEach { assistant ->
                val isSelected = assistant.id == selectedAssistantId
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Tokens.spaceXs),
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected)
                        MaterialTheme.colorScheme.primaryContainer
                    else
                        MaterialTheme.colorScheme.surface,
                    contentColor = if (isSelected)
                        MaterialTheme.colorScheme.onPrimaryContainer
                    else
                        MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Tokens.spaceSm)
                            .clickable { onSelect(assistant.id) }
                            .padding(Tokens.spaceSm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                        )
                        Text(
                            text = assistant.name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(Tokens.spaceMd))
        }
    }
}
