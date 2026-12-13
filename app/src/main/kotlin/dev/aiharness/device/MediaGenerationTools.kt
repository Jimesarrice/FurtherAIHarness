package dev.aiharness.device

import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.core.engine.LocalContentSource
import android.content.Context
import android.os.Environment
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import dev.aiharness.agent.media.*
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

@Singleton
class MediaGenerationTools @Inject constructor(
    @ApplicationContext private val context:Context,
    val store:MediaServiceStore,
    private val http:MediaHttpClient,
    private val capabilities:CapabilityBroker,
) {
    private data class RequestPreview(val signature: String, val atNanos: Long)
    private val requestPreviews = LinkedHashMap<Pair<String, String>, RequestPreview>()
    private val locks=ConcurrentHashMap<String,Mutex>()
    private val generatedRoot = File(context.filesDir.canonicalFile, "agent-files/generated")
    private val generatedFiles = GeneratedMediaFiles(generatedRoot)
    private val fs=SafeFileSystem(File(context.filesDir,"agent-files"),writableRoots={if(capabilities.granted("files"))listOf(Environment.getExternalStorageDirectory())else emptyList()},readOnlyRoots={listOf(File(context.cacheDir,"chat-attachments"))})

    private fun definition(name:String,description:String,params:String,read:Boolean=true,level:Int=0,run:suspend(JsonObject,ToolExecutionContext)->ToolResult)=ToolDefinition(
        ToolSchema(name,description,params),read,false,object:ToolExecutor{
            override suspend fun execute(argumentsJson:String)=executeWithContext(argumentsJson,ToolInvoker{_,_->error("无嵌套工具")},ToolExecutionContext())
            override suspend fun executeWithContext(argumentsJson:String,invoker:ToolInvoker,context:ToolExecutionContext)=withContext(Dispatchers.IO){run(dev.aiharness.core.engine.ToolArguments.parseObject(argumentsJson),context)}
        },approvalLevel={level},approvalSummary={raw->
            val args=dev.aiharness.core.engine.ToolArguments.parseObject(raw)
            val summary = if (name == "media_generate") requestPreview(prepare(args)).toString().take(3500)
                else previewBody(args).toString().take(3500)
            "$description\n$summary"
        },
    )
    val definitions get()=listOf(
        definition("media_service_info","读取媒体服务、各模式默认模型和已知模型选项；不返回API Key，不联网。","""{"type":"object","properties":{}}"""){_,_->ToolResult(store.publicConfig().toString())},
        definition("media_request_preview","预览实际媒体请求，不联网。使用 request_template 时，生成必须使用同一轮预览过的参数。",GENERATE){args,context->
            val prepared=prepare(args)
            validateRepair(args, context, prepared)
            if ("request_template" in args) rememberPreview(args, context, prepared)
            ToolResult(requestPreview(prepared).toString())
        },
        definition("media_template_update","更新指定模式的接口模板，仅保存不发起生成；普通按次指定模型应使用media_generate的model，不要改默认设置。","""{"type":"object","properties":{"mode":{"type":"string","enum":["t2i","i2i","t2v","r2v","i2v"]},"template":{"type":"object"}},"required":["mode","template"]}""",false,2){args,_->
            store.updateTemplate(args.s("mode"),args.getValue("template").jsonObject)
            ToolResult(buildJsonObject{put("saved",true);put("mode",args.s("mode"))}.toString())
        },
        definition("media_generate","按用户指定的mode、model、prompt、parameters向配置的媒体服务提交一次生成（可能计费）。先预览核对。同步成功会附上本地预览；异步用media_task，不盲目重提。",GENERATE,false,3){args,context->present(submit(args,context),context)},
        definition("media_task", "查询原任务，不重新生成。查询接口不匹配时，按供应商文档传 query_template 修正路径和回执字段，继续查询同一个远端任务。", QUERY, true) { args, context ->
            val id = args.s("id")
            val correction = args["query_template"]?.jsonObject
            if (id.isBlank()) {
                require(correction == null) { "修正查询需要指定本地任务 ID" }
                ToolResult(JsonArray(store.tasks().map(::publicTask)).toString(), localSources = accountSources)
            } else present(refresh(id, args.i("wait_seconds").coerceIn(0,30), correction, context), context)
        },
        definition("media_download","下载成功任务第index个结果（默认0）并在本聊天显示图片或视频；已下载时复用本机文件。不重新生成，不发送API Key。","""{"type":"object","properties":{"id":{"type":"string"},"index":{"type":"integer","minimum":0}},"required":["id"]}""",false,2){args,_->
            val result=download(args.s("id"),args.i("index"))
            ToolResult(buildJsonObject {
                put("id", args.s("id")); put("index", args.i("index"))
            }.toString(), media = listOfNotNull(asMedia(result)), localSources = accountSources)
        },
    )
    private data class Prepared(val mode:String,val config:MediaConfig,val template:MediaTemplate,val model:String,val body:JsonObject,val sources:Set<LocalContentSource>)

    internal fun approvalFingerprint(raw: String): String {
        val args = Json.parseToJsonElement(raw).jsonObject
        return requestSignature(args, prepare(args))
    }

    private fun requestSignature(args: JsonObject, prepared: Prepared): String {
        val payload = buildJsonObject {
            put("origin", prepared.config.origin)
            put("key_ref", prepared.config.keyRef)
            put("mode", prepared.mode)
            put("repair_of", args.s("repair_of"))
            put("template", prepared.template.json())
            put("body", prepared.body)
        }
        val bytes = canonicalJson(payload).toString().toByteArray(Charsets.UTF_8)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    private fun canonicalJson(node: JsonElement): JsonElement = when (node) {
        is JsonObject -> JsonObject(node.toSortedMap().mapValues { canonicalJson(it.value) })
        is JsonArray -> JsonArray(node.map(::canonicalJson))
        else -> node
    }

    private fun rememberPreview(args: JsonObject, context: ToolExecutionContext, prepared: Prepared) {
        if (context.sessionId.isBlank() || context.turnId.isBlank()) return
        val preview = RequestPreview(requestSignature(args, prepared), System.nanoTime())
        synchronized(requestPreviews) {
            requestPreviews[context.sessionId to context.turnId] = preview
            if (requestPreviews.size > 64) requestPreviews.remove(requestPreviews.keys.first())
        }
    }

    private fun requirePreview(args: JsonObject, context: ToolExecutionContext, prepared: Prepared) {
        val scope = context.sessionId to context.turnId
        val signature = requestSignature(args, prepared)
        synchronized(requestPreviews) {
            val preview = requestPreviews[scope]
            require(preview?.signature == signature && System.nanoTime() - preview.atNanos < 900_000_000_000L) {
                "请在本轮先用 media_request_preview 预览这组修正参数，再使用完全相同的参数提交。"
            }
            requestPreviews.remove(scope)
        }
    }

    private fun secretFields(value: JsonElement): Boolean = when (value) {
        is JsonObject -> value.any { (key, item) ->
            key.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z]"), "") in SECRET_FIELDS || secretFields(item)
        }
        is JsonArray -> value.any(::secretFields)
        else -> false
    }

    private fun credentialQuery(path: String): Boolean = path.substringAfter('?', "").split('&').any { param ->
        param.substringBefore('=').lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z]"), "") in SECRET_FIELDS
    }

    private fun containsValue(value: JsonElement, model: String, field: String): Boolean = when (value) {
        is JsonObject -> value.entries.any { (key, item) -> key == field && item == JsonPrimitive(model) || containsValue(item, model, field) }
        is JsonArray -> value.any { containsValue(it, model, field) }
        else -> false
    }

    private fun image(value:String):String {
        if(value.startsWith("https://") || value.startsWith("data:image/"))return value
        val file=fs.resolve(value);require(file.isFile && file.length()<=8*1024*1024){"参考图必须是8MB以内的图片"}
        val mime=ChatMedia.mimeForName(file.name)?.takeIf{it in setOf("image/png","image/jpeg","image/webp","image/bmp","image/gif")}?:error("不支持的参考图片格式")
        return "data:$mime;base64,"+Base64.encodeToString(file.readBytes(),Base64.NO_WRAP)
    }

    private fun modelFor(config:MediaConfig,args:JsonObject):MediaTemplate {
        val mode=args.s("mode")
        val current = config.templates[mode] ?: error("不支持的生成模式")
        val model = args.s("model", current.model)
        val example = args["request_template"]
        if (example == null) {
            val selected = MediaProviderProfiles.select(config.origin, mode, current, model)
            require(!MediaProviderProfiles.needsServiceTemplate(config.origin, mode, selected)) {
                "当前服务没有为 ${selected.model} 配置 $mode 接口。请从已发现的模型中选择有对应接口的模型，或导入服务商文档。"
            }
            return selected
        }
        require(example is JsonObject) { "request_template 必须是 JSON 对象" }
        require("body" !in args) { "request_template 与完整 body 只能选择一种" }
        require(example.keys.all { it in REQUEST_TEMPLATE_FIELDS }) { "request_template 只接受路径、请求体和回执字段" }
        val template = MediaTemplate.parse(JsonObject(example + ("model" to JsonPrimitive(MediaProtocol.validateModel(model)))))
        require(!secretFields(template.body) && !credentialQuery(template.submitPath) && !credentialQuery(template.taskPath)) {
            "请从示例中删除凭证、鉴权字段与私有链接"
        }
        return template
    }

    private fun prepare(args:JsonObject):Prepared {
        val config=store.config();check(config.enabled){"请在设置→图片与视频生成配置并启用媒体服务"}
        val mode=args.s("mode");val template=modelFor(config,args)
        val inputs=(args["images"] as? JsonArray).orEmpty();val references=(args["references"] as? JsonArray).orEmpty()
        require(inputs.size<=10 && references.size<=10){"参考媒体最多10项"}
        val images=inputs.map{ image(it.jsonPrimitive.content) }
        val refs=JsonArray(references.map{element->
            val ref=element.jsonObject;val type=ref.s("type")
            require(type in setOf("reference_image","reference_video","first_frame","last_frame","driving_audio","reference_audio"))
            val url=if(type.endsWith("image") || type.endsWith("frame"))image(ref.s("url"))else ref.s("url").also{require(it.startsWith("https://"))}
            JsonObject(ref+("url" to JsonPrimitive(url)))
        })
        val defaults = if ("request_template" in args && template.parametersAtRoot) buildJsonObject { }
            else MediaProviderProfiles.defaults(mode, template)
        val parameters=args["parameters"] as? JsonObject
        val override=args["body"] as? JsonObject
        if(parameters!=null && override!=null)require(parameters==override["parameters"]){"parameters 与完整 body 不一致；请只提供一种形式，或使用完全相同的 parameters"}
        val effectiveParameters = if (template.parametersAtRoot) JsonObject(defaults + parameters.orEmpty()) else parameters ?: defaults
        if (override == null && MediaProviderProfiles.usesHangzhouSeedancePreset(config.origin, mode, template)) {
            if (mode == "t2v") require(images.isEmpty() && refs.isEmpty()) {
                "文生视频不接受参考素材，请选图生视频或参考生视频。"
            }
            if (mode == "i2v") {
                val frame = images.singleOrNull()?.let { runCatching { URI(it) }.getOrNull() }
                require(frame?.scheme == "https" && frame.host != null && frame.rawUserInfo == null && refs.isEmpty()) {
                    "杭州 AI Store 首帧图生视频需要一张可公开读取的 HTTPS 首帧。"
                }
                require("ratio" !in effectiveParameters && "resolution_ratio" !in effectiveParameters) {
                    "首帧图生视频沿用图片比例，请省略 ratio 和 resolution_ratio。"
                }
            }
        }
        val body=MediaProtocol.body(mode,template,args.s("prompt"),images,refs,effectiveParameters,override)
        if (mode == "i2v" && MediaProviderProfiles.isHangzhouWan(config.origin, template.submitPath)) {
            val frame = runCatching { URI(body.s("img_url")) }.getOrNull()
            require(images.size <= 1 && frame?.scheme == "https" && frame.host != null && frame.rawUserInfo == null) {
                "杭州 AI Store 万相图生视频需要一张可公开读取的 HTTPS 首帧。可使用同一供应商生图返回的链接。"
            }
        }
        val actual=(body["model"] as? JsonPrimitive)?.takeIf{it.isString}?.contentOrNull
        if ("request_template" in args) {
            require(!secretFields(body)) { "请求体不能携带鉴权字段" }
            require(actual == template.model || actual == null && containsValue(body, template.model, "model")) {
                "示例请求须使用用户指定的模型，请通过 \$model 注入"
            }
        } else if ("model" in args) require(actual == template.model) {
            "实际请求体的 model 与指定模型不一致；请用 \$model 模板或传入一致的 body.model"
        }
        val sources = if ("request_template" in args || containsMediaReference(body)) setOf(LocalContentSource.MEDIA) else emptySet()
        return Prepared(mode,config,template,actual?:template.model,body,sources)
    }

    private fun containsMediaReference(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.values.any(::containsMediaReference)
        is JsonArray -> element.any(::containsMediaReference)
        is JsonPrimitive -> element.isString && element.content.trim().let { value ->
            // This is the substituted payload, not the tool's input fields. Text may itself include a reference.
            "data:" in value.lowercase() || "https://" in value.lowercase() || "http://" in value.lowercase() ||
                "file:" in value.lowercase() || "content://" in value.lowercase() ||
                value.startsWith('/') || value.matches(Regex("[A-Za-z]:[\\/].*")) ||
                value.length >= 128 && value.all { it.isLetterOrDigit() || it in "+/=_-" }
        }
    }

    private suspend fun validateRepair(args: JsonObject, context: ToolExecutionContext, prepared: Prepared) {
        val repairOf = args.s("repair_of")
        if ("repair_of" !in args) return
        require(repairOf.isNotBlank() && "request_template" in args && context.userText.isNotBlank()) {
            "请在当前对话提供脱敏示例，并指定要修正的失败任务。"
        }
        val failed = store.task(repairOf)
        val rejection = rejectionFor(failed, failed.i("http_status").takeIf { it > 0 }, failed.s("error_code"), failed.s("provider_detail"))
        require(context.sessionId.isNotBlank() && failed.s("session_id") == context.sessionId &&
            context.turnId.isNotBlank() && failed.s("turn_id") != context.turnId &&
            failed.s("status") == "FAILED" && failed.s("remote_id").isBlank() &&
            (failed.s("failure_type") in setOf("REQUEST_FORMAT", "PROVIDER_REJECTED", "UPSTREAM_ROUTE") ||
                failed.s("failure_type").isBlank() && rejection.needsExample()) &&
            failed.s("origin") == MediaModelCatalog.address(prepared.config.origin).origin &&
            failed.s("model") == prepared.model && failed.s("mode") == prepared.mode) {
            "修正请求须在新的用户回合匹配本对话中未受理的同模型、同模式任务。已有远端任务请先查询。"
        }
    }

    private suspend fun submit(args: JsonObject, context: ToolExecutionContext): JsonObject {
        require(OutboundPrivacy.active() == null || "body" !in args) {
            "在线对话无法核验完整 body 的参考素材。请使用 images、references 和已配置模板。"
        }
        val prepared = prepare(args)
        validateRepair(args, context, prepared)
        val id = UUID.randomUUID().toString()
        val sessionId = context.sessionId
        val origin = MediaModelCatalog.address(prepared.config.origin).origin
        val initial=buildJsonObject {
            put("id",id);put("mode",prepared.mode);put("model",prepared.model);put("provider",prepared.config.name)
            put("origin",origin);put("key_ref",prepared.config.keyRef);put("template",prepared.template.json())
            put("submit_path", prepared.template.submitPath)
            args.s("repair_of").takeIf { it.isNotBlank() }?.let { put("repair_of", it) }
            if (sessionId.isNotBlank()) put("session_id", sessionId)
            if (context.turnId.isNotBlank()) put("turn_id", context.turnId)
            put("status","SUBMITTING");put("created_at",System.currentTimeMillis())
        }
        val key = store.key(prepared.config.keyRef)
        if ("request_template" in args) requirePreview(args, context, prepared)
        val submitUrl = origin + prepared.template.submitPath
        OutboundPrivacy.check(OutboundRecipient.endpoint("media_generate", submitUrl, prepared.config.keyRef, key),
            fingerprint(prepared.body.toString()), prepared.sources)
        store.saveTask(initial)
        val started = System.nanoTime()
        val response = try {
            http.json(submitUrl, key, prepared.body, prepared.template.dashScopeAsync)
        } catch (failure: MediaHttpException) {
            return persistSubmissionFailure(initial, started) {
                val rejected = failure.status in REJECTED_HTTP
                put("status", if (rejected) "FAILED" else "SUBMISSION_UNKNOWN")
                put("http_status", failure.status)
                failure.providerCode?.let { put("error_code", it) }
                failure.requestId?.let { put("request_id", it) }
                if (rejected) {
                    rejectionFields(initial, rejectionFor(initial, failure.status, failure.providerCode, failure.detail), failure.detail)
                } else {
                    failure.detail?.let { put("provider_detail", it) }
                    put("message", "供应商返回 HTTP ${failure.status}。请在控制台核对是否已受理后再继续。")
                }
            }
        } catch (failure: MediaTransportException) {
            return persistSubmissionFailure(initial, started) {
                put("status", if (failure.beforeUpload) "REQUEST_NOT_SENT" else "SUBMISSION_UNKNOWN")
                put("error_code", failure.problem.name)
                put("request_phase", failure.phase.name)
                failure.status?.let { put("http_status", it) }
                failure.requestId?.let { put("request_id", it) }
                val guidance = if (failure.beforeUpload) "请检查手机网络和媒体服务地址。"
                    else "请先在供应商控制台核对是否已受理。"
                put("message", "${failure.problem.description}。$guidance")
            }
        } catch (failure: CancellationException) {
            persistSubmissionFailure(initial, started) {
                put("status", "SUBMISSION_UNKNOWN")
                put("error_code", "CLIENT_CANCELLED")
                put("message", "已停止等待。请在供应商控制台核对是否已受理。")
            }
            throw failure
        } catch (_: java.io.IOException) {
            return persistSubmissionFailure(initial, started) {
                put("status", "SUBMISSION_UNKNOWN")
                put("error_code", "CONNECTION_LOST")
                put("message", "连接中断。请在供应商控制台核对是否已受理。")
            }
        }
        val attempt = JsonObject(initial + ("elapsed_ms" to JsonPrimitive(elapsedMs(started))))
        return withContext(NonCancellable) { applyResponse(attempt, response, key, submission = true) }
    }

    private suspend fun persistSubmissionFailure(initial: JsonObject, started: Long, setFields: JsonObjectBuilder.() -> Unit): JsonObject =
        withContext(NonCancellable) {
            val task = JsonObject(initial + buildJsonObject {
                put("elapsed_ms", elapsedMs(started))
                put("updated_at", System.currentTimeMillis())
                setFields()
            })
            store.saveTask(task)
            task
        }

    private fun elapsedMs(started: Long) = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)

    private fun rejectionFor(task: JsonObject, status: Int?, code: String?, detail: String?): MediaRejection {
        val path = task.s("submit_path", (task["template"] as? JsonObject)?.s("submit_path").orEmpty())
        if (URI(task.s("origin")).host.equals("aistore.hztele.com.cn", ignoreCase = true) &&
            path == "/v1/video_generation" && code == "1020001002" &&
            detail?.contains("Invalid URL (POST /v1/video_generation)", ignoreCase = true) == true) {
            return MediaRejection.UPSTREAM_ROUTE
        }
        return MediaRejection.classify(status, code, detail)
    }

    private fun JsonObjectBuilder.rejectionFields(record: JsonObject, kind: MediaRejection, detail: String?) {
        put("failure_type", kind.name)
        put("provider_example_needed", kind.needsExample())
        put("message", kind.message(record.s("provider"), record.s("origin"), record.s("model")))
        if (kind.needsExample()) {
            put("expected_example", "提交方法和路径、JSON 请求体；异步服务另附状态查询路径及成功回执字段。删除密钥、私有链接和 Base64 内容。")
            val next = if (record.s("remote_id").isNotBlank()) "已有远端任务 ID；先按文档查询已有任务，不可改为重新提交。"
                else "请用户发来当前服务商的文档链接（用 media_provider_doc 导入），也可提供脱敏示例。保留原模型、提示词、素材和参数，使用 repair_of 和 request_template，预览后经审批提交同一请求。"
            put("next_action", next)
        }
        if (detail != null) put("provider_detail", detail)
    }

    private suspend fun applyResponse(previous: JsonObject, response: JsonObject, key: String, submission: Boolean = false, query: Boolean = false): JsonObject {
        val template = MediaTemplate.parse(previous.getValue("template").jsonObject)
        val roots = listOfNotNull(response, response["data"] as? JsonObject, response["result"] as? JsonObject)
        fun values(path: String) = roots.flatMap { MediaProtocol.values(it, path) }.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        fun first(vararg paths: String) = paths.asSequence().flatMap { values(it) }.firstOrNull { it.isNotBlank() }
        val hangzhouWan = MediaProviderProfiles.isHangzhouWan(previous.s("origin"), template.submitPath)
        val returnedId = if (hangzhouWan) first(template.taskIdPath, "requestId", "request_id", "id")
            else first(template.taskIdPath, "task_id", "task.id")
        val knownId = previous.s("remote_id").ifBlank { null }
        val remote = if (query) knownId else returnedId ?: knownId
        val results = template.resultPaths.flatMap(::values)
        val urls = results.filter { it.startsWith("https://") && it.length <= 8192 && key !in it }.distinct().take(MAX_RESULTS)
        val inline = if (previous.s("mode").endsWith("i")) {
            val inlinePaths = template.resultPaths.filter { it.endsWith(".b64_json") || it == "b64_json" }
            val rows = roots.flatMap { MediaProtocol.values(it, "data").filterIsInstance<JsonObject>() }
            val standard = rows.filter { it.s("url") !in urls }.map { it.s("b64_json") }
            (standard + inlinePaths.flatMap(::values) + results.filter { it.startsWith("data:image/") })
                .filter { it.isNotBlank() && it != key }.distinct().take(MAX_RESULTS - urls.size)
        } else emptyList()
        val hasOutput = urls.isNotEmpty() || inline.isNotEmpty()
        val code = providerErrorCode(response, key)?.takeUnless { hangzhouWan && it == "10000" }
        val detail = redactProviderDiagnostic(providerErrorDetail(response), key)
        val explicitError = roots.any { root -> root["error"] is JsonObject || root["success"] == JsonPrimitive(false) }
        val wanData = response["data"] as? JsonObject
        val wanState = if (query && hangzhouWan) when {
            wanData?.s("status") == "2" -> "SUCCEEDED"
            wanData?.s("status") == "3" -> "FAILED"
            response["processing"] == JsonPrimitive(true) || code in setOf("990003", "992008", "500") -> "RUNNING"
            wanData?.s("status") in setOf("0", "1") || response.s("code") == "10000" -> "RUNNING"
            else -> null
        } else null
        val status = wanState ?: first(template.statusPath, "task.status", "status")?.uppercase(java.util.Locale.ROOT)
        val normalized = when {
            query && returnedId != null && returnedId != knownId -> "QUERY_NEEDS_DOCUMENT"
            query && !hasOutput && status !in TASK_STATES -> "QUERY_NEEDS_DOCUMENT"
            query && !hasOutput && status in SUCCESS_STATES -> "QUERY_NEEDS_DOCUMENT"
            !query && (code != null || explicitError) && !hasOutput && remote == null -> "FAILED"
            else -> when (status) {
                in SUCCESS_STATES -> when {
                    hasOutput -> "SUCCEEDED"
                    submission && remote != null -> "PENDING"
                    else -> "RESPONSE_UNRECOGNIZED"
                }
                "FAILURE", "ERROR", "FAILED" -> "FAILED"
                "CANCELLED", "CANCELED" -> "CANCELED"
                "QUEUED", "PROCESSING", "IN_PROGRESS", "RUNNING", "PENDING", "UNKNOWN" -> status
                else -> when { code != null -> "FAILED"; hasOutput -> "SUCCEEDED"; remote != null -> "PENDING"; else -> "RESPONSE_UNRECOGNIZED" }
            }
        }
        val task = JsonObject(previous + buildJsonObject {
            put("status", normalized)
            put("urls", JsonArray(urls.map(::JsonPrimitive)))
            put("updated_at", System.currentTimeMillis())
            if (remote != null) put("remote_id", remote)
            if (code != null && normalized !in ACTIVE_STATES) put("error_code", code)
            providerRequestId(response, key)?.let { put("request_id", it) }
            first("task.model", "model")?.takeIf { runCatching { MediaProtocol.validateModel(it) }.isSuccess }?.let { put("reported_model", it) }
            first("task.duration", "duration")?.toIntOrNull()?.takeIf { it > 0 }?.let { put("reported_duration", it) }
            first("task.usage.input_image_count", "usage.input_image_count")?.toIntOrNull()?.takeIf { it >= 0 }?.let { put("input_image_count", it) }
            if (normalized == "FAILED") {
                rejectionFields(JsonObject(previous + ("remote_id" to JsonPrimitive(remote.orEmpty()))), rejectionFor(previous, null, code, detail), detail)
            } else if (normalized == "QUERY_NEEDS_DOCUMENT") {
                if (detail != null) put("provider_detail", detail)
            } else if (normalized == "RESPONSE_UNRECOGNIZED") {
                put("message", "未识别到任务 ID 或生成结果，请先在供应商记录中核对是否已受理。若回执格式不同，请从该服务商取得脱敏的成功回执示例。")
            }
        })
        if (normalized == "QUERY_NEEDS_DOCUMENT") return task
        if (normalized != "SUCCEEDED" || inline.isEmpty()) {
            store.saveTask(task)
            return task
        }
        return persistInlineImages(task, urls.size, inline)
    }

    private suspend fun persistInlineImages(task: JsonObject, firstIndex: Int, images: List<String>): JsonObject {
        val written = mutableListOf<JsonObject>()
        val rejected = mutableListOf<JsonElement>()
        var saved = false
        try {
            images.forEachIndexed { index, image ->
                val resultIndex = firstIndex + index
                try {
                    written += generatedFiles.write(task.s("id"), resultIndex, image)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    rejected += JsonPrimitive(resultIndex)
                }
            }
            val finished = JsonObject(task + buildJsonObject {
                put("result_count", firstIndex + images.size)
                put("downloads", JsonArray(written))
                if (rejected.isNotEmpty()) {
                    put("unreadable_inline_indices", JsonArray(rejected))
                    put("preview_note", "部分内联图片无法解码或保存。请核对供应商回执中的结果格式。")
                }
            })
            store.saveTask(finished)
            saved = true
            return finished
        } finally {
            if (!saved) written.forEach { File(it.s("path")).delete() }
        }
    }

    private fun queryTemplate(saved: MediaTemplate, correction: JsonObject): MediaTemplate {
        require(correction.keys.all { it in QUERY_TEMPLATE_FIELDS }) { "只能修正查询路径、状态字段和结果字段" }
        val template = MediaTemplate.parse(JsonObject(saved.json() + correction))
        require(template.taskPath.length <= 1024 && "{task_id}" in template.taskPath && !credentialQuery(template.taskPath)) {
            "查询路径须为原服务内的相对路径，包含 {task_id}，且不得携带凭证"
        }
        require(template.statusPath.matches(FIELD_PATH) && template.resultPaths.isNotEmpty() &&
            template.resultPaths.all { it.matches(FIELD_PATH) }) { "请提供实际的状态和结果 JSON 字段路径" }
        return template
    }

    private fun queryNeedsDocument(task: JsonObject, failed: JsonObject): JsonObject = JsonObject(task + buildJsonObject {
        put("status", "QUERY_NEEDS_DOCUMENT")
        put("provider_example_needed", true)
        put("failure_type", "QUERY_FORMAT")
        failed["http_status"]?.let { put("http_status", it) }
        failed["error_code"]?.let { put("error_code", it) }
        failed["request_id"]?.let { put("request_id", it) }
        failed["provider_detail"]?.let { put("provider_detail", it) }
        put("message", "原远端任务仍保留。请发送该供应商的状态查询文档链接；导入后用 media_task 的 query_template 继续查询，不要重新生成。")
    })

    private fun queryFailed(task: JsonObject, message: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
        JsonObject(task + buildJsonObject {
            put("status", "QUERY_FAILED")
            put("remote_status", task.s("status"))
            put("message", message)
            fields()
        })

    suspend fun refresh(
        id: String,
        seconds: Int = 0,
        correction: JsonObject? = null,
        context: ToolExecutionContext = ToolExecutionContext(),
    ): JsonObject = locks.getOrPut(id) { Mutex() }.withLock {
        var task = store.task(id)
        val remote = task.s("remote_id")
        if (correction != null) {
            require(context.sessionId.isNotBlank() && task.s("session_id") == context.sessionId && remote.isNotBlank()) {
                "只能修正本对话已受理任务的查询格式"
            }
            require(task.s("status") !in TERMINAL) { "已结束的任务不接受新的查询格式" }
        }
        if (remote.isBlank() || task.s("status") in TERMINAL) return@withLock task
        val saved = MediaTemplate.parse(task.getValue("template").jsonObject)
        val template = correction?.let { queryTemplate(saved, it) } ?: saved
        val encoded = java.net.URLEncoder.encode(remote, "UTF-8").replace("+", "%20")
        val path = MediaProtocol.path(template.taskPath.replace("{task_id}", encoded))
        val keyRef = task.s("key_ref")
        val key = store.key(keyRef)
        val endpoint = MediaProtocol.origin(task.s("origin")) + path
        val recipient = OutboundRecipient.endpoint("media_task", endpoint, keyRef, key, originOnly = true,
            requiresFreshConsent = true)
        val requestKey = fingerprint(endpoint)
        val until = System.currentTimeMillis() + seconds * 1000L
        var polled = false
        do {
            val response = try {
                OutboundPrivacy.check(recipient, requestKey, accountSources)
                http.json(endpoint, key)
            } catch (denied: OutboundPrivacyDenied) {
                if (!polled) throw denied
                return@withLock queryFailed(task, denied.guidance) { put("error_code", "PRIVACY_DENIED") }
            } catch (error: MediaHttpException) {
                val fields = buildJsonObject {
                    put("http_status", error.status)
                    error.providerCode?.let { put("error_code", it) }
                    error.requestId?.let { put("request_id", it) }
                    error.detail?.let { put("provider_detail", it) }
                }
                val reason = MediaRejection.classify(error.status, error.providerCode, error.detail)
                return@withLock if (reason == MediaRejection.REQUEST_FORMAT) queryNeedsDocument(task, fields)
                else queryFailed(task, "查询原任务时，供应商返回 HTTP ${error.status}。任务 ID 已保留。") {
                    fields.forEach { (key, value) -> put(key, value) }
                }
            } catch (error: MediaTransportException) {
                return@withLock queryFailed(task, "查询原任务失败。${error.problem.description}。") {
                    put("request_phase", error.phase.name)
                    put("error_code", error.problem.name)
                    error.status?.let { put("http_status", it) }
                    error.requestId?.let { put("request_id", it) }
                }
            }
            polled = true
            val request = JsonObject(task + ("template" to template.json()))
            val candidate = withContext(NonCancellable) { applyResponse(request, response, key, query = true) }
            if (candidate.s("status") == "QUERY_NEEDS_DOCUMENT") return@withLock queryNeedsDocument(task, candidate)
            task = candidate
            if (System.currentTimeMillis() >= until || task.s("status") in TERMINAL) break
            val interval = if ("/query/video_generation/" in template.taskPath ||
                "/contents/generations/tasks/" in template.taskPath ||
                MediaProviderProfiles.isHangzhouWan(task.s("origin"), template.submitPath)) 10_000L else 3_000L
            delay(minOf(interval, (until - System.currentTimeMillis()).coerceAtLeast(0L)))
        } while (true)
        task
    }

    suspend fun download(id:String,index:Int=0):JsonObject=withContext(Dispatchers.IO){locks.getOrPut(id){Mutex()}.withLock{
        val task=store.task(id);check(task.s("status")=="SUCCEEDED"){"任务尚未成功完成"}
        val previous = (task["downloads"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        previous.lastOrNull { it.i("index", -1) == index && asMedia(it) != null }?.let { return@withLock it }
        val url = ((task["urls"] as? JsonArray)?.getOrNull(index) as? JsonPrimitive)?.contentOrNull
            ?: error("这一项没有可重新下载的链接")
        OutboundPrivacy.check(OutboundRecipient.endpoint("media_download", url, originOnly = true, requiresFreshConsent = true),
            fingerprint(url), accountSources)
        val pending = generatedFiles.createDownload()
        var file: File? = null
        var committed = false
        try {
            val bytes = http.download(url, pending)
            check(bytes > 0 && pending.isFile && pending.length() == bytes) { "下载文件不完整" }
            val downloaded = generatedFiles.finish(id, index, pending, video = task.s("mode").endsWith("v"))
            file = File(downloaded.s("path"))
            withContext(NonCancellable) {
                val downloads = JsonArray(previous.filterNot { it.i("index", -1) == index } + downloaded)
                store.saveTask(JsonObject(task + ("downloads" to downloads)))
                committed = true
            }
            downloaded
        } finally {
            pending.delete()
            if (!committed) file?.delete()
        }
    }}

    private fun asMedia(record:JsonObject):ChatMedia? {
        val file=File(record.s("path"))
        if(file.parentFile!=generatedRoot || !file.isFile || file.length()<=0 || file.canonicalFile!=file.absoluteFile)return null
        return ChatMedia.mimeForName(file.name)?.let{ChatMedia(file.path,it,sessionOwned=true)}
    }

    private suspend fun present(task:JsonObject,context:ToolExecutionContext):ToolResult {
        if (context.sessionId.isBlank() || task.s("session_id") != context.sessionId || task.s("status") != "SUCCEEDED") {
            val error = task.s("status") in FAILED_STATES
            return ToolResult(publicTask(task).toString(), isError = error, awaitUser = error, localSources = accountSources)
        }
        val id = task.s("id")
        val count = task.i("result_count", (task["urls"] as? JsonArray)?.size ?: 0)
        val media=mutableListOf<ChatMedia>();val failures=mutableListOf<Int>()
        val autoCount=minOf(count,6)
        var downloadBlocked: String? = null
        withTimeoutOrNull(150_000){
            for(index in 0 until autoCount){
                try{media+=checkNotNull(asMedia(download(id,index)))}
                catch(error:CancellationException){throw error}
                catch(denied:OutboundPrivacyDenied){downloadBlocked = denied.guidance; break}
                catch(_:Exception){failures+=index}
            }
        }
        val result=JsonObject(publicTask(store.task(id))+buildJsonObject{
            put("preview_count",media.size)
            if ((media.size < count || count == 0) && task.s("preview_note").isBlank()) {
                put("preview_note", "部分结果暂不可预览。使用 media_download 按索引重新下载有链接的结果。")
            }
            downloadBlocked?.let { put("download_note", it) }
            if(failures.isNotEmpty())put("failed_indices",JsonArray(failures.map(::JsonPrimitive)))
        })
        return ToolResult(result.toString(), media = media, localSources = accountSources)
    }

    private fun publicTask(record: JsonObject) = buildJsonObject {
        val remote = record.s("remote_id")
        val encodedRemote = java.net.URLEncoder.encode(remote, "UTF-8").replace("+", "%20")
        record.filterKeys { it in PUBLIC_TASK_FIELDS }.forEach { (key, value) ->
            if (key == "id" || value !is JsonPrimitive || !value.isString) {
                put(key, value)
            } else {
                // Some providers alias the task ID as request_id, or echo it in a diagnostic.
                val text = value.content
                if (key in PUBLIC_PROVIDER_DIAGNOSTICS && remote.isNotBlank() &&
                    (text == remote || text == encodedRemote)) return@forEach
                val withoutLinks = PUBLIC_LINK.replace(text) { link ->
                    // Built-in guidance can name the configured provider origin, never a result URL.
                    link.value.takeIf { key == "message" && it == record.s("origin") } ?: "[已隐藏地址或素材]"
                }
                val safeText = if (remote.isBlank() || key !in PUBLIC_PROVIDER_DIAGNOSTICS) withoutLinks else withoutLinks
                    .replace(remote, "[已隐藏任务编号]").replace(encodedRemote, "[已隐藏任务编号]")
                put(key, safeText)
            }
        }
        val links = (record["urls"] as? JsonArray)?.size ?: 0
        val count = record.i("result_count", links).coerceIn(0, MAX_RESULTS)
        if (count > 0) {
            put("result_count", count)
            put("result_indices", JsonArray((0 until count).map(::JsonPrimitive)))
        }
    }
    private fun requestPreview(request: Prepared) = buildJsonObject {
        put("url", previewAddress(MediaModelCatalog.address(request.config.origin).origin + request.template.submitPath))
        put("async", request.template.async)
        put("dashscope_async", request.template.dashScopeAsync)
        put("model", request.model)
        put("body", previewBody(request.body))
    }

    // Preview only known protocol fields; do not echo arbitrary vendor fields or URL credentials.
    private fun previewBody(node: JsonElement): JsonElement = when (node) {
        is JsonObject -> JsonObject(node.filterKeys { it in PREVIEW_FIELDS }.mapValues { previewBody(it.value) })
        is JsonArray -> JsonArray(node.map(::previewBody))
        is JsonPrimitive -> if (node.isString) JsonPrimitive(previewText(node.content)) else node
    }

    private fun previewText(value: String): String = PREVIEW_LINK.replace(value) { match ->
        if (match.value.startsWith("data:", ignoreCase = true)) "[参考素材]" else previewAddress(match.value)
    }

    private fun previewAddress(value: String): String = runCatching {
        val uri = URI(value)
        val host = requireNotNull(uri.host)
        "${uri.scheme}://$host${if (uri.port >= 0) ":${uri.port}" else ""}${uri.rawPath.orEmpty()}"
    }.getOrDefault("[已隐藏地址]")

    companion object {
        private val accountSources = setOf(LocalContentSource.CLOUD_FILES)
        private val PUBLIC_TASK_FIELDS = setOf("id", "status", "mode", "model", "provider", "created_at", "updated_at",
            "http_status", "request_phase", "error_code", "request_id", "provider_detail", "provider_example_needed",
            "failure_type", "message", "next_action", "expected_example", "remote_status", "reported_model",
            "reported_duration", "input_image_count", "unreadable_inline_indices", "preview_note", "elapsed_ms")
        private val PUBLIC_PROVIDER_DIAGNOSTICS = setOf("request_id", "provider_detail", "error_code", "reported_model", "message")
        private val PREVIEW_FIELDS = setOf("id", "index", "mode", "model", "prompt", "negative_prompt", "text", "input",
            "content", "messages", "images", "image", "image_url", "img_url", "url", "video", "video_url", "audio_url",
            "type", "role", "references", "parameters", "options", "size", "n", "width", "height", "duration", "ratio",
            "resolution", "resolution_ratio", "seed", "response_format", "output_format", "fps", "watermark", "generate_audio",
            "prompt_extend", "quality", "style", "cfg_scale", "steps", "guidance_scale", "strength", "repair_of")
        private val PREVIEW_LINK = Regex("""(?i)(?:https?://|data:)[^\s"'<>]+""")
        private val PUBLIC_LINK = Regex("""(?i)(?:https?://|data:)[^\s"'<>），。；！？]+""")
        private val SUCCESS_STATES = setOf("SUCCESS", "COMPLETED", "DONE", "SUCCEEDED")
        private val ACTIVE_STATES = setOf("QUEUED", "PROCESSING", "IN_PROGRESS", "RUNNING", "PENDING")
        private val TASK_STATES = SUCCESS_STATES + ACTIVE_STATES + setOf("FAILURE", "ERROR", "FAILED", "CANCELLED", "CANCELED", "UNKNOWN")
        private val QUERY_TEMPLATE_FIELDS = setOf("task_path", "status_path", "result_paths")
        private val FIELD_PATH = Regex("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*")
        private const val QUERY = """{"type":"object","properties":{"id":{"type":"string"},"wait_seconds":{"type":"integer","minimum":0,"maximum":30},"query_template":{"type":"object","description":"用供应商文档修正原任务的 GET 查询。不得改变域名、模型、凭证或远端任务 ID。","properties":{"task_path":{"type":"string","description":"服务内路径，包含 {task_id}"},"status_path":{"type":"string"},"result_paths":{"type":"array","items":{"type":"string"}}},"additionalProperties":false}}}"""
        private const val MAX_RESULTS = 20
        private val REJECTED_HTTP = setOf(400, 401, 402, 403, 404, 405, 412, 413, 415, 422, 429)
        private val FAILED_STATES = setOf("FAILED", "RESPONSE_UNRECOGNIZED", "SUBMISSION_UNKNOWN", "REQUEST_NOT_SENT", "QUERY_NEEDS_DOCUMENT", "QUERY_FAILED")
        private val TERMINAL = setOf("SUCCEEDED", "CANCELED", "UNKNOWN") + FAILED_STATES - setOf("QUERY_NEEDS_DOCUMENT", "QUERY_FAILED")
        private val REQUEST_TEMPLATE_FIELDS = setOf("submit_path", "body", "async", "task_path", "task_id_path", "status_path", "result_paths", "parameters_at_root", "dashscope_async")
        private val SECRET_FIELDS = setOf("authorization", "apikey", "xapikey", "accesskey", "accesstoken", "authtoken", "secretkey", "clientsecret", "password", "token")
        const val GENERATE="""{"type":"object","properties":{"mode":{"type":"string","enum":["t2i","i2i","t2v","r2v","i2v"]},"model":{"type":"string","description":"用户指定的精确模型ID；不传才使用该模式的设置默认值"},"prompt":{"type":"string"},"images":{"type":"array","maxItems":10,"items":{"type":"string"}},"references":{"type":"array","maxItems":10,"items":{"type":"object"}},"parameters":{"type":"object","description":"实际模型参数，例如尺寸、张数、seed、时长；保留用户明确给定的值"},"body":{"type":"object","description":"按当前模板路径发送的完整请求体。显式 model 须与 body.model 一致"},"repair_of":{"type":"string","description":"按前次失败回执修正时，传入同一对话的失败任务本地 id"},"request_template":{"type":"object","description":"根据用户提供的供应商示例单次修正。传 submit_path、body 和 result_paths；异步还传 async、task_path、task_id_path、status_path。只有千问原生接口要求 X-DashScope-Async 时才启用 dashscope_async。body 使用 ${'$'}model/${'$'}prompt/${'$'}image/${'$'}images/${'$'}content/${'$'}parameters 等模板占位符。Seedance/CDance 的 r2v 可将根级 content 的整个值设为 ${'$'}seedance_reference_content，从 prompt 和 references（type=reference_image/reference_video/reference_audio，url 为素材的 HTTPS 链接）生成文本及带角色的素材数组；此占位符仅由 Harness 在模板中展开，不写进 prompt 或外发的完整 body。路径必须位于已保存的服务，不传密钥。先把相同参数传给 media_request_preview。","properties":{"submit_path":{"type":"string"},"body":{"type":"object"},"async":{"type":"boolean"},"task_path":{"type":"string"},"task_id_path":{"type":"string"},"status_path":{"type":"string"},"result_paths":{"type":"array","items":{"type":"string"}},"parameters_at_root":{"type":"boolean"},"dashscope_async":{"type":"boolean"}},"required":["submit_path","body","result_paths"],"additionalProperties":false}},"required":["mode","prompt"],"additionalProperties":false}"""
    }
}
