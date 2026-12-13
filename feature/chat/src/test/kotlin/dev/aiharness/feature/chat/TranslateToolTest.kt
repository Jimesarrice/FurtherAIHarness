package dev.aiharness.feature.chat

import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import org.junit.Test

class TranslateToolTest {
    private val raw = """{"text":"synthetic fixture","target_lang":"zh-CN"}"""

    @Test fun defaultsToCurrentAndPreservesExplicitSourceLanguage() = runTest {
        val tool = TranslateTool(RoutingTranslator({ input -> "current:${input.sourceLang}:${input.targetLang}" },
            { error("unexpected local inference") }))
        assertEquals("current:en:zh-CN", tool.definition.executor.execute(raw.dropLast(1) + """, "source_lang":"en"}""").content)
    }

    @Test fun attachmentUsesCurrentAuthorizedRouteAndSensitiveFlagStillForcesLocal() = runTest {
        val sources = setOf(LocalContentSource.DOCUMENT)
        var approved = 0
        val scope = dev.aiharness.core.engine.OutboundPrivacy(sources, "blocked") { _, _, actual ->
            assertEquals(sources, actual)
            approved++
            true
        }
        val routes = RoutingTranslator({
            dev.aiharness.core.engine.OutboundPrivacy.check(dev.aiharness.core.engine.OutboundRecipient.named("translate", "fixture"))
            "current"
        }, { "local" })
        val tool = TranslateTool(routes, sources).definition.executor
        kotlinx.coroutines.withContext(scope) {
            val result = tool.execute(raw)
            assertEquals("current", result.content)
            assertEquals(sources, result.localSources)
            assertEquals("local", tool.execute(raw.dropLast(1) + """, "sensitive":true}""").content)
        }
        assertEquals(1, approved)
    }

    @Test fun taggedInputAndAllSensitiveSessionSourcesUseOnlyLocal() = runTest {
        val routes = RoutingTranslator({ error("online inference forbidden") }, { "local" })
        for (source in setOf(LocalContentSource.RECORDING, LocalContentSource.MAIL, LocalContentSource.SMS, LocalContentSource.NOTIFICATION)) {
            val result = TranslateTool(routes, setOf(source)).definition.executor.execute(raw)
            assertEquals("local", result.content)
            assertEquals(setOf(source), result.localSources)
        }
        val tagged = TranslateTool(routes).definition.executor.execute(raw.dropLast(1) + """, "sensitive":true}""")
        assertEquals("local", tagged.content)
        assertTrue(tagged.awaitUser)
    }

    @Test fun terminalSensitiveTranslationRemainsInCardWithoutAnotherModelRequest() = runTest {
        val translate = TranslateTool(RoutingTranslator({ error("unexpected translation via cloud") }, { "synthetic private translation" })).definition
        val raw = raw.dropLast(1) + """, "sensitive":true}"""
        var modelRequests = 0
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = kotlinx.coroutines.flow.flow {
                check(++modelRequests == 1) { "translated text must not reach the model" }
                emit(dev.aiharness.core.engine.StreamChunk.BlockEnd(0, dev.aiharness.core.engine.ContentBlock.ToolCall("t", "translate", raw)))
                emit(dev.aiharness.core.engine.StreamChunk.Finish(dev.aiharness.core.engine.FinishReason.TOOL_CALLS))
            }
            override suspend fun stop() = Unit
        }
        val request = dev.aiharness.core.engine.GenerateRequest("fixture", listOf(dev.aiharness.core.engine.ChatMessage(dev.aiharness.core.engine.Role.USER, "fixture")))
        var timeline = LiveTranscript()
        dev.aiharness.agent.AgentLoop(engine, dev.aiharness.agent.ToolRegistry(listOf(translate))).run(request)
            .collect { timeline = timeline.reduce(it) }
        val card = timeline.parts.filterIsInstance<TimelinePart.Tools>().single().cards.single()
        assertEquals(1, modelRequests)
        assertEquals("synthetic private translation", card.result)
        assertEquals(setOf(LocalContentSource.SENSITIVE_TEXT), card.localSources)
        var requestedSources: Set<LocalContentSource>? = null
        dev.aiharness.agent.AgentLoop(engine, dev.aiharness.agent.ToolRegistry(listOf(translate)), authorizeLocalContent = {
            requestedSources = it; false
        }).run(request.copy(messages = request.messages + timeline.messages())).collect { }
        assertEquals(setOf(LocalContentSource.SENSITIVE_TEXT), requestedSources)
        assertEquals(1, modelRequests)
    }

    @Test fun missingLocalNeverFallsBackAndOversizedOrMalformedArgumentsNeverDispatch() = runTest {
        var online = 0
        var local = 0
        var offline = 0
        val routes = RoutingTranslator({ online++; "online" }, { local++; null }, { offline++; "offline" })
        val tool = TranslateTool(routes, setOf(LocalContentSource.MAIL)).definition
        assertTrue(tool.executor.execute(raw).let { it.isError && "端侧" in it.content })
        val untagged = TranslateTool(routes).definition
        val tagged = untagged.executor.execute(raw.dropLast(1) + """, "sensitive":true, "offline":true}""")
        assertTrue(tagged.isError)
        assertNotNull(tagged.terminalMessage)
        assertEquals(setOf(LocalContentSource.SENSITIVE_TEXT), tagged.localSources)
        assertTrue(untagged.executor.execute(raw.replace("synthetic fixture", "x".repeat(8001))).isError)
        assertTrue(untagged.executor.execute(raw.dropLast(1) + """, "sensitive":"false"}""").isError)
        assertEquals(0, online)
        assertEquals(2, local)
        assertEquals(0, offline)
    }

    @Test fun offlineIsOptInRequiresSourceLanguageAndDoesNotFallBack() = runTest {
        var online = 0
        val requested = mutableListOf<TranslationInput>()
        val route = RoutingTranslator({ online++; "online" }, { error("unexpected private inference") }, {
            requested += it
            if (it.targetLang == "zh-CN") "offline fixture" else null
        })
        val tool = TranslateTool(route).definition.executor
        assertTrue(tool.execute(raw.dropLast(1) + """, "offline":true}""").isError)
        val args = raw.dropLast(1) + """, "offline":true, "source_lang":"en"}"""
        assertEquals("offline fixture", tool.execute(args).content)
        assertTrue(tool.execute(args.replace("zh-CN", "fr")).isError)
        assertEquals(listOf("zh-CN", "fr"), requested.map { it.targetLang })
        assertTrue(requested.all { it.offline && it.sourceLang == "en" })
        assertEquals(0, online)
    }
}
