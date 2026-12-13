package dev.aiharness.device.video

internal object VideoProjectNames {
    private val generic = Regex("(?i)(?:未命名(?:视频(?:工程)?)?|(?:新建|新)?视频(?:工程|项目)?|新(?:建)?(?:工程|项目|会话)|对话|video(?: project)?|untitled(?: video)?|video-[0-9a-f]{16})[ ·_#-]*[0-9]*")
    private val quotedName = Regex("(?:命名为|取名(?:为)?|标题(?:为|是)?[：:]?)\\s*[《“「\"]([^》”」\"\\r\\n]{1,160})[》”」\"]")
    private val subject = Regex("[《“「\"]([^》”」\"\\r\\n]{1,80})[》”」\"]")
    private val taskPrefix = Regex("^(?:请\\s*)?(?:帮我\\s*)?(?:继续|开始|新建|制作|生成|创建|写|做|拍|剪|一个|一段|一部|一条|关于|有关|用于|的)+\\s*")
    private val taskSuffix = Regex("(?:的)?(?:视频(?:工程|项目)?|短片|成片)[。！？!?.]*$")

    fun choose(title:String, request:String, userText:String, contextTitle:String, fallback:String):String {
        fun candidate(raw:String, infer:Boolean=false):String? {
            var value=raw.lineSequence().firstOrNull{it.isNotBlank()}?.trim().orEmpty().replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
            if(infer){
                value=value.split('。','！','？','\n','；','，').first().trim()
                value=value.replace(taskPrefix, "").replace(taskSuffix, "").trim()
            }
            return value.take(160).takeIf{part->part.any{it.isLetterOrDigit()} && !generic.matches(part) && (!infer || part.length<=90)}
        }
        val exact=sequenceOf(userText,request).mapNotNull{quotedName.find(it)?.groupValues?.get(1)}.mapNotNull{candidate(it)}.firstOrNull()
        return exact ?: candidate(title) ?: sequenceOf(request,userText,contextTitle).mapNotNull { raw ->
            subject.find(raw)?.groupValues?.get(1)?.let{candidate(it)} ?: candidate(raw,true)
        }.firstOrNull() ?: fallback
    }
}
