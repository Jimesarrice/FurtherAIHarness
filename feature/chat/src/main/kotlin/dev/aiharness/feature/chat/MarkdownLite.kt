package dev.aiharness.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString

/** 兼容旧调用点的轻量内联 Markdown；完整块级渲染见 [MarkdownText]。 */
internal fun markdownLite(text: String, codeBackground: Color): AnnotatedString =
    buildInlineMarkdown(text, codeBackground)