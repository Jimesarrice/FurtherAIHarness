package dev.aiharness.device.image

import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.Approver
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.engine.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import dev.aiharness.engine.image.*
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class LocalImageToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun approvalAndStableAdmissionErrors() = runTest {
        val fs = SafeFileSystem(tmp.newFolder())
        for (code in listOf(ImageError.MODEL_MISSING, ImageError.LICENSE_REQUIRED, ImageError.BUSY, ImageError.OUT_OF_MEMORY)) {
            val tools = LocalImageTools(fs, { "image" }, { it.name }) { throw ImageFailure(code) }.definitions
            assertEquals(LocalImageTools.names, tools.map { it.name }.toSet())
            assertTrue(tools.all { !it.isReadOnly && it.approvalLevel?.invoke("{}") == 1 })
            val result = tools.first().executor.execute("""{"prompt":"tree"}""")
            assertTrue(result.isError)
            assertEquals(code.name, Json.parseToJsonElement(result.content).jsonObject["error_code"]?.jsonPrimitive?.content)
        }
    }

    @Test fun unexpectedImageErrorUsesStructuredDiagnosticWithoutRawDetails() = runTest {
        val tools = LocalImageTools(SafeFileSystem(tmp.newFolder()), { "image" }, { "Readable: ${it.name}" }) {
            error("private runtime details")
        }.definitions
        val result = tools.first().executor.execute("""{"prompt":"tree"}""")
        assertTrue(result.isError)
        assertEquals("Readable: INFERENCE_FAILED", Json.parseToJsonElement(result.content).jsonObject.getValue("message").jsonPrimitive.content)
        assertFalse("private runtime details" in result.content)
        assertTrue(result.localSources.isEmpty())
    }

    @Test fun referencesRejectExternalMountsTraversalAndMalformedArguments() = runTest {
        val root = tmp.newFolder()
        val external = tmp.newFolder()
        val outside = File(external, "outside.png").apply { writeText("outside") }
        val fs = SafeFileSystem(root, readOnlyRoots = { listOf(external) })
        var calls = 0
        val tool = LocalImageTools(fs, { "image" }, { it.name }) { calls++; throw ImageFailure(ImageError.MODEL_MISSING) }.definitions.last()
        fun args(vararg paths: String) = buildJsonObject {
            put("prompt", "change background")
            put("references", JsonArray(paths.map(::JsonPrimitive)))
        }.toString()
        assertTrue(ImageError.WORKSPACE_IMAGE_REQUIRED.name in tool.executor.execute(args(outside.absolutePath)).content)
        assertTrue(ImageError.WORKSPACE_IMAGE_REQUIRED.name in tool.executor.execute(args("../outside.png")).content)
        assertTrue(ImageError.INVALID_ARGUMENTS.name in tool.executor.execute(args("a.png", "b.png", "c.png")).content)
        assertEquals(0, calls)
        File(root, "input.png").writeText("fixture")
        assertTrue(ImageError.MODEL_MISSING.name in tool.executor.execute(args("input.png")).content)
        assertEquals(1, calls)
    }

    @Test fun onlineFailedStartsDoNotTaintTheRetryAndEditInputsStillRequireConsent() = runTest {
        val root = tmp.newFolder()
        File(root, "input.png").writeText("reference")
        val output = File(root, "result.png").apply { writeText("fixture") }
        for (name in LocalImageTools.names) {
            val edit = name == LocalImageTools.EDIT
            val args = if (edit) """{"prompt":"tree","references":["input.png"]}""" else """{"prompt":"tree"}"""
            var starts = 0
            val tools = LocalImageTools(SafeFileSystem(root), { "image" }, { it.name }) { request ->
                if (++starts == 1) throw ImageFailure(ImageError.BUSY)
                ImageJob("fixture", 1, request.ratio, request.tier, request.steps, request.seed, request.turbo, 0,
                    JobState.COMPLETED) to output
            }.definitions
            val requests = mutableListOf<GenerateRequest>()
            val engine = object : CompletionEngine {
                override val id = "fixture"
                override fun stream(request: GenerateRequest) = flow {
                    requests += request
                    if (requests.size <= 2) {
                        emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("call-" + requests.size, name, args)))
                        emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    } else emit(StreamChunk.Finish(FinishReason.STOP))
                }
                override suspend fun stop() = Unit
            }
            val consent = mutableListOf<Pair<Int, Set<LocalContentSource>>>()
            val provenance = setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH)
            val events = AgentLoop(engine, ToolRegistry(tools), ApprovalGate(Approver { _, _, _ -> true }),
                authorizeLocalContent = { consent += requests.size to it; true },
            ).run(GenerateRequest(model = "fixture", messages = listOf(ChatMessage(Role.USER, "fixture")))).toList()
            assertEquals(2, starts)
            val (failed, successful) = events.filterIsInstance<AgentEvent.ToolExecuted>().map { it.result }
            assertTrue(failed.isError)
            assertTrue(failed.localSources.isEmpty())
            assertTrue(requests[1].messages.all { it.localSources.isEmpty() })
            assertEquals(provenance, successful.localSources)
            // Local retries need no upload approval. Ask once before returning the result to the model.
            assertEquals(listOf(2 to provenance), consent)
            assertEquals(3, requests.size)
        }
    }

    @Test fun successfulResultCarriesChatMediaAndRoute() = runTest {
        val root = tmp.newFolder()
        val output = File(root, "result.png").apply { writeText("fixture") }
        val tool = LocalImageTools(SafeFileSystem(root), { "image" }, { it.name }) { request ->
            val job = ImageJob("fixture", 1, request.ratio, request.tier, request.steps, request.seed, request.turbo, 0,
                JobState.COMPLETED, dimensions = ImageDimensions(128, 128))
            job to output
        }.definitions.first()
        val result = tool.executor.execute("""{"prompt":"tree","tier":"pico","steps":6,"seed":72}""")
        assertFalse(result.isError)
        assertEquals(output.path, result.media.single().path)
        assertEquals("image/png", result.media.single().mimeType)
        assertEquals("local", Json.parseToJsonElement(result.content).jsonObject["route"]?.jsonPrimitive?.content)
    }
}
