package dev.aiharness.device

import android.content.Context
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.media.*
import dev.aiharness.core.data.security.SecretVault
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class MediaConfig(val enabled:Boolean=false,val name:String="千问AI平台",val origin:String=MediaProtocol.DEFAULT_ORIGIN,val keyRef:String="",val templates:Map<String,MediaTemplate> = MediaProtocol.presets())

@Singleton
class MediaServiceStore @Inject constructor(@ApplicationContext context:Context,private val vault:SecretVault){
    private val prefs=context.getSharedPreferences("media-service",Context.MODE_PRIVATE)
    private val taskRoot=File(context.filesDir,"media-tasks").apply{mkdirs()}
    private val mutex=Mutex()
    fun config():MediaConfig {
        val origin = prefs.getString("origin", MediaProtocol.DEFAULT_ORIGIN)!!
        val saved = prefs.getString("templates", null)?.let { raw ->
            runCatching { Json.parseToJsonElement(raw).jsonObject.mapValues { MediaTemplate.parse(it.value.jsonObject) } }.getOrNull()
        }?.takeIf { it.keys == MediaProtocol.modes } ?: MediaProtocol.presets()
        val templates = saved.mapValues { (mode, template) -> MediaProviderProfiles.effectiveDefault(origin, mode, template) }
        return MediaConfig(prefs.getBoolean("enabled",false),prefs.getString("name","千问AI平台")!!,origin,prefs.getString("key_ref","")!!,templates)
    }
    fun catalog(): MediaModelDiscovery.ModelDiscoveryResult? {
        val raw = prefs.getString("model_catalog", null) ?: return null
        return runCatching {
            val saved = Json.parseToJsonElement(raw).jsonObject
            val models = MediaModelCatalog.parse(saved) ?: return null
            MediaModelDiscovery.ModelDiscoveryResult(models, saved.s("endpoint"), saved.s("message"))
        }.getOrNull()
    }

    suspend fun saveCatalog(snapshot: MediaConfig, result: MediaModelDiscovery.ModelDiscoveryResult): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = config()
            if (snapshot.origin != current.origin || snapshot.keyRef != current.keyRef) return@withLock false
            prefs.edit().putString("model_catalog", result.json().toString()).commit()
        }
    }

    fun publicConfig():JsonObject {
        val c=config()
        val catalog = catalog()
        return buildJsonObject{
            put("enabled",c.enabled);put("name",c.name);put("origin",c.origin);put("has_key",c.keyRef.isNotBlank())
            put("templates",JsonObject(c.templates.mapValues{it.value.json()}))
            val requiresSetup = c.templates.filter { (mode, template) ->
                MediaProviderProfiles.needsServiceTemplate(c.origin, mode, MediaProviderProfiles.select(c.origin, mode, template, template.model))
            }
            put("route_setup_required", JsonArray(requiresSetup.keys.map(::JsonPrimitive)))
            put("configuration_state", when {
                !c.enabled -> "disabled"
                c.keyRef.isBlank() -> "credential_required"
                requiresSetup.size == c.templates.size -> "route_setup_required"
                else -> "configured"
            })
            put("mode_status", buildJsonObject {
                c.templates.forEach { (mode, template) ->
                    put(mode, buildJsonObject {
                        put("model", template.model)
                        put("route_configured", mode !in requiresSetup)
                        if (mode !in requiresSetup) put("submit_path", template.submitPath)
                        if (catalog != null) put("model_listed", catalog.models.any { it.id == template.model })
                    })
                }
            })
            put("model_options", buildJsonObject {
                c.templates.forEach { (mode, template) ->
                    val discovered = catalog?.models.orEmpty().filter { model ->
                        mode in model.modes && !MediaProviderProfiles.needsServiceTemplate(c.origin, mode,
                            MediaProviderProfiles.select(c.origin, mode, template, model.id))
                    }.map { it.id }
                    val selected = listOf(template.model).filter { mode !in requiresSetup }
                    val suggestions = MediaProviderProfiles.suggestedModels(c.origin, mode)
                    put(mode, JsonArray((selected + discovered + suggestions).distinct().take(64).map(::JsonPrimitive)))
                }
            })
        }
    }
    suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(!enabled || config().keyRef.isNotBlank()) { "请填写服务API Key" }
            check(prefs.edit().putBoolean("enabled", enabled).commit())
        }
    }

    suspend fun save(enabled:Boolean,name:String,origin:String,apiKey:String?,templates:String)=withContext(Dispatchers.IO){mutex.withLock{
        val address = MediaModelCatalog.address(origin)
        val endpoint = address.origin + if (address.modelsPath == "/models") address.modelsPath else address.modelsPath.removeSuffix("/models")
        val parsed=Json.parseToJsonElement(templates).jsonObject
        require(parsed.keys==MediaProtocol.modes){"模板必须包含t2i/i2i/t2v/i2v/r2v"}
        val validated = parsed.mapValues { (mode, item) ->
            MediaProviderProfiles.effectiveDefault(endpoint, mode, MediaTemplate.parse(item.jsonObject))
        }
        val previous=config()
        // A key never silently migrates to a newly typed origin.
        val sameOrigin = address.origin == MediaModelCatalog.address(previous.origin).origin
        require(sameOrigin || !enabled || !apiKey.isNullOrBlank()) { "更换服务域名时请重新填写该服务的 Key" }
        var ref=if(sameOrigin)previous.keyRef else ""
        if(apiKey!=null){if(apiKey.isBlank()){ref=""}else{ref=vault.newKeyRef();vault.put(ref,apiKey.trim())}}
        require(!enabled || ref.isNotBlank()){"请填写服务API Key"}
        val edit = prefs.edit().putBoolean("enabled", enabled).putString("name", name.trim().take(80).ifBlank { "媒体服务" })
            .putString("origin", endpoint).putString("key_ref", ref)
            .putString("templates", JsonObject(validated.mapValues { it.value.json() }).toString())
        if (endpoint != previous.origin || ref != previous.keyRef) edit.remove("model_catalog")
        check(edit.commit()) { "无法保存媒体服务" }
        // Old references may belong to still-pending durable tasks and remain in Keystore until those tasks expire.
    }}
    suspend fun updateTemplate(mode:String,template:JsonObject)=withContext(Dispatchers.IO){mutex.withLock{
        require(mode in MediaProtocol.modes)
        val validated=MediaTemplate.parse(template)
        val config=config()
        check(prefs.edit().putString("templates",JsonObject((config.templates+(mode to validated)).mapValues{it.value.json()}).toString()).commit())
    }}
    suspend fun key(ref:String):String=vault.get(ref)?.takeIf{it.isNotBlank()}?:error("媒体服务Key不存在，请重新配置")
    suspend fun saveTask(record:JsonObject)=withContext(Dispatchers.IO){mutex.withLock{
        val id=record.getValue("id").jsonPrimitive.content;require(Regex("[a-f0-9-]{36}").matches(id))
        val target=File(taskRoot,"$id.json")
        val pending=File(taskRoot,"$id-${java.util.UUID.randomUUID()}.part")
        try{
            java.io.FileOutputStream(pending).use{stream->stream.write(record.toString().toByteArray(Charsets.UTF_8));stream.fd.sync()}
            Files.move(pending.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally{if(pending.canonicalFile.parentFile==taskRoot.canonicalFile)pending.delete()}
    }}
    suspend fun task(id:String):JsonObject=withContext(Dispatchers.IO){mutex.withLock{
        require(Regex("[a-f0-9-]{36}").matches(id))
        Json.parseToJsonElement(File(taskRoot,"$id.json").readText(Charsets.UTF_8)).jsonObject
    }}
    suspend fun tasks():List<JsonObject> = withContext(Dispatchers.IO){mutex.withLock{
        taskRoot.listFiles()?.filter{it.extension=="json"}?.sortedByDescending{it.lastModified()}?.take(100)?.mapNotNull{runCatching{Json.parseToJsonElement(it.readText(Charsets.UTF_8)).jsonObject}.getOrNull()}.orEmpty()
    }}
}
