package dev.aiharness.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens

private val localProvider = ProviderEntity(
    id = LocalChatModelSource.PROVIDER_ID,
    name = LocalChatModelSource.PROVIDER_NAME,
    apiType = LocalChatModelSource.API_TYPE,
    baseUrl = "local://device",
    keyRef = null,
    createdAt = 0L,
)

internal fun chatModelOptions(
    models: List<ModelEntity>,
    providers: List<ProviderEntity>,
    localModels: List<LocalChatModel>,
): List<ModelOption> {
    val byId = providers.associateBy { it.id }
    fun option(model: ModelEntity, provider: ProviderEntity) = ModelOption(
        modelEntityId = model.id,
        modelId = model.modelId,
        label = "${provider.name} · ${model.displayName}",
        providerName = provider.name,
        provider = provider,
        model = model,
    )
    // Keep cloud-first ordering for the existing default-selection policy, independent of UI grouping.
    return models.mapNotNull { model -> byId[model.providerId]?.let { option(model, it) } } +
        localModels.map { model ->
            option(
                ModelEntity(
                    id = LocalChatModelSource.MODEL_PREFIX + model.fileName,
                    providerId = localProvider.id,
                    modelId = model.fileName,
                    displayName = model.displayName,
                    addedAt = 0L,
                ),
                localProvider,
            )
        }
}

internal fun isLocalModel(option: ModelOption?): Boolean = option?.provider?.apiType == LocalChatModelSource.API_TYPE

@Composable
internal fun modelChipLabel(option: ModelOption): String = if (isLocalModel(option)) {
    "${stringResource(R.string.chat_model_group_local)} · ${option.model.displayName}"
} else {
    option.label
}

@Composable
internal fun ModelSelectionSheet(
    models: List<ModelOption>,
    selectedModelEntityId: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onDownloadModels: (() -> Unit)?,
) {
    val (local, online) = remember(models) { models.partition(::isLocalModel) }
    val providers = remember(online) { online.groupBy { it.provider.id } }
    AppSheet(onDismissRequest = onDismiss, title = stringResource(R.string.chat_select_model)) {
        // The title is outside the scrolling body. A short list measures to its content height.
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup().testTag("chat-model-list"),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            if (models.isEmpty()) {
                item { Text(stringResource(R.string.chat_no_model_hint)) }
                if (onDownloadModels != null) {
                    item {
                        OutlinedButton(onClick = onDownloadModels) {
                            Text(stringResource(dev.aiharness.core.ui.R.string.s7_model_downloads))
                        }
                    }
                }
            }
            if (local.isNotEmpty()) {
                item("section:local") {
                    ModelSectionTitle(stringResource(R.string.chat_model_group_local), AppIcons.Memory, "chat-model-group-local")
                }
                items(local, key = { "model:${it.modelEntityId}" }) { option ->
                    ModelChoice(option, selectedModelEntityId, onSelect)
                }
            }
            if (providers.isNotEmpty()) {
                item("section:online") {
                    ModelSectionTitle(stringResource(R.string.chat_model_group_online), AppIcons.Cloud, "chat-model-group-online")
                }
                providers.forEach { (id, options) ->
                    item("provider:$id") {
                        ModelSectionTitle(options.first().providerName, null, "chat-model-provider:$id")
                    }
                    items(options, key = { "model:${it.modelEntityId}" }) { option ->
                        ModelChoice(option, selectedModelEntityId, onSelect)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSectionTitle(title: String, icon: ImageVector?, tag: String) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { heading() }
            .padding(top = Tokens.spaceSm, bottom = Tokens.spaceXs),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ModelChoice(option: ModelOption, selectedId: String?, onSelect: (String) -> Unit) {
    val selected = option.modelEntityId == selectedId
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().testTag("chat-model:${option.modelEntityId}")
                .selectable(selected, role = Role.RadioButton, onClick = { onSelect(option.modelEntityId) })
                .padding(Tokens.spaceMd),
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected, onClick = null)
            Text(option.model.displayName, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
