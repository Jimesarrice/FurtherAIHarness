package dev.aiharness.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.LocalLiquidGlassEnabled
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Motion
import dev.aiharness.core.ui.theme.liquidGlass

internal data class ChatColors(
    val paper: Color,
    val text: Color,
    val secondary: Color,
    val user: Color,
    val singleTool: Color,
    val singleToolSurface: Color,
    val toolGroup: Color,
    val toolGroupSurface: Color,
)

private val lightChat = ChatColors(
    Color.White, Color(0xFF17181B), Color(0xFF5F6368), Color(0xFFF1F2F4),
    Color(0xFF175BA7), Color(0xFFEDF5FF), Color(0xFF08766C), Color(0xFFE9F6F3),
)
private val darkChat = ChatColors(
    Color(0xFF17181B), Color(0xFFF2F3F5), Color(0xFFB9BDC4), Color(0xFF2C2E33),
    Color(0xFF9AC8FF), Color(0xFF1F3147), Color(0xFF80DBCC), Color(0xFF1B3634),
)

@Composable
internal fun chatColors(): ChatColors = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) darkChat else lightChat

internal val chatBodyStyle = TextStyle(
    fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 24.sp, textAlign = TextAlign.Left,
)

@Composable
internal fun ChatReplyText(text: String, shownImagePaths: Set<String> = emptySet()) {
    MarkdownText(text, style = chatBodyStyle, color = chatColors().text, shownImagePaths = shownImagePaths)
}

@Composable
internal fun ChatReasoning(
    text: String,
    active: Boolean = false,
    onInteraction: () -> Unit = {},
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val tone = chatColors().secondary
    val label = stringResource(if (active) R.string.chat_refine_thinking else R.string.chat_refine_thought)
    val action = stringResource(if (expanded) R.string.chat_hide_thinking else R.string.chat_show_thinking)
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = action) {
                onInteraction()
                expanded = !expanded
            }.padding(end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown, null, Modifier.size(16.dp), tint = tone)
            Text(label, style = MaterialTheme.typography.labelLarge, color = tone)
        }
        ChatDisclosure(expanded) {
            MarkdownText(
                text = text,
                modifier = Modifier.padding(start = 22.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = tone,
                showImages = false,
            )
        }
    }
}

@Composable
internal fun ChatDisclosure(expanded: Boolean, content: @Composable () -> Unit) {
    if (LocalReducedMotion.current) {
        if (expanded) content()
    } else {
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(Motion.springDefault(), expandFrom = Alignment.Top),
            exit = shrinkVertically(Motion.springDefault(), shrinkTowards = Alignment.Top),
        ) { content() }
    }
}

@Composable
internal fun ToolTimelineIcon(multiple: Boolean, accent: Color, background: Color) {
    if (!multiple) {
        Icon(AppIcons.Settings, null, Modifier.size(20.dp), tint = accent)
    } else {
        Canvas(Modifier.size(20.dp)) {
            val stroke = Stroke(1.5.dp.toPx())
            val square = Size(size.width * 0.52f, size.height * 0.52f)
            drawRoundRect(accent, Offset(size.width * 0.32f, size.height * 0.12f), square, CornerRadius(2.dp.toPx()),
                style = stroke)
            drawRoundRect(background, Offset(size.width * 0.12f, size.height * 0.34f), square, CornerRadius(2.dp.toPx()))
            drawRoundRect(accent, Offset(size.width * 0.12f, size.height * 0.34f), square, CornerRadius(2.dp.toPx()),
                style = stroke)
        }
    }
}

@Composable
internal fun ToolStatusLine(status: ChatToolStatus, accent: Color) {
    val parts = buildList {
        if (status.awaitingApproval > 0) add(stringResource(R.string.chat_refine_tools_approval, status.awaitingApproval))
        if (status.failed > 0) add(stringResource(R.string.chat_refine_tools_failed, status.failed))
        if (status.pending > 0) add(stringResource(R.string.chat_refine_tools_pending, status.pending))
        if (status.succeeded > 0) add(stringResource(R.string.chat_refine_tools_done, status.succeeded))
    }
    Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
        color = if (status.failed > 0) MaterialTheme.colorScheme.error else accent)
}

@Composable
internal fun ChatComposerSurface(
    modifier: Modifier,
    radius: Dp,
    elevation: Dp,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val glass = LocalLiquidGlassEnabled.current
    Surface(
        modifier = if (glass) modifier.liquidGlass(shape) else modifier,
        shape = shape,
        color = if (glass) Color.Transparent else chatColors().paper,
        contentColor = chatColors().text,
        shadowElevation = if (glass) 0.dp else elevation,
        border = if (glass) null else BorderStroke(1.dp, borderColor),
        content = content,
    )
}

@Composable
internal fun ChatSendButton(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactions,
        modifier = modifier.chatPressScale(interactions).size(44.dp),
        shape = CircleShape,
        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (enabled) MaterialTheme.colorScheme.onPrimary else chatColors().secondary,
        content = content,
    )
}

@Composable
private fun Modifier.chatPressScale(interactions: MutableInteractionSource): Modifier {
    if (LocalReducedMotion.current) return this
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, Motion.springDefault(), label = "chat-press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}
