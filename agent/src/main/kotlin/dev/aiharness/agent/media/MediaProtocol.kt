package dev.aiharness.agent.media

import java.net.URI
import kotlinx.serialization.json.*

data class MediaTemplate(
    val model:String,
    val submitPath:String,
    val body:JsonObject,
    val async:Boolean=false,
    val taskPath:String="/api/v1/tasks/{task_id}",
    val taskIdPath:String="output.task_id",
    val statusPath:String="output.task_status",
    val resultPaths:List<String> = listOf("output.choices.message.content.image","output.results.url","output.video_url","data.url"),
    val dashScopeAsync:Boolean=async && submitPath.startsWith("/api/v1/services/aigc/"),
    val parametersAtRoot:Boolean=false,
) {
    fun json()=buildJsonObject {
        put("model",model);put("submit_path",submitPath);put("async",async);put("body",body)
        put("task_path",taskPath);put("task_id_path",taskIdPath);put("status_path",statusPath)
        put("result_paths",JsonArray(resultPaths.map(::JsonPrimitive)))
        if (async || dashScopeAsync) put("dashscope_async", dashScopeAsync)
        if(parametersAtRoot) put("parameters_at_root",true)
    }
    companion object {
        fun parse(raw:JsonObject):MediaTemplate {
            fun string(name:String,default:String="")=raw[name]?.jsonPrimitive?.content?:default
            val async = (raw["async"] as? JsonPrimitive)?.booleanOrNull ?: false
            val submitPath = string("submit_path")
            val result = MediaTemplate(
                string("model"), submitPath, raw["body"]?.jsonObject ?: error("缺少body"), async,
                string("task_path", "/api/v1/tasks/{task_id}"), string("task_id_path", "output.task_id"),
                string("status_path", "output.task_status"),
                (raw["result_paths"] as? JsonArray)?.map { it.jsonPrimitive.content }
                    ?: listOf("output.choices.message.content.image", "output.results.url", "output.video_url", "data.url"),
                (raw["dashscope_async"] as? JsonPrimitive)?.booleanOrNull ?: (async && submitPath.startsWith("/api/v1/services/aigc/")),
                (raw["parameters_at_root"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
            require(result.model.isNotBlank() && result.model.length<=200)
            MediaProtocol.path(result.submitPath)
            MediaProtocol.path(result.taskPath.replace("{task_id}","id"))
            require(result.body.toString().length<=128*1024 && result.resultPaths.size<=20)
            return result
        }
    }
}

object MediaProtocol {
    val modes=setOf("t2i","i2i","t2v","r2v","i2v")
    const val DEFAULT_ORIGIN="https://maas.qianwenaiapi.com"
    internal const val SEEDANCE_REFERENCE_CONTENT = "\$seedance_reference_content"
    fun origin(raw:String):String {
        val uri=URI(raw.trim())
        require(uri.scheme=="https" && !uri.host.isNullOrBlank() && uri.rawUserInfo==null && uri.rawQuery==null && uri.rawFragment==null && uri.path.orEmpty() in setOf("","/")){"请输入HTTPS服务根地址，例如 https://maas.qianwenaiapi.com；API路径在模板中设置"}
        return raw.trim().trimEnd('/')
    }
    fun path(value:String):String {
        val uri=URI(value)
        require(value.startsWith('/') && !value.startsWith("//") && !value.contains('\\') && uri.scheme==null && uri.host==null && uri.rawFragment==null && !value.contains("..")){"接口路径必须是服务内的绝对路径"}
        return value
    }
    fun values(root:JsonElement,path:String):List<JsonElement> {
        fun find(node:JsonElement,parts:List<String>):List<JsonElement> {
            if(parts.isEmpty())return if(node is JsonArray)node.flatMap{find(it,emptyList())}else listOf(node)
            if (node is JsonArray) {
                val index = parts.first().takeIf { it.all(Char::isDigit) }?.toIntOrNull()
                if (index != null) return node.getOrNull(index)?.let { find(it, parts.drop(1)) }.orEmpty()
                return node.flatMap { find(it, parts) }
            }
            return (node as? JsonObject)?.get(parts.first())?.let{find(it,parts.drop(1))}.orEmpty()
        }
        return find(root,path.split('.').filter{it.isNotBlank()})
    }
    fun replace(template:JsonElement,variables:Map<String,JsonElement>):JsonElement=when(template){
        is JsonObject -> JsonObject(template.mapValues{replace(it.value,variables)})
        is JsonArray -> JsonArray(template.map{replace(it,variables)})
        is JsonPrimitive -> if(template.isString && template.content.startsWith('$'))variables[template.content.drop(1)]?:template else template
        else -> template
    }
    fun body(mode:String,template:MediaTemplate,prompt:String,images:List<String>,references:JsonArray,parameters:JsonObject,override:JsonObject?=null):JsonObject {
        require(mode in modes && prompt.isNotBlank() && prompt.length<=10000)
        require(images.size<=10 && references.size<=10)
        if(override==null && (mode=="i2i" || mode=="i2v"))require(images.isNotEmpty()){"${mode}需要参考图片"}
        if(override==null && mode=="r2v")require(references.isNotEmpty()){"r2v需要参考媒体"}
        images.forEach{require(it.startsWith("https://") || it.startsWith("data:image/")){"参考图片须为HTTPS URL或data:image；本地图片通过images路径字段读取后编码"}}
        val content=JsonArray(images.map{buildJsonObject{put("image",it)}}+buildJsonObject{put("text",prompt)})
        val variables = mutableMapOf<String,JsonElement>(
            "model" to JsonPrimitive(template.model), "prompt" to JsonPrimitive(prompt),
            "image" to JsonPrimitive(images.firstOrNull().orEmpty()), "images" to JsonArray(images.map(::JsonPrimitive)),
            "image_or_images" to if(images.size==1) JsonPrimitive(images.first()) else JsonArray(images.map(::JsonPrimitive)),
            "content" to content, "references" to references, "parameters" to parameters,
        )
        if (override==null && template.body["content"]==JsonPrimitive("\$h3_content")) {
            require(prompt.length<=7000 && (mode!="i2v" || images.size in 1..2)) { "MiniMax H3 图生视频支持一张首帧或首尾两帧" }
            variables["h3_content"] = buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", prompt) })
                images.takeIf { mode == "i2v" }.orEmpty().forEachIndexed { index, image ->
                    add(h3Part("image", if(index==0) "first_frame" else "last_frame", image))
                }
                if (mode == "r2v") references.forEach { reference ->
                    val item = reference.jsonObject
                    val role = item.getValue("type").jsonPrimitive.content.let { if(it=="driving_audio") "reference_audio" else it }
                    require(role in setOf("reference_image", "reference_video", "reference_audio")) { "H3 参考生视频仅接受参考图、视频和音频" }
                    add(h3Part(role.substringAfter("reference_"), role, item.getValue("url").jsonPrimitive.content))
                }
            }
        }
        if (override == null && template.body["content"] == JsonPrimitive(SEEDANCE_REFERENCE_CONTENT)) {
            require(mode == "r2v" && images.isEmpty() && references.isNotEmpty()) {
                "参考生视频请在 references 中提供参考图、视频或音频。"
            }
            variables[SEEDANCE_REFERENCE_CONTENT.drop(1)] = buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", prompt) })
                references.forEach { reference ->
                    val item = reference.jsonObject
                    val role = item.getValue("type").jsonPrimitive.content
                    require(role in setOf("reference_image", "reference_video", "reference_audio")) {
                        "Seedance 参考生视频仅接受 reference_image、reference_video 或 reference_audio。"
                    }
                    val url = item.getValue("url").jsonPrimitive.content
                    val uri = runCatching { URI(url) }.getOrNull()
                    require(uri?.scheme == "https" && uri.host != null && uri.rawUserInfo == null) {
                        "杭州 AI Store 参考素材需要服务能够访问的 HTTPS 链接。"
                    }
                    val field = role.removePrefix("reference_") + "_url"
                    add(buildJsonObject {
                        put("type", field)
                        put(field, buildJsonObject { put("url", url) })
                        put("role", role)
                    })
                }
            }
        }
        val base = override ?: replace(template.body,variables).jsonObject.let { rendered ->
            if (!template.parametersAtRoot) rendered else {
                require(parameters.keys.none { it in rendered }) { "parameters 不可覆盖模型、提示词或参考素材" }
                JsonObject(rendered + parameters)
            }
        }
        require(base.toString().length<=24*1024*1024){"请求体超过24MB限制"}
        return base
    }
    private fun h3Part(kind: String, role: String, url: String) = buildJsonObject {
        val field = "${kind}_url"
        put("type", field)
        put(field, buildJsonObject { put("url", url) })
        put("role", role)
    }
    fun validateModel(value:String):String = value.trim().also {
        require(it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,199}"))){"模型 ID 无效；请填写供应商使用的精确 ID"}
    }

    fun models(mode:String):List<String> = when(mode){
        "t2i", "i2i" -> listOf("qwen-image-3.0", "qwen-image-3.0-pro", "qwen-image-2.1-pro", "qwen-image-2.1-turbo")
        "t2v" -> listOf("wan2.6-t2v", "wan2.7-t2v", "wan3.0-video")
        "i2v" -> listOf("wan2.6-i2v-flash", "wan2.7-i2v", "wan2.7-i2v-2026-06-12", "wan3.0-video")
        "r2v" -> listOf("wan2.7-r2v-2026-06-12", "wan2.6-r2v-flash", "wan2.7-r2v")
        else -> emptyList()
    }

    fun selectModel(mode:String, current:MediaTemplate, model:String, usePresets:Boolean):MediaTemplate {
        val id=validateModel(model)
        if(id==current.model)return current
        val known=presets().getValue(mode)
        if(usePresets && current==variant(mode,known,current.model))return variant(mode,known,id)
        return current.copy(model=id)
    }

    private fun variant(mode:String,base:MediaTemplate,model:String):MediaTemplate {
        if(mode!="i2v" || !(model.startsWith("wan2.7-") || model.startsWith("wan3.")))return base.copy(model=model)
        val input=buildJsonObject {
            put("prompt", "\$prompt")
            put("media", buildJsonArray { add(buildJsonObject{put("type","first_frame");put("url","\$image")}) })
        }
        return base.copy(model=model,body=JsonObject(base.body+("input" to input)))
    }

    fun presets():Map<String,MediaTemplate> {
        fun obj(text:String)=Json.parseToJsonElement(text).jsonObject
        val image="/api/v1/services/aigc/multimodal-generation/generation"
        val video="/api/v1/services/aigc/video-generation/video-synthesis"
        val multimodal=obj("""{"model":"${'$'}model","input":{"messages":[{"role":"user","content":"${'$'}content"}]},"parameters":"${'$'}parameters"}""")
        val plain=obj("""{"model":"${'$'}model","input":{"prompt":"${'$'}prompt"},"parameters":"${'$'}parameters"}""")
        val firstFrame=obj("""{"model":"${'$'}model","input":{"prompt":"${'$'}prompt","img_url":"${'$'}image"},"parameters":"${'$'}parameters"}""")
        val reference=obj("""{"model":"${'$'}model","input":{"prompt":"${'$'}prompt","media":"${'$'}references"},"parameters":"${'$'}parameters"}""")
        return linkedMapOf("t2i" to MediaTemplate("qwen-image-3.0",image,multimodal),"i2i" to MediaTemplate("qwen-image-3.0",image,multimodal),"t2v" to MediaTemplate("wan2.6-t2v",video,plain,true),"i2v" to MediaTemplate("wan2.6-i2v-flash",video,firstFrame,true),"r2v" to MediaTemplate("wan2.7-r2v-2026-06-12",video,reference,true))
    }
}
