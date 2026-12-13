package dev.aiharness.feature.workspace

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.aiharness.core.markdown.*

@Composable
internal fun MarkdownDocumentPreview(
    source: String,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
) {
    val blocks=remember(source){parseMarkdownDocument(source)}
    val primary=MaterialTheme.colorScheme.primary
    val codeBackground=MaterialTheme.colorScheme.surfaceVariant
    fun inline(source:String):AnnotatedString = buildAnnotatedString{
        markdownRuns(source).forEach{run->
            val span=SpanStyle(fontWeight=if(run.bold)FontWeight.Bold else null,fontStyle=if(run.italic)FontStyle.Italic else null,fontFamily=if(run.code)FontFamily.Monospace else null,background=if(run.code)codeBackground else Color.Unspecified,textDecoration=if(run.strike)TextDecoration.LineThrough else null,color=if(run.url!=null)primary else Color.Unspecified)
            withStyle(span){if(run.url!=null)withLink(LinkAnnotation.Url(run.url!!)){append(run.text)}else append(run.text)}
        }
    }
    SelectionContainer(modifier){
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
            header()
            if (blocks.isEmpty()) Text(
                stringResource(R.string.document_preview_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            blocks.forEach{node->when(node){
                is MarkdownNode.Heading -> Text(inline(node.text),style=when(node.level){1->MaterialTheme.typography.headlineLarge;2->MaterialTheme.typography.headlineMedium;3->MaterialTheme.typography.headlineSmall;else->MaterialTheme.typography.titleLarge},fontWeight=FontWeight.Bold)
                is MarkdownNode.Paragraph -> Text(inline(node.text),style=MaterialTheme.typography.bodyLarge)
                is MarkdownNode.Quote -> Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=MaterialTheme.shapes.small){Row(Modifier.padding(12.dp)){Text("▎",color=primary);Text(inline(node.text),style=MaterialTheme.typography.bodyLarge)}}
                is MarkdownNode.Code -> Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=MaterialTheme.shapes.small){Column(Modifier.fillMaxWidth().padding(12.dp)){
                    if(node.language.isNotBlank())Text(node.language,style=MaterialTheme.typography.labelSmall)
                    Text(node.code,modifier=Modifier.horizontalScroll(rememberScrollState()),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodyMedium)
                }}
                is MarkdownNode.Bullets -> Column(verticalArrangement=Arrangement.spacedBy(6.dp)){node.items.forEach{item->Row(Modifier.padding(start=(item.level.coerceAtMost(12)*16).dp)){
                    Text((item.checked?.let{if(it)"☑" else "☐"}?:item.marker)+" ",color=primary)
                    Text(inline(item.text),style=MaterialTheme.typography.bodyLarge)
                }}}
                is MarkdownNode.Table -> Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())){
                    Column{(listOf(node.headers)+node.rows).forEachIndexed{index,row->
                        Surface(color=if(index==0)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface){Row{
                            repeat(node.headers.size.coerceAtLeast(1)){column->Text(inline(row.getOrNull(column).orEmpty()),modifier=Modifier.width(180.dp).padding(10.dp),fontWeight=if(index==0)FontWeight.Bold else FontWeight.Normal)}
                        }};HorizontalDivider()
                    }}
                }
                MarkdownNode.Rule -> HorizontalDivider()
                is MarkdownNode.Image -> Text(inline("[${node.alt.ifBlank{"图片"}}](${node.source})"),style=MaterialTheme.typography.bodyMedium)
            }}
        }
    }
}
