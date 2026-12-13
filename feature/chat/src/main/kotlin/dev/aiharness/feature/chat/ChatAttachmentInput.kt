package dev.aiharness.feature.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Kept in memory by the host, never in route arguments. The exact initial draft binds provenance. */
class PendingChatPrompt(
    val sessionId: String,
    val draft: SessionDraft,
    val attachment: ChatAttachment?,
    // A late handoff can keep its own attachment without sending after the user left.
    val autoSend: Boolean = true,
) {
    companion object {
        fun forNewChat(sessionId: String, draft: SessionDraft, attachment: ChatAttachment?, autoSend: Boolean): PendingChatPrompt? {
            val eligible = attachment != null || autoSend && draft.text.isNotBlank()
            return if (eligible) PendingChatPrompt(sessionId, draft, attachment, autoSend) else null
        }
    }
}

@Composable
internal fun rememberChatDocumentPicker(onPicked: (Uri) -> Unit): () -> Unit {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onPicked(uri)
    }
    return { picker.launch(arrayOf("*/*")) }
}

@Composable
internal fun ChatAttachButton(onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
        Icon(AppIcons.Plus, stringResource(R.string.chat_attach), Modifier.size(21.dp))
    }
}

@Composable
internal fun ChatAttachmentRow(
    attachment: ChatAttachment,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        Text(
            stringResource(R.string.chat_attachment, attachment.name, attachment.sizeLabel),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.chat_attachment_remove)) }
    }
}

/** 把 SAF 文件复制到应用缓存，返回可供 DeepSeek 文件类 Skill 使用的本机路径。 */
internal suspend fun copyAttachment(context: Context, uri: Uri): ChatAttachment = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val displayName = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "attachment.bin"
    val safe = displayName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(100)
    val mime = resolver.getType(uri)?.takeUnless { it == "application/octet-stream" } ?: ChatMedia.mimeForName(displayName)
    val media = mime?.startsWith("image/") == true || mime?.startsWith("video/") == true
    val dir = (if (media) File(context.filesDir, "agent-files/chat-media") else File(context.cacheDir, "chat-attachments")).apply { mkdirs() }
    val target = File(dir, "chat-att-${java.util.UUID.randomUUID()}-$safe")
    val stream = resolver.openInputStream(uri) ?: error("无法读取所选文件")
    stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
    ChatAttachment(
        name = displayName,
        path = target.absolutePath,
        sizeBytes = target.length(),
        sizeLabel = formatAttachmentSize(target.length()),
        mimeType = mime,
    )
}

internal fun formatAttachmentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
