package dev.aiharness.core.data.settings

import androidx.datastore.preferences.core.stringPreferencesKey
import dev.aiharness.core.data.db.ModelEntity

internal val providerDefaultKey = stringPreferencesKey("default_chat_provider")
internal val modelDefaultKey = stringPreferencesKey("default_chat_model")
internal val providerOrderKey = stringPreferencesKey("chat_provider_order")
internal const val modelOrderPrefix = "chat_model_order_"
internal fun String?.orderedIds() = orEmpty().lineSequence().filter(String::isNotEmpty).toList()

data class ProviderPreferences(
    val defaultProviderId: String? = null,
    val defaultModelId: String? = null,
    val providerOrder: List<String> = emptyList(),
    val modelOrders: Map<String, List<String>> = emptyMap(),
) {
    fun <T> defaultOption(options: List<T>, id: (T) -> String, providerId: (T) -> String): T? =
        options.firstOrNull { id(it) == defaultModelId && providerId(it) == defaultProviderId }
            ?: options.firstOrNull { providerId(it) == defaultProviderId }
            ?: options.firstOrNull()

    internal fun orderModels(models: List<ModelEntity>, providerIds: List<String>): List<ModelEntity> {
        if (modelOrders.isEmpty() && providerOrder.isEmpty()) return models
        val byProvider = models.groupBy { it.providerId }.mapValues { (id, rows) ->
            rows.inSavedOrder(modelOrders[id].orEmpty()) { it.id }
        }
        if (providerOrder.isNotEmpty()) {
            return providerIds.inSavedOrder(providerOrder) { it }.flatMap { byProvider[it].orEmpty() }
        }
        // Keep legacy cross-provider order until providers are explicitly reordered.
        val ordered = byProvider.mapValues { it.value.iterator() }
        return models.map { ordered.getValue(it.providerId).next() }
    }
}

internal fun <T> List<T>.inSavedOrder(order: List<String>, id: (T) -> String): List<T> {
    if (order.isEmpty()) return this
    val rank = order.withIndex().associate { it.value to it.index }
    return sortedBy { rank[id(it)] ?: Int.MAX_VALUE }
}
