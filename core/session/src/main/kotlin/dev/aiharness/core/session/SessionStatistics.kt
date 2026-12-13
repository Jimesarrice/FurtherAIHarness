package dev.aiharness.core.session

import dev.aiharness.core.engine.TokenUsage

/** One model request, including failed/retried requests. Tool execution is outside these clocks. */
data class InferenceMetrics(
    val turnId:String,
    val requestId:String,
    val model:String,
    val firstTokenMs:Long?=null,
    val elapsedMs:Long=0,
    val generationMs:Long?=null,
    val usage:TokenUsage?=null,
    val contextLimit:Int=0,
    val estimatedInputTokens:Int=0,
    val failed:Boolean=false,
)

data class SessionStatistics(
    val rounds:Int=0,
    val requests:Int=0,
    val measuredRequests:Int=0,
    val averageFirstTokenMs:Double?=null,
    val averageTokensPerSecond:Double?=null,
    val inputTokens:Long=0,
    val outputTokens:Long=0,
    val reasoningTokens:Long=0,
    val cacheReadTokens:Long=0,
    val cacheWriteTokens:Long=0,
    val cacheHitRate:Double?=null,
    val cacheMeasuredRequests:Int=0,
    val contextUsed:Long?=null,
    val contextLimit:Int=0,
    val contextEstimated:Boolean=true,
) {
    val totalTokens get()=inputTokens+outputTokens+reasoningTokens+cacheReadTokens+cacheWriteTokens
    val contextFraction:Float? get()=contextUsed?.takeIf{contextLimit>0}?.let{(it.toDouble()/contextLimit).coerceIn(0.0,1.0).toFloat()}
    companion object {
        fun derive(events:List<LoggedEvent>):SessionStatistics {
            val active=mutableListOf<LoggedEvent>()
            events.forEach{le->val e=le.event;if(e is SessionEvent.HistoryRewind)active.removeAll{it.seq>=e.fromSeq} else active+=le}
            val samples=active.mapNotNull{(it.event as? SessionEvent.InferenceMeasured)?.metrics}.distinctBy{it.requestId}
            val usages=samples.mapNotNull{it.usage};val cache=usages.filter{it.cacheMetricsAvailable}
            val cacheInput=cache.sumOf{it.inputTokens.toLong()+it.cacheReadTokens+it.cacheWriteTokens}
            val times=samples.mapNotNull{it.firstTokenMs?.toDouble()}
            val speeds=samples.mapNotNull{s->val tokens=s.usage?.let{it.outputTokens.toLong()+it.reasoningTokens};if(tokens!=null && tokens>1 && (s.generationMs?:0)>0)(tokens-1)*1000.0/s.generationMs!! else null}
            val last=samples.lastOrNull();val lastUsage=last?.usage
            return SessionStatistics(
                rounds=active.count{it.event is SessionEvent.UserMessage},requests=samples.size,measuredRequests=usages.size,
                averageFirstTokenMs=times.takeIf{it.isNotEmpty()}?.average(),averageTokensPerSecond=speeds.takeIf{it.isNotEmpty()}?.average(),
                inputTokens=usages.sumOf{it.inputTokens.toLong()},outputTokens=usages.sumOf{it.outputTokens.toLong()},reasoningTokens=usages.sumOf{it.reasoningTokens.toLong()},
                cacheReadTokens=usages.sumOf{it.cacheReadTokens.toLong()},cacheWriteTokens=usages.sumOf{it.cacheWriteTokens.toLong()},
                cacheHitRate=if(cacheInput>0)cache.sumOf{it.cacheReadTokens.toLong()}.toDouble()/cacheInput else null,cacheMeasuredRequests=cache.size,
                contextUsed=lastUsage?.let{it.inputTokens.toLong()+it.cacheReadTokens+it.cacheWriteTokens+it.outputTokens+it.reasoningTokens}?:last?.estimatedInputTokens?.toLong(),
                contextLimit=last?.contextLimit?:0,contextEstimated=lastUsage==null,
            )
        }
    }
}
