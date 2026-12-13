package dev.aiharness.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens

@Composable
internal fun DrawerMore(label: String, tag: String, items: @Composable (() -> Unit) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.testTag(tag)) {
            Icon(AppIcons.MoreVert, label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items { expanded = false }
        }
    }
}

@Composable
internal fun DrawerMenuItem(@StringRes label: Int, tag: String, dismiss: () -> Unit, action: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) }, modifier = Modifier.testTag(tag),
        onClick = { dismiss(); action() },
    )
}

@Composable
internal fun drawerSessionTitle(title: String): String = title.ifBlank { stringResource(R.string.drawer_new_chat) }

@Composable
internal fun DrawerSessionRow(
    session: SessionEntity,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onGroup: () -> Unit,
    onDelete: () -> Unit,
    onArchive: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
) {
    val title = drawerSessionTitle(session.title)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).then(
            if (selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 52.dp)
                .testTag("session-row-${session.id}")
                .semantics { this.selected = selected }
                .combinedClickable(onClick = onClick, onLongClick = onSelect,
                    onLongClickLabel = stringResource(R.string.drawer_toggle_selection), role = Role.Button)
                .padding(start = Tokens.spaceLg, end = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selecting && selected) Icon(AppIcons.Check, null, Modifier.size(20.dp).padding(end = 2.dp))
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!selecting) DrawerMore(stringResource(R.string.drawer_row_more, title), "session-more-${session.id}") { dismiss ->
            DrawerMenuItem(R.string.drawer_rename, "session-rename-${session.id}", dismiss, onRename)
            DrawerMenuItem(R.string.drawer_assign_group, "session-group-${session.id}", dismiss, onGroup)
            DrawerMenuItem(R.string.sessions_delete, "session-delete-${session.id}", dismiss, onDelete)
            DrawerMenuItem(R.string.drawer_archive, "session-archive-${session.id}", dismiss, onArchive)
            onMoveUp?.let { DrawerMenuItem(R.string.drawer_move_up, "session-up-${session.id}", dismiss, it) }
            onMoveDown?.let { DrawerMenuItem(R.string.drawer_move_down, "session-down-${session.id}", dismiss, it) }
        }
    }
}

@Composable
internal fun DrawerGroupHeading(
    section: PersistentSessionSection,
    canCollapse: Boolean,
    onToggle: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
) {
    val id = section.group.id
    val state = stringResource(if (section.collapsed) R.string.drawer_group_collapsed else R.string.drawer_group_expanded)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = Tokens.minTouchTarget).testTag("drawer-group-$id")
                .semantics { heading(); if (canCollapse) stateDescription = state }
                .then(if (canCollapse) Modifier.combinedClickable(role = Role.Button, onClick = onToggle) else Modifier)
                .padding(horizontal = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(section.group.name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (canCollapse) Icon(if (section.collapsed) AppIcons.ChevronRight else AppIcons.ChevronDown, null)
        }
        if (onMoveUp != null || onMoveDown != null) {
            DrawerMore(stringResource(R.string.drawer_row_more, section.group.name), "group-more-$id") { dismiss ->
                onMoveUp?.let { DrawerMenuItem(R.string.drawer_move_up, "group-up-$id", dismiss, it) }
                onMoveDown?.let { DrawerMenuItem(R.string.drawer_move_down, "group-down-$id", dismiss, it) }
            }
        }
    }
}

@Composable
internal fun DrawerNameDialog(
    @StringRes title: Int,
    @StringRes label: Int,
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by rememberSaveable(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(name, { name = it.take(120) }, singleLine = true,
                label = { Text(stringResource(label)) })
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onSave(name.trim()); onDismiss() }) {
                Text(stringResource(CoreR.string.common_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) } },
    )
}

/** Also used by the ordinary new-chat title bar. Choosing a group never sends a draft. */
@Composable
fun SessionGroupDialog(
    groups: List<SessionGroupEntity>,
    selectedId: String?,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    val sorted = groups.sortedWith(compareBy<SessionGroupEntity> { it.manualPosition == null }
        .thenBy { it.manualPosition }.thenBy { it.createdAt }.thenBy { it.id })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drawer_assign_group)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 320.dp).selectableGroup()) {
                item {
                    GroupChoice(stringResource(R.string.drawer_ungrouped), selectedId == null) {
                        onSelect(null); onDismiss()
                    }
                }
                items(sorted, key = { it.id }) { group ->
                    GroupChoice(group.name, selectedId == group.id) { onSelect(group.id); onDismiss() }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) } },
    )
}

@Composable
private fun GroupChoice(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget)
        .selectable(selected, role = Role.RadioButton, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, Modifier.padding(end = Tokens.spaceMd))
        Text(title)
    }
}
