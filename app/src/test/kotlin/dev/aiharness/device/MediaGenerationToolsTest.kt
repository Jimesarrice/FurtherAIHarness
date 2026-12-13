package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import java.util.Base64
import dev.aiharness.agent.media.*
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaGenerationToolsTest {
    private class Vault:SecretVault{
        private val secrets=mutableMapOf<String,String>()
        override suspend fun put(keyRef:String,secret:String){secrets[keyRef]=secret}
        override suspend fun get(keyRef:String)=secrets[keyRef]
        override suspend fun delete(keyRef:String){secrets.remove(keyRef)}
        override suspend fun contains(keyRef:String)=keyRef in secrets
    }
    private class Transport:MediaHttpClient(){
        data class Call(val url:String,val key:String,val body:JsonObject?,val async:Boolean)
        val calls = mutableListOf<Call>()
        val responses = ArrayDeque<JsonObject>()
        var failure: IOException? = null
        var downloads = 0
        val replies get() = responses
        override suspend fun json(url:String,key:String,body:JsonObject?,async:Boolean):JsonObject{
            calls+=Call(url,key,body,async)
            failure?.let { throw it }
            return replies.removeFirst()
        }
        override suspend fun download(url: String, destination: File): Long {
            downloads++
            val bytes = if (url.endsWith(".mp4")) "\u0000\u0000\u0000\u0018ftypmp42\u0000\u0000\u0000\u0000".toByteArray()
                else Base64.getDecoder().decode(TEST_PNG)
            destination.writeBytes(bytes)
            return bytes.size.toLong()
        }
    }
    private lateinit var app:Application
    private lateinit var vault:Vault
    private lateinit var store:MediaServiceStore
    private lateinit var transport:Transport
    private lateinit var tools:MediaGenerationTools
    private val templates get()=JsonObject(MediaProtocol.presets().mapValues{it.value.json()}).toString()
    @Before fun setup()=runBlocking{
        app=ApplicationProvider.getApplicationContext();app.getSharedPreferences("media-service",0).edit().clear().commit()
        vault=Vault();store=MediaServiceStore(app,vault);transport=Transport();tools=MediaGenerationTools(app,store,transport,CapabilityBroker(app))
        store.save(true,"test","https://provider.example","test-secret",templates)
    }
    private suspend fun invoke(name:String,args:String)=Json.parseToJsonElement(tools.definitions.single{it.name==name}.executor.execute(args).content).jsonObject
    @Test fun onlineOpaqueBodyNeverReachesTransportEvenWithoutPriorSensitiveContext() = runBlocking {
        val privacy = OutboundPrivacy(emptySet(), "blocked") { _, _, _ -> true }
        val failure = assertFailsWith<IllegalArgumentException> {
            withContext(privacy) {
                invoke("media_generate", """{"mode":"t2i","body":{"vendor_blob":"opaque fixture"}}""")
            }
        }
        assertTrue(failure.message.orEmpty().contains("完整 body"))
        assertTrue(transport.calls.isEmpty())
        assertTrue(store.tasks().isEmpty())
    }

    @Test fun substitutedMediaBodyIsCheckedBeforeTransport() = runBlocking {
        val seen = mutableListOf<Set<LocalContentSource>>()
        val privacy = OutboundPrivacy(emptySet(), "blocked") { recipient, _, sources ->
            assertEquals("media_generate · https://provider.example", recipient.label)
            seen += sources
            false
        }
        assertFailsWith<OutboundPrivacyDenied> {
            withContext(privacy) {
                invoke("media_generate", """{"mode":"i2v","prompt":"fixture","images":["https://images.example/fixture.png"]}""")
            }
        }
        assertEquals(listOf(setOf(LocalContentSource.MEDIA)), seen)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun asyncTaskSurvivesStoreRecreationAndPinsOriginalOriginAndKey()=runBlocking{
        transport.replies+=Json.parseToJsonElement("""{"output":{"task_id":"remote-1","task_status":"PENDING"}}""").jsonObject
        val submitted=invoke("media_generate","""{"mode":"t2v","prompt":"test"}""")
        val id=submitted.getValue("id").jsonPrimitive.content
        assertEquals("PENDING",submitted.getValue("status").jsonPrimitive.content)
        assertFalse(submitted.toString().contains("test-secret"));assertFalse(submitted.containsKey("key_ref"))
        store.save(true,"other","https://other.example","new-secret",templates)
        val restored=MediaServiceStore(app,vault)
        val afterRestart=MediaGenerationTools(app,restored,transport,CapabilityBroker(app))
        transport.replies+=Json.parseToJsonElement("""{"output":{"task_id":"remote-1","task_status":"SUCCEEDED","video_url":"https://cdn.example/test.mp4"}}""").jsonObject
        assertEquals("SUCCEEDED",afterRestart.refresh(id).getValue("status").jsonPrimitive.content)
        assertEquals("https://provider.example/api/v1/tasks/remote-1",transport.calls.last().url)
        assertEquals("test-secret",transport.calls.last().key)
        assertEquals(1,transport.calls.count{it.body!=null});assertTrue(transport.calls.first().async)
        val download=afterRestart.download(id)
        assertTrue(File(download.getValue("path").jsonPrimitive.content).isFile)
        assertEquals(1,restored.task(id).getValue("downloads").jsonArray.size)
        assertFalse(restored.task(id).toString().contains("test-secret"))
    }
    @Test fun refreshingAnExistingTaskChecksConsentBeforeItsProviderRequest() = runBlocking {
        transport.replies += Json.parseToJsonElement("""{"output":{"task_id":"remote-1","task_status":"PENDING"}}""").jsonObject
        val id = invoke("media_generate", """{"mode":"t2v","prompt":"test"}""").s("id")
        val args = """{"id":"$id"}"""
        val denied = OutboundPrivacy(emptySet(), "blocked") { recipient, _, sources ->
            assertEquals("media_task · https://provider.example", recipient.label)
            assertTrue(recipient.requiresFreshConsent)
            assertEquals(setOf(LocalContentSource.CLOUD_FILES), sources)
            false
        }
        assertFailsWith<OutboundPrivacyDenied> { withContext(denied) { invoke("media_task", args) } }
        assertEquals(1, transport.calls.size)
        transport.replies += Json.parseToJsonElement("""{"output":{"task_id":"remote-1","task_status":"PENDING"}}""").jsonObject
        val allowed = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { _, _, sources ->
            assertEquals(setOf(LocalContentSource.DOCUMENT, LocalContentSource.CLOUD_FILES), sources)
            true
        }
        withContext(allowed) { invoke("media_task", args) }
        assertEquals("https://provider.example/api/v1/tasks/remote-1", transport.calls.last().url)
        assertEquals(2, transport.calls.size)
    }

    @Test fun publicReceiptsOmitRemoteAliasesAndLegacyDiagnosticLinks() = runBlocking {
        val remote = "remote-fixture-01"
        transport.replies += Json.parseToJsonElement("""{"request_id":"$remote","output":{"task_id":"$remote","task_status":"PENDING"}}""").jsonObject
        val submitted = invoke("media_generate", """{"mode":"t2v","prompt":"fixture"}""")
        val id = submitted.s("id")
        val saved = store.task(id)
        assertEquals(remote, saved.s("remote_id"))
        assertFalse(remote in submitted.toString())
        store.saveTask(JsonObject(saved + ("provider_detail" to JsonPrimitive(
            "Task $remote; result https://cdn.example/result?signature=fixture-signature",
        ))))
        val listed = tools.definitions.single { it.name == "media_task" }.executor.execute("{}")
        val receipt = Json.parseToJsonElement(listed.content).jsonArray.single().jsonObject
        assertEquals(id, receipt.s("id"))
        assertEquals("PENDING", receipt.s("status"))
        assertFalse(remote in listed.content)
        assertFalse("fixture-signature" in listed.content)
        assertFalse("cdn.example" in listed.content)
    }

    @Test fun signedDownloadDenialSkipsTransportForExplicitAndAutomaticPaths() = runBlocking {
        val url = "https://cdn.example/result.png?token=private-download"
        val response = Json.parseToJsonElement("""{"data":[{"url":"$url"}]}""").jsonObject
        val call = ToolExecutionContext(sessionId = "fixture", turnId = "turn")
        val denied = OutboundPrivacy(emptySet(), "blocked") { recipient, _, sources ->
            assertEquals("media_download · https://cdn.example", recipient.label)
            assertTrue(recipient.requiresFreshConsent)
            assertEquals(setOf(LocalContentSource.CLOUD_FILES), sources)
            false
        }
        transport.replies += response
        val generated = withContext(denied) {
            tools.definitions.single { it.name == "media_generate" }.executor.executeWithContext(
                """{"mode":"t2i","prompt":"test"}""", ToolInvoker { _, _ -> error("not nested") }, call)
        }
        val receipt = Json.parseToJsonElement(generated.content).jsonObject
        val id = receipt.s("id")
        assertEquals(setOf(LocalContentSource.CLOUD_FILES), generated.localSources)
        assertEquals(JsonArray(listOf(JsonPrimitive(0))), receipt["result_indices"])
        assertEquals("blocked", receipt.s("download_note"))
        assertFalse("urls" in receipt)
        assertFalse("private-download" in generated.content)
        val list = tools.definitions.single { it.name == "media_task" }.executor.execute("{}")
        assertEquals(setOf(LocalContentSource.CLOUD_FILES), list.localSources)
        assertFalse("private-download" in list.content)
        assertFailsWith<OutboundPrivacyDenied> {
            withContext(denied) { invoke("media_download", """{"id":"$id"}""") }
        }
        assertEquals(0, transport.downloads)
        tools.download(id)
        val cached = withContext(denied) { invoke("media_download", """{"id":"$id"}""") }
        assertEquals(setOf("id", "index"), cached.keys)
        assertEquals(1, transport.downloads)
    }

    @Test fun withdrawalBetweenPollsStopsBeforeNextTransportCall() = runBlocking {
        val pending = Json.parseToJsonElement("""{"output":{"task_id":"remote-1","task_status":"PENDING"}}""").jsonObject
        transport.replies += pending
        val id = invoke("media_generate", """{"mode":"t2v","prompt":"test"}""").s("id")
        transport.replies += pending
        var checks = 0
        val privacy = OutboundPrivacy(emptySet(), "withdrawn") { _, _, _ -> ++checks == 1 }
        val receipt = withContext(privacy) { invoke("media_task", """{"id":"$id","wait_seconds":1}""") }
        assertEquals(2, checks)
        assertEquals(2, transport.calls.size) // submit and first poll only
        assertEquals("PRIVACY_DENIED", receipt.s("error_code"))
        assertEquals("PENDING", store.task(id).s("status"))
    }

    @Test fun previewAndApprovalSummaryOmitCredentialsAndUnknownFields() = runBlocking {
        val args = """{"mode":"t2i","prompt":"fixture","body":{"model":"fixture","image_url":"https://user:pass@cdn.example/image.png?signature=one&token=two&X-Amz-Credential=three&Expires=four#five","authorization":"secret-auth","vendor_blob":"secret-blob"}}"""
        val preview = invoke("media_request_preview", args)
        val body = preview.getValue("body").jsonObject
        assertEquals("https://cdn.example/image.png", body.s("image_url"))
        val summary = tools.definitions.single { it.name == "media_generate" }.approvalSummary!!.invoke(args)
        for (value in listOf("user:pass", "signature=", "token=", "X-Amz-", "Expires=", "#five", "secret-auth", "secret-blob")) {
            assertFalse(value in preview.toString())
            assertFalse(value in summary)
        }
    }

    @Test fun uncertainSubmissionIsDurableAndRefreshNeverResubmits()=runBlocking{
        transport.failure = IOException("Disconnected after request write")
        val result=invoke("media_generate","""{"mode":"t2i","prompt":"test"}""")
        assertEquals("SUBMISSION_UNKNOWN",result.s("status"))
        val record=store.tasks().single{it.getValue("status").jsonPrimitive.content=="SUBMISSION_UNKNOWN"}
        val id=record.getValue("id").jsonPrimitive.content
        tools.refresh(id)
        assertEquals(1,transport.calls.size)
        assertEquals("SUBMISSION_UNKNOWN",store.task(id).getValue("status").jsonPrimitive.content)
    }
    @Test fun specifiedModelAndParametersReachWireAndSuccessfulResultAttachesRealFile()=runBlocking{
        val raw="""{"mode":"t2i","model":"qwen-image-3.0-pro","prompt":"evening","parameters":{"n":2,"size":"1280*720","seed":37,"watermark":false}}"""
        val preview=invoke("media_request_preview",raw)
        assertEquals("qwen-image-3.0-pro",preview.s("model"))
        val wire=preview.getValue("body").jsonObject
        assertEquals(Json.parseToJsonElement(raw).jsonObject["parameters"],wire["parameters"])
        transport.replies+=Json.parseToJsonElement("""{"data":[{"url":"https://cdn.example/test.png"}]}""").jsonObject
        val definition=tools.definitions.single{it.name=="media_generate"}
        val result=definition.executor.executeWithContext(raw,dev.aiharness.agent.ToolInvoker{_,_->error("unexpected call")},dev.aiharness.agent.ToolExecutionContext(sessionId="media-test"))
        assertEquals(wire,transport.calls.single().body)
        val media=result.media.single()
        assertTrue(media.sessionOwned);assertEquals("image/png",media.mimeType);assertTrue(File(media.path).isFile)
        assertEquals("qwen-image-3.0",store.config().templates.getValue("t2i").model)
        assertFailsWith<IllegalArgumentException>{invoke("media_request_preview","""{"mode":"t2i","model":"specified","prompt":"test","body":{"model":"other"}}""")}
        assertEquals(1,transport.calls.size)
    }

    @Test fun modelDiscoveryUsesSavedAuthorityAndInvalidatesCatalogWhenKeyChanges()=runBlocking {
        transport.replies+=Json.parseToJsonElement("""{"object":"list","data":[{"id":"Doubao-Seedream-5.0-lite"},{"id":"MiniMax-H3"}]}""").jsonObject
        val discovery=MediaModelDiscovery(store,transport)
        val result=discovery.discover()
        assertEquals("https://provider.example/v1/models",result.endpoint)
        assertEquals(listOf("Doubao-Seedream-5.0-lite","MiniMax-H3"), result.models.map { it.id })
        val call=transport.calls.single()
        assertEquals("test-secret",call.key)
        assertNull(call.body)
        assertEquals(result.models,MediaServiceStore(app,vault).catalog()?.models)
        assertTrue(store.publicConfig().getValue("model_options").jsonObject.getValue("i2v").jsonArray.any { it.jsonPrimitive.content == "MiniMax-H3" })
        val old=store.config()
        store.save(true,"test","https://provider.example/v1","changed-test-key",templates)
        assertNull(store.catalog())
        assertFalse(store.saveCatalog(old,result))
        assertFalse(store.publicConfig().toString().contains("changed-test-key"))
    }

    @Test fun tokenHubH3TaskUsesFirstFrameAndDownloadsFromWrappedResponse()=runBlocking {
        store.save(true,"TokenHub","https://ai.ctaigw.cn/v1","test-key",templates)
        transport.replies+=Json.parseToJsonElement("""{"code":200,"data":{"task_id":"h3-remote"}}""").jsonObject
        val args="""{"mode":"i2v","model":"MiniMax-H3","prompt":"小猫搓毛线球","images":["https://generated.example/frame.jpeg"],"parameters":{"duration":5,"resolution":"768P"}}"""
        val submit=invoke("media_generate",args)
        val submitted=transport.calls.single()
        assertEquals("https://ai.ctaigw.cn/v1/video_generation",submitted.url)
        assertFalse(submitted.async)
        assertEquals(5,submitted.body?.getValue("duration")?.jsonPrimitive?.int)
        val item=submitted.body!!.getValue("content").jsonArray[1].jsonObject
        assertEquals("first_frame",item.s("role"))
        transport.replies+=Json.parseToJsonElement("""{"code":200,"data":{"task":{"id":"h3-remote","status":"succeeded","model":"MiniMax-H3","duration":5,"content":{"url":"https://generated.example/cat.mp4"}}}}""").jsonObject
        val done=tools.refresh(submit.s("id"))
        assertEquals("SUCCEEDED",done.s("status"))
        assertEquals("https://ai.ctaigw.cn/v1/query/video_generation/h3-remote",transport.calls.last().url)
        assertEquals(5,done.i("reported_duration"))
        assertTrue(File(tools.download(submit.s("id")).s("path")).isFile)
        assertEquals(1,transport.calls.count { it.body != null })
    }

    @Test fun requestFormatRejectionGuidesOneShotRepairWithoutChangingSavedTemplates()=runBlocking {
        val context=dev.aiharness.agent.ToolExecutionContext(sessionId="repair-session",turnId="turn-1",userText="请生成一张猫咪图")
        val invokeNested=dev.aiharness.agent.ToolInvoker { _,_->error("unexpected nested tool") }
        suspend fun call(name:String,args:JsonObject,turn:dev.aiharness.agent.ToolExecutionContext=context) = tools.definitions
            .single{it.name==name}.executor.executeWithContext(args.toString(),invokeNested,turn)
        val before=store.config().templates
        val args=buildJsonObject { put("mode","t2i");put("model","vendor-image");put("prompt","一只猫");put("parameters",buildJsonObject{put("n",1)}) }
        transport.replies+=Json.parseToJsonElement("""{"error":{"code":"invalid_parameter","message":"Missing required field 'text'. Do not echo https://example.test/private and test-secret"}}""").jsonObject
        val rejected=call("media_generate",args)
        val failure=Json.parseToJsonElement(rejected.content).jsonObject
        assertTrue(rejected.isError && rejected.awaitUser)
        assertEquals("REQUEST_FORMAT",failure.s("failure_type"))
        assertTrue(failure.s("message").contains("https://provider.example"))
        assertFalse(rejected.content.contains("test-secret") || rejected.content.contains("https://example.test/private"))
        val repair=JsonObject(args+mapOf("repair_of" to JsonPrimitive(failure.s("id")),"request_template" to buildJsonObject {
            put("submit_path","/v1/images/create")
            put("body",buildJsonObject { put("model","\$model");put("text","\$prompt");put("options","\$parameters") })
            put("result_paths",buildJsonArray { add("image.url") })
        }))
        assertFailsWith<IllegalArgumentException> { call("media_request_preview",repair) }
        val next=context.copy(turnId="turn-2",userText="这是供应商的脱敏示例，按示例继续。")
        assertFailsWith<IllegalArgumentException> { call("media_request_preview",repair,next.copy(sessionId="other")) }
        assertFailsWith<IllegalArgumentException> { call("media_generate",repair,next) }
        val preview=Json.parseToJsonElement(call("media_request_preview",repair,next).content).jsonObject
        assertFailsWith<IllegalArgumentException> { call("media_generate",JsonObject(repair+("prompt" to JsonPrimitive("后改的参数"))),next) }
        assertEquals("https://provider.example/v1/images/create",preview.s("url"))
        transport.replies+=Json.parseToJsonElement("""{"image":{"url":"https://cdn.example/cat.png"}}""").jsonObject
        val success=call("media_generate",repair,next)
        assertFalse(success.isError)
        assertTrue(File(success.media.single().path).isFile)
        assertEquals(preview.getValue("body").jsonObject, transport.calls.last().body)
        assertEquals(before,store.config().templates)
        assertEquals(2,transport.calls.size)
    }

    @Test fun queryRepairKeepsAcceptedTaskAndNeverResubmits() = runBlocking {
        val context = dev.aiharness.agent.ToolExecutionContext(sessionId="query-session", turnId="query-turn", userText="按供应商文档查询")
        val nested = dev.aiharness.agent.ToolInvoker { _, _ -> error("unexpected tool") }
        suspend fun call(name: String, args: JsonObject, turn: dev.aiharness.agent.ToolExecutionContext = context) =
            tools.definitions.single { it.name == name }.executor.executeWithContext(args.toString(), nested, turn)
        transport.replies += Json.parseToJsonElement("""{"output":{"task_id":"existing-task","task_status":"PENDING"}}""").jsonObject
        val submit = call("media_generate", buildJsonObject { put("mode", "t2v"); put("prompt", "猫咪") })
        val id = Json.parseToJsonElement(submit.content).jsonObject.s("id")
        val query = buildJsonObject { put("id", id) }
        transport.replies += Json.parseToJsonElement("""{"code":404,"msg":"invalid URL (GET /wrong)"}""").jsonObject
        val failed = call("media_task", query)
        assertTrue(failed.isError && failed.awaitUser)
        assertEquals("QUERY_NEEDS_DOCUMENT", Json.parseToJsonElement(failed.content).jsonObject.s("status"))
        assertEquals("PENDING", store.task(id).s("status"))
        val corrected = JsonObject(query + ("query_template" to buildJsonObject {
            put("task_path", "/v1/video-status/{task_id}")
            put("status_path", "payload.state")
            put("result_paths", buildJsonArray { add("payload.asset") })
        }))
        assertFailsWith<IllegalArgumentException> { call("media_task", corrected, context.copy(sessionId="another")) }
        transport.replies += Json.parseToJsonElement("""{"payload":{"state":"completed","asset":"https://cdn.example/cat.mp4"}}""").jsonObject
        val result = call("media_task", corrected)
        assertEquals("video/mp4", result.media.single().mimeType)
        assertEquals("https://provider.example/v1/video-status/existing-task", transport.calls.last().url)
        assertEquals(1, transport.calls.count { it.body != null })
    }

    @Test fun reorderedPreviewAndSubmissionSaveOpenAiInlineImageLocally() = runBlocking {
        store.save(true, "TokenMetro", "https://tokenmetro.com/v1", "test-secret", templates)
        val previewArgs = """{"mode":"t2i","model":"gpt-image-2.6-sunburst","prompt":"fixture","parameters":{"size":"1024x1024","n":1},"request_template":{"submit_path":"/v1/images/generations","body":{"model":"${'$'}model","prompt":"${'$'}prompt","size":"1024x1024","n":1},"result_paths":["data.0.url","data.url"]}}"""
        val root = Json.parseToJsonElement(previewArgs).jsonObject
        fun reverseKeys(node: JsonElement): JsonElement = when (node) {
            is JsonObject -> JsonObject(node.entries.reversed().associate { (key, value) -> key to reverseKeys(value) })
            is JsonArray -> JsonArray(node.map(::reverseKeys))
            else -> node
        }
        val context = ToolExecutionContext("preview-reorder", "turn-1", "生成测试图片")
        val nested = ToolInvoker { _, _ -> error("unexpected tool") }
        suspend fun call(name: String, raw: String) = tools.definitions.single { it.name == name }.executor.executeWithContext(raw, nested, context)
        val reordered = reverseKeys(root).toString()
        assertNotEquals(previewArgs, reordered)
        assertEquals(tools.approvalFingerprint(previewArgs), tools.approvalFingerprint(reordered))
        call("media_request_preview", previewArgs)
        val changed = JsonObject(root + ("prompt" to JsonPrimitive("different prompt"))).toString()
        assertFailsWith<IllegalArgumentException> { call("media_generate", changed) }
        transport.replies += buildJsonObject {
            put("data", buildJsonArray { add(buildJsonObject { put("b64_json", TEST_PNG) }) })
            put("request_id", "image-fixture-1")
        }
        val result = call("media_generate", reordered)
        val summary = Json.parseToJsonElement(result.content).jsonObject
        assertEquals("SUCCEEDED", summary.s("status"))
        assertEquals(1, summary.i("result_count"))
        assertEquals("image-fixture-1", summary.s("request_id"))
        assertEquals("image/png", result.media.single().mimeType)
        assertContentEquals(Base64.getDecoder().decode(TEST_PNG), File(result.media.single().path).readBytes())
        assertEquals(result.media.single().path, tools.download(summary.s("id")).s("path"))
        assertFalse(summary.toString().contains(TEST_PNG))
        assertFalse(store.task(summary.s("id")).toString().contains(TEST_PNG))
        assertEquals(0, transport.downloads)
        assertEquals(1, transport.calls.size)
    }

    @Test fun tokenMetroSavedAddressUsesFlareAndTheExampleBodyWithoutCatalog() = runBlocking {
        val fullUrl = "https://tokenmetro.com/v1/images/generations"
        store.save(true, "TokenMetro", fullUrl, "fixture-key", templates)
        assertEquals("https://tokenmetro.com/v1", store.config().origin)
        assertEquals("gpt-image-2.5-flare", store.config().templates.getValue("t2i").model)
        assertNull(store.catalog())
        val info = invoke("media_service_info", "{}")
        assertEquals("gpt-image-2.5-flare", info.getValue("model_options").jsonObject.getValue("t2i").jsonArray.single().jsonPrimitive.content)
        val raw = """{"mode":"t2i","prompt":"A serene koi pond at sunset, ukiyo-e style."}"""
        val preview = invoke("media_request_preview", raw)
        assertEquals(fullUrl, preview.s("url"))
        val expected = Json.parseToJsonElement("""{"model":"gpt-image-2.5-flare","prompt":"A serene koi pond at sunset, ukiyo-e style.","size":"1024x1024","n":1}""").jsonObject
        assertEquals(expected, preview.getValue("body").jsonObject)
        transport.replies += Json.parseToJsonElement("""{"data":[{"url":"https://image.example/artifact"}]}""").jsonObject
        val result = tools.definitions.single { it.name == "media_generate" }.executor.executeWithContext(
            raw, ToolInvoker { _, _ -> error("unexpected tool") }, ToolExecutionContext("tokenmetro-flare-test"),
        )
        assertEquals("image/png", result.media.single().mimeType)
        assertEquals(expected, transport.calls.single().body)
        assertEquals(fullUrl, transport.calls.single().url)
        assertFalse(transport.calls.single().async)
        val updated = JsonObject(store.config().templates.mapValues { it.value.json() } +
            ("t2i" to store.config().templates.getValue("t2i").copy(model = "gpt-image-2.6-sunburst", submitPath = "/custom/image").json()))
        store.save(true, "TokenMetro", "https://tokenmetro.com/v1", null, updated.toString())
        assertEquals("/custom/image", store.config().templates.getValue("t2i").submitPath)
        assertEquals("gpt-image-2.6-sunburst", store.config().templates.getValue("t2i").model)
    }

    @Test fun hangzhouDefaultsUseSupportedRoutesAndPreserveAnExplicitModel() = runBlocking {
        val base = "https://aistore.hztele.com.cn/v1"
        store.save(true, "Hangzhou", base, "fixture-key", templates)
        val info = invoke("media_service_info", "null")
        val modes = info.getValue("mode_status").jsonObject
        val options = info.getValue("model_options").jsonObject
        for ((mode, model) in mapOf("t2i" to "Doubao-Seedream-5.0-lite", "i2v" to "cdance2.5")) {
            val state = modes.getValue(mode).jsonObject
            assertEquals(model, state.s("model"))
            assertEquals(JsonPrimitive(true), state["route_configured"])
            assertTrue(JsonPrimitive(model) in options.getValue(mode).jsonArray)
        }
        val prompt = """{"mode":"i2v","prompt":"roll the yarn","images":["https://cdn.example/frame.jpeg"]}"""
        val preview = invoke("media_request_preview", prompt)
        val body = preview.getValue("body").jsonObject
        assertEquals("https://aistore.hztele.com.cn/v1/contents/generations/tasks", preview.s("url"))
        assertEquals(JsonPrimitive(false), preview["dashscope_async"])
        assertEquals(5, body.i("duration"))
        assertFalse(body.containsKey("ratio"))
        assertEquals("https://cdn.example/frame.jpeg", body.getValue("content").jsonArray.last().jsonObject
            .getValue("image_url").jsonObject.s("url"))
        val wrongRatio = """{"mode":"i2v","prompt":"roll the yarn","images":["https://cdn.example/frame.jpeg"],"parameters":{"ratio":"16:9"}}"""
        assertFailsWith<IllegalArgumentException> { invoke("media_request_preview", wrongRatio) }
        val selected = MediaProviderProfiles.select(base, "i2v", store.config().templates.getValue("i2v"), "another-model")
        val changed = JsonObject(store.config().templates.mapValues { it.value.json() } + ("i2v" to selected.json()))
        store.save(true, "Hangzhou", base, null, changed.toString())
        val updated = store.publicConfig()
        val state = updated.getValue("mode_status").jsonObject.getValue("i2v").jsonObject
        assertEquals("another-model", state.s("model"))
        assertEquals(JsonPrimitive(false), state["route_configured"])
        assertTrue(JsonPrimitive("i2v") in updated.getValue("route_setup_required").jsonArray)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun hangzhouVideoModesPreviewSubmitAndPollOnTheirSeedanceRoute() = runBlocking {
        val base = "https://aistore.hztele.com.cn"
        val path = "/v1/contents/generations/tasks"
        store.save(true, "Hangzhou", "$base/v1", "fixture-key", templates)
        val prefs = app.getSharedPreferences("media-service", 0)
        val saved = store.config().templates.toMutableMap()
        for (mode in listOf("t2v", "r2v")) saved[mode] = MediaProtocol.presets().getValue(mode)
        val oldTemplates = JsonObject(saved.mapValues { it.value.json() }).toString()
        assertTrue(prefs.edit().putString("templates", oldTemplates).commit())
        val info = store.publicConfig()
        assertTrue(info.getValue("route_setup_required").jsonArray.isEmpty())
        val modes = info.getValue("mode_status").jsonObject
        val modelOptions = info.getValue("model_options").jsonObject
        val references = """[{"type":"reference_image","url":"https://assets.example/cat.jpg"},{"type":"reference_video","url":"https://assets.example/ref.mp4"},{"type":"reference_audio","url":"https://assets.example/ref.wav"}]"""
        val requests = mapOf(
            "t2v" to """{"mode":"t2v","prompt":"A cat playing with yarn"}""",
            "r2v" to """{"mode":"r2v","prompt":"A cat playing with yarn","references":$references}""",
        )
        for ((mode, args) in requests) {
            assertEquals(path, modes.getValue(mode).jsonObject.s("submit_path"))
            assertEquals(JsonPrimitive("cdance2.5"), modelOptions.getValue(mode).jsonArray.first())
            val preview = invoke("media_request_preview", args)
            assertEquals(base + path, preview.s("url"))
            assertEquals(JsonPrimitive(true), preview["async"])
            assertEquals(JsonPrimitive(false), preview["dashscope_async"])
            val body = preview.getValue("body").jsonObject
            assertEquals("cdance2.5", body.s("model"))
            assertEquals("16:9", body.s("ratio"))
            assertEquals(5, body.i("duration"))
            val content = body.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals("text", content.first().s("type"))
            if (mode == "t2v") assertEquals(1, content.size)
            else {
                assertEquals(listOf("reference_image", "reference_video", "reference_audio"), content.drop(1).map { it.s("role") })
                assertEquals(listOf("image_url", "video_url", "audio_url"), content.drop(1).map { it.s("type") })
                assertEquals("https://assets.example/cat.jpg", content[1].getValue("image_url").jsonObject.s("url"))
            }
            transport.replies += Json.parseToJsonElement("""{"id":"remote-$mode","status":"queued"}""").jsonObject
            val receipt = invoke("media_generate", args)
            assertEquals(body, transport.calls.last().body)
            assertEquals("remote-$mode", store.task(receipt.s("id")).s("remote_id"))
            transport.replies += Json.parseToJsonElement("""{"id":"remote-$mode","status":"succeeded","content":{"video_url":"https://assets.example/result.mp4"}}""").jsonObject
            assertEquals("SUCCEEDED", tools.refresh(receipt.s("id")).s("status"))
            assertEquals("$base$path/remote-$mode", transport.calls.last().url)
            assertTrue(File(tools.download(receipt.s("id")).s("path")).isFile)
        }
        assertEquals(2, transport.calls.count { it.body != null })
        assertEquals(oldTemplates, prefs.getString("templates", null))
    }

    @Test fun documentedSeedanceReferenceTemplateExpandsInRequestPreview() = runBlocking {
        store.save(true, "Hangzhou", "https://aistore.hztele.com.cn/v1", "fixture-key", templates)
        val placeholder = "\$seedance_reference_content"
        assertTrue(placeholder in MediaGenerationTools.GENERATE)
        val preview = invoke("media_request_preview", """{
          "mode":"r2v","model":"cdance2.5","prompt":"fixture text",
          "references":[{"type":"reference_image","url":"https://assets.example/reference.jpg"}],
          "request_template":{
            "submit_path":"/v1/contents/generations/tasks",
            "body":{"model":"${'$'}model","content":"$placeholder"},"async":true,
            "task_path":"/v1/contents/generations/tasks/{task_id}","task_id_path":"id","status_path":"status",
            "result_paths":["content.video_url"]
          }
        }""")
        val body = preview.getValue("body").jsonObject
        assertFalse(placeholder in body.toString())
        val parts = body.getValue("content").jsonArray
        assertEquals("fixture text", parts[0].jsonObject.s("text"))
        assertEquals("reference_image", parts[1].jsonObject.s("role"))
        assertEquals("https://assets.example/reference.jpg", parts[1].jsonObject.getValue("image_url").jsonObject.s("url"))
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun hangzhouReferenceModeRejectsFirstFrameAndInlineReferencesWithoutNetwork() = runBlocking {
        store.save(true, "Hangzhou", "https://aistore.hztele.com.cn/v1", "fixture-key", templates)
        for (reference in listOf(
            """{"type":"first_frame","url":"https://assets.example/frame.jpg"}""",
            """{"type":"reference_image","url":"data:image/png;base64,YQ=="}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                invoke("media_request_preview", """{"mode":"r2v","prompt":"fixture","references":[$reference]}""")
            }
        }
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun knownProvidersRejectMismatchedStockTemplateBeforeNetwork() = runBlocking {
        store.save(true, "Hangzhou", "https://aistore.hztele.com.cn", "test-secret", templates)
        assertFailsWith<IllegalArgumentException> { invoke("media_request_preview", """{"mode":"t2i","model":"gpt-image-2.5-flare","prompt":"fixture"}""") }
        assertFailsWith<IllegalArgumentException> { invoke("media_generate", """{"mode":"t2i","model":"gpt-image-2.5-flare","prompt":"fixture"}""") }
        assertEquals(0, transport.calls.size)
        store.save(true, "TokenMetro", "https://tokenmetro.com/gateway/v1", "test-secret", templates)
        val result = invoke("media_request_preview", """{"mode":"t2i","model":"gpt-image-2.6-sunburst","prompt":"fixture","parameters":{"n":1,"size":"1024x1024"}}""")
        assertEquals("https://tokenmetro.com/gateway/v1/images/generations", result.s("url"))
        val body = result.getValue("body").jsonObject
        assertEquals(setOf("model", "prompt", "n", "size"), body.keys)
    }

    @Test fun capturesHttpFailureAndConnectionStageWithoutAnotherPost() = runBlocking {
        transport.failure = MediaHttpException(502, "upstream_gone", "Upstream is temporarily unavailable", "gateway-req-123")
        val args = """{"mode":"t2i","prompt":"fixture"}"""
        val gateway = invoke("media_generate", args)
        assertEquals("SUBMISSION_UNKNOWN", gateway.s("status"))
        assertEquals(502, gateway.i("http_status"))
        assertEquals("gateway-req-123", gateway.s("request_id"))
        assertEquals("upstream_gone", gateway.s("error_code"))
        transport.failure = MediaTransportException(MediaTransportProblem.TIMEOUT, MediaRequestPhase.CONNECT)
        val timeout = invoke("media_generate", args)
        assertEquals("REQUEST_NOT_SENT", timeout.s("status"))
        assertEquals("CONNECT", timeout.s("request_phase"))
        assertEquals("TIMEOUT", timeout.s("error_code"))
        tools.refresh(timeout.s("id"))
        assertEquals(2, transport.calls.size)
    }

    @Test fun retainsHangzhouH3UpstreamRouteRejection() = runBlocking {
        store.save(true, "Hangzhou", "https://aistore.hztele.com.cn/v1", "test-secret", templates)
        transport.replies += Json.parseToJsonElement("""{"code":1020001002,"data":null,"msg":"创建 MiniMax 视频任务失败：Invalid URL (POST /v1/video_generation)"}""").jsonObject
        val response = invoke("media_generate", """{"mode":"i2v","model":"minimax-h3","prompt":"fixture","images":["https://cdn.example/frame.jpeg"],"parameters":{"duration":5,"resolution":"768P","ratio":"16:9"}}""")
        assertEquals("FAILED", response.s("status"))
        assertEquals("UPSTREAM_ROUTE", response.s("failure_type"))
        assertEquals("1020001002", response.s("error_code"))
        assertTrue(response.s("remote_id").isBlank())
        tools.refresh(response.s("id"))
        assertEquals(1, transport.calls.size)
    }

    @Test fun hangzhouWanUsesSeedreamFrameAndContinuesPollingAfterTransientGatewayReplies() = runBlocking {
        val base = "https://aistore.hztele.com.cn/v1"
        val source = "https://cdn.example/seedream.jpeg"
        val gpt = checkNotNull(MediaProviderProfiles.preset("https://tokenmetro.com/v1", "t2i", "gpt-image-2.5-flare"))
        val inherited = JsonObject(MediaProtocol.presets().mapValues { it.value.json() } + ("t2i" to gpt.json()))
        store.save(true, "Hangzhou", base, "test-key", inherited.toString())
        val image = invoke("media_request_preview", """{"mode":"t2i","model":"Doubao-Seedream-5.0-lite","prompt":"kitten"}""")
        assertEquals("url", image.getValue("body").jsonObject.s("response_format"))

        val context = ToolExecutionContext(sessionId = "seedream-wan", turnId = "turn-1", userText = "用同一首帧生成五秒视频")
        val nested = ToolInvoker { _, _ -> error("Unexpected nested tool") }
        suspend fun call(name: String, args: String) = tools.definitions.single { it.name == name }.executor.executeWithContext(args, nested, context)
        val args = """{"mode":"i2v","model":"wan2.7-i2v","prompt":"kitten rolls the yarn","images":["$source"]}"""
        val preview = Json.parseToJsonElement(call("media_request_preview", args).content).jsonObject
        assertEquals("https://aistore.hztele.com.cn/v1/video/generations", preview.s("url"))
        assertEquals(JsonPrimitive(false), preview["dashscope_async"])
        val body = preview.getValue("body").jsonObject
        assertEquals(source, body.s("img_url"))
        assertEquals(5, body.i("duration"))
        assertEquals("16:9", body.s("resolution_ratio"))
        assertEquals("480P", body.s("resolution"))
        assertFalse(body.containsKey("parameters"))

        transport.replies += Json.parseToJsonElement("""{"code":10000,"data":{"requestId":"wan-task-1"}}""").jsonObject
        val receipt = Json.parseToJsonElement(call("media_generate", args).content).jsonObject
        val id = receipt.s("id")
        assertEquals("wan-task-1", store.task(receipt.s("id")).s("remote_id"))
        assertEquals("PENDING", receipt.s("status"))
        assertFalse(transport.calls.single().async)
        assertEquals(body, transport.calls.single().body)

        val query = """{"id":"$id"}"""
        for (raw in listOf("""{"code":"990003","processing":true,"data":null}""", """{"code":500,"data":null}""")) {
            transport.replies += Json.parseToJsonElement(raw).jsonObject
            val running = call("media_task", query)
            assertFalse(running.isError)
            assertEquals("RUNNING", store.task(id).s("status"))
        }
        transport.replies += Json.parseToJsonElement("""{"code":"10000","data":{"status":2,"task_result":{"out_video":["https://cdn.example/result.mp4"]}}}""").jsonObject
        val done = call("media_task", query)
        assertEquals("SUCCEEDED", store.task(id).s("status"))
        assertEquals("video/mp4", done.media.single().mimeType)
        assertEquals(1, transport.calls.count { it.body != null })
        assertTrue(transport.calls.drop(1).all { it.url == "https://aistore.hztele.com.cn/v1/video/generations/wan-task-1" })
    }

    @Test fun previewAndTemplateEditsAreOfflineAndCredentialChangesCannotFollowOriginSilently()=runBlocking{
        val preview=invoke("media_request_preview","""{"mode":"t2i","prompt":"quoted \"text\""}""")
        assertTrue(transport.calls.isEmpty());assertFalse(preview.toString().contains("test-secret"))
        val template=MediaProtocol.presets().getValue("t2i").json()
        invoke("media_template_update",buildJsonObject{put("mode","t2i");put("template",template)}.toString())
        assertTrue(transport.calls.isEmpty())
        assertFailsWith<IllegalArgumentException>{store.save(true,"other","https://other.example",null,templates)}
        assertEquals("https://provider.example",store.config().origin)
        assertFalse(store.publicConfig().containsKey("key_ref"))
    }

    private companion object {
        const val TEST_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGM4G6CgcHomAAl0AsIFKeo+AAAAAElFTkSuQmCC"
    }
}
