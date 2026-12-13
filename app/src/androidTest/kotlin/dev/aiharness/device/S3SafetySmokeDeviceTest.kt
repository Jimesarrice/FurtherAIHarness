package dev.aiharness.device

import android.app.Instrumentation
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.activity.compose.setContent
import androidx.lifecycle.SavedStateHandle
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.Approver
import dev.aiharness.agent.PreToolDecision
import dev.aiharness.agent.HostTools
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.feature.chat.ChatScreen
import dev.aiharness.feature.chat.ChatToolRegistryFactory
import kotlinx.coroutines.flow.flow
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aiharness.MainActivity
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.feature.chat.ChatEngineFactory
import dev.aiharness.feature.chat.ChatViewModel
import dev.aiharness.feature.chat.FakeChatStore
import dev.aiharness.feature.chat.FakeDeepSeekChatTools
import dev.aiharness.feature.chat.FakeLocalChatModelSource
import dev.aiharness.feature.chat.FakeToolRegistryFactory
import dev.aiharness.feature.chat.LocalContentAudit
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses synthetic data only; no cloud connection, grants, biometrics, or external writes. */
@RunWith(AndroidJUnit4::class)
class S3SafetySmokeDeviceTest {
    private val instrumentation: Instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private suspend fun resumedActivity(): MainActivity {
        val context = instrumentation.targetContext
        val launched = shell("am start -W -f 0x04000000 -n ${context.packageName}/dev.aiharness.MainActivity")
        check("Status: ok" in launched) { "Could not launch test activity: $launched" }
        return kotlinx.coroutines.withTimeoutOrNull(10_000) {
            var current: MainActivity? = null
            while (current == null) {
                instrumentation.runOnMainSync {
                    current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull()
                }
                if (current == null) delay(50)
            }
            checkNotNull(current)
        } ?: error("MainActivity did not reach RESUMED after launch: $launched")
    }

    @Test fun nativeBiometricPromptNeverRunsSyntheticToolWhenCancelledOrUnavailable(): Unit = runBlocking {
        val activity = resumedActivity()
        val provider = ProviderEntity("bio-provider", "Synthetic", "openai", "https://disabled.example.test/v1", null, createdAt = 1)
        val model = ModelEntity("bio-model", provider.id, "fixture", "Fixture", addedAt = 1)
        val session = SessionEntity("bio-fixture", null, "Synthetic biometric smoke", model.id, createdAt = 1, updatedAt = 1)
        val store = FakeChatStore(listOf(session), listOf(model), listOf(provider))
        val events = InMemoryEventStore()
        val executions = AtomicInteger()
        val calls = AtomicInteger()
        val fixture = ToolDefinition(ToolSchema("intent_send", "synthetic only", "{}"), isReadOnly = false,
            executor = ToolExecutor { executions.incrementAndGet(); ToolResult("synthetic effect") })
        val registry = object : ChatToolRegistryFactory {
            override fun create(budget: dev.aiharness.agent.SearchBudget) = ToolRegistry(listOf(fixture))
        }
        val host = object : HostTools {
            override fun definitions() = emptyList<ToolDefinition>()
            override fun approvalMode() = ApprovalMode.FULL // Synthetic tool only; native gate still required.
        }
        val engines = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?) =
                object : CompletionEngine {
                    override val id = "synthetic-biometric"
                    override suspend fun stop() = Unit
                    override fun stream(request: GenerateRequest) = flow {
                        if (calls.getAndIncrement() == 0) {
                            emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("bio-call", "intent_send", "{}")))
                            emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                        } else emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
        }
        lateinit var vm: ChatViewModel
        instrumentation.runOnMainSync {
            vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to session.id)), store, engines,
                FakeLocalChatModelSource(), FakeDeepSeekChatTools(), registry, events, Dispatchers.IO, host)
            activity.setContent { AiHarnessTheme { ChatScreen(session.id, viewModel = vm) } }
        }
        fun nativePromptVisible() = instrumentation.uiAutomation.rootInActiveWindow
            ?.findAccessibilityNodeInfosByText("验证高风险工具操作").orEmpty().isNotEmpty()
        try {
            withTimeout(10_000) { vm.state.first { it.historyLoaded && it.selectedModelEntityId == model.id } }
            instrumentation.runOnMainSync { assertTrue(vm.send("Test a synthetic authorization")) }
            var promptShown = false
            withTimeout(10_000) {
                while (vm.state.value.running || calls.get() == 0) {
                    if (nativePromptVisible()) {
                        promptShown = true
                        assertEquals(0, executions.get())
                        shell("input keyevent KEYCODE_BACK")
                        break
                    }
                    delay(75)
                }
            }
            withTimeout(10_000) { vm.state.first { !it.running && it.approval == null } }
            assertEquals(0, executions.get())
            val denial = events.events(session.id).map { it.event }.filterIsInstance<SessionEvent.ToolResult>().single()
            assertEquals("bio-call", denial.callId)
            assertTrue(denial.isError)
            assertTrue(denial.content, denial.content.contains("生物识别"))
            android.util.Log.i("S3SafetySmoke", "biometricPromptShown=$promptShown; no tool execution")
        } finally {
            if (nativePromptVisible()) shell("input keyevent KEYCODE_BACK")
            instrumentation.runOnMainSync { vm.disposeRuntime(); activity.finish() }
        }
    }

    @Test fun officeToolsHandOffOnlyMapAndDraftIntents(): Unit = runBlocking {
        val context = instrumentation.targetContext
        val activity = resumedActivity()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "s3-office-handoff-").toFile()
        val broker = CapabilityBroker(context)
        instrumentation.runOnMainSync { broker.attach(activity); broker.foreground = true }
        val captured = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if ((intent.action == Intent.ACTION_VIEW && intent.scheme == "geo") || intent.action == Intent.ACTION_SENDTO) {
                    captured += Intent(intent)
                    // Keep system handoff on-device without opening a real account or transmitting data.
                    return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
                }
                return null
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            val tools = OfficeSystemTools(context, broker).definitions(SafeFileSystem(root)).associateBy { it.name }
            val map = tools.getValue("map_open")
            val mail = tools.getValue("mail_compose_intent")
            for (tool in listOf(map, mail)) {
                assertEquals(1, tool.approvalLevel?.invoke("{}"))
                assertTrue(ApprovalGate(approver = Approver { _, _, _ -> false }, mode = { ApprovalMode.MANUAL })
                    .decide(tool, "{}") is PreToolDecision.Deny)
            }
            assertTrue(captured.isEmpty())
            assertFalse(map.executor.execute("""{"latitude":0,"longitude":0,"query":"AIH synthetic fixture"}""").isError)
            val draft = mail.executor.execute("""{"to":"fixture@example.invalid","subject":"Synthetic S3","body":"draft only"}""")
            assertFalse(draft.isError)
            assertTrue(draft.content.contains("未发送"))
            assertEquals(2, captured.size)
            assertEquals(Intent.ACTION_VIEW, captured[0].action)
            assertEquals("geo:0.0,0.0?q=AIH%20synthetic%20fixture", captured[0].dataString)
            assertEquals(Intent.ACTION_SENDTO, captured[1].action)
            assertEquals("mailto:fixture@example.invalid?subject=Synthetic%20S3&body=draft%20only", captured[1].dataString)
            assertEquals(null, captured[1].clipData)
            assertEquals(0, captured[1].flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } finally {
            instrumentation.removeMonitor(monitor)
            root.delete()
        }
    }

    @Test fun systemPrintPreviewCanBeCancelledWithoutSubmittingJob() = runBlocking {
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "s3-print-fixture-").toFile()
        val activity = resumedActivity()
        val broker = CapabilityBroker(context)
        instrumentation.runOnMainSync { broker.attach(activity); broker.foreground = true }
        val fixture = File(root, "synthetic-preview.pdf")
        try {
            val pdf = PdfDocument()
            try {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 200, 1).create())
                pdf.finishPage(page)
                fixture.outputStream().use { pdf.writeTo(it) }
            } finally {
                pdf.close()
            }
            val manager = activity.getSystemService(android.print.PrintManager::class.java)
            val before = manager.printJobs.map { it.id }.toSet()
            val tool = OfficeSystemTools(context, broker).definitions(SafeFileSystem(root)).single { it.name == "print_document" }
            val result = tool.executor.execute("""{"path":"synthetic-preview.pdf"}""")
            assertFalse(result.isError)
            assertTrue(result.content.contains("未验证是否打印"))
            fun previewOpen() = instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith(".printspooler") == true
            try {
                withTimeout(10_000) { while (!previewOpen()) delay(75) }
                shell("input keyevent KEYCODE_BACK")
                withTimeout(10_000) {
                    while (previewOpen() || manager.printJobs.any { it.id !in before && !it.isCancelled && !it.isFailed }) delay(75)
                }
            } finally {
                if (previewOpen()) shell("input keyevent KEYCODE_BACK")
            }
            assertTrue(fixture.isFile)
        } finally {
            fixture.delete()
            root.delete()
        }
    }

    @Test fun systemDocumentPickerSavesAndImportsOnlyTheChosenFixture(): Unit = runBlocking {
        org.junit.Assume.assumeTrue("Requires explicit local DocumentsUI selection", InstrumentationRegistry.getArguments().getString("safInteractive") == "true")
        val context = instrumentation.targetContext
        val resolver = context.contentResolver
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "s3-saf-roundtrip-").toFile()
        val filename = "aih-saf-${java.util.UUID.randomUUID()}.txt"
        val shared = "/sdcard/Download/$filename"
        val payload = "SAF round trip / $filename\n文件验收\n".toByteArray(Charsets.UTF_8)
        val source = File(root, "source.txt").apply { writeBytes(payload) }
        val imported = File(root, "imported.txt")
        val activity = resumedActivity()
        val broker = CapabilityBroker(context)
        instrumentation.runOnMainSync { broker.attach(activity); broker.foreground = true }
        fun tools() = OfficeSystemTools(context, broker).definitions(SafeFileSystem(root)).associateBy { it.name }
        fun grants() = resolver.persistedUriPermissions.associate { it.uri to (it.isReadPermission to it.isWritePermission) }
        val before = grants()
        val prefs = context.getSharedPreferences("office-saf-grants", 0)
        val priorIds = prefs.all.keys
        var documentId: String? = null
        var pickedUri: android.net.Uri? = null
        var attemptedSave = false
        try {
            check(shell("ls -d $shared").trim() != shared) { "Fixture already present" }
            val initial = tools()
            val save = async(Dispatchers.IO) {
                initial.getValue("saf_write").executor.execute("""{"path":"source.txt","name":"$filename","mime":"text/plain"}""")
            }
            attemptedSave = true
            android.util.Log.i("S3SafetySmoke", "saf_save_pending file=$filename; select local Downloads and save")
            val saved = kotlinx.coroutines.withTimeoutOrNull(100_000) { save.await() }
                ?: error("System save did not return a result")
            assertFalse(saved.content, saved.isError)
            assertTrue(saved.content, saved.content.contains("${payload.size} 字节"))
            assertEquals(shared, shell("ls -d $shared").trim())
            assertEquals("Save must not persist a write grant", before, grants())

            val pick = async(Dispatchers.IO) {
                initial.getValue("saf_pick").executor.execute("""{"mime":"text/plain"}""")
            }
            android.util.Log.i("S3SafetySmoke", "saf_pick_pending file=$filename; select only this fixture")
            val picked = kotlinx.coroutines.withTimeoutOrNull(100_000) { pick.await() }
                ?: error("System file selection did not return a result")
            assertFalse(picked.content, picked.isError)
            val id = Json.parseToJsonElement(picked.content).jsonObject.getValue("document_id").jsonPrimitive.content
            assertFalse(id in priorIds)
            documentId = id
            val uri = android.net.Uri.parse(checkNotNull(prefs.getString(id, null)))
            pickedUri = uri
            assertFalse(uri in before)
            assertEquals(mapOf(uri to (true to false)), grants().filterKeys { it !in before })
            assertEquals(before, grants().filterKeys { it in before })
            val info = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            assertEquals(filename, info?.use { if (it.moveToFirst()) it.getString(0) else null })

            // New tool instance must still resolve the persisted ID; no arbitrary URI is passed to the tool.
            val read = tools().getValue("saf_read").executor
            val arguments = """{"document_id":"$id","path":"imported.txt"}"""
            val copied = read.execute(arguments)
            assertFalse(copied.content, copied.isError)
            assertTrue("Saved and imported bytes must match the original", payload.contentEquals(imported.readBytes()))
            imported.writeText("existing workspace content")
            assertRejected { read.execute(arguments) }
            assertEquals("existing workspace content", imported.readText())
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertRejected { read.execute("""{"document_id":"$id","path":"revoked.txt"}""") }
            assertFalse(File(root, "revoked.txt").exists())
            assertEquals(before, grants())
        } finally {
            if (documentNodes().isNotEmpty()) shell("input keyevent KEYCODE_BACK")
            pickedUri?.let { uri ->
                if (uri !in before && grants()[uri]?.first == true) {
                    resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            documentId?.let { check(prefs.edit().remove(it).commit()) }
            if (attemptedSave) {
                shell("rm -f $shared")
                check(shell("ls -d $shared").trim() != shared) { "Could not remove synthetic Downloads fixture" }
            }
            source.delete()
            imported.delete()
            check(root.delete())
        }
    }

    private suspend fun assertRejected(action: suspend () -> ToolResult) {
        val rejected = try {
            action().isError
        } catch (e: IllegalArgumentException) {
            true
        }
        assertTrue("Expected the file operation to be rejected", rejected)
    }

    private fun documentNodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        fun tree(node: android.view.accessibility.AccessibilityNodeInfo): Sequence<android.view.accessibility.AccessibilityNodeInfo> =
            sequenceOf(node) + (0 until node.childCount).asSequence().mapNotNull { node.getChild(it) }.flatMap { tree(it) }
        return instrumentation.uiAutomation.rootInActiveWindow
            ?.takeIf { it.packageName?.toString() in setOf("com.google.android.documentsui", "com.android.documentsui") }
            ?.let { tree(it).filter { node -> node.isVisibleToUser }.toList() }.orEmpty()
    }

    @Test fun systemDocumentPickerBackDoesNotGrantAccess() = runBlocking {
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "s3-saf-fixture-").toFile()
        val broker = CapabilityBroker(context)
        val priorGrants = context.contentResolver.persistedUriPermissions.map { it.uri to it.isReadPermission }.toSet()
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }, null, false)
        var pickerOpened = false
        try {
            val activity = resumedActivity()
            instrumentation.runOnMainSync { broker.attach(activity); broker.foreground = true }
            val tool = OfficeSystemTools(context, broker).definitions(SafeFileSystem(root)).single { it.name == "saf_pick" }
            val result = async(Dispatchers.IO) { runCatching { tool.executor.execute("{}") } }
            withTimeout(10_000) {
                while (true) {
                    var resumed = true
                    instrumentation.runOnMainSync {
                        resumed = activity in ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    }
                    if (monitor.hits > 0 && !resumed) break
                    if (result.isCompleted) error("Picker returned without opening the system UI: ${result.await()}")
                    delay(75)
                }
            }
            pickerOpened = true
            shell("input keyevent KEYCODE_BACK")
            val outcome = withTimeout(10_000) { result.await() }
            pickerOpened = false
            val failure = outcome.exceptionOrNull()?.message ?: outcome.getOrNull()?.takeIf { it.isError }?.content
            assertTrue("Expected the actual picker cancellation, got: $failure", failure.orEmpty().contains("用户取消文档选择"))
            assertEquals(priorGrants, context.contentResolver.persistedUriPermissions.map { it.uri to it.isReadPermission }.toSet())
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            if (pickerOpened) shell("input keyevent KEYCODE_BACK")
            instrumentation.removeMonitor(monitor)
            root.delete()
        }
    }

    @Test fun cancellingSyntheticCloudConsentNeverCreatesEngine() = runBlocking {
        withIsolatedAudit { verifyCloudConsent(it, null) }
    }

    @Test fun approvingSyntheticCloudConsentInUiWritesAuditBeforeInference() = runBlocking {
        val activity = resumedActivity()
        try {
            withIsolatedAudit { verifyCloudConsent(it, activity) }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun withIsolatedAudit(checkAudit: suspend (ToolAuditStore) -> Unit) {
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "s3-audit-fixture-").toFile()
        val isolatedContext = object : ContextWrapper(context) {
            override fun getDatabasePath(name: String): File = File(root, name)
        }
        try {
            ToolAuditStore(isolatedContext).use { audit ->
                check(File(audit.writableDatabase.path).parentFile?.canonicalFile == root.canonicalFile)
                checkAudit(audit)
            }
        } finally {
            root.deleteRecursively() // Only the newly created private fixture directory.
        }
    }

    private suspend fun verifyCloudConsent(audit: ToolAuditStore, approvalActivity: MainActivity?) {
        val provider = ProviderEntity("s3-fixture-provider", "Synthetic", "openai", "https://disabled.example.test/v1", null, createdAt = 1)
        val model = ModelEntity("s3-fixture-model", provider.id, "fixture", "Fixture", addedAt = 1)
        val session = SessionEntity("s3-fixture", null, "Synthetic privacy smoke", model.id, createdAt = 1, updatedAt = 1)
        val store = FakeChatStore(listOf(session), listOf(model), listOf(provider))
        val events = InMemoryEventStore()
        val sources = setOf(LocalContentSource.RECORDING)
        val sentinel = "SYNTHETIC-S3-TRANSCRIPT"
        events.append(session.id, SessionEvent.AssistantStep(sentinel, localSources = sources))
        val engineCreations = AtomicInteger()
        val recorded = CompletableDeferred<String>()
        val engines = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?): CompletionEngine {
                engineCreations.incrementAndGet()
                check(approvalActivity != null) { "Cancelled consent must not create an engine" }
                check(audit.query().contains("\"result\":\"approved\"")) { "Engine created before audit commit" }
                return object : CompletionEngine {
                    override val id = "synthetic-consent"
                    override suspend fun stop() = Unit
                    override fun stream(request: GenerateRequest) = flow {
                        check(request.messages.any { it.content == sentinel && it.localSources == sources })
                        emit(StreamChunk.TextDelta(0, "SYNTHETIC-CONSENT-OK"))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
            }
        }
        lateinit var vm: ChatViewModel
        instrumentation.runOnMainSync {
            vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to session.id)), store, engines,
                FakeLocalChatModelSource(), FakeDeepSeekChatTools(), FakeToolRegistryFactory(), events, Dispatchers.IO,
                localContentAudit = LocalContentAudit { id, target, actual, decision ->
                    assertEquals(session.id, id)
                    assertTrue(target.contains("disabled.example.test"))
                    assertEquals(sources, actual)
                    audit.recordLocalContentDecision(id, target, actual, decision)
                    recorded.complete(decision)
                },
            )
            approvalActivity?.setContent { AiHarnessTheme { ChatScreen(session.id, viewModel = vm) } }
        }
        val expectedDecision = if (approvalActivity == null) "cancelled" else "approved"
        try {
            withTimeout(10_000) { vm.state.first { it.historyLoaded && it.selectedModelEntityId == model.id } }
            instrumentation.runOnMainSync { assertTrue(vm.send("Summarize synthetic fixture")) }
            val pending = withTimeout(10_000) { vm.state.first { it.approval != null } }
            assertEquals("local_content_cloud", pending.approval?.toolName)
            assertFalse(pending.approval?.argumentsJson.orEmpty().contains(sentinel))
            assertEquals(0, engineCreations.get())
            if (approvalActivity == null) {
                instrumentation.runOnMainSync { vm.approve(true); vm.stop() }
            } else {
                val allowLabel = approvalActivity.getString(dev.aiharness.feature.chat.R.string.chat_allow)
                var titleVisible = false
                var allowButtons = 0
                val clicked = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    while (true) {
                        val root = instrumentation.uiAutomation.rootInActiveWindow
                        fun nodes(node: android.view.accessibility.AccessibilityNodeInfo): Sequence<android.view.accessibility.AccessibilityNodeInfo> =
                            sequenceOf(node) + (0 until node.childCount).asSequence()
                                .mapNotNull { node.getChild(it) }.flatMap { nodes(it) }
                        val visible = root?.let { nodes(it).filter { node ->
                            node.isVisibleToUser && node.packageName?.toString() == approvalActivity.packageName
                        }.toList() }.orEmpty()
                        titleVisible = visible.any { it.text?.toString() == "发送本地内容到在线模型？" }
                        val buttons = visible.filter { it.text?.toString() == allowLabel }
                        allowButtons = buttons.size
                        if (titleVisible && buttons.size == 1) {
                            val bounds = android.graphics.Rect()
                            buttons.single().getBoundsInScreen(bounds)
                            if (!bounds.isEmpty) {
                                shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
                                break
                            }
                        }
                        delay(75)
                    }
                    true
                } ?: false
                check(clicked) { "Consent dialog not clickable: title=$titleVisible buttons=$allowButtons" }
            }
            assertEquals(expectedDecision, kotlinx.coroutines.withTimeoutOrNull(10_000) { recorded.await() }
                ?: error("Consent decision was not written"))
            val settled = kotlinx.coroutines.withTimeoutOrNull(10_000) { vm.state.first { !it.running && it.approval == null } }
                ?: error("Consent test did not settle")
            assertEquals(if (approvalActivity == null) 0 else 1, engineCreations.get())
            if (approvalActivity != null) assertTrue(settled.messages.any { it.content == "SYNTHETIC-CONSENT-OK" })
            val rows = audit.query()
            assertFalse(rows.contains(sentinel))
            val row = Json.parseToJsonElement(rows).jsonArray.single().jsonObject
            assertEquals("local_content_cloud", row.getValue("tool").jsonPrimitive.content)
            assertEquals(expectedDecision, row.getValue("result").jsonPrimitive.content)
            val metadata = Json.parseToJsonElement(row.getValue("args").jsonPrimitive.content).jsonObject
            assertEquals(setOf("session_id", "destination", "sources"), metadata.keys)
        } finally {
            instrumentation.runOnMainSync { vm.disposeRuntime() }
        }
    }
}
