package dev.aiharness.device

/** Bounded output/work, independent of the source document's page count. */
object PdfPages {
    fun select(expression:String?,total:Int,limit:Int,defaultAll:Boolean=true):List<Int>{
        require(total>0){"PDF没有可用页面"}
        if(expression.isNullOrBlank()){
            require(defaultAll && total<=limit){"PDF共${total}页；单次最多处理${limit}页，请传pages，例如1-${minOf(total,limit)}，可分批继续"}
            return (1..total).toList()
        }
        require(expression.length<=2000){"pages表达式过长；请分批选择"}
        val result=mutableListOf<Int>();val selected=mutableSetOf<Int>()
        expression.split(',').forEach{part->
            val match=Regex("(\\d+)(?:-(\\d+))?").matchEntire(part.trim())?:error("无效页码：$part；格式如1-3,5")
            val start=match.groupValues[1].toIntOrNull()?:error("无效起始页码")
            val end=(match.groupValues[2].ifEmpty{match.groupValues[1]}).toIntOrNull()?:error("无效结束页码")
            require(start in 1..total && end in start..total){"页码超出1..${total}范围或区间倒序：$part"}
            require(end.toLong()-start+1+result.size<=limit){"单次最多选择${limit}页；源文档共${total}页，可分批选择"}
            for(page in start..end){require(selected.add(page)){"页码重复：$page"};result+=page}
        }
        return result
    }
}
