package dev.aiharness.feature.workspace

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.*
import dev.aiharness.core.markdown.*
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/** Local A4 pagination from the same semantic Markdown tree as the preview and DOCX writer. */
object SimplePdfWriter {
    private const val WIDTH=595
    private const val HEIGHT=842
    private const val MARGIN=48f
    fun write(title:String,text:String):ByteArray {
        val document=PdfDocument()
        var pageNumber=0
        var page:PdfDocument.Page?=null
        var y=MARGIN
        val usable=WIDTH-MARGIN*2
        val rulePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.rgb(170,180,192);strokeWidth=0.6f}
        val fillPaint=Paint().apply{color=Color.rgb(241,243,245)}
        fun finishPage(){
            page?.let{old->
                val footer=Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=9f;color=Color.GRAY;textAlign=Paint.Align.CENTER}
                old.canvas.drawText(pageNumber.toString(),WIDTH/2f,HEIGHT-24f,footer)
                document.finishPage(old);page=null
            }
        }
        fun newPage(){
            finishPage()
            page=document.startPage(PdfDocument.PageInfo.Builder(WIDTH,HEIGHT,++pageNumber).create());y=MARGIN
        }
        // Layout.BREAK_STRATEGY_* equals LineBreaker's values; LineBreaker needs API 29 and minSdk is 26.
        @SuppressLint("WrongConstant")
        fun layout(source:String,width:Float,size:Float=12f,bold:Boolean=false,code:Boolean=false):StaticLayout{
            val styled=SpannableStringBuilder()
            val runs=if(code)listOf(MarkdownRun(source,code=true))else markdownRuns(source)
            runs.forEach{run->
                val start=styled.length;styled.append(run.text);val end=styled.length
                fun span(value:Any){if(start<end)styled.setSpan(value,start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)}
                if(run.bold || bold)span(StyleSpan(if(run.italic)Typeface.BOLD_ITALIC else Typeface.BOLD)) else if(run.italic)span(StyleSpan(Typeface.ITALIC))
                if(run.code){span(TypefaceSpan("monospace"));span(BackgroundColorSpan(Color.rgb(241,243,245)))}
                // Keep decimal punctuation searchable when an OEM fallback font maps it to U+0000.
                if(!run.code && run.text.any{it.isDigit()} && run.text.all{it.isDigit() || it in ".,+-/% "})span(TypefaceSpan("monospace"))
                if(run.strike)span(StrikethroughSpan())
                if(run.url!=null){span(ForegroundColorSpan(Color.rgb(23,105,170)));span(UnderlineSpan())}
            }
            val paint=TextPaint(Paint.ANTI_ALIAS_FLAG).apply{textSize=size;color=Color.BLACK;typeface=Typeface.create(if(code)"monospace" else "sans-serif",if(bold)Typeface.BOLD else Typeface.NORMAL)}
            return StaticLayout.Builder.obtain(styled,0,styled.length,paint,width.toInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(3f,1.08f).setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).build()
        }
        fun block(source:String,size:Float=12f,bold:Boolean=false,code:Boolean=false,indent:Float=0f,quote:Boolean=false,keepNext:Boolean=false){
            val padding=if(code)8f else 0f
            val left=MARGIN+indent+padding
            val item=layout(source,usable-indent-padding*2,size,bold,code)
            if(keepNext && y+min(item.height.toFloat()+30f,200f)>HEIGHT-MARGIN)newPage()
            var first=0
            while(first<item.lineCount){
                var last=first
                val available=HEIGHT-MARGIN-y-padding*2
                while(last<item.lineCount && item.getLineBottom(last)-item.getLineTop(first)<=available)last++
                if(last==first){newPage();continue}
                val height=(item.getLineBottom(last-1)-item.getLineTop(first)).toFloat()
                val canvas=page!!.canvas
                if(code)canvas.drawRect(MARGIN+indent,y,WIDTH-MARGIN,y+height+padding*2,fillPaint)
                if(quote)canvas.drawLine(MARGIN+indent-7f,y,MARGIN+indent-7f,y+height,rulePaint)
                canvas.save();canvas.clipRect(left,y+padding,WIDTH-MARGIN-padding,y+padding+height)
                canvas.translate(left,y+padding-item.getLineTop(first));item.draw(canvas);canvas.restore()
                y+=height+padding*2;first=last
                if(first<item.lineCount)newPage()
            }
            y+=if(code)7f else 9f
        }
        fun table(node:MarkdownNode.Table){
            val columns=node.headers.size.coerceAtLeast(1)
            val cellWidth=usable/columns
            val rows=listOf(node.headers)+node.rows
            rows.forEachIndexed{rowIndex,row->
                val cells=(0 until columns).map{layout(row.getOrNull(it).orEmpty(),cellWidth-10f,11f,bold=rowIndex==0)}
                val maxLines=cells.maxOf{it.lineCount}
                var first=0
                while(first<maxLines){
                    if(y+32f>HEIGHT-MARGIN)newPage()
                    var last=first+1
                    fun chunkHeight(end:Int)=cells.maxOf{cell->if(first>=cell.lineCount)0 else cell.getLineBottom(min(end,cell.lineCount)-1)-cell.getLineTop(first)}.toFloat()+10f
                    while(last<maxLines && y+chunkHeight(last+1)<=HEIGHT-MARGIN)last++
                    val h=chunkHeight(last)
                    if(y+h>HEIGHT-MARGIN){newPage();continue}
                    val canvas=page!!.canvas
                    if(rowIndex==0){val headerFill=Paint().apply{color=Color.rgb(232,238,245)};canvas.drawRect(MARGIN,y,WIDTH-MARGIN,y+h,headerFill)}
                    cells.forEachIndexed{col,cell->
                        val left=MARGIN+col*cellWidth
                        canvas.drawLine(left,y,left,y+h,rulePaint)
                        if(first<cell.lineCount){
                            val end=min(last,cell.lineCount)
                            val drawHeight=cell.getLineBottom(end-1)-cell.getLineTop(first)
                            canvas.save();canvas.clipRect(left+5f,y+5f,left+cellWidth-5f,y+5f+drawHeight)
                            canvas.translate(left+5f,y+5f-cell.getLineTop(first));cell.draw(canvas);canvas.restore()
                        }
                    }
                    canvas.drawLine(WIDTH-MARGIN,y,WIDTH-MARGIN,y+h,rulePaint)
                    canvas.drawLine(MARGIN,y,WIDTH-MARGIN,y,rulePaint);canvas.drawLine(MARGIN,y+h,WIDTH-MARGIN,y+h,rulePaint)
                    y+=h;first=last
                    if(first<maxLines)newPage()
                }
            };y+=10f
        }
        try{
            newPage()
            val nodes=parseMarkdownDocument(text)
            if(nodes.firstOrNull() !is MarkdownNode.Heading && title.isNotBlank())block(title,20f,bold=true,keepNext=true)
            nodes.forEach{node->when(node){
                is MarkdownNode.Heading -> block(node.text,listOf(22f,19f,16f,14f,13f,12f)[node.level-1],bold=true,keepNext=true)
                is MarkdownNode.Paragraph -> block(node.text)
                is MarkdownNode.Quote -> block(node.text,indent=14f,quote=true)
                is MarkdownNode.Code -> block(node.code,10.5f,code=true)
                is MarkdownNode.Bullets -> node.items.forEach{item->block((item.checked?.let{if(it)"☑" else "☐"}?:item.marker)+" "+item.text,indent=(item.level.coerceAtMost(12)+1)*12f)}
                is MarkdownNode.Table -> table(node)
                is MarkdownNode.Image -> block("[图片] ${node.alt}\n${node.source}",10f)
                MarkdownNode.Rule -> {if(y+16f>HEIGHT-MARGIN)newPage();page!!.canvas.drawLine(MARGIN,y+4,WIDTH-MARGIN,y+4,rulePaint);y+=16f}
            }}
            finishPage()
            val output=ByteArrayOutputStream();document.writeTo(output);return output.toByteArray()
        }finally{page?.let{runCatching{document.finishPage(it)}};document.close()}
    }
}
