package dev.aiharness.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.icons.AppIcons

@Composable
internal fun ChatAttachmentMenu(
    enabled: Boolean = true,
    onFile: () -> Unit,
    onImage: () -> Unit,
    onPhoto: () -> Unit,
    onScan: (() -> Unit)?,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ChatAttachButton({ expanded = true }, enabled, Modifier.testTag("chat-attachment-menu"))
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            listOf(
                Triple(R.string.s7_chat_file, AppIcons.Folder, onFile),
                Triple(R.string.s7_chat_image, AppIcons.Image, onImage),
                Triple(R.string.s7_chat_photo, AppIcons.Camera, onPhoto),
                Triple(R.string.s7_chat_scan, AppIcons.Scan, onScan),
            ).forEach { (label, icon, choose) ->
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    leadingIcon = { Icon(icon, null) },
                    onClick = { expanded = false; choose?.invoke() },
                    enabled = choose != null,
                )
            }
        }
    }
}
