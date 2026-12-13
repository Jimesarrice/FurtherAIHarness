package dev.aiharness.core.session

import dev.aiharness.core.engine.TokenUsage
import org.junit.Test
import kotlin.test.*

class SessionStatisticsTest {
    private fun log(vararg events:SessionEvent)=events.mapIndexed{i,e->LoggedEvent(i+1L,0,"s",e)}
    private fun measured(id:String,turn:String="t",input:Int=80,output:Int=21,cache:Int=20,cacheAvailable:Boolean=true,first:Long=100,generation:Long=1000)=SessionEvent.InferenceMeasured(InferenceMetrics(turn,id,"m",first,first+generation,generation,TokenUsage(input,output,0,cache,0,cacheAvailable),1000,111))
    @Test fun aggregatesEachRequestOnceIncludingCacheTokensAndWeightsHitRateByInput(){
        val a=measured("a");val b=measured("b",input=180,cache=20,first=300,generation=2000)
        val stats=SessionStatistics.derive(log(SessionEvent.UserMessage("q"),a,a,b,SessionEvent.CompactionSummary("summary",1)))
        assertEquals(1,stats.rounds);assertEquals(2,stats.requests);assertEquals(342L,stats.totalTokens);assertEquals(200.0,stats.averageFirstTokenMs)
        assertEquals(15.0,stats.averageTokensPerSecond);assertEquals(40.0/300,stats.cacheHitRate);assertEquals(221L,stats.contextUsed);assertFalse(stats.contextEstimated)
    }
    @Test fun rewindRemovesMetricsAndRoundsFromDiscardedBranchAndCompactionKeepsTotals(){
        val stats=SessionStatistics.derive(log(SessionEvent.UserMessage("keep"),measured("a"),SessionEvent.UserMessage("discard"),measured("b"),SessionEvent.HistoryRewind(3),SessionEvent.UserMessage("new"),measured("c"),SessionEvent.CompactionSummary("summary",2)))
        assertEquals(2,stats.rounds);assertEquals(2,stats.requests)
    }
    @Test fun missingUsageAndCacheRemainUnknownRatherThanZeroAndUseExplicitContextEstimate(){
        val stats=SessionStatistics.derive(log(SessionEvent.UserMessage("legacy"),SessionEvent.InferenceMeasured(InferenceMetrics("t","a","m",contextLimit=500,estimatedInputTokens=120))))
        assertEquals(1,stats.rounds);assertEquals(0,stats.measuredRequests);assertNull(stats.averageTokensPerSecond);assertNull(stats.averageFirstTokenMs);assertNull(stats.cacheHitRate);assertTrue(stats.contextEstimated);assertEquals(120L,stats.contextUsed)
        val unknown=SessionStatistics.derive(log(measured("b",cache=0,cacheAvailable=false)))
        assertNull(unknown.cacheHitRate)
        val zero=SessionStatistics.derive(log(measured("b",cache=0,cacheAvailable=true)))
        assertEquals(0.0,zero.cacheHitRate)
    }
    @Test fun requestWindowUsageCannotBeMistakenForCumulativeSessionTokens(){
        val stats=SessionStatistics.derive(log(measured("a",input=500),measured("b",input=70,cache=0)))
        assertEquals(91L,stats.contextUsed);assertEquals(632L,stats.totalTokens)
    }
}
