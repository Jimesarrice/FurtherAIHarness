package dev.aiharness.core.markdown

/** Formatting survives conversion to preview, OOXML and Android styled text. */
data class MarkdownRun(val text:String,val bold:Boolean=false,val italic:Boolean=false,val code:Boolean=false,val strike:Boolean=false,val url:String?=null)

fun markdownRuns(source:String):List<MarkdownRun> {
    val result=mutableListOf<MarkdownRun>()
    fun parse(text:String,style:MarkdownRun,depth:Int){
        if(depth>16){result+=style.copy(text=text);return}
        val plain=StringBuilder()
        fun flush(){if(plain.isNotEmpty()){result+=style.copy(text=plain.toString());plain.setLength(0)}}
        var i=0
        while(i<text.length){
            if(text[i]=='\\' && i+1<text.length && text[i+1] in "\\`*_{}[]()#+-.!~<>"){plain.append(text[i+1]);i+=2;continue}
            if(text[i]=='_' && i>0 && (text[i-1].isLetterOrDigit() || text[i-1]=='_')){plain.append(text[i++]);continue}
            if(text[i]=='`'){
                val n=text.drop(i).takeWhile{it=='`'}.length
                val marker="`".repeat(n);val end=text.indexOf(marker,i+n)
                if(end>=0){flush();result+=style.copy(text=text.substring(i+n,end),code=true);i=end+n;continue}
            }
            if(text[i]=='['){
                val labelEnd=text.indexOf("](",i+1)
                val urlEnd=if(labelEnd>=0)text.indexOf(')',labelEnd+2)else -1
                if(urlEnd>=0){
                    val url=text.substring(labelEnd+2,urlEnd).trim().removeSurrounding("<",">")
                    if(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:")){
                        flush();parse(text.substring(i+1,labelEnd),style.copy(url=url),depth+1);i=urlEnd+1;continue
                    }
                }
            }
            val marker=listOf("**","__","~~","*","_").firstOrNull{text.startsWith(it,i)}
            if(marker!=null){
                val end=text.indexOf(marker,i+marker.length)
                if(end>i+marker.length){
                    flush()
                    val next=when(marker){"**","__"->style.copy(bold=true);"~~"->style.copy(strike=true);else->style.copy(italic=true)}
                    parse(text.substring(i+marker.length,end),next,depth+1);i=end+marker.length;continue
                }
            }
            plain.append(text[i++])
        }
        flush()
    }
    parse(source,MarkdownRun(""),0)
    return result
}

fun markdownPlainText(source:String):String = parseMarkdownDocument(source).joinToString("\n\n"){node->
    fun plain(text:String)=markdownRuns(text).joinToString(""){it.text}
    when(node){
        is MarkdownNode.Heading -> plain(node.text)
        is MarkdownNode.Paragraph -> plain(node.text)
        is MarkdownNode.Code -> node.code
        is MarkdownNode.Quote -> plain(node.text)
        is MarkdownNode.Bullets -> node.items.joinToString("\n"){"  ".repeat(it.level.coerceAtMost(20))+(it.checked?.let{checked->if(checked)"[x] " else "[ ] "}?:"${it.marker} ")+plain(it.text)}
        is MarkdownNode.Table -> (listOf(node.headers)+node.rows).joinToString("\n"){row->row.joinToString("\t"){plain(it)}}
        is MarkdownNode.Image -> "${node.alt} (${node.source})"
        MarkdownNode.Rule -> "────────"
    }
}
