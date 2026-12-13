package dev.aiharness.feature.providers

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.aiharness.core.ui.icons.AppIcons
import kotlinx.coroutines.delay

internal class ProviderReorder(private val list: LazyListState) {
    var active by mutableStateOf<String?>(null)
        private set
    private var center by mutableFloatStateOf(0f)
    private var halfSize = 0f
    private var order by mutableStateOf<List<String>>(emptyList())

    fun displayed(ids: List<String>): List<String> {
        if (active == null) return ids
        val live = ids.toSet()
        return order.filter { it in live } + ids.filterNot { it in order }
    }

    fun start(id: String, ids: List<String>) {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        halfSize = item.size / 2f
        center = item.offset + halfSize
        order = ids
        active = id
    }

    fun drag(delta: Float) { center += delta; swapIfNeeded(delta) }

    private fun swapIfNeeded(delta: Float) {
        val id = active ?: return
        val from = order.indexOf(id)
        if (from < 0 || delta == 0f) return
        val candidates = list.layoutInfo.visibleItemsInfo.filter { item ->
            val at = (item.key as? String)?.let(order::indexOf) ?: -1
            at >= 0 && if (delta > 0) at > from && center > item.offset + item.size / 2f
            else at < from && center < item.offset + item.size / 2f
        }
        val target = if (delta > 0) candidates.lastOrNull() else candidates.firstOrNull()
        if (target != null) order = order.toMutableList().apply { add(order.indexOf(target.key as String), removeAt(from)) }
    }

    fun finish(ids: List<String>): List<String> = displayed(ids).also { active = null }

    fun translation(id: String): Float = if (id != active) 0f else
        list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.let { center - halfSize - it.offset } ?: 0f

    suspend fun autoScroll() {
        while (active != null) {
            val layout = list.layoutInfo
            val scroll = when {
                center < layout.viewportStartOffset + 64 -> -12f
                center > layout.viewportEndOffset - 64 -> 12f
                else -> 0f
            }
            if (scroll != 0f) swapIfNeeded(list.scrollBy(scroll))
            delay(16)
        }
    }
}

@Composable
internal fun rememberProviderReorder(list: LazyListState): ProviderReorder {
    val reorder = remember(list) { ProviderReorder(list) }
    LaunchedEffect(reorder.active) { if (reorder.active != null) reorder.autoScroll() }
    return reorder
}

internal fun Modifier.reorderItem(id: String, reorder: ProviderReorder) =
    zIndex(if (reorder.active == id) 1f else 0f).graphicsLayer { translationY = reorder.translation(id) }

@Composable
internal fun ReorderHandle(id: String, ids: List<String>, reorder: ProviderReorder, save: (List<String>) -> Unit) {
    if (ids.size < 2) return
    val currentIds by rememberUpdatedState(ids)
    val onSave by rememberUpdatedState(save)
    val index = ids.indexOf(id)
    fun move(to: Int): Boolean {
        if (index < 0 || to !in ids.indices) return false
        onSave(ids.toMutableList().apply { add(to, removeAt(index)) })
        return true
    }
    val up = stringResource(R.string.s7_move_up)
    val down = stringResource(R.string.s7_move_down)
    Box(Modifier.size(48.dp)
        .semantics {
            customActions = buildList {
                if (index > 0) add(CustomAccessibilityAction(up) { move(index - 1) })
                if (index < ids.lastIndex) add(CustomAccessibilityAction(down) { move(index + 1) })
            }
        }
        .pointerInput(id, reorder) {
            detectDragGesturesAfterLongPress(
                onDragStart = { reorder.start(id, currentIds) },
                onDrag = { change, amount -> change.consume(); reorder.drag(amount.y) },
                onDragCancel = { if (reorder.active == id) reorder.finish(currentIds) },
                onDragEnd = {
                    if (reorder.active == id) reorder.finish(currentIds).takeIf { it != currentIds }?.let(onSave)
                },
            )
        }, contentAlignment = Alignment.Center) {
        Icon(AppIcons.Menu, contentDescription = stringResource(R.string.s7_reorder))
    }
}
