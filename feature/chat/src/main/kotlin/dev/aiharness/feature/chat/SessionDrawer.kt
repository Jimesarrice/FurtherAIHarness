package dev.aiharness.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.semantics.contentDescription
import dev.aiharness.core.data.db.SessionArchiveEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.data.repo.SessionDeletionPreview
import dev.aiharness.core.data.settings.FlatSessionSort
import dev.aiharness.core.data.settings.SessionListPreferences
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 历史会话、搜索和工作区快捷入口。 */
@Composable
fun SessionDrawer(
    sessions: List<SessionEntity>,
    error: ChatError?,
    selectedSessionId: String?,
    appName: String,
    versionName: String,
    onClose: () -> Unit,
    onNewChat: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenWorkspace: () -> Unit,
    onDeleteSession: suspend (String, String) -> Unit,
    modifier: Modifier = Modifier,
    onNewMeeting: () -> Unit = {},
    onRenameSession: (String,String) -> Unit = {_,_->},
    previewDeletion: suspend (String) -> SessionDeletionPreview,
    onOpenTodo: (() -> Unit)? = null,
    onOpenMail: (() -> Unit)? = null,
    onOpenAutomation: (() -> Unit)? = null,
    onOpenInterpret: (() -> Unit)? = null,
    groups: List<SessionGroupEntity> = emptyList(),
    preferences: SessionListPreferences = SessionListPreferences(),
    archives: List<SessionArchiveEntity> = emptyList(),
    onCreateGroup: (String) -> Unit = {},
    onAssignGroup: (String, String?) -> Unit = { _, _ -> },
    onGroupingEnabled: (Boolean) -> Unit = {},
    onFlatSort: (FlatSessionSort) -> Unit = {},
    onGroupCollapsed: (String, Boolean) -> Unit = { _, _ -> },
    onMoveGroup: (String, Int) -> Unit = { _, _ -> },
    onMoveSession: (String, Int) -> Unit = { _, _ -> },
    onArchiveSession: suspend (String) -> Unit = { error("Archive unavailable") },
    onRestoreSession: suspend (String) -> SessionRestoreNotice = { error("Restore unavailable") },
    drawerOpen: Boolean = true,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingRename by remember { mutableStateOf<SessionEntity?>(null) }
    var pendingGroup by remember { mutableStateOf<SessionEntity?>(null) }
    var creatingGroup by remember { mutableStateOf(false) }
    var showingArchives by remember { mutableStateOf(false) }
    var operation by remember { mutableStateOf<DrawerOperation?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(drawerOpen) {
        if (drawerOpen) {
            // The previous item's key may now sit below newly updated sessions.
            listState.requestScrollToItem(0)
        } else {
            selectedIds = emptySet()
        }
    }
    val selection = sessions.filter { it.id in selectedIds }
    val selecting = selection.isNotEmpty()
    val projection = remember(sessions, groups, preferences, query) { projectSessionList(sessions, groups, preferences, query) }
    val flat = projection as? SessionListProjection.Flat
    val grouped = projection as? SessionListProjection.Grouped
    val searchHint = stringResource(R.string.drawer_search_hint)
    val toggleSelection: (String) -> Unit = { id -> selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id }

    val row: @Composable (SessionEntity, Int, Int) -> Unit = { session, index, count ->
        val canMove = flat != null && preferences.flatSort == FlatSessionSort.MANUAL && query.isBlank()
        val shape = RoundedCornerShape(topStart = if (index == 0) Radius.md else 0.dp,
            topEnd = if (index == 0) Radius.md else 0.dp,
            bottomStart = if (index == count - 1) Radius.md else 0.dp,
            bottomEnd = if (index == count - 1) Radius.md else 0.dp)
        Column(Modifier.clip(shape).background(AppTheme.extendedColors.groupedCell)) {
            if (index > 0) HorizontalDivider(Modifier.padding(start = Tokens.spaceLg), color = AppTheme.extendedColors.separator)
            DrawerSessionRow(
                session, selecting, if (selecting) session.id in selectedIds else session.id == selectedSessionId,
                onClick = { if (selecting) toggleSelection(session.id) else { onClose(); onOpenSession(session.id) } },
                onSelect = { toggleSelection(session.id) },
                onRename = { pendingRename = session },
                onGroup = { pendingGroup = session },
                onDelete = { operation = DrawerOperation(DrawerMutation.DELETE, listOf(session)) },
                onArchive = { operation = DrawerOperation(DrawerMutation.ARCHIVE, listOf(session)) },
                onMoveUp = if (canMove && index > 0) ({ onMoveSession(session.id, -1) }) else null,
                onMoveDown = if (canMove && index < count - 1) ({ onMoveSession(session.id, 1) }) else null,
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = Tokens.spaceLg, end = Tokens.spaceSm, top = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_follow_the_star),
                contentDescription = null,
                modifier = Modifier.size(42.dp),
            )
            Column(
                modifier = Modifier.weight(1f).padding(horizontal = Tokens.spaceMd),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = appName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.drawer_tagline),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onClose) {
                Icon(
                    AppIcons.Close,
                    contentDescription = stringResource(CoreR.string.common_close),
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        BasicTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd)
                .testTag("drawer-search").semantics { contentDescription = searchHint },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { inner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = Tokens.spaceLg),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        AppIcons.Search,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(Tokens.spaceSm))
                    Box(modifier = Modifier.weight(1f)) {
                        if (query.isEmpty()) {
                            Text(
                                text = searchHint,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }, modifier = Modifier.size(28.dp)) {
                            Icon(
                                AppIcons.Close,
                                contentDescription = stringResource(CoreR.string.common_close),
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
        )

        // Three equal actions: the primary one (new chat) is filled, the other two are tonal.
        Row(Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg), horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            DrawerAction(AppIcons.Plus, stringResource(R.string.drawer_new_chat), primary = true, tag = "drawer-new-chat",
                modifier = Modifier.weight(1f)) { onClose(); onNewChat() }
            DrawerAction(AppIcons.Meeting, stringResource(R.string.drawer_new_meeting), tag = "drawer-new-meeting",
                modifier = Modifier.weight(1f)) { onClose(); onNewMeeting() }
            onOpenInterpret?.let { open ->
                DrawerAction(AppIcons.Translate, stringResource(CoreR.string.interpret_shortcut), tag = "drawer-interpret",
                    modifier = Modifier.weight(1f)) { onClose(); open() }
            }
        }
        if (error != null) {
            Text(
                text = chatErrorText(error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
            )
        }

        Row(
            Modifier.fillMaxWidth().padding(start = Tokens.spaceLg, end = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (selecting) stringResource(R.string.drawer_selected_count, selection.size) else stringResource(R.string.drawer_chats),
                Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selecting) {
                DrawerMore(stringResource(R.string.drawer_selection_actions), "drawer-batch-more") { dismiss ->
                    DrawerMenuItem(R.string.drawer_archive, "drawer-batch-archive", dismiss) {
                        operation = DrawerOperation(DrawerMutation.ARCHIVE, selection)
                    }
                    DrawerMenuItem(R.string.sessions_delete, "drawer-batch-delete", dismiss) {
                        operation = DrawerOperation(DrawerMutation.DELETE, selection)
                    }
                }
                IconButton(onClick = { selectedIds = emptySet() }, modifier = Modifier.testTag("drawer-selection-cancel")) {
                    Icon(AppIcons.Close, stringResource(R.string.drawer_cancel_selection))
                }
            } else {
                DrawerMore(stringResource(R.string.drawer_list_more), "drawer-list-more") { dismiss ->
                    DrawerMenuItem(R.string.drawer_create_group, "drawer-create-group", dismiss) { creatingGroup = true }
                    DrawerMenuItem(
                        if (preferences.groupingEnabled) R.string.drawer_flat_view else R.string.drawer_grouped_view,
                        "drawer-view-mode", dismiss,
                    ) { onGroupingEnabled(!preferences.groupingEnabled) }
                    if (!preferences.groupingEnabled) {
                        for (sort in FlatSessionSort.entries) {
                            val label = if (sort == FlatSessionSort.RECENT) R.string.drawer_sort_recent else R.string.drawer_sort_manual
                            DropdownMenuItem(
                                text = { Text(stringResource(label)) },
                                trailingIcon = if (sort == preferences.flatSort) ({ Icon(AppIcons.Check, null) }) else null,
                                onClick = { dismiss(); onFlatSort(sort) },
                            )
                        }
                    }
                    DrawerMenuItem(R.string.drawer_archives, "drawer-archives", dismiss) { showingArchives = true }
                }
            }
        }

        val empty = flat?.sessions?.isEmpty() ?: (grouped?.groups.isNullOrEmpty() && grouped?.ungrouped.isNullOrEmpty())
        if (empty) {
            Text(
                text = stringResource(if (query.isBlank()) R.string.drawer_empty else R.string.drawer_no_results),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceLg),
            )
            Spacer(Modifier.weight(1f))
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = Tokens.spaceLg, end = Tokens.spaceLg, bottom = Tokens.spaceSm),
            ) {
                flat?.let { sessionRows(it.sessions, row) }
                grouped?.let { list ->
                    list.groups.forEachIndexed { index, section ->
                        val id = section.group.id
                        item(key = "group-$id") {
                            DrawerGroupHeading(section, canCollapse = query.isBlank(),
                                onToggle = { onGroupCollapsed(id, !section.collapsed) },
                                onMoveUp = if (query.isBlank() && index > 0) ({ onMoveGroup(id, -1) }) else null,
                                onMoveDown = if (query.isBlank() && index < list.groups.lastIndex) ({ onMoveGroup(id, 1) }) else null,
                            )
                        }
                        if (!section.collapsed) sessionRows(section.sessions, row)
                    }
                    if (list.ungrouped.isNotEmpty()) {
                        item(key = "ungrouped-heading") {
                            Text(stringResource(R.string.drawer_ungrouped), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = Tokens.spaceSm, top = Tokens.spaceMd, bottom = Tokens.spaceSm))
                        }
                        sessionRows(list.ungrouped, row)
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    onClose()
                    onOpenWorkspace()
                }
                .padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    AppIcons.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(CoreR.string.nav_workspace),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.drawer_workspace_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                AppIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onOpenTodo != null || onOpenAutomation != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm)
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    Triple(onOpenTodo, CoreR.string.nav_todo, AppIcons.Check),
                    Triple(onOpenAutomation, CoreR.string.automation_title, AppIcons.Settings),
                ).forEach { (open, label, icon) ->
                    if (open != null) {
                        OutlinedButton(
                            onClick = { onClose(); open() },
                            modifier = Modifier.weight(1f).heightIn(min = Tokens.minTouchTarget).fillMaxHeight(),
                            contentPadding = PaddingValues(horizontal = Tokens.spaceSm, vertical = Tokens.spaceSm),
                        ) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(Tokens.spaceXs))
                            Text(stringResource(label))
                        }
                    }
                }
            }
        }
        if (onOpenMail != null) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable {
                    onClose()
                    onOpenMail()
                }.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            ) {
                Box(
                    modifier = Modifier.size(38.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AppIcons.Chat, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Text(stringResource(CoreR.string.mail_title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Icon(AppIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            text = stringResource(R.string.drawer_version, versionName),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.padding(start = Tokens.spaceLg, bottom = Tokens.spaceSm),
        )
    }

    pendingRename?.let { session ->
        DrawerNameDialog(CoreR.string.session_rename_title, CoreR.string.session_name, session.title,
            onDismiss = { pendingRename = null }, onSave = { onRenameSession(session.id, it) })
    }
    pendingGroup?.let { session ->
        SessionGroupDialog(groups, session.groupId, onDismiss = { pendingGroup = null }) { onAssignGroup(session.id, it) }
    }
    if (creatingGroup) {
        DrawerNameDialog(R.string.drawer_create_group, R.string.drawer_group_name, "",
            onDismiss = { creatingGroup = false }, onSave = onCreateGroup)
    }
    operation?.let { request ->
        DrawerOperationDialog(request, previewDeletion, onDeleteSession, onArchiveSession,
            onRemoved = { selectedIds -= it }, onDismiss = { operation = null })
    }
    if (showingArchives) {
        DrawerArchiveDialog(archives, onRestoreSession, onDismiss = { showingArchives = false })
    }
}

private fun LazyListScope.sessionRows(
    sessions: List<SessionEntity>,
    row: @Composable (SessionEntity, Int, Int) -> Unit,
) = itemsIndexed(sessions, key = { _, session -> "session-${session.id}" }) { index, session ->
    row(session, index, sessions.size)
}

@Composable
internal fun chatErrorText(error: ChatError): String = stringResource(
    when (error) {
        ChatError.NO_SESSION -> R.string.chat_error_no_session
        ChatError.NO_MODEL -> R.string.chat_error_no_model
        ChatError.PROVIDER_NOT_FOUND -> R.string.chat_error_provider
        ChatError.SEND_FAILED -> R.string.chat_error_send
        ChatError.LOAD_FAILED -> R.string.chat_error_load
    }
)

@Composable
private fun DrawerAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(76.dp).testTag(tag),
        shape = RoundedCornerShape(16.dp),
        color = if (primary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (primary) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.fillMaxSize().padding(Tokens.spaceSm),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
    }
}
