package dev.aiharness.feature.chat

import dev.aiharness.core.markdown.MarkdownNode as MarkdownBlock

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource

internal fun parseMarkdown(source:String)=dev.aiharness.core.markdown.parseMarkdownDocument(source)

internal fun buildInlineMarkdown(
    text: String,
    codeBackground: Color,
    linkColor: Color = Color.Unspecified,
): AnnotatedString = buildAnnotatedString {
    appendInline(text, codeBackground, linkColor)
}

internal fun AnnotatedString.Builder.appendInline(
    text: String,
    codeBackground: Color,
    linkColor: Color,
) {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 1 < text.length && text[i + 1] in "\\`*_{}[]()#+-.!~<>") {
            append(text[i + 1])
            i += 2
            continue
        }
        // Intraword underscores are literal (snake_case, file names, identifiers).
        if (c == '_' && i > 0 && (text[i - 1].isLetterOrDigit() || text[i - 1] == '_')) {
            append(c)
            i++
            continue
        }
        if (text.startsWith("**", i) || text.startsWith("__", i)) {
            val marker = text.substring(i, i + 2)
            val end = text.indexOf(marker, i + 2)
            if (end > i + 2 && '\n' !in text.substring(i + 2, end)) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    appendInline(text.substring(i + 2, end), codeBackground, linkColor)
                }
                i = end + 2
                continue
            }
            append(marker)
            i += 2
            continue
        }
        if (text.startsWith("~~", i)) {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2 && '\n' !in text.substring(i + 2, end)) {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    appendInline(text.substring(i + 2, end), codeBackground, linkColor)
                }
                i = end + 2
                continue
            }
            append("~~")
            i += 2
            continue
        }
        if (c == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1 && end - i <= 300 && '\n' !in text.substring(i + 1, end)) {
                withStyle(
                    SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)
                ) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        if (c == '[') {
            val close = text.indexOf(']', i + 1)
            if (close > i && close + 1 < text.length && text[close + 1] == '(') {
                val urlEnd = text.indexOf(')', close + 2)
                if (urlEnd > close + 2) {
                    val label = text.substring(i + 1, close)
                    val url = text.substring(close + 2, urlEnd).trim().removePrefix("<").removeSuffix(">")
                    if (url.isNotBlank()) {
                        val styled = SpanStyle(textDecoration = TextDecoration.Underline)
                        if (linkColor != Color.Unspecified) {
                            withStyle(styled.copy(color = linkColor)) {
                                withLink(LinkAnnotation.Url(url)) { appendInline(label, codeBackground, linkColor) }
                            }
                        } else {
                            withStyle(styled) {
                                withLink(LinkAnnotation.Url(url)) { appendInline(label, codeBackground, linkColor) }
                            }
                        }
                        i = urlEnd + 1
                        continue
                    }
                }
            }
        }
        if ((c == '*' || c == '_') && i + 1 < text.length) {
            val end = text.indexOf(c, i + 1)
            if (end > i + 1 && '\n' !in text.substring(i + 1, end)) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    appendInline(text.substring(i + 1, end), codeBackground, linkColor)
                }
                i = end + 1
                continue
            }
        }
        if (linkColor != Color.Unspecified &&
            (text.startsWith("http://", i) || text.startsWith("https://", i))
        ) {
            var end = i
            while (end < text.length && !text[end].isWhitespace() && text[end] !in ")>]") end++
            val url = text.substring(i, end)
            withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                withLink(LinkAnnotation.Url(url)) { append(url) }
            }
            i = end
            continue
        }
        append(c)
        i++
    }
}

@Composable
internal fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    shownImagePaths: Set<String> = emptySet(),
    showImages: Boolean = true,
) {
    val blocks = remember(text) { parseMarkdown(text) }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        blocks.forEach { block -> MarkdownBlockView(block, style, color, shownImagePaths, showImages) }
    }
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    style: TextStyle,
    color: Color,
    shownImagePaths: Set<String>,
    showImages: Boolean,
) {
    when (block) {
        is MarkdownBlock.Heading -> {
            val headingStyle = when (block.level) {
                1 -> MaterialTheme.typography.headlineSmall
                2 -> MaterialTheme.typography.titleLarge
                3 -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleSmall
            }
            Text(
                text = buildInlineMarkdown(
                    block.text,
                    MaterialTheme.colorScheme.surfaceVariant,
                    MaterialTheme.colorScheme.primary,
                ),
                style = headingStyle,
                fontWeight = FontWeight.Bold,
                color = color,
            )
        }

        is MarkdownBlock.Paragraph -> Text(
            text = buildInlineMarkdown(
                block.text,
                MaterialTheme.colorScheme.surfaceVariant,
                MaterialTheme.colorScheme.primary,
            ),
            style = style,
            color = color,
        )

        is MarkdownBlock.Code -> CodeBlock(block)
        is MarkdownBlock.Bullets -> BulletList(block, style, color)
        is MarkdownBlock.Quote -> Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            )
            Text(
                text = buildInlineMarkdown(
                    block.text,
                    MaterialTheme.colorScheme.surfaceVariant,
                    MaterialTheme.colorScheme.primary,
                ),
                style = style,
                color = chatColors().secondary,
                modifier = Modifier.padding(start = 10.dp),
            )
        }

        is MarkdownBlock.Table -> TableBlock(block)
        MarkdownBlock.Rule -> HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
        is MarkdownBlock.Image -> if (showImages) {
            val source = remember(block.source, shownImagePaths) { resolveMarkdownImage(block.source, shownImagePaths) }
            // Typed images already have an independently visible preview in the message or tool group.
            if (source !is ChatImageSource.Local) ChatImage(block.alt, source)
        } else if (block.alt.isNotBlank()) {
            Text(block.alt, style = style, color = color)
        }
    }
}

@Composable
private fun BulletList(block: MarkdownBlock.Bullets, style: TextStyle, color: Color) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        block.items.forEach { item ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = (item.level * 14).dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when (item.checked) {
                        true -> "☑"
                        false -> "☐"
                        null -> item.marker
                    },
                    style = style,
                    color = chatColors().secondary,
                )
                Text(
                    text = buildInlineMarkdown(
                        item.text,
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.primary,
                    ),
                    style = style,
                    color = color,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TableBlock(block: MarkdownBlock.Table) {
    val scroll = rememberScrollState()
    Column(
        modifier = Modifier.horizontalScroll(scroll).background(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            RoundedCornerShape(8.dp),
        ),
    ) {
        TableRow(block.headers, header = true)
        block.rows.forEach { row ->
            TableRow(row, header = false)
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, header: Boolean) {
    Row(modifier = Modifier.fillMaxWidth()) {
        cells.forEach { cell ->
            Box(
                modifier = Modifier
                    .widthIn(min = 92.dp, max = 240.dp)
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Text(
                    text = buildInlineMarkdown(
                        cell,
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.primary,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
    if (header) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun CodeBlock(block: MarkdownBlock.Code) {
    val clipboard = LocalClipboardManager.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = block.language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                TextButton(onClick = { clipboard.setText(AnnotatedString(block.code)) }) {
                    Text(
                        text = stringResource(R.string.chat_copy),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            SelectionContainer {
                Text(
                    text = block.code,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}