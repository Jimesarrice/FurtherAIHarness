package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class CloudParseQuotaTest {
    private fun fresh():Pair<Context,CloudParseQuota>{val c=ApplicationProvider.getApplicationContext<Context>();c.getSharedPreferences("cloud-parse-quota",0).edit().clear().commit();return c to CloudParseQuota(c)}
    @Test fun contradictoryConfigurationIsRejectedWithoutRaisingBudget(){
        val(_,q)=fresh();val error=assertFailsWith<IllegalArgumentException>{q.configureBudget(1000,1000)}
        assertTrue(error.message!!.contains("CLOUD_CONFIG_CONFLICT"));assertEquals(30L,q.budgetCents);assertFalse(q.budgetConfigured);assertFalse(q.enabled)
        q.configureAll(1024,4096,3,3000,1000);q.enabled=true
        assertEquals(3,q.remainingCalls);repeat(3){q.reserve(100);assertEquals(2-it,q.remainingCalls)}
        assertFailsWith<CloudQuotaException>{q.reserve(1)}
    }
    @Test fun legacyLowBudgetRemainsHonestAndDoesNotSilentlyRaiseSpending(){
        val(c,_)=fresh();c.getSharedPreferences("cloud-parse-quota",0).edit().putBoolean("enabled",true).putLong("budget_cents",1000).putLong("reserve_cents",1000).putInt("calls",3).commit()
        val q=CloudParseQuota(c);assertTrue(q.enabled);assertFalse(q.configurationConsistent);assertEquals(1,q.remainingCalls)
        q.reserve(1);assertEquals(0,q.remainingCalls);assertEquals("CLOUD_BUDGET_LIMIT",assertFailsWith<CloudQuotaException>{q.reserve(1)}.code)
        assertEquals(1000L,q.budgetCents);assertTrue(q.status().contains("configuration_hint"))
    }
    @Test fun defaultDeniesAndReservationsSurviveReconstruction(){
        val(c,q)=fresh();assertFailsWith<IllegalArgumentException>{q.reserve(1)};assertFailsWith<IllegalArgumentException>{q.enabled=true}
        assertTrue(q.configurationConsistent)
        assertFalse(q.budgetConfigured)
        assertEquals(0, q.remainingCalls)
        assertTrue(q.status().contains("needs_confirmation"))
        q.configureAll(10,15,2,10,5);q.enabled=true;q.reserve(10)
        val second=CloudParseQuota(c);assertFailsWith<IllegalArgumentException>{second.reserve(6)};second.reserve(5)
        assertFailsWith<IllegalArgumentException>{second.reserve(1)};assertTrue(second.status().contains("\"used_calls\":2"));assertEquals(0,second.remainingCalls)
        assertFailsWith<IllegalArgumentException>{second.configure(10,15,3)}
    }
}
