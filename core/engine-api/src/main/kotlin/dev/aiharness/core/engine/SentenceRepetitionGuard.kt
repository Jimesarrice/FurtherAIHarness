package dev.aiharness.core.engine

/** Stops a local decoding loop after five consecutively repeated sentences, including cycles. */
class SentenceRepetitionGuard {
    private val pending=StringBuilder()
    private val recent=ArrayDeque<String>()
    var stopped=false
        private set
    fun feed(piece:String):Boolean {
        if(stopped)return true
        for(c in piece){
            pending.append(c)
            if(c in "。！？!?\n" || c=='.' && pending.length>2){
                val sentence=pending.toString().replace(Regex("\\s+"),"").trim('。','！','？','!','?','.','\n')
                pending.clear()
                if(sentence.isBlank())continue
                recent.addLast(sentence);while(recent.size>64)recent.removeFirst()
                val history=recent.toList()
                // Five adjacent copies of a sentence or phrase cycle; unrelated recurrence is fine.
                for(period in 1..minOf(8,history.size/5)){
                    val tail=history.takeLast(period*5)
                    if((period until tail.size).all{tail[it]==tail[it%period]}){stopped=true;return true}
                }
            }
            // A pathological punctuation-free phrase is outside sentence repetition detection.
            if(pending.length>32768)pending.delete(0,pending.length-16384)
        }
        return false
    }
}
