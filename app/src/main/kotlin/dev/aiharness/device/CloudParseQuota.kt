package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

/** Durable estimated reservation before upload. Never silently raises the user's budget. */
@Singleton
class CloudParseQuota private constructor(private val prefs:android.content.SharedPreferences){
    @Inject constructor(@ApplicationContext context:Context):this(context.getSharedPreferences("cloud-parse-quota",Context.MODE_PRIVATE))
    companion object {
        private const val DEFAULT_RESERVE_CENTS = 10L
        internal fun isolatedForAcceptance(context:Context,name:String):CloudParseQuota {
            require(Regex("acceptance-quota-[a-f0-9-]{36}").matches(name))
            return CloudParseQuota(context.getSharedPreferences(name,Context.MODE_PRIVATE))
        }
    }
    private val usesSuggestedBudget: Boolean
        get() = !prefs.contains("budget_cents") && !prefs.contains("reserve_cents")
    val budgetCents: Long
        get() = if (usesSuggestedBudget) DEFAULT_RESERVE_CENTS * dailyCalls else prefs.getLong("budget_cents", 0)
    val reserveCents: Long
        get() = if (usesSuggestedBudget) DEFAULT_RESERVE_CENTS else prefs.getLong("reserve_cents", 0)
    val budgetConfigured: Boolean
        get() = !usesSuggestedBudget && budgetCents > 0 && reserveCents > 0
    val configurationConsistent: Boolean
        get() = budgetCents in 1..100_000 && reserveCents in 1..budgetCents && budgetCents / reserveCents >= dailyCalls

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false) && budgetConfigured
        @Synchronized set(value) {
            require(!value || budgetConfigured && configurationConsistent) {
                "CLOUD_CONFIG_CONFLICT：请先在设置保存预算。每日预算至少应覆盖单次预留 × 每日次数。"
            }
            check(prefs.edit().putBoolean("enabled", value).commit())
        }
    @Synchronized fun configureBudget(dailyCents:Long,perCallCents:Long){
        validate(dailyCents,perCallCents,dailyCalls)
        check(prefs.edit().putLong("budget_cents",dailyCents).putLong("reserve_cents",perCallCents).commit())
    }
    private fun validate(daily:Long,reserve:Long,calls:Int){require(daily in 1..100000 && reserve in 1..daily && daily>=reserve*calls){"CLOUD_CONFIG_CONFLICT：每日预算须为1..100000分，且至少为单次预留 × 每日次数（${reserve*calls}分）；不会自动提高预算"}}
    private fun usedCents()=if(prefs.getString("day","")==LocalDate.now().toString())prefs.getLong("used_cents",0) else 0L
    val singleBytes get()=prefs.getLong("single",1024*1024)
    val dailyBytes get()=prefs.getLong("daily",5L*1024*1024)
    val dailyCalls get()=prefs.getInt("calls",3)
    @Synchronized fun configure(single:Long,daily:Long,calls:Int){
        require(single in 1..20L*1024*1024 && daily in single..100L*1024*1024 && calls in 1..100)
        if(budgetConfigured)validate(budgetCents,reserveCents,calls)
        check(prefs.edit().putLong("single",single).putLong("daily",daily).putInt("calls",calls).commit())
    }
    @Synchronized fun configureAll(single:Long,daily:Long,calls:Int,budget:Long,reserve:Long){
        require(single in 1..20L*1024*1024 && daily in single..100L*1024*1024 && calls in 1..100)
        validate(budget,reserve,calls)
        check(prefs.edit().putLong("single",single).putLong("daily",daily).putInt("calls",calls).putLong("budget_cents",budget).putLong("reserve_cents",reserve).commit())
    }
    private fun usage():Pair<Long,Int> = if(prefs.getString("day","")==LocalDate.now().toString())prefs.getLong("used_bytes",0) to prefs.getInt("used_calls",0) else 0L to 0
    val remainingCalls: Int @Synchronized get() {
        if (!enabled || reserveCents <= 0) return 0
        val (bytes, calls) = usage()
        if (bytes >= dailyBytes) return 0
        val byBudget = (budgetCents - usedCents()).coerceAtLeast(0) / reserveCents
        return minOf((dailyCalls - calls).coerceAtLeast(0).toLong(), byBudget).toInt()
    }

    @Synchronized fun status(): String {
        val (bytes, calls) = usage()
        return buildJsonObject {
            put("enabled", enabled)
            put("configuration_consistent", configurationConsistent)
            put("budget_configured", budgetConfigured)
            put("configuration_state", when {
                !configurationConsistent -> "budget_conflict"
                usesSuggestedBudget -> "needs_confirmation"
                !enabled -> "disabled"
                else -> "enabled"
            })
            put("single_bytes", singleBytes)
            put("daily_bytes", dailyBytes)
            put("daily_calls", dailyCalls)
            put("used_bytes", bytes)
            put("used_calls", calls)
            put("remaining_calls", remainingCalls)
            put("remaining_bytes", (dailyBytes - bytes).coerceAtLeast(0))
            put("daily_budget_cents", budgetCents)
            put("per_call_reserve_cents", reserveCents)
            put("reserved_cents", usedCents())
            put("remaining_budget_cents", if (enabled) (budgetCents - usedCents()).coerceAtLeast(0) else 0)
            put("billing_limit", "user_estimate_reservation; vendor_actual_billing_unknown")
            if (usesSuggestedBudget) put("configuration_hint", "文件解析与云配额已预填估算值。请在设置中确认并开启。")
            else if (!configurationConsistent) put("configuration_hint", "请在设置核对预算 ≥ 单次预留 × 次数。")
        }.toString()
    }
    @Synchronized fun checkAvailable(bytes:Long){
        fun checkQuota(ok:Boolean,code:String,message:String){if(!ok)throw CloudQuotaException(code,message)}
        checkQuota(enabled,"CLOUD_QUOTA_DISABLED","云解析配额未开启；请在设置 > 文件解析与云配额中开启；未上传，未预留费用")
        val(used,calls)=usage()
        checkQuota(bytes in 1..singleBytes,"CLOUD_SINGLE_LIMIT","单次上传字节数超限：$bytes / $singleBytes B")
        checkQuota(used+bytes<=dailyBytes,"CLOUD_DAILY_BYTES_LIMIT","今日上传字节配额不足；剩余 ${(dailyBytes-used).coerceAtLeast(0)} B")
        checkQuota(calls<dailyCalls,"CLOUD_DAILY_CALLS_LIMIT","今日云解析次数配额已用尽；剩余0次")
        checkQuota(usedCents()+reserveCents<=budgetCents,"CLOUD_BUDGET_LIMIT","今日费用预留已达到预算，实际剩余0次；预算${budgetCents}分 / 单次预留${reserveCents}分。请在设置核对预算、预留和次数")
    }
    @Synchronized fun reserve(bytes:Long){
        checkAvailable(bytes);val(used,calls)=usage()
        if(!prefs.edit().putString("day",LocalDate.now().toString()).putLong("used_cents",usedCents()+reserveCents).putLong("used_bytes",used+bytes).putInt("used_calls",calls+1).commit())throw CloudQuotaException("CLOUD_RESERVATION_FAILED","配额预留失败；未上传")
    }
}
