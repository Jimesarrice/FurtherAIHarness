package dev.aiharness.agent

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Agent 循环（fake engine 驱动，离线可复跑）：工具回喂、触顶 nudge 禁 tools、错误自纠、
 * 审批拒绝回喂、未知工具、重复提醒、确定性 id 合成、并发安全并行。
 */
class AgentLoopTest {

    /** 按请求次序返回脚本化响应的假引擎（记录每次请求）。 */
    private class FakeEngine(private val responses: List<List<StreamChunk>>) : CompletionEngine {
        override val id = "fake"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest): Flow<StreamChunk> {
            val idx = requests.size.coerceAtMost(responses.size - 1)
            requests.add(request)
            return responses[idx].asFlow()
        }
        override suspend fun stop() {}
    }

    private fun toolCall(id: String, name: String, args: String): List<StreamChunk> = listOf(
        StreamChunk.BlockStart(0, BlockType.TOOL_CALL),
        StreamChunk.ToolCallDelta(0, id, name, args),
        StreamChunk.BlockEnd(0, ContentBlock.ToolCall(id, name, args)),
        StreamChunk.Finish(FinishReason.TOOL_CALLS),
    )

    private fun text(t: String): List<StreamChunk> = listOf(
        StreamChunk.BlockStart(0, BlockType.TEXT),
        StreamChunk.TextDelta(0, t),
        StreamChunk.BlockEnd(0, ContentBlock.Text(t)),
        StreamChunk.Finish(FinishReason.STOP),
    )

    private fun req() = GenerateRequest(model = "m", messages = listOf(ChatMessage(Role.USER, "hi")))
    private fun calcRegistry() = ToolRegistry(listOf(CalculateTool.definition))

    @Test
    fun cacheConfirmationDetailsStayLocalOnApprovalAndDenial() = runTest {
        val temp = org.junit.rules.TemporaryFolder().apply { create() }
        try {
            for (onDevice in listOf(false, true)) for (allow in listOf(true, false)) {
                val root = temp.newFolder()
                val file = oldReadAloudFile(root, 4102, 37)
                val details = "${file.name} | 37 字节 | ${java.nio.file.Files.getLastModifiedTime(file.toPath()).toInstant()}"
                val audit = mutableListOf<ToolResult>()
                val approvals = mutableListOf<String>()
                val tool = StorageCacheTool(SyntheticReadAloudCache.create(root)) { audit += it }.definition
                val engine = FakeEngine(listOf(toolCall("cache", tool.name, "{}"), text("finished")))
                val gate = ApprovalGate(Approver { _, _, summary ->
                    assertTrue(file.exists())
                    approvals += summary
                    allow
                }, alwaysAllowed = setOf(tool.name), mode = { ApprovalMode.FULL })
                val request = if (!onDevice) req() else req().copy(messages = listOf(
                    ChatMessage(Role.USER, "synthetic protected context", localSources = setOf(LocalContentSource.RECORDING)),
                ))
                val events = AgentLoop(engine, ToolRegistry(listOf(tool)), gate, onDevice = onDevice).run(request).toList()
                assertTrue(details in approvals.single())
                val receipt = events.filterIsInstance<AgentEvent.ToolExecuted>().single().result
                assertEquals(!allow, receipt.isError)
                assertEquals(!allow, file.exists())
                if (allow) assertEquals("""{"deleted_files":1,"removed_logical_bytes":37,"failed_files":0}""", receipt.content)
                else assertEquals("CACHE_APPROVAL_DENIED", audit.single().content)
                assertEquals(2, engine.requests.size)
                assertTrue(engine.requests.last().messages.any { it.role == Role.TOOL })
                for (local in details.split(" | ")) {
                    assertTrue(local !in receipt.content)
                    assertTrue(local !in audit.single().content)
                    assertTrue(engine.requests.none { local in it.toString() })
                }
            }
        } finally { temp.delete() }
    }

    @Test
    fun cacheConfirmationRefusesOverlongPreviewBeforeApproval() = runTest {
        val temp = org.junit.rules.TemporaryFolder().apply { create() }
        try {
            val root = temp.newFolder()
            val files = (1..50).map { oldReadAloudFile(root, it, 1) }
            val tool = StorageCacheTool(SyntheticReadAloudCache.create(root)).definition
            val approvedPreview = checkNotNull(tool.prepareApproval).invoke("{}")
            assertTrue(files.all { "${it.name} | " in approvedPreview.summary && it.exists() })
            val extra = oldReadAloudFile(root, 51, 1)
            var prompts = 0
            val engine = FakeEngine(listOf(toolCall("cache", tool.name, "{}"), text("finished")))
            val gate = ApprovalGate(Approver { _, _, _ -> prompts++; true }, mode = { ApprovalMode.FULL })
            val receipt = AgentLoop(engine, ToolRegistry(listOf(tool)), gate).run(req()).toList()
                .filterIsInstance<AgentEvent.ToolExecuted>().single().result
            assertTrue(receipt.isError && "条目过多" in receipt.content)
            assertEquals(0, prompts)
            assertTrue((files + extra).all(java.io.File::exists))
        } finally { temp.delete() }
    }

    @Test
    fun reviewedToolsRunInOnlineChatWithLocalProvenance() = runTest {
        val names = listOf("media_service_info", "media_request_preview", "doc_write", "doc_edit", "notification_post",
            "file_zip", "file_restore", "automation_list", "script_list", "apk_development_guide", "apk_toolchain_status",
            "apk_workspace_status", "termux_status")
        val calls = names.flatMapIndexed { i, name -> toolCall("call-$i", name, "{}").dropLast(1) } +
            StreamChunk.Finish(FinishReason.TOOL_CALLS)
        for (ask in listOf(false, true)) {
            val executed = mutableListOf<String>()
            val prompts = mutableListOf<Set<LocalContentSource>>()
            val registry = ToolRegistry(names.map { name ->
                ToolDefinition(ToolSchema(name, name, "{}"), false, executor = ToolExecutor {
                    executed += name
                    ToolResult("fixture receipt")
                }, requiresConfirmation = true)
            })
            val sources = setOf(LocalContentSource.DOCUMENT)
            val engine = FakeEngine(listOf(calls, text("finished")))
            val events = AgentLoop(engine, registry, ApprovalGate(Approver { _, _, _ -> true }),
                authorizeLocalContent = { if (ask) prompts += it; true },
            ).run(req().copy(messages = listOf(ChatMessage(Role.USER, "fixture", localSources = sources)))).toList()
            assertEquals(names, executed)
            assertEquals(2, engine.requests.size)
            assertTrue(events.filterIsInstance<AgentEvent.ToolExecuted>().none { it.result.isError })
            if (ask) {
                assertEquals(sources, prompts.first())
                assertTrue(LocalContentSource.SENSITIVE_TEXT in prompts.last())
            }
        }
    }

    @Test
    fun modelUploadConsentDoesNotPermitSyncBackedWrites() = runTest {
        for (name in listOf("calendar_insert", "calendar_update", "calendar_delete", "contacts_insert")) {
            var executed = false
            var actionPrompts = 0
            val tool = ToolDefinition(ToolSchema(name, name, "{}"), false,
                executor = ToolExecutor { executed = true; ToolResult("fixture") })
            val engine = FakeEngine(listOf(toolCall("a", name, "{}"), text("finished")))
            val events = AgentLoop(engine, ToolRegistry(listOf(tool)),
                approval = ApprovalGate(Approver { _, _, _ -> actionPrompts++; true }),
                authorizeLocalContent = { true }, authorizeResolvedEgress = { _, _, _ -> true },
            ).run(req().copy(messages = listOf(ChatMessage(Role.USER, "fixture",
                localSources = setOf(LocalContentSource.DOCUMENT))))).toList()
            val result = events.filterIsInstance<AgentEvent.ToolExecuted>().single().result
            assertTrue(result.isError && name in result.content)
            assertTrue(!executed)
            assertEquals(0, actionPrompts)
        }
    }

    @Test
    fun restrictedHandoffsAskAfterOperationApprovalAndBeforeExecution() = runTest {
        val sources = setOf(LocalContentSource.DOCUMENT)
        val name = "office_open_external"
        val args = """{"action":"open","path":"/docs/meeting-notes.pdf"}"""
        for (onDevice in listOf(false, true)) for (approval in listOf(false, true)) for (egress in listOf(false, true)) {
            val order = mutableListOf<String>()
            val tool = ToolDefinition(ToolSchema(name, name, "{}"), false, requiresConfirmation = true,
                preflight = { order += "preflight"; null }, executor = ToolExecutor {
                    order += "execute"
                    ToolResult("opened")
                })
            val loop = AgentLoop(FakeEngine(listOf(toolCall("a", name, args), text("done"))), ToolRegistry(listOf(tool)),
                approval = ApprovalGate(Approver { _, _, _ -> order += "approval"; approval }),
                onDevice = onDevice, authorizeLocalContent = { true },
                authorizeToolEgress = { toolName, raw, actual ->
                    assertEquals(name, toolName)
                    assertEquals(args, raw)
                    assertEquals(sources + LocalContentSource.FILE_PATH, actual)
                    order += "egress"
                    egress
                },
            )
            val events = loop.run(req().copy(messages = listOf(ChatMessage(Role.USER, "fixture", localSources = sources)))).toList()
            assertEquals(listOf("preflight", "approval") + listOfNotNull("egress".takeIf { approval }, "execute".takeIf { approval && egress }), order)
            assertEquals(!(approval && egress), events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
        }
    }

    @Test
    fun automaticRecordingParseStaysLocalAndExplicitCloudIsStillRefused() = runTest {
        for (engine in listOf("auto", "cloud")) {
            val calls = mutableListOf<String>()
            val name = "doc_parse"
            val tool = ToolDefinition(ToolSchema(name, name, "{}"), true, executor = ToolExecutor {
                calls += it
                ToolResult("local")
            })
            val args = """{"path":"meetings/fixture/notes.txt","engine":"$engine"}"""
            val result = AgentLoop(FakeEngine(listOf(toolCall("a", name, args), text("done"))),
                ToolRegistry(listOf(tool)), onDevice = true).run(req()).toList()
                .filterIsInstance<AgentEvent.ToolExecuted>().single().result
            assertEquals(engine == "cloud", result.isError)
            if (engine == "auto") {
                assertTrue("\"local\"" in calls.single())
                assertTrue(LocalContentSource.RECORDING in result.localSources)
            } else assertTrue(calls.isEmpty())
        }
    }

    @Test
    fun recordingPathBlocksHandoffBeforeEitherApproval() = runTest {
        val name = "office_open_external"
        val args = """{"action":"open","path":"meetings/fixture/audio.wav"}"""
        val tool = ToolDefinition(ToolSchema(name, name, "{}"), false, requiresConfirmation = true,
            executor = ToolExecutor { error("must not execute") })
        val events = AgentLoop(FakeEngine(listOf(toolCall("a", name, args), text("done"))), ToolRegistry(listOf(tool)),
            approval = ApprovalGate(Approver { _, _, _ -> error("must not ask for operation approval") }),
            onDevice = true, authorizeToolEgress = { _, _, _ -> error("must not ask for egress approval") },
        ).run(req()).toList()
        assertTrue(events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
    }

    @Test
    fun hostWrappedMcpUsesTheCurrentSourcesOnBothModelRoutes() = runTest {
        val sources = setOf(LocalContentSource.FILE_PATH, LocalContentSource.CONTACTS)
        for (onDevice in listOf(false, true)) {
            val name = "mcp_fixture_lookup"
            var executed = false
            val tool = ToolDefinition(ToolSchema(name, name, "{}"), true, handlesResolvedEgress = true,
                executor = ToolExecutor {
                    assertEquals(sources, dev.aiharness.core.engine.OutboundPrivacy.active()?.sources)
                    executed = true
                    ToolResult("read")
                })
            AgentLoop(FakeEngine(listOf(toolCall("a", name, "{}"), text("done"))), ToolRegistry(listOf(tool)),
                onDevice = onDevice, authorizeLocalContent = { true },
                authorizeToolEgress = { _, _, _ -> error("MCP wrapper owns authorization") },
            ).run(req().copy(messages = listOf(ChatMessage(Role.USER, "fixture", localSources = sources)))).toList()
            assertTrue(executed)
        }
    }

    @Test
    fun deepSeekFileIdRequiresOnwardConsentWithoutTrackedSources() = runTest {
        for (onDevice in listOf(false, true)) for (allow in listOf(false, true)) {
            var sent = false
            val name = "deepseek_file_delete"
            val tool = ToolDefinition(ToolSchema(name, name, "{}"), false, executor = ToolExecutor {
                dev.aiharness.core.engine.OutboundPrivacy.check(
                    dev.aiharness.core.engine.OutboundRecipient.named("DeepSeek", "fixture"), "request")
                sent = true
                ToolResult("deleted file-fixture")
            })
            val engine = FakeEngine(listOf(toolCall("fixture", name, """{"file_id":"file-fixture"}"""), text("done")))
            val approvals = mutableListOf<Set<LocalContentSource>>()
            AgentLoop(engine, ToolRegistry(listOf(tool)), approval = ApprovalGate(Approver { _, _, _ -> true }),
                onDevice = onDevice, authorizeLocalContent = { true },
                authorizeResolvedEgress = { _, _, sources -> approvals += sources; allow },
            ).run(req()).toList()
            assertEquals(listOf(setOf(LocalContentSource.CLOUD_FILES)), approvals)
            assertEquals(allow, sent)
        }
    }

    @Test
    fun localReadsAreAuthorizedAtModelSendAndUnknownBridgesStayRestricted() = runTest {
        val readers = listOf("termux_status" to """{"run_id":"fixture"}""", "saf_read" to "{}",
            "media_download" to "{}", "media_provider_doc" to "{}", "script_list" to "{}")
        for ((name, args) in readers + listOf("script_x" to "{}", "mcp_x" to "{}")) {
            val dynamic = name.endsWith("_x")
            for (allow in listOf(false, true)) {
                var executed = false
                val requests = mutableListOf<Set<LocalContentSource>>()
                val registry = ToolRegistry(listOf(ToolDefinition(ToolSchema(name, name, "{}"), true,
                    executor = ToolExecutor { executed = true; ToolResult("fixture private content") })))
                val engine = FakeEngine(listOf(toolCall("a", name, args), text("finished")))
                val provenance = if (dynamic) setOf(LocalContentSource.DOCUMENT) else emptySet()
                val events = AgentLoop(engine, registry, authorizeLocalContent = { requests += it; allow || dynamic },
                        authorizeToolEgress = { _, _, _ -> error("unclassified definitions are not consentable") },
                    ).run(req().copy(messages = listOf(ChatMessage(Role.USER, "fixture", localSources = provenance)))).toList()
                val result = events.filterIsInstance<AgentEvent.ToolExecuted>().single().result
                if (dynamic) {
                    assertTrue(result.isError && name in result.content)
                    assertTrue(!executed)
                } else {
                    assertEquals(1, requests.size)
                    assertTrue(executed)
                    assertEquals(if (allow) 2 else 1, engine.requests.size)
                }
            }
        }
    }

    @Test
    fun nestedReadProvenanceSurvivesWrapperFailureAndReachesLaterEgress() = runTest {
        val reader = ToolDefinition(ToolSchema("calendar_query", "read", "{}"), true,
            executor = ToolExecutor { ToolResult("local calendar") })
        fun wrapper(name: String, invoke: suspend (ToolInvoker) -> ToolResult) = ToolDefinition(
            ToolSchema(name, "wrapper", "{}"), true, executor = object : ToolExecutor {
                override suspend fun execute(argumentsJson: String): ToolResult = error("scoped invoker required")
                override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker) = invoke(invoker)
            }, sandboxedScript = true,
        )
        val inner = wrapper("script_inner") {
            it.invoke(reader.name, "{}")
            error("failed after local read")
        }
        val search = ToolDefinition(ToolSchema("web_search", "search", "{}"), true, executor = ToolExecutor {
            dev.aiharness.core.engine.OutboundPrivacy.check(dev.aiharness.core.engine.OutboundRecipient.named("search", "fixture"))
            ToolResult("sent")
        })
        val outer = wrapper("script_outer") {
            assertTrue(it.invoke(inner.name, "{}").isError)
            it.invoke(search.name, "{}")
        }
        val checked = mutableListOf<Set<LocalContentSource>>()
        val engine = FakeEngine(listOf(toolCall("a", outer.name, "{}"), text("done")))
        val events = AgentLoop(engine, ToolRegistry(listOf(reader, inner, outer, search)), onDevice = true,
            authorizeResolvedEgress = { _, _, sources -> checked += sources; false },
        ).run(req()).toList()
        assertEquals(listOf(setOf(LocalContentSource.CALENDAR, LocalContentSource.SENSITIVE_TEXT)), checked)
        val result = events.filterIsInstance<AgentEvent.ToolExecuted>().single().result
        assertTrue(result.isError)
        assertTrue(LocalContentSource.CALENDAR in result.localSources)
    }

    @Test
    fun incompatiblePreflightEndsLocallyBeforeApprovalAndSkipsRemainingBatch() = runTest {
        var executions=0;var approvals=0
        val message="APK_DEVELOPMENT_INCOMPATIBLE: requires Android 8/API26 arm64; current API25"
        val blocked=ToolDefinition(ToolSchema("apk_build","build","{}"),false,executor=ToolExecutor{executions++;ToolResult("wrong")},
            preflight={ToolResult("{\"retryable\":false,\"stop_development\":true}",true,terminalMessage=message)})
        val after=ToolDefinition(ToolSchema("expensive_download","download","{}"),false,executor=ToolExecutor{executions++;ToolResult("wrong")})
        val response=toolCall("a","apk_build","{}").dropLast(1)+toolCall("b","expensive_download","{}")
        val engine=FakeEngine(listOf(response,text("must never run")))
        val store=dev.aiharness.core.session.InMemoryEventStore()
        val gate=ApprovalGate(Approver{_,_,_->approvals++;true})
        val events=AgentLoop(engine,ToolRegistry(listOf(blocked,after)),approval=gate,eventStore=store,sessionId="compat").run(req()).toList()
        assertEquals(1,engine.requests.size);assertEquals(0,approvals);assertEquals(0,executions)
        assertTrue(events.filterIsInstance<AgentEvent.ModelChunk>().any{(it.chunk as? StreamChunk.TextDelta)?.text==message})
        val history=dev.aiharness.core.session.MessageProjection.deriveMessages(store.events("compat"))
        assertEquals(message,history.last().content)
        assertEquals(2,history.count{it.role==Role.TOOL})
        assertTrue(store.events("compat").last().event is dev.aiharness.core.session.SessionEvent.TurnEnd)
    }

    @Test
    fun nestedCompatibilityRejectionSurvivesWrapperFailure() = runTest {
        val message="incompatible host"
        val blocked=ToolDefinition(ToolSchema("apk_build","build","{}"),false,executor=ToolExecutor{error("not executed")},
            preflight={ToolResult("incompatible",true,terminalMessage=message)})
        val wrapper=ToolDefinition(ToolSchema("script","script","{}"),true,executor=object:ToolExecutor{
            override suspend fun execute(argumentsJson:String)=ToolResult("unused")
            override suspend fun executeWithTools(argumentsJson:String,invoker:ToolInvoker):ToolResult{
                invoker.invoke("apk_build","{}");error("wrapper abort")
            }
        })
        val engine=FakeEngine(listOf(toolCall("a","script","{}"),text("must not run")))
        val result=AgentLoop(engine,ToolRegistry(listOf(blocked,wrapper))).run(req()).toList()
        assertEquals(1,engine.requests.size)
        assertEquals(message,result.filterIsInstance<AgentEvent.ToolExecuted>().single().result.terminalMessage)
    }

    @Test
    fun ordinaryToolFailureStillReachesModelForCorrection() = runTest {
        val failed=ToolDefinition(ToolSchema("tool","ordinary failure","{}"),true,executor=ToolExecutor{ToolResult("fixable",true)})
        val engine=FakeEngine(listOf(toolCall("a","tool","{}"),text("explanation")))
        AgentLoop(engine,ToolRegistry(listOf(failed)),onDevice=true).run(req()).toList()
        assertEquals(2,engine.requests.size)
    }

    @Test
    fun mediaRejectionPausesBatchButLetsModelGuideUser() = runTest {
        var submissions=0
        val rejected=ToolDefinition(ToolSchema("media_generate","generate media","{}"),true,executor=ToolExecutor {
            submissions++
            ToolResult("需要服务商的脱敏调用示例",isError=true,awaitUser=true)
        })
        val calls=toolCall("a","media_generate","{}").dropLast(1)+toolCall("b","media_generate","{}")
        val engine=FakeEngine(listOf(calls,text("请提供服务商的调用示例")))
        val modelApprovals = mutableListOf<Set<LocalContentSource>>()
        val events = AgentLoop(engine, ToolRegistry(listOf(rejected)),
            authorizeLocalContent = { sources -> modelApprovals += sources; true },
        ).run(req()).toList()
        assertEquals(listOf(setOf(LocalContentSource.CLOUD_FILES)), modelApprovals)
        assertEquals(1,submissions)
        assertEquals(2,engine.requests.size)
        assertTrue(engine.requests.last().tools.isEmpty())
        assertTrue(engine.requests.last().messages.any { it.role==Role.TOOL && it.content.contains("脱敏调用示例") })
        assertTrue(events.filterIsInstance<AgentEvent.ModelChunk>().any { (it.chunk as? StreamChunk.TextDelta)?.text=="请提供服务商的调用示例" })
    }

    @Test
    fun toolCallThenAnswer() = runTest {
        val engine = FakeEngine(listOf(listOf(StreamChunk.ReasoningDelta(0, "original reasoning")) + toolCall("c1", "calculate", """{"expression":"23*45"}"""), text("1035")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()

        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
        assertEquals("1035", executed.result.content)
        assertEquals("c1", executed.call.id)
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertEquals(2, completed.iterations)

        // 第一轮注入 tools；第二轮回填 assistant tool_calls + TOOL 结果
        assertTrue(engine.requests[0].tools.any { it.name == "calculate" })
        val second = engine.requests[1].messages
        assertEquals("original reasoning", second.single { it.role == Role.ASSISTANT }.reasoning)
        assertTrue(second.any { it.role == Role.ASSISTANT && it.toolCalls.any { c -> c.id == "c1" } })
        assertTrue(second.any { it.role == Role.TOOL && it.toolCallId == "c1" && it.content == "1035" })
    }

    @Test
    fun approvalToolReturnsDistinctDeniedAndTimeoutStatuses() = runTest {
        for (timeout in listOf(false, true)) {
            var executed = false
            val tool = ToolDefinition(ToolSchema("request_approval", "approval", "{}"), false,
                executor = ToolExecutor { executed = true; ToolResult("approved") }, approvalLevel = { 2 })
            val gate = ApprovalGate(Approver { _, _, _ -> if (timeout) kotlinx.coroutines.awaitCancellation() else false })
            val engine = FakeEngine(listOf(toolCall("a", "request_approval", "{}"), text("done")))
            val result = AgentLoop(engine, ToolRegistry(listOf(tool)), approval = gate).run(req()).toList()
                .filterIsInstance<AgentEvent.ToolExecuted>().single().result
            assertEquals(if (timeout) "timeout" else "denied", result.content)
            assertTrue(!executed)
        }
    }

    @Test
    fun iterationLimitNudgeDisablesTools() = runTest {
        // 每轮都返回工具调用 → 触顶
        val engine = FakeEngine(listOf(toolCall("c", "calculate", """{"expression":"1+1"}""")))
        val events = AgentLoop(engine, calcRegistry(), config = AgentConfig(maxIterations = 2)).run(req()).toList()

        assertTrue(events.any { it is AgentEvent.Nudge }, "触顶应发 nudge")
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertEquals(3, completed.iterations) // 2 工具轮 + 1 强制收尾轮
        assertTrue(engine.requests[2].tools.isEmpty(), "收尾轮应禁用 tools")
    }

    @Test
    fun toolErrorFedBackForSelfCorrection() = runTest {
        val engine = FakeEngine(listOf(toolCall("c1", "calculate", """{"expression":"1/0"}"""), text("除零了")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
        assertTrue(executed.result.isError)
        assertTrue(executed.result.content.contains("除以零"))
        // 错误作为 TOOL 结果回喂（不中断循环）
        assertTrue(engine.requests[1].messages.any { it.role == Role.TOOL && it.content.contains("除以零") })
        assertEquals(2, events.filterIsInstance<AgentEvent.Completed>().single().iterations)
    }

    @Test
    fun approvalDenyFedBack() = runTest {
        val writeTool = ToolDefinition(ToolSchema("doc_write", "write", "{}"), isReadOnly = false, executor = ToolExecutor { ToolResult("written") })
        val engine = FakeEngine(listOf(toolCall("c1", "doc_write", "{}"), text("好的")))
        // 无答复器 → fail-closed 拒绝
        val events = AgentLoop(engine, ToolRegistry(listOf(writeTool)), ApprovalGate()).run(req()).toList()
        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
        assertTrue(executed.result.isError)
        assertTrue(executed.result.content.contains("拒绝"))
    }

    @Test
    fun unknownToolFedBack() = runTest {
        val engine = FakeEngine(listOf(toolCall("c1", "nonexistent", "{}"), text("ok")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
        assertTrue(executed.result.isError)
        assertTrue(executed.result.content.contains("未知工具"))
    }

    @Test
    fun repeatReminderAtThreshold() = runTest {
        val same = toolCall("c", "calculate", """{"expression":"1+1"}""")
        val engine = FakeEngine(listOf(same, same, same, text("done")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        val reminders = events.filterIsInstance<AgentEvent.RepeatReminder>()
        assertTrue(reminders.any { it.count == 3 && it.toolName == "calculate" }, "同工具同参 3 次应提醒")
    }

    @Test
    fun blankIdSynthesizedDeterministically() = runTest {
        val engine = FakeEngine(listOf(toolCall("", "calculate", """{"expression":"2*2"}"""), text("4")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
        assertEquals("call_1_0", executed.call.id)
        assertEquals("4", executed.result.content)
    }

    @Test
    fun parallelConcurrencySafeTools() = runTest {
        // 单轮两个并发安全工具（calculate）→ 并行执行，两个结果都回喂
        val two = listOf(
            StreamChunk.BlockStart(0, BlockType.TOOL_CALL),
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("a", "calculate", """{"expression":"2*2"}""")),
            StreamChunk.BlockStart(1, BlockType.TOOL_CALL),
            StreamChunk.BlockEnd(1, ContentBlock.ToolCall("b", "calculate", """{"expression":"3*3"}""")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        )
        val engine = FakeEngine(listOf(two, text("4 和 9")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>()
        assertEquals(2, executed.size)
        assertEquals(setOf("4", "9"), executed.map { it.result.content }.toSet())
    }

    @Test
    fun noToolCallCompletesImmediately() = runTest {
        val engine = FakeEngine(listOf(text("直接回答")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        assertTrue(events.none { it is AgentEvent.ToolExecuted })
        assertEquals(1, events.filterIsInstance<AgentEvent.Completed>().single().iterations)
    }
}