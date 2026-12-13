package dev.aiharness.agent

import dev.aiharness.core.engine.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** 会话已含录音等本地敏感内容时，云端模型下只有“不外传”的设备端工具可以继续执行。 */
class LocalProcessingToolsTest {
    private fun tool(name: String, sources: Set<LocalContentSource> = emptySet(), onRun: () -> Unit = {}) = ToolDefinition(
        ToolSchema(name, "fixture $name", "{}"), isReadOnly = true, isConcurrencySafe = true,
        executor = ToolExecutor { onRun(); ToolResult("ok $name", localSources = sources) },
    )

    private class Engine(private vararg val rounds: List<String>) : CompletionEngine {
        override val id = "fixture"
        private var round = 0
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest) = flow {
            requests += request
            val names = rounds.getOrNull(round++).orEmpty()
            names.forEachIndexed { i, name -> emit(StreamChunk.BlockEnd(i, ContentBlock.ToolCall("$name-$round", name, "{}"))) }
            emit(StreamChunk.Finish(if (names.isEmpty()) FinishReason.STOP else FinishReason.TOOL_CALLS))
        }
        override suspend fun stop() = Unit
    }

    @Test
    fun deviceOnlyScanAndPdfToolsRunAfterRecordingContentButOtherToolsStayBlocked() = runTest {
        val ran = mutableListOf<String>()
        val deviceOnly = listOf("doc_scan", "pdf_ocr_layer", "pdf_annotate", "pdf_form_fill", "pdf_sign")
        val outbound = "office_open_external"
        val tools = listOf(tool("meeting_read", setOf(LocalContentSource.RECORDING))) +
            (deviceOnly + outbound).map { name -> tool(name) { ran += name } }

        val events = AgentLoop(
            Engine(listOf("meeting_read"), deviceOnly + outbound, emptyList()), ToolRegistry(tools),
            authorizeLocalContent = { true },
        ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "scan")), tools = tools.map { it.schema })).toList()

        val results = events.filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertEquals(deviceOnly.toSet(), ran.toSet(), "设备端工具应执行")
        deviceOnly.forEach { assertFalse(results.getValue(it).isError, "$it 不应被隐私门拒绝") }
        assertTrue(results.getValue(outbound).isError, "会把文件交给外部应用的工具仍须被拦截")
        assertTrue(outbound !in ran)
    }

    @Test
    fun officeEditToolsRunAfterRecordingContentButOpenExternalStaysBlocked() = runTest {
        val ran = mutableListOf<String>()
        val officeLocal = listOf(
            "office_read", "office_review_read", "office_replace", "office_fill_template", "office_table_edit", "office_insert",
            "xlsx_read_range", "xlsx_write_range", "xlsx_append_rows", "pptx_read", "pptx_replace",
            "pptx_fill_template", "pptx_duplicate_slide", "xlsx_fill_template",
        )
        val outbound = "office_open_external"
        val tools = listOf(tool("meeting_read", setOf(LocalContentSource.RECORDING))) +
            (officeLocal + outbound).map { name -> tool(name) { ran += name } }

        val events = AgentLoop(
            Engine(listOf("meeting_read"), officeLocal + outbound, emptyList()), ToolRegistry(tools),
            authorizeLocalContent = { true },
        ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "edit")), tools = tools.map { it.schema })).toList()

        val results = events.filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertEquals(officeLocal.toSet(), ran.toSet(), "只读写工作区文件的办公工具应执行")
        officeLocal.forEach { assertFalse(results.getValue(it).isError, "$it 不应被隐私门拒绝") }
        assertTrue(results.getValue(outbound).isError, "会把文件交给外部应用的工具仍须被拦截")
        assertTrue(outbound !in ran)
    }

    @Test
    fun semanticSearchStaysLocalAndTranslateIsBlockedBeforeOutboundExecution() = runTest {
        var translationRequests = 0
        val tools = listOf(tool("semantic_search"), tool("translate").copy(executor = ToolExecutor {
            OutboundPrivacy.check(OutboundRecipient.named("translator", "fixture"), "translate")
            translationRequests++
            ToolResult("translated")
        }))
        val events = AgentLoop(Engine(tools.map { it.name }), ToolRegistry(tools), authorizeLocalContent = { true })
            .run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "fixture", localSources = setOf(LocalContentSource.SMS))),
                tools = tools.map { it.schema })).toList()
        val results = events.filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertFalse(results.getValue("semantic_search").isError)
        assertTrue(results.getValue("translate").let { it.isError && it.authorizationDenied && "端侧会话" !in it.content })
        assertEquals(0, translationRequests)
    }

    @Test
    fun imageOcrAllowedInSensitiveContextButEgressIsStillBlocked() = runTest {
        var outbound = 0
        val tools = listOf(tool("image_ocr", setOf(LocalContentSource.SENSITIVE_TEXT)),
            tool("read_url").copy(executor = ToolExecutor {
                OutboundPrivacy.check(OutboundRecipient.named("web", "fixture"), "read")
                outbound++
                ToolResult("read")
            }), tool("office_open_external") { outbound++ })
        val events = AgentLoop(Engine(listOf("image_ocr"), listOf("read_url", "office_open_external")),
            ToolRegistry(tools), authorizeLocalContent = { true })
            .run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "read image",
                localSources = setOf(LocalContentSource.SENSITIVE_TEXT))), tools = tools.map { it.schema })).toList()
        val results = events.filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertFalse(results.getValue("image_ocr").isError)
        assertEquals(setOf(LocalContentSource.SENSITIVE_TEXT), results.getValue("image_ocr").localSources)
        assertTrue(results.getValue("read_url").isError)
        assertTrue(results.getValue("office_open_external").isError)
        assertEquals(0, outbound)
    }

    @Test
    fun localImageToolsRunInPreviouslyAuthorizedSensitiveContext() = runTest {
        val names = listOf("image_generate_local", "image_edit_local")
        val ran = mutableListOf<String>()
        val tools = names.map { name -> tool(name) { ran += name } }
        val input = ChatMessage(Role.USER, "fixture", localSources = setOf(LocalContentSource.SENSITIVE_TEXT))
        val results = AgentLoop(Engine(names), ToolRegistry(tools), authorizeLocalContent = { true })
            .run(GenerateRequest("fixture", listOf(input), tools = tools.map { it.schema })).toList()
            .filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertEquals(names.toSet(), ran.toSet())
        assertEquals(names.toSet(), results.keys)
        assertTrue(results.values.none { it.isError })
    }

    @Test
    fun localReadersRunAndOnlyTheActualCloudRequestAsksForConsent() = runTest {
        val readers = linkedMapOf(
            "contacts_query" to LocalContentSource.CONTACTS, "calendar_query" to LocalContentSource.CALENDAR,
            "clipboard_read" to LocalContentSource.CLIPBOARD, "location_get" to LocalContentSource.LOCATION,
            "app_list" to LocalContentSource.APPS, "view_image" to LocalContentSource.MEDIA,
            "office_review_read" to LocalContentSource.DOCUMENT, "deepseek_files" to LocalContentSource.CLOUD_FILES,
            "sms_query" to LocalContentSource.SMS, "mail_read" to LocalContentSource.MAIL,
            "notification_listen_query" to LocalContentSource.NOTIFICATION, "meeting_read" to LocalContentSource.RECORDING,
            "image_ocr" to LocalContentSource.SENSITIVE_TEXT, "calllog_query" to LocalContentSource.CALL_LOG,
            "file_stat" to LocalContentSource.FILE_PATH, "archive_inspect" to LocalContentSource.FILE_PATH, "index_explain" to LocalContentSource.FILE_PATH,
        )
        val safe = listOf("permission_status", "permission_request", "request_approval", "file_hash",
            "media_probe", "apk_toolchain_check")
        for (allow in listOf(false, true)) {
            val ran = mutableListOf<String>()
            val requested = mutableSetOf<LocalContentSource>()
            val tools = (readers.keys + safe).map { name -> tool(name) { ran += name } }
            val results = AgentLoop(Engine(tools.map { it.name }), ToolRegistry(tools), authorizeLocalContent = {
                requested += it
                allow
            }).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "fixture")),
                tools = tools.map { it.schema }), useDefaultTools = false).toList().filterIsInstance<AgentEvent.ToolExecuted>().associateBy { it.call.name }
            assertEquals(readers.values.toSet(), requested)
            assertEquals(readers.keys + safe, ran.toSet())
            readers.forEach { (name, source) ->
                assertFalse(results.getValue(name).result.isError, name)
                assertEquals(setOf(source), results.getValue(name).result.localSources, name)
            }
        }
    }

    @Test
    fun outboundConsentIsIndependentAndReceivesSourcesFromEarlierInTheBatch() = runTest {
        for (onDevice in listOf(false, true)) for (allowEgress in listOf(false, true)) {
            val outbound = mutableListOf<String>()
            val checked = mutableListOf<Pair<String, Set<LocalContentSource>>>()
            fun external(name: String) = tool(name).copy(executor = ToolExecutor {
                OutboundPrivacy.check(OutboundRecipient.named(name, name), "request")
                outbound += name
                ToolResult("sent")
            })
            val tools = listOf(tool("contacts_query"), external("web_search"), external("deepseek_ocr"))
            AgentLoop(Engine(tools.map { it.name }), ToolRegistry(tools), onDevice = onDevice,
                authorizeLocalContent = { true },
                authorizeResolvedEgress = { recipient, _, sources -> checked += recipient.label to sources; allowEgress },
            ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "fixture")), tools = tools.map { it.schema })).toList()
            assertEquals(listOf("web_search" to setOf(LocalContentSource.CONTACTS),
                "deepseek_ocr" to setOf(LocalContentSource.CONTACTS, LocalContentSource.DOCUMENT)), checked)
            assertEquals(if (allowEgress) checked.map { it.first } else emptyList(), outbound)
        }
    }

    @Test
    fun onDeviceReadersAndLocalToolsRunWithRecordingProvenance() = runTest {
        val names = listOf("contacts_query", "meeting_read", "calendar_query", "file_stat", "permission_request", "request_approval")
        val ran = mutableListOf<String>()
        val tools = names.map { name -> tool(name) { ran += name } }
        var sent = false
        val search = tool("web_search").copy(executor = ToolExecutor {
            OutboundPrivacy.check(OutboundRecipient.named("search", "fixture"), "request")
            sent = true
            ToolResult("sent")
        })
        val results = AgentLoop(Engine(names + search.name), ToolRegistry(tools + search), onDevice = true,
            authorizeLocalContent = { error("on-device model must not ask") },
            authorizeToolEgress = { _, _, _ -> error("local tools must not ask") },
        ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "fixture")))).toList()
        assertEquals(names, ran)
        assertFalse(sent)
        assertTrue(results.filterIsInstance<AgentEvent.ToolExecuted>().last().result.isError)
    }

    @Test
    fun unknownToolCanRunButItsUntaggedResultCannotReachCloudWithoutConsent() = runTest {
        val engine = Engine(listOf("third_party_fixture"))
        val unknown = tool("third_party_fixture")
        val checks = mutableListOf<Set<LocalContentSource>>()
        val events = AgentLoop(engine, ToolRegistry(listOf(unknown)), authorizeLocalContent = {
            checks += it
            false
        }).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "use fixture")))).toList()
        assertFalse(events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
        assertEquals(listOf(setOf(LocalContentSource.SENSITIVE_TEXT)), checks)
        assertEquals(1, engine.requests.size)
        assertTrue(engine.requests.single().messages.none { it.role == Role.TOOL })
    }

    @Test
    fun untaggedHistoricalDocumentNeverReachesTheModelWhenConsentIsDenied() = runTest {
        for ((name, args) in listOf("text_diff" to "{}", "office_table_edit" to """{"action":"read"}""",
            "pdf_form_fill" to """{"action":"list"}""")) {
            val engine = Engine()
            val checks = mutableListOf<Set<LocalContentSource>>()
            val history = listOf(
                ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef("old", name, args))),
                ChatMessage(Role.TOOL, "unlabelled private document", toolCallId = "old"),
                ChatMessage(Role.USER, "continue"),
            )
            AgentLoop(engine, ToolRegistry(emptyList()), authorizeLocalContent = {
                checks += it
                false
            }).run(GenerateRequest("fixture", history)).toList()
            assertEquals(listOf(setOf(LocalContentSource.DOCUMENT)), checks, name)
            assertTrue(engine.requests.isEmpty(), name)
        }
    }

    @Test
    fun authorizedDocumentReadDoesNotBlockLocalWrite() = runTest {
        var writes = 0
        val tools = listOf(tool("doc_read"), tool("file_write") { writes++ })
        val engine = Engine(listOf("doc_read"), listOf("file_write"))
        AgentLoop(engine, ToolRegistry(tools), authorizeLocalContent = { true },
            authorizeResolvedEgress = { _, _, _ -> error("local edits do not send onward") },
        ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "read and edit")))).toList()
        assertEquals(1, writes)
        assertEquals(setOf(LocalContentSource.FILE_PATH), engine.requests.last().messages.last().localSources)
    }

    @Test
    fun mailReadMarksMailAndPreventsSendAndReply() = runTest {
        var sent = false
        val tools = listOf(tool("mail_read"), tool("mail_search")) + listOf("mail_send", "mail_reply").map { name ->
            tool(name).copy(executor = ToolExecutor {
                OutboundPrivacy.check(OutboundRecipient.named("mail", "fixture"), name)
                sent = true
                ToolResult("sent")
            })
        }
        val events = AgentLoop(
            Engine(listOf("mail_read"), listOf("mail_search", "mail_send", "mail_reply")), ToolRegistry(tools),
            authorizeLocalContent = { true },
        ).run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "read")), tools = tools.map { it.schema })).toList()
        val results = events.filterIsInstance<AgentEvent.ToolExecuted>().associate { it.call.name to it.result }
        assertEquals(setOf(LocalContentSource.MAIL), results.getValue("mail_read").localSources)
        assertFalse(results.getValue("mail_search").isError)
        assertTrue(results.getValue("mail_send").isError)
        assertTrue(results.getValue("mail_reply").isError)
        assertFalse(sent)
    }
}
