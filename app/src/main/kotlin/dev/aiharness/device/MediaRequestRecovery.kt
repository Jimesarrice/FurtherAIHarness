package dev.aiharness.device

import kotlinx.serialization.json.*

internal enum class MediaRejection {
    REQUEST_FORMAT, AUTHORIZATION, BILLING, RATE_LIMIT, CONTENT_POLICY, ACCESS_GATEWAY, UPSTREAM_ROUTE, PROVIDER_REJECTED;

    companion object {
        fun classify(http: Int?, code: String?, detail: String?): MediaRejection {
            val text = "$code $detail"
            return when {
                http in setOf(401, 403) || code in setOf("401", "403", "500004") || AUTH.containsMatchIn(text) -> AUTHORIZATION
                http == 402 || code == "402" || BILL.containsMatchIn(text) -> BILLING
                http == 429 || code == "429" || RATE.containsMatchIn(text) -> RATE_LIMIT
                http == 412 || code == "412" -> ACCESS_GATEWAY
                POLICY.containsMatchIn(text) -> CONTENT_POLICY
                http in setOf(400, 404, 405, 413, 415, 422) || code in setOf("400", "404", "405", "413", "415", "422") || FORMAT.containsMatchIn(text) -> REQUEST_FORMAT
                else -> PROVIDER_REJECTED
            }
        }

        private val AUTH = Regex("(?i)unauthorized|invalid.api.key|authentication|auth_failed|permission.denied|未登录|鉴权失败|密钥无效|没有权限")
        private val BILL = Regex("(?i)insufficient.balance|payment.required|billing|余额不足|欠费|额度不足|积分不足")
        private val RATE = Regex("(?i)rate.limit|too.many.requests|频率限制|限流")
        private val POLICY = Regex("(?i)sensitive.content|content.policy|content.filter|moderation|审核|违规|敏感内容")
        private val FORMAT = Regex("(?i)invalid[_ -](?:request|parameter|argument|payload|url\\s*\\((?:post|get)\\b)|bad_request|missing[_ -](?:required|parameter|field)|unsupported[_ -](?:format|media.type|field)|invalid json|参数(?:错误|无效|不合法)|缺少.{0,12}(?:参数|字段)|请求格式|格式不支持")
    }

    fun needsExample() = this == REQUEST_FORMAT || this == PROVIDER_REJECTED

    fun message(service: String, origin: String, model: String): String = when (this) {
        REQUEST_FORMAT -> "${service}拒绝了 $model 的接口路径或请求格式。请发送当前服务商（$origin）中该模型、该生成模式的文档链接，或粘贴去掉密钥和私有链接的调用示例。"
        PROVIDER_REJECTED -> "${service}拒绝了 $model 的请求。请在当前服务商（$origin）核对权限和服务状态；若需修正格式，可发送该模式的文档链接或脱敏示例。"
        AUTHORIZATION -> "供应商未授权这次调用，请在媒体设置或当前服务商核对 API Key 和模型权限，不要在对话中发送密钥。"
        BILLING -> "供应商计费或额度检查未通过，请在服务商核对余额和该模型额度。"
        RATE_LIMIT -> "供应商限制了请求频率，请核对并发额度。"
        ACCESS_GATEWAY -> "供应商网关拒绝了 API 连接。请在媒体设置核对接口地址和访问条件。"
        UPSTREAM_ROUTE -> "$service 的网关拒绝了 $model 的上游路由。请让供应商确认当前账号的可用接口，再重新提交。"
        CONTENT_POLICY -> "供应商内容审核未通过；请根据服务商反馈检查输入，不要用格式修正绕过审核。"
    }
}

internal fun redactProviderDiagnostic(detail: String?, key: String): String? = detail?.let {
    val withoutKey = if (key.isBlank()) it else it.replace(key, "[已隐藏凭证]")
    withoutKey.replace(Regex("(?i)(?:https?://|data:)[^\\s\\\"'<>]+"), "[已隐藏地址或素材]")
        .replace(Regex("(?i)bearer\\s+[^\\s,;]+"), "[已隐藏凭证]")
        .replace(Regex("(?i)\\b(?:sk-|eyJ)[A-Za-z0-9._-]{12,}"), "[已隐藏凭证]")
        .replace(Regex("[A-Za-z0-9_+/-]{64,}={0,2}"), "[已隐藏长值]")
        .replace(Regex("[\\p{Cc}\\p{Cf}]"), " ").take(300).trim().ifEmpty { null }
}

internal fun safeIdentifier(value: String?, key: String, limit: Int): String? = value?.takeIf {
    it.length in 1..limit && it.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in "-_.:" } &&
        (key.isBlank() || key !in it) && !it.startsWith("sk-", ignoreCase = true) && !it.startsWith("eyJ")
}

internal fun providerErrorCode(response: JsonObject?, key: String): String? = response?.let { root ->
    providerValues(root, "error.code", "task.error.code", "base_resp.status_code", "code")
        .mapNotNull { safeIdentifier(it, key, 48) }
        .firstOrNull { !it.equals("success", true) && it !in setOf("0", "200") }
}

internal fun providerRequestId(response: JsonObject?, key: String): String? = response?.let { root ->
    providerValues(root, "request_id", "requestId", "error.request_id", "error.requestId")
        .mapNotNull { safeIdentifier(it, key, 128) }.firstOrNull()
}

internal fun providerErrorDetail(response: JsonObject): String? =
    providerValues(response, "error.message", "task.error.message", "base_resp.status_msg", "message", "msg", "detail")
        .firstOrNull { it.isNotBlank() }?.take(1500)

private fun providerValues(response: JsonObject, vararg paths: String): Sequence<String> {
    val roots = listOfNotNull(response, response["data"] as? JsonObject, response["result"] as? JsonObject)
    return paths.asSequence().flatMap { path -> roots.asSequence().flatMap { root ->
        dev.aiharness.agent.media.MediaProtocol.values(root, path).asSequence()
    } }.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}
