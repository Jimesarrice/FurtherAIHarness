package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.Approver
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.device.video.VideoStudioEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ToolArgumentDeviceTest {
    private fun entry(): VideoStudioEntryPoint = EntryPointAccessors.fromApplication(
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext,
        VideoStudioEntryPoint::class.java,
    )

    @Test fun emptyAndNullArgumentsWorkForAllSixTools() = runBlocking {
        val app = entry()
        val host = app.hostTools()
        val before = app.settings().settings.first()
        val definitions = host.definitions().associateBy { it.name }
        val registry = ToolRegistry(statusTools.keys.map { name -> host.decorate(definitions.getValue(name)) })
        for (approvalMode in ApprovalMode.entries) {
            var approvalCount = 0
            val gate = ApprovalGate(Approver { _, _, summary ->
                assertTrue("Expected normalized arguments in the approval summary", summary.endsWith("{}"))
                approvalCount++
                true
            }, mode = { approvalMode })
            val calls = statusTools.keys.flatMap { name -> listOf("", " \t\n", "null", "{}").map { name to it } }
            val events = runCalls(registry, gate, calls)
            assertEquals(calls.size, events.size)
            events.forEach { event ->
                assertEquals("{}", event.call.argumentsJson)
                assertTrue("${event.call.name} failed in $approvalMode", !event.result.isError)
                assertTrue(event.result.content.contains(statusTools.getValue(event.call.name)))
            }
            assertEquals(if (approvalMode == ApprovalMode.MANUAL) calls.size else 0, approvalCount)
        }
        assertEquals(before, app.settings().settings.first())
    }

    @Test fun queryingVoiceCannotModifySettingsAndWritingRequiresApproval() = runBlocking {
        val app = entry()
        val host = app.hostTools()
        val before = app.settings().settings.first()
        val tools = host.definitions().filter { it.name in setOf("video_voice_settings", "video_voice_configure") }
        val registry = ToolRegistry(tools.map(host::decorate))
        val edits = """{"backend":"qwen3-local","local_voice":"vivian"}"""
        val calls = listOf("video_voice_settings" to """{"op":"get"}""", "video_voice_settings" to edits, "video_voice_configure" to edits)
        val approvals = mutableListOf<String>()
        val gate = ApprovalGate(Approver { _, name, _ -> approvals += name; false }, mode = { ApprovalMode.AUTOMATIC })
        val events = runCalls(registry, gate, calls)
        assertEquals(listOf(false, true, true), events.map { it.result.isError })
        assertTrue(events.first().result.content.contains("configuration_state"))
        assertEquals(listOf("video_voice_configure"), approvals)
        assertEquals(before, app.settings().settings.first())
    }

    private suspend fun runCalls(registry: ToolRegistry, gate: ApprovalGate, calls: List<Pair<String, String>>): List<AgentEvent.ToolExecuted> {
        val engine = object : CompletionEngine {
            override val id = "fixture"
            private var initial = true
            override fun stream(request: GenerateRequest) = flow {
                assertEquals(registry.schemas().map { it.name }, request.tools.map { it.name })
                if (initial) {
                    initial = false
                    calls.forEachIndexed { index, (name, raw) ->
                        val callId = "test-$index"
                        emit(StreamChunk.BlockStart(index, BlockType.TOOL_CALL))
                        if (raw.isNotEmpty()) emit(StreamChunk.ToolCallDelta(index, callId, name, raw))
                        emit(StreamChunk.BlockEnd(index, ContentBlock.ToolCall(callId, name, raw)))
                    }
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                } else {
                    assertEquals(calls.size, request.messages.count { it.role == Role.TOOL })
                    emit(StreamChunk.Finish(FinishReason.STOP))
                }
            }

            override suspend fun stop() = Unit
        }
        return AgentLoop(engine, registry, approval = gate)
            .run(GenerateRequest(model = "fixture", messages = listOf(ChatMessage(Role.USER, "检查工具配置"))))
            .toList().filterIsInstance<AgentEvent.ToolExecuted>()
    }

    private companion object {
        val statusTools = linkedMapOf(
            "device_info" to "api=",
            "index_status" to "indexed_files=",
            "cloud_quota_status" to "remaining_calls",
            "media_service_info" to "model_options",
            "video_voice_settings" to "backend",
            "termux_status" to "run_command_permission",
        )
    }
}
