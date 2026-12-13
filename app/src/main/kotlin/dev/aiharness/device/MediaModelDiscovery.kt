package dev.aiharness.device

import dev.aiharness.agent.media.MediaModel
import dev.aiharness.agent.media.MediaModelCatalog
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

@Singleton
class MediaModelDiscovery @Inject constructor(private val store: MediaServiceStore, private val http: MediaHttpClient) {
    suspend fun discover(): ModelDiscoveryResult {
        val config = store.config()
        if (config.keyRef.isBlank()) return ModelDiscoveryResult(message = "请先保存媒体服务地址和 API Key")
        val address = MediaModelCatalog.address(config.origin)
        val key = store.key(config.keyRef)
        var failure = "供应商没有返回模型列表"
        for (path in MediaModelCatalog.paths(address.origin, address.modelsPath)) {
            val endpoint = address.origin + path
            try {
                val response = withTimeoutOrNull(25_000) { http.json(endpoint, key) }
                if (response == null) {
                    failure = "模型列表请求超时"
                    continue
                }
                val models = MediaModelCatalog.parse(response)
                if (models != null) {
                    val result = ModelDiscoveryResult(models, endpoint, "已拉取 ${models.size} 个模型")
                    if (store.saveCatalog(config, result)) return result
                    return ModelDiscoveryResult(message = "媒体服务配置已变更，请刷新模型")
                }
                failure = "模型列表响应格式无法识别"
                val code = (response["code"] as? JsonPrimitive)?.intOrNull
                if (code == 401 || code == 403) {
                    failure = "模型列表鉴权失败（$code）"
                    break
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: MediaHttpException) {
                failure = "模型列表 HTTP ${error.status}"
                if (error.status in setOf(401, 403, 412, 429)) break
            } catch (error: MediaTransportException) {
                failure = error.problem.description
                if (error.beforeUpload) break
            } catch (_: Exception) {
                failure = "模型列表连接失败或响应不是 JSON"
            }
        }
        return ModelDiscoveryResult(message = "自动拉取失败：$failure。可手工填写模型 ID。")
    }

    data class ModelDiscoveryResult(
        val models: List<MediaModel> = emptyList(),
        val endpoint: String = "",
        val message: String = "",
    ) {
        fun json() = buildJsonObject {
            put("endpoint", endpoint);put("message", message);put("models", JsonArray(models.map { it.json() }))
        }
    }
}
