package dev.aiharness.feature.chat

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.effects.HomeTouchGlow
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 新对话首页：官方客户端式的留白、品牌标识与悬浮输入卡。
 *
 * 会话历史不在这里重复展示，统一收进左侧抽屉；发送后由宿主创建会话并注入首条消息。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatHomeScreen(
    onStartChat: (String, ChatAttachment?) -> Unit,
    creating: Boolean,
    models: List<ModelOption> = emptyList(),
    selectedModelId: String? = null,
    onSelectModel: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    homeTouchGlowEnabled: Boolean = true,
    dictation: ChatDictationBinding? = null,
    onDownloadModels: (() -> Unit)? = null,
    aboveComposer: @Composable (() -> Unit)? = null,
) {
    var input by remember { mutableStateOf("") }
    var modelSheetOpen by remember { mutableStateOf(false) }
    var attachment by remember { mutableStateOf<ChatAttachment?>(null) }
    var copyingAttachment by remember { mutableStateOf(false) }
    var attachmentError by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun attach(uri: Uri) {
        copyingAttachment = true
        attachmentError = false
        scope.launch {
            try {
                attachment = copyAttachment(context, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                attachmentError = true
            } finally {
                copyingAttachment = false
            }
        }
    }
    val openDocument = rememberChatDocumentPicker(::attach)
    val keyboard = LocalSoftwareKeyboardController.current
    val selected = models.firstOrNull { it.modelEntityId == selectedModelId }
    val canSend = !creating && !copyingAttachment && selected != null &&
        (input.isNotBlank() || attachment != null)

    HomeTouchGlow(
        enabled = homeTouchGlowEnabled,
        dimmed = WindowInsets.isImeVisible,
        modifier = modifier.fillMaxSize().background(chatColors().paper),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = Tokens.spaceXl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    // 胶囊模型选择按钮
                    Surface(
                        modifier = Modifier.padding(top = Tokens.spaceSm),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        androidx.compose.material3.TextButton(
                            onClick = { modelSheetOpen = true },
                            enabled = !creating,
                            modifier = Modifier.padding(horizontal = Tokens.spaceMd).testTag("home-model-button"),
                        ) {
                            Text(
                                selected?.let { modelChipLabel(it) }
                                    ?: stringResource(R.string.chat_select_model),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Image(
                        painter = painterResource(R.drawable.ic_follow_the_star),
                        contentDescription = null,
                        modifier = Modifier.size(68.dp),
                    )
                    Spacer(Modifier.height(Tokens.spaceXl))
                    Text(
                        text = stringResource(R.string.home_welcome),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(Tokens.spaceSm))
                    Text(
                        text = stringResource(R.string.home_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.weight(1.25f))
                }
                aboveComposer?.let { content ->
                    Box(Modifier.align(Alignment.BottomEnd).padding(bottom = Tokens.spaceXs)) { content() }
                }
            }
            ChatComposerSurface(
                modifier = Modifier.fillMaxWidth(),
                radius = 28.dp,
                elevation = 12.dp,
            ) {
                Column(modifier = Modifier.padding(start = Tokens.spaceLg, end = Tokens.spaceSm, top = Tokens.spaceXs)) {
                    val voice = dictation?.let { rememberChatVoiceInput("home", it) }
                    if (voice != null) {
                        ChatVoiceResults(voice) { spoken -> input = appendVoiceText(input, spoken) }
                        ChatVoicePanel(voice, onModelDownload = dictation?.onModelDownload)
                    }
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = {
                            Text(
                                text = stringResource(R.string.home_input_hint),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 1,
                        maxLines = 5,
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
                    attachment?.let {
                        if (it.isImage) ChatAttachmentImage(it.name, it.path)
                        ChatAttachmentRow(it, onRemove = { attachment = null; attachmentError = false },
                            enabled = !creating && !copyingAttachment)
                    }
                    if (attachmentError) {
                        Text(stringResource(R.string.s7_chat_attachment_error), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChatAttachButton(openDocument, !creating && !copyingAttachment, Modifier.testTag("home-attach"))
                        Spacer(Modifier.weight(1f))
                        if (creating) {
                            Text(
                                text = stringResource(R.string.home_creating),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = Tokens.spaceSm),
                            )
                        }
                        if (voice != null && dictation != null) {
                            ChatVoiceButton(voice, enabled = !creating, isCurrentPage = dictation.isCurrentPage,
                                modifier = Modifier.padding(end = Tokens.spaceSm, bottom = Tokens.spaceSm))
                        }
                        ChatSendButton(
                            onClick = {
                                if (canSend) {
                                    keyboard?.hide()
                                    onStartChat(input.trim(), attachment)
                                }
                            },
                            enabled = canSend,
                            modifier = Modifier.padding(bottom = Tokens.spaceSm),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (creating) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    Icon(
                                        AppIcons.Send,
                                        contentDescription = stringResource(R.string.chat_send),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(Tokens.spaceLg))
        }
    }

    // 模型选择 AppSheet（分组显示）
    if (modelSheetOpen) {
        ModelSelectionSheet(
            models = models,
            selectedModelEntityId = selectedModelId,
            onSelect = { modelId ->
                onSelectModel(modelId)
                modelSheetOpen = false
            },
            onDismiss = { modelSheetOpen = false },
            onDownloadModels = onDownloadModels?.let { open -> { modelSheetOpen = false; open() } },
        )
    }
}
