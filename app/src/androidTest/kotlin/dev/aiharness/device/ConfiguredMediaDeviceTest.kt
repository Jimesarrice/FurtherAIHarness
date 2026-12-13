package dev.aiharness.device

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.*
import dev.aiharness.agent.media.MediaModel
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.MessageProjection
import java.io.File
import java.net.URI
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/** This suite uses the configured account only when explicitly selected with its authority. */
@RunWith(AndroidJUnit4::class)
class ConfiguredMediaDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val entry get() = EntryPointAccessors.fromApplication(context.applicationContext, MediaAcceptanceEntryPoint::class.java)
    private val evidence get() = File(context.getExternalFilesDir(null), "media-catalog-acceptance").apply { check(isDirectory || mkdirs()) }

    private fun requireConfiguration(): String {
        val config = entry.mediaStore().config()
        check(config.enabled && config.keyRef.isNotBlank()) { "请在同一个 Android 应用包中保存并启用媒体服务" }
        val host = URI(config.origin).host
        check(host == InstrumentationRegistry.getArguments().getString("expected_media_host")) { "媒体服务域名与验收参数不一致" }
        return host
    }

    private fun select(models: List<MediaModel>, expected: Set<String>, name: String): String {
        fun normalized(value: String) = value.lowercase().replace(Regex("[^a-z0-9]"), "")
        return models.firstOrNull { normalized(it.id) in expected || normalized(it.label) in expected }?.id
            ?: error("模型列表缺少 $name")
    }

    @Test fun retrievesConfiguredMediaModels() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().containsKey("expected_media_host"))
        requireConfiguration()
        val result = entry.modelDiscovery().discover()
        val media = result.models.filter { it.modes.isNotEmpty() }
        File(evidence, "models.json").writeText(buildJsonObject {
            put("endpoint", result.endpoint)
            put("message", result.message)
            put("total", result.models.size)
            put("media_models", JsonArray(media.map { it.json() }))
        }.toString())
        check(result.endpoint.isNotBlank() && result.models.isNotEmpty()) { result.message }
        check(entry.mediaStore().catalog()?.models == result.models) { "本地模型列表不一致" }
        Unit
    }

    @Test(timeout = 500_000) fun generatesTokenMetroFlareUsingSavedPhoneConfiguration() = runBlocking {
        val options = InstrumentationRegistry.getArguments()
        assumeTrue(options.getString("generate_tokenmetro_flare") == "true")
        check(requireConfiguration() == "tokenmetro.com")
        val store = entry.mediaStore()
        val sessionTitle = "TokenMetro · GPT Image 2.5 Flare"
        val sessions = entry.sessions()
        val session = sessions.observeAll().first().firstOrNull { it.title == sessionTitle } ?: sessions.create(sessionTitle)
        val events = entry.events()
        val history = MessageProjection.deriveMessages(events.events(session.id))
        val previous = store.tasks().firstOrNull { it.s("session_id") == session.id && it.s("model") == FLARE }
        check(previous == null || previous.s("status") in setOf("REQUEST_NOT_SENT", "SUCCEEDED")) {
            "已有供应商回执，验收不会重复提交：${previous?.s("status")}"
        }
        val request = buildJsonObject { put("mode", "t2i"); put("prompt", FLARE_PROMPT) }
        val expected = buildJsonObject {
            put("model", FLARE); put("prompt", FLARE_PROMPT); put("size", "1024x1024"); put("n", 1)
        }
        val host = entry.mediaHostTools()
        val tools = ToolRegistry(host.definitions().filter { it.name in setOf("media_request_preview", "media_generate", "media_task") }.map(host::decorate))
        var step = 0
        var result: JsonObject? = null
        var preview: ChatMedia? = null
        val engine = object : CompletionEngine {
            override val id = "tokenmetro-flare-acceptance"
            override suspend fun stop() = Unit
            override fun stream(requestContext: GenerateRequest) = flow {
                val (name, args) = when (step++) {
                    0 -> "media_request_preview" to request
                    1 -> {
                        val planned = checkNotNull(result)
                        check(planned.s("url") == "https://tokenmetro.com/v1/images/generations")
                        check(planned["body"] == expected && planned["async"] == JsonPrimitive(false))
                        if (previous?.s("status") == "SUCCEEDED") {
                            "media_task" to buildJsonObject { put("id", previous.s("id")) }
                        } else "media_generate" to request
                    }
                    else -> {
                        emit(StreamChunk.TextDelta(0, if (preview != null) "GPT Image 2.5 Flare 已生成图片。"
                            else result?.s("message").orEmpty().ifBlank { "本次调用未取得可预览的图像。" }))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                        return@flow
                    }
                }
                emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall(java.util.UUID.randomUUID().toString(), name, args.toString())))
                emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
            }
        }
        val confirmation = ApprovalGate(approver = Approver { _, tool, _ -> tool == "media_generate" }, mode = { ApprovalMode.AUTOMATIC })
        val input = ChatMessage(Role.USER, "使用 TokenMetro 的 GPT Image 2.5 Flare 生成一张 1024×1024 的图。$FLARE_PROMPT")
        val proxy = options.getString("tokenmetro_test_proxy_port")?.toIntOrNull()
        val oldProxy = java.net.ProxySelector.getDefault()
        if (proxy != null) {
            require(proxy in 1024..65535)
            // Debug instrumentation only. Forward encrypted traffic for this host through a local test tunnel.
            java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
                override fun select(uri: URI): List<java.net.Proxy> =
                    if (uri.scheme == "https" && uri.host == "tokenmetro.com" && uri.port in setOf(-1, 443)) {
                        listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", proxy)))
                    } else oldProxy?.select(uri) ?: listOf(java.net.Proxy.NO_PROXY)
                override fun connectFailed(uri: URI, address: java.net.SocketAddress, error: java.io.IOException) = Unit
            })
        }
        try {
            AgentLoop(engine, tools, approval = confirmation, eventStore = events, sessionId = session.id)
                .run(GenerateRequest(model = engine.id, messages = history + input), userInput = UserTurnContext(input, sessionTitle = sessionTitle))
                .collect { event ->
                    if (event is AgentEvent.ToolExecuted) {
                        result = runCatching { Json.parseToJsonElement(event.result.content).jsonObject }.getOrNull()
                        preview = event.result.media.firstOrNull() ?: preview
                    }
                }
        } finally {
            if (proxy != null) java.net.ProxySelector.setDefault(oldProxy)
        }
        val receipt = checkNotNull(result) { "App 未返回任务回执" }
        val persisted = checkNotNull(store.tasks().firstOrNull { it.s("id") == receipt.s("id") })
        val resultFile = File(evidence, "tokenmetro-flare-result.json")
        val originalRoute = if (previous?.s("status") == "SUCCEEDED" && resultFile.isFile) {
            runCatching { Json.parseToJsonElement(resultFile.readText()).jsonObject }
                .getOrNull()?.takeIf { it.s("id") == persisted.s("id") }?.s("route")
        } else null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        preview?.let { BitmapFactory.decodeFile(it.path, bounds) }
        resultFile.writeText(buildJsonObject {
            put("session_id", session.id)
            put("route", originalRoute ?: if (proxy == null) "phone" else "test_tunnel")
            put("reused_task", previous?.s("status") == "SUCCEEDED")
            put("request_body", expected)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                put("width", bounds.outWidth)
                put("height", bounds.outHeight)
            }
            listOf("id", "model", "status", "request_phase", "request_id", "http_status", "error_code", "failure_type", "elapsed_ms").forEach { key ->
                persisted[key]?.let { put(key, it) }
            }
        }.toString())
        val media = checkNotNull(preview) { "${receipt.s("status")}: ${receipt.s("error_code")} ${receipt.s("message")}" }
        check(persisted.s("status") == "SUCCEEDED" && media.mimeType.startsWith("image/"))
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "供应商文件无法解码" }
        check(MessageProjection.deriveMessages(events.events(session.id)).any { media in it.media })
        val ext = File(media.path).extension
        File(media.path).copyTo(File(evidence, "tokenmetro-flare.$ext"), overwrite = true)
        Unit
    }

    private companion object {
        const val FLARE = "gpt-image-2.5-flare"
        const val FLARE_PROMPT = "A serene koi pond at sunset, ukiyo-e style."
    }

    @Test(timeout=840_000) fun generatesCatFirstFrameAndFiveSecondVideoInConversation() = runBlocking {
        val flags = InstrumentationRegistry.getArguments()
        assumeTrue(flags.getString("generate_cat_yarn") == "true")
        requireConfiguration()
        val catalog = entry.modelDiscovery().discover()
        check(catalog.endpoint.isNotBlank()) { catalog.message }
        val seedream = select(catalog.models, setOf("doubaoseedream50lite", "doubaoseedream50lite260128", "doubaoseedream50260128"), "Doubao-Seedream-5.0-lite")
        val h3 = select(catalog.models, setOf("minimaxh3", "minimaxvideoh3"), "MiniMax H3")
        val title = "猫咪搓毛线球 · Seedream × H3"
        val sessions = entry.sessions()
        val session = sessions.observeAll().first().firstOrNull { it.title == title } ?: sessions.create(title)
        val events = entry.events()
        val store = entry.mediaStore()
        val host = entry.mediaHostTools()
        val registry = ToolRegistry(host.definitions().filter { it.name in setOf("media_generate", "media_task", "media_request_preview") }.map(host::decorate))
        val progress = File(evidence, "cat-progress.txt")
        fun report(value: String) { progress.appendText("${System.currentTimeMillis()} $value\n") }
        report("session=${session.id} image=$seedream video=$h3")

        suspend fun generate(mode: String, model: String, prompt: String, parameters: JsonObject, firstFrame: String? = null): ChatMedia {
            val attempts = store.tasks().filter { it.s("session_id") == session.id && it.s("mode") == mode }
            val previous = attempts.firstOrNull()
            val retried = mode == "i2v" && attempts.size == 2 && previous != null &&
                previous.s("id") == flags.getString("retry_rejected_video") && previous.s("status") == "FAILED" &&
                previous.s("remote_id").isBlank() && previous.s("provider_detail").contains("Invalid URL (POST /v1/video_generation)") &&
                flags.getString("provider_doc") == H3_PROVIDER_DOC
            val correctedTemplate = if (retried) {
                val imported = Json.parseToJsonElement(File(evidence, "h3-document.json").readText()).jsonObject
                check(imported.s("document_url") == H3_PROVIDER_DOC && imported.s("status") == "DOCUMENT_IMPORTED")
                val documentation = imported.s("documentation")
                check("POST /v1/video_generation" in documentation && "16:9" in documentation && "task.content.url" in documentation)
                val template = checkNotNull(dev.aiharness.agent.media.MediaProviderProfiles.preset(store.config().origin, mode, model))
                JsonObject(template.json().filterKeys { it != "model" })
            } else null
            val arguments = buildJsonObject {
                put("mode", mode); put("model", model); put("prompt", prompt); put("parameters", parameters)
                firstFrame?.let { put("images", JsonArray(listOf(JsonPrimitive(it)))) }
                if (correctedTemplate != null) {
                    put("repair_of", checkNotNull(previous).s("id"))
                    put("request_template", correctedTemplate)
                }
            }
            val isImage = mode == "t2i"
            val mediaType = if (isImage) "image/" else "video/"
            check(previous == null || previous.s("model") == model)
            var taskId = previous?.s("id").orEmpty()
            var step = if (previous == null || retried) 0 else 2
            if (retried) report("i2v correcting the rejected request from the imported supplier documentation; reusing the first frame")
            var resultMedia: ChatMedia? = null
            val engine = object : CompletionEngine {
                override val id = "configured-media-acceptance"
                override suspend fun stop() = Unit
                override fun stream(request: GenerateRequest) = flow {
                    val result = request.messages.lastOrNull()?.takeIf { it.role == Role.TOOL }?.let {
                        runCatching { Json.parseToJsonElement(it.content).jsonObject }.getOrNull()
                    }
                    if (step == 1) {
                        check(result?.s("model") == model && result["body"] is JsonObject) { "实际媒体请求预览不匹配" }
                        val body = result.getValue("body").jsonObject
                        check(body.s("model") == model)
                        parameters.forEach { (key,value) -> check(body[key] == value) { "生成参数未进入请求：$key" } }
                        if (!isImage) {
                            val frames = body.getValue("content").jsonArray.filter { it.jsonObject.s("role") == "first_frame" }
                            check(frames.size == 1) { "视频请求必须绑定一张首帧" }
                        }
                        report("$mode preview=verified")
                    }
                    if (step >= 2 && result?.s("id").orEmpty().isNotBlank()) taskId = result!!.s("id")
                    if (step >= 2 && result?.s("id") == taskId && taskId.isNotBlank()) {
                        val status = result.s("status")
                        report("$mode task=$taskId status=$status code=${result.s("http_status", result.s("error_code"))}")
                        if (status !in setOf("SUCCEEDED", "PENDING", "QUEUED", "PROCESSING", "IN_PROGRESS", "RUNNING")) {
                            emit(StreamChunk.TextDelta(0, result.s("message", "生成服务未返回可用结果。")))
                            emit(StreamChunk.Finish(FinishReason.STOP))
                            return@flow
                        }
                        if (status == "SUCCEEDED" && resultMedia != null) {
                            emit(StreamChunk.TextDelta(0, if (isImage) "Doubao-Seedream-5.0-lite 首帧已生成。" else "MiniMax H3 已生成 5 秒猫咪搓毛线球视频。"))
                            emit(StreamChunk.Finish(FinishReason.STOP))
                            return@flow
                        }
                    }
                    check(step < 30) { "视频任务仍在 processing，可用已保存的任务 ID 查询" }
                    val name = when (step++) { 0 -> "media_request_preview"; 1 -> "media_generate"; else -> "media_task" }
                    val args = if (name == "media_task") {
                        check(taskId.isNotBlank()) { "生成请求未返回本地任务 ID" }
                        buildJsonObject { put("id", taskId); put("wait_seconds", 30) }
                    } else arguments
                    emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall(java.util.UUID.randomUUID().toString(), name, args.toString())))
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                }
            }
            val user = ChatMessage(Role.USER, when {
                isImage -> "用 Doubao-Seedream-5.0-lite 生成一张猫咪搓毛线球视频的首帧，并在对话中预览。"
                retried -> "按授权文档 $H3_PROVIDER_DOC 修正上次请求。继续用原首帧和 MiniMax H3 生成 5 秒猫咪搓毛线球视频。"
                else -> "用刚生成的首帧和 MiniMax H3 生成 5 秒猫咪搓毛线球的视频，并在对话中预览。"
            })
            val history = MessageProjection.deriveMessages(events.events(session.id))
            val approval = ApprovalGate(
                approver = Approver { _, tool, _ -> tool == "media_generate" },
                mode = { ApprovalMode.AUTOMATIC },
            )
            AgentLoop(engine, registry, approval, AgentConfig(maxIterations = 32), events, session.id)
                .run(GenerateRequest("configured-media-acceptance", history + user), userInput = UserTurnContext(user))
                .collect { event ->
                    if (event is AgentEvent.ToolExecuted) {
                        if (event.result.isError) {
                            val receipt = runCatching { Json.parseToJsonElement(event.result.content).jsonObject }.getOrNull()
                            if (receipt == null) report("$mode ${event.call.name} failed: ${event.result.content.take(240)}")
                            else report("$mode ${event.call.name} status=${receipt.s("status")} code=${receipt.s("http_status",receipt.s("error_code"))} detail=${receipt.s("provider_detail")}")
                        }
                        resultMedia = event.result.media.firstOrNull { it.mimeType.startsWith(mediaType) } ?: resultMedia
                    }
                }
            return checkNotNull(resultMedia) { "没有可预览的 $mode 文件" }
        }

        val image = generate("t2i", seedream,
            "横版16:9，写实宠物摄影。暖阳照亮干净的木地板，一只蓬松的橘色虎斑小猫蹲在地毯中央，橘色眼睛，白色前爪正轻触单个青绿色毛线球。两只前爪和球完整入镜，球的一段毛线松散垂在地毯上。猫视角固定中近景、柔和自然光、浅景深、无文字、无拼贴。",
            buildJsonObject { put("size", "2848x1600"); put("response_format", "url"); put("watermark", false) })
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(image.path, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "首帧无法解码" }
        val still = File(evidence, "cat-first-frame.${File(image.path).extension}")
        File(image.path).copyTo(still, overwrite = true)
        report("image local=${still.name} size=${bounds.outWidth}x${bounds.outHeight}")

        val originFrame = store.tasks().first { it.s("session_id") == session.id && it.s("mode") == "t2i" && it.s("status") == "SUCCEEDED" }
        val stillUrl = originFrame.getValue("urls").jsonArray.first().jsonPrimitive.content
        require(URI(stillUrl).let { it.scheme == "https" && it.host != null && it.userInfo == null })
        val video = generate("i2v", h3,
            "严格接续这张首帧，固定低机位、保持暖阳构图。小橘猫认真盯着青绿色毛线球，左右前爪交替轻搓、轻拍，让球在两爪之间来回滚动半圈，一小段毛线自然松开，猫最后伸一只白爪把球按住，好奇地眨眼。动作连贯，符合猫的身体结构，保持猫和球的颜色，五秒单镜头，无剪切、无字幕，无人声。",
            buildJsonObject { put("duration", 5); put("resolution", "768P"); put("ratio", "16:9") }, stillUrl)
        val retriever = MediaMetadataRetriever()
        val duration: Long
        val width: String
        val height: String
        try {
            retriever.setDataSource(video.path)
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).orEmpty()
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).orEmpty()
            check(duration in 4_900..5_150) { "成片实际时长 ${duration}ms" }
            check(width.toIntOrNull()?.let { it > 0 } == true && height.toIntOrNull()?.let { it > 0 } == true)
        } finally { retriever.release() }
        File(video.path).copyTo(File(evidence, "cat-yarn-5s.mp4"), overwrite = true)
        val previews = MessageProjection.deriveMessages(events.events(session.id)).flatMap { it.media }
        check(image in previews && video in previews) { "对话回放缺失真实媒体" }
        File(evidence, "cat-result.json").writeText(buildJsonObject {
            put("session", session.id); put("title", title); put("image_model", seedream); put("video_model", h3)
            put("image", still.name); put("image_width", bounds.outWidth); put("image_height", bounds.outHeight)
            put("video", "cat-yarn-5s.mp4"); put("duration_ms", duration); put("video_width", width.toInt()); put("video_height", height.toInt())
            put("persistent_chat_previews", true)
        }.toString())
        report("video verified ${width}x${height}, ${duration}ms")
        Unit
    }
}
