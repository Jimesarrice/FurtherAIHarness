package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.*

/**
 * web_search 内置工具（计划书 §4.6、08 分册 §1，R14）。
 *
 * 统一接口多后端（模型无感知）；搜索预算守卫（≤5 次/任务 + 注入 token 上限）；
 * 结果带 [n] 引用编号供来源卡片。后端用真实官方端点，**禁代理替换**（URL 纪律）。
 * 只读但消费预算 → 非并发安全（独占）。
 */
class WebSearchTool(
    private val backend: SearchBackend,
    private val budget: SearchBudget,
) {
    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "web_search",
            description = "搜索互联网，默认3条精简摘要；max_results最多10。language=auto|zh|en，domains限定域名、exclude_domains排除域名。语言按标题/摘要字符启发式过滤，非供应商语言保证。",
            parametersJson = """{"type":"object","properties":{"query":{"type":"string"},"max_results":{"type":"integer","default":3},"language":{"type":"string","enum":["auto","zh","en"]},"domains":{"type":"array","items":{"type":"string"}},"exclude_domains":{"type":"array","items":{"type":"string"}},"time_range":{"type":"string","enum":["day","week","month","year"]}},"required":["query"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = false,
        executor = ToolExecutor { args -> run(args) },
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = try {
            json.parseToJsonElement(argumentsJson).jsonObject
        } catch (_: Exception) {
            return ToolResult("搜索失败：参数非法 JSON", isError = true)
        }
        val query = obj["query"]?.jsonPrimitive?.content
            ?: return ToolResult("搜索失败：缺少 query 参数", isError = true)
        val maxResults = (obj["max_results"]?.jsonPrimitive?.intOrNull ?: 3).coerceIn(1,10)
        val language=obj["language"]?.jsonPrimitive?.content?:if(query.any{it.code in 0x4e00..0x9fff})"zh" else "auto"
        if(language !in setOf("auto","zh","en"))return ToolResult("SEARCH_LANGUAGE_INVALID：language须为auto/zh/en",true)
        fun domains(key:String):List<String> = (obj[key] as? JsonArray)?.map{it.jsonPrimitive.content.lowercase().trim().removePrefix("www.")}.orEmpty().also{require(it.size<=10 && it.all{d->d.length<=253 && Regex("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\\.[a-z]{2,63}").matches(d)}){"SEARCH_DOMAIN_INVALID：请填写域名，不含URL或路径"}}
        val allowed:List<String>;val excluded:List<String>
        try{allowed=domains("domains");excluded=domains("exclude_domains")}catch(e:Exception){return ToolResult(e.message?:"SEARCH_DOMAIN_INVALID",true)}
        val filteredQuery=query+if(allowed.isNotEmpty())" ("+allowed.joinToString(" OR "){"site:$it"}+")" else ""
        val timeRange = obj["time_range"]?.jsonPrimitive?.content

        val privacy = dev.aiharness.core.engine.OutboundPrivacy.active()
        val before = privacy?.approvedRequests
        if (!budget.tryConsumeSearch()) return ToolResult(budget.exhaustedMessage(), isError = true)
        return try {
            val outcome = backend.searchWithOutcome(filteredQuery, if(language!="auto" || allowed.isNotEmpty() || excluded.isNotEmpty())10 else maxResults, timeRange)
            fun matches(host:String,domains:List<String>)=domains.any{host==it || host.endsWith(".$it")}
            val results=outcome.results.filter{result->val uri=runCatching{java.net.URI(result.url)}.getOrNull();val host=uri?.host?.lowercase().orEmpty();val text=result.title+result.snippet
                uri?.scheme in setOf("http","https") && (allowed.isEmpty()||matches(host,allowed)) && !matches(host,excluded) && when(language){"zh"->text.any{it.code in 0x4e00..0x9fff};"en"->text.count{it.code in 0x4e00..0x9fff}*5<text.count{it.isLetter()};else->true}
            }.distinctBy{SearchResultProcessor.normalizeUrl(it.url)}.take(maxResults).map{it.copy(title=it.title.take(200),snippet=it.snippet.take(600))}
            if (results.isEmpty()) return ToolResult("未找到符合语言/域名过滤条件的结果。可调整language=auto或域名后重试。")
            val text = buildString {
                append("搜索来源：").append(sourceLabel(outcome.backendId))
                outcome.note?.let { append("（").append(it).append("）") }
                append("\n\n")
                append("过滤：language=$language（字符启发式），domains=${allowed.joinToString().ifBlank{"不限"}}\n\n")
                append(formatResults(results))
            }
            if (!budget.tryConsumeTokens(text)) return ToolResult(budget.exhaustedMessage(), isError = true)
            ToolResult(text)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: dev.aiharness.core.engine.OutboundPrivacyDenied) {
            if (privacy != null && privacy.approvedRequests == before) budget.refundUnsentSearch()
            throw e
        }
        catch (e: PublicSearchFailure) { ToolResult("搜索失败：${e.message}", isError = true) }
        catch (e: Exception) {
            ToolResult("搜索失败：${e.message ?: e.toString()}（检查后端可达/key，或切换搜索服务）", isError = true)
        }
    }

    private fun sourceLabel(id: String): String = when {
        id == "bing" -> "必应"
        id == "baidu" -> "百度"
        "local" in id -> "本地代理"
        "deepseek" in id -> "DeepSeek 搜索 API"
        "tavily" in id -> "Tavily API"
        "brave" in id -> "Brave API"
        "bocha" in id -> "博查 API"
        "searxng" in id -> "SearXNG"
        else -> id
    }

    private fun formatResults(results: List<SearchResult>): String =
        results.mapIndexed { i, r ->
            buildString {
                append("[${i + 1}] ${r.title}\n${r.url}\n${r.snippet}")
                if (r.publishedDate != null) append("\n发布日期：${r.publishedDate}")
            }
        }.joinToString("\n\n")
}