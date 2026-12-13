package dev.aiharness.engine.local

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalToolCallAssemblerTest {

    private val malformedNotice = "本机模型的工具调用格式有误，未执行。可以重试，或换用在线模型。"

    private val docWrite = ToolSchema("doc_write", "write", "{}")
    private val offeredTools = listOf(docWrite, ToolSchema("datetime", "time", "{}"),
        ToolSchema("calculate", "math", "{}"), ToolSchema("deepseek_balance", "balance", "{}"),
        ToolSchema("deepseek_search", "search", "{}"), ToolSchema("video_script_write", "video", "{}"))

    private fun assembler(id: String = "local_tool_call", tools: List<ToolSchema> = offeredTools) =
        LocalToolCallAssembler(id, tools)

    private fun collect(
        assembler: LocalToolCallAssembler,
        tokens: List<String>,
        reason: FinishReason = FinishReason.STOP,
    ): List<StreamChunk> {
        val out = assembler.start().toMutableList()
        tokens.forEach { out += assembler.onToken(it) }
        out += assembler.finish(reason, 10, 4)
        return out
    }

    private fun diagnosticAssembler(samples: MutableList<DroppedCallSample>) =
        LocalToolCallAssembler(tools = offeredTools, malformedSink = MalformedCallSink { samples.add(it) })

    @Test
    fun `diagnostic preserves exact malformed JSON body and excludes later text`() {
        val raw = " \r\n{not json}\t  \n"
        val samples = mutableListOf<DroppedCallSample>()
        val events = collect(diagnosticAssembler(samples), listOf("<tool_call>", raw, "</tool_call>after"))
        assertEquals(listOf(DroppedCallSample(raw, DroppedCallReason.PARSE_FAILED, DroppedCallFormat.JSON,
            true, null, raw.length, false)), samples)
        assertEquals("after", bodyText(events))
    }

    @Test
    fun `diagnostic preserves each malformed XML and other capture separately`() {
        val xml = " \n<function=doc_write><parameter=title>标题</parameter> \t"
        val other = " loose text "
        val samples = mutableListOf<DroppedCallSample>()
        collect(diagnosticAssembler(samples), listOf("<tool_call>$xml</tool_call><tool_call>$other</tool_call>"))
        assertEquals(listOf(
            DroppedCallSample(xml, DroppedCallReason.PARSE_FAILED, DroppedCallFormat.XML, true, null, xml.length, false),
            DroppedCallSample(other, DroppedCallReason.PARSE_FAILED, DroppedCallFormat.OTHER, true, null, other.length, false),
        ), samples)
    }

    @Test
    fun `diagnostic captures interrupted tool text but not reasoning`() {
        val before = " \n{\"name\":\"doc_write\","
        val after = "\"arguments\":{}} \t"
        val samples = mutableListOf<DroppedCallSample>()
        val events = collect(diagnosticAssembler(samples), listOf("<tool_call>$before", "<think>thought</think>", after, "</tool_call>"))
        assertEquals(listOf(DroppedCallSample(before + after, DroppedCallReason.CAPTURE_INTERRUPTED_BY_THINKING,
            DroppedCallFormat.JSON, true, null, before.length + after.length, false)), samples)
        assertTrue(toolCalls(events).isEmpty())
    }

    @Test
    fun `diagnostic preserves unterminated capture at STOP and LENGTH`() {
        val raw = " \n{\"name\":\"doc_write\",\"arguments\":{ \t"
        for ((finish, drop) in listOf(FinishReason.STOP to DroppedCallReason.UNTERMINATED_AT_STOP,
            FinishReason.LENGTH to DroppedCallReason.UNTERMINATED_NOT_STOPPED)) {
            val samples = mutableListOf<DroppedCallSample>()
            val events = collect(diagnosticAssembler(samples), listOf("<tool_call>$raw"), finish)
            assertEquals(listOf(DroppedCallSample(raw, drop, DroppedCallFormat.JSON, false, finish, raw.length, false)), samples)
            assertEquals(malformedNotice, bodyText(events))
        }
    }

    @Test
    fun `diagnostic captures ignored empty tail without changing drop count`() {
        val samples = mutableListOf<DroppedCallSample>()
        val a = diagnosticAssembler(samples)
        val raw = " \n\t"
        val events = collect(a, listOf("<tool_call>{\"name\":\"datetime\",\"arguments\":{}}</tool_call><tool_call>$raw"))
        assertEquals(listOf(DroppedCallSample(raw, DroppedCallReason.EMPTY_OR_PARTIAL_TAIL, DroppedCallFormat.UNKNOWN,
            false, FinishReason.STOP, raw.length, false)), samples)
        assertEquals(0, a.droppedMalformed)
        assertEquals("datetime", toolCalls(events).single().name)
    }

    @Test
    fun `valid call produces no diagnostic sample`() {
        val samples = mutableListOf<DroppedCallSample>()
        val events = collect(diagnosticAssembler(samples), listOf("<tool_call>{\"name\":\"doc_write\",\"arguments\":{}}</tool_call>"))
        assertEquals("doc_write", toolCalls(events).single().name)
        assertTrue(samples.isEmpty())
    }

    @Test
    fun `throwing diagnostic sink does not affect malformed-call chunks`() {
        val tokens = listOf("<tool_call>{not json}</tool_call>", "<tool_call>{")
        var sinkCalls = 0
        val throwing = LocalToolCallAssembler(tools = offeredTools, malformedSink = MalformedCallSink {
            sinkCalls++
            error("test sink failure")
        })
        assertEquals(collect(assembler(), tokens), collect(throwing, tokens))
        assertEquals(2, sinkCalls)
        assertEquals(2, throwing.droppedMalformed)
    }

    @Test
    fun `oversized diagnostic is capped at 32 KiB of UTF-8 without splitting a code point`() {
        val prefix = "  " + "文".repeat(10_921)
        val raw = prefix + "😀" + " tail "
        val samples = mutableListOf<DroppedCallSample>()
        collect(diagnosticAssembler(samples), listOf("<tool_call>$raw</tool_call>"))
        val sample = samples.single()
        assertEquals(prefix, sample.rawText)
        assertTrue(sample.rawText.toByteArray(Charsets.UTF_8).size <= 32 * 1024)
        assertEquals(raw.length, sample.totalCharLength)
        assertTrue(sample.truncated)
    }

    @Test
    fun `plain text is streamed unchanged`() {
        val events = collect(assembler("call-1"), listOf("你", "好", "！"))
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("你好！", text)
        assertTrue(events.filterIsInstance<StreamChunk.ToolCallDelta>().isEmpty())
        assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason)
    }

    @Test
    fun `tool call split across tokens becomes a tool block`() {
        val a = assembler("call-7")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("先查一下 ")
        events += a.onToken("<tool_c")
        events += a.onToken("all>{\"name\":\"deepseek_balance\",\"arguments\":{}}")
        events += a.onToken("</tool_call>")
        assertFalse(a.stopRequested, "多工具协议不提前取消生成")
        val finishEvents = a.finish(FinishReason.STOP, 20, 6)
        events += finishEvents
        val tool = events.filterIsInstance<StreamChunk.BlockEnd>()
            .map { it.block }
            .filterIsInstance<ContentBlock.ToolCall>()
            .single()
        assertEquals("deepseek_balance", tool.name)
        assertEquals("{}", tool.argumentsJson)
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("先查一下 ", text)
        val finish = finishEvents.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals(FinishReason.TOOL_CALLS, finish.reason)
    }

    @Test
    fun `arguments as json string are normalized`() {
        val a = assembler("call-8")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("<tool_call>{\"name\":\"deepseek_search\",\"arguments\":\"{\\\"query\\\":\\\"x\\\"}\"}</tool_call>")
        events += a.finish(FinishReason.STOP, 1, 1)
        val tool = events.filterIsInstance<StreamChunk.BlockEnd>()
            .map { it.block }
            .filterIsInstance<ContentBlock.ToolCall>()
            .single()
        assertEquals("{\"query\":\"x\"}", tool.argumentsJson)
    }

    @Test
    fun `malformed tool json is not shown as body`() {
        val a = assembler("call-9")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("<tool_call>{not json}</tool_call>")
        events += a.finish(FinishReason.STOP, 1, 1)
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        // WP-S3-F1b：解析失败的工具调用标记不作为正文显示
        assertFalse(text.contains("<tool_call>"), "畸形工具调用标记不得泄漏到正文")
        assertEquals(malformedNotice, text)
        assertEquals(ContentBlock.Text(malformedNotice), events.filterIsInstance<StreamChunk.BlockEnd>().single().block)
        assertEquals(1, a.droppedMalformed)
        assertTrue(events.filterIsInstance<StreamChunk.BlockEnd>().none { it.block is ContentBlock.ToolCall })
        assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason)
    }

    @Test
    fun `incomplete tool tag is dropped at finish but preceding text kept`() {
        val a = assembler("call-10")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("答案<tool_call>{\"name\":")
        events += a.finish(FinishReason.LENGTH, 1, 1)
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        // 被截断的工具调用不作为正文显示，之前的正文保留
        assertEquals("答案", text)
        assertEquals(1, a.droppedMalformed)
        assertEquals(FinishReason.LENGTH, events.filterIsInstance<StreamChunk.Finish>().single().reason)
    }

    @Test
    fun `complete unclosed call is emitted only at STOP`() {
        val raw = "<tool_call>\n" + """{"name":"datetime","arguments":{}}""" + "\n"
        val assembler = assembler()
        assembler.start()
        assertTrue(toolCalls(assembler.onToken(raw)).isEmpty())
        val stopped = assembler.finish(FinishReason.STOP, 1, 1)
        assertEquals("datetime", toolCalls(stopped).single().name)
        assertEquals(FinishReason.TOOL_CALLS, stopped.filterIsInstance<StreamChunk.Finish>().single().reason)
        assertEquals(0, assembler.droppedMalformed)

        for (reason in listOf(FinishReason.CANCELLED, FinishReason.LENGTH, FinishReason.ERROR)) {
            val interrupted = assembler()
            val events = collect(interrupted, listOf(raw), reason)
            assertTrue(toolCalls(events).isEmpty(), "$reason")
            assertEquals(malformedNotice, bodyText(events), "$reason")
            assertEquals(1, interrupted.droppedMalformed, "$reason")
            assertEquals(reason, events.filterIsInstance<StreamChunk.Finish>().single().reason)
        }
    }

    @Test
    fun `incomplete unclosed JSON is not dispatched at STOP`() {
        val events = collect(assembler(), listOf("<tool_call>{\"name\":\"datetime\",\"arguments\":{}"))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(malformedNotice, bodyText(events))
        assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason)
    }

    @Test
    fun `multiple tool calls in one reply are all emitted`() {
        val a = assembler("call-m")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("先算 ")
        events += a.onToken("<tool_call>{\"name\":\"calculate\",\"arguments\":{\"expression\":\"1+1\"}}</tool_call>\n")
        events += a.onToken("<tool_call>{\"name\":\"datetime\",\"arguments\":{}}</tool_call>")
        val finish = a.finish(FinishReason.STOP, 10, 9)
        events += finish
        val tools = events.filterIsInstance<StreamChunk.BlockEnd>()
            .map { it.block }
            .filterIsInstance<ContentBlock.ToolCall>()
        assertEquals(2, tools.size)
        assertEquals(listOf("call-m_1", "call-m_2"), tools.map { it.id })
        assertEquals(listOf("calculate", "datetime"), tools.map { it.name })
        assertEquals(
            FinishReason.TOOL_CALLS,
            finish.filterIsInstance<StreamChunk.Finish>().single().reason,
        )
        assertEquals(
            "先算 ",
            events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertFalse(a.stopRequested)
    }

    @Test
    fun `start emits text block start`() {
        val start = assembler("call-11").start()
        val block = start.single() as StreamChunk.BlockStart
        assertEquals(0, block.index)
        assertEquals(BlockType.TEXT, block.type)
    }

    // ── WP-S3-F1b：真机抓取的 Qwen3.5-2B 实际样本（docs/evidence/v2.0/S3/F1b/raw-*.txt）──

    @Test
    fun `captured datetime parameters survive every split without blank thinking or body`() {
        // raw-tool-call-datetime-2.txt
        val raw = "<think>\n\n</think>\n\n<tool_call>\n" +
            "{\"name\":\"datetime\",\"parameters\":{\"timezone\":\"Asia/Shanghai\"}}\n</tool_call>\n"
        for (size in 1..raw.length) {
            val events = collect(assembler("rt-1"), raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("datetime", tool.name)
            assertEquals("{\"timezone\":\"Asia/Shanghai\"}", tool.argumentsJson)
            assertEquals("", bodyText(events), "chunk size $size")
            assertTrue(events.none { it is StreamChunk.ReasoningDelta }, "chunk size $size")
            assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason)
        }
    }

    @Test
    fun `captured doc write with repeated opening marker dispatches across chunk sizes`() {
        // raw-tool-call-docwrite-unclosed.txt (¶ represents a newline in the capture).
        val args = """{"title":"apple banana cherry","content":"# Apple\nApple is a type of fruit.\n\n# Banana\nBanana is a type of fruit.\n\n# Cherry\nCherry is a type of fruit."}"""
        val raw = "<think>\n\n</think>\n\n<tool_call>\n{\"name\":\"doc_write\",\"arguments\":$args}\n<tool_call>"
        for (size in (1..40).toList() + raw.length) {
            val assembler = assembler()
            val events = collect(assembler, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("doc_write", tool.name, "chunk size $size")
            assertEquals(args, tool.argumentsJson, "chunk size $size")
            assertEquals("", bodyText(events), "chunk size $size")
            assertEquals(0, assembler.droppedMalformed, "chunk size $size")
            assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason)
        }
    }

    @Test
    fun `captured doc write repairs first call and drops truncated tail across chunk sizes`() {
        val raw = TestResources.projectRoot.resolve(
            "engine/local/src/test/fixtures/tool-calls/raw-tool-call-docwrite-invalid-json.txt",
        ).readText().trimEnd().replace('¶', '\n')
        val content = """
            # Apple, Banana, Cherry

            ## 介绍

            *   **Apple**: 苹果，一种常见的水果。
            *   **Banana**: 香蕉，一种常见的香蕉水果。
            *   **Cherry**: 樱桃，一种小浆果。

            ## 总结

            这三种水果各有其独特的风味，都是生活中常见的水果。希望这个例子帮助您理解如何使用 Doc_write 工具。
        """.trimIndent() + "\n"
        for (size in 1..40) {
            val events = collect(assembler(), raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("doc_write", tool.name, "chunk size $size")
            assertEquals(JsonPrimitive(content), Json.parseToJsonElement(tool.argumentsJson).jsonObject["content"], "chunk size $size")
            assertEquals("", bodyText(events), "chunk size $size")
        }
    }

    private fun capturedDocWrite(run: Int) = TestResources.projectRoot.resolve(
        "engine/local/src/test/fixtures/tool-calls/raw-tool-call-docwrite-$run-197d256.txt",
    ).readLines().map { it.replace('¶', '\n') }

    @Test
    fun `captured content-wrapped doc write with a missing outer brace is recovered at STOP`() {
        val raw = capturedDocWrite(2).single()
        for (size in 1..raw.length) {
            val a = assembler(tools = listOf(docWrite))
            val events = collect(a, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("doc_write", tool.name)
            assertEquals(
                """{"title":"F1B-QA-REPAIR-8153","content":"repair check line one"}""",
                tool.argumentsJson,
                "chunk size $size",
            )
            assertTrue(events.any { it is StreamChunk.ReasoningDelta && it.text.isNotBlank() })
            assertEquals("", bodyText(events))
            assertEquals(0, a.droppedMalformed)
            assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason)
        }
    }

    @Test
    fun `captured wrapped call is not recovered on cancellation or with a conflicting title`() {
        val raw = capturedDocWrite(2).single()
        val mismatch = raw.replace("content\":\"F1B-QA-REPAIR-8153", "content\":\"DIFFERENT-TITLE")
        assertFalse(mismatch == raw)
        for ((text, reason) in listOf(raw to FinishReason.CANCELLED, mismatch to FinishReason.STOP)) {
            val a = assembler()
            val events = collect(a, text.chunked(1), reason)
            assertTrue(toolCalls(events).isEmpty())
            assertEquals(malformedNotice, bodyText(events))
            assertTrue(events.any { it is StreamChunk.ReasoningDelta && it.text.isNotBlank() })
            assertEquals(1, a.droppedMalformed)
        }
    }

    @Test
    fun `captured incomplete string and wrong closing tag are not recovered`() {
        val raw = listOf(capturedDocWrite(3).single(), capturedDocWrite(1)[1])
        for (text in raw) {
            for (size in listOf(1, 7, text.length)) {
                val a = assembler()
                val events = collect(a, text.chunked(size))
                assertTrue(toolCalls(events).isEmpty())
                assertEquals(malformedNotice, bodyText(events))
                assertEquals(1, a.droppedMalformed)
            }
        }
    }

    // Minimized from the 4B captures; the evidence files are ignored by Git.
    private val docArgs4b = """{"title":"F1B-QA-REPAIR-8153","content":"repair check line one"}"""
    private val canonical4b = """{"name":"doc_write","arguments":$docArgs4b}"""
    private val keyed4b = """{"doc_write":$docArgs4b}"""
    private val flat4b = """{"name":"doc_write",${docArgs4b.drop(1)}"""

    private fun captured4b(run: Int): String = when (run) {
        2 -> "<tool_call>\n$docArgs4b\n}\n<tool_call>\ndoc_write\ntitle=\"t\"\ncontent=\"c\"\n</tool_call>"
        3 -> "<tool_call>$keyed4b\n</tool_call>"
        4 -> "<tool_call>$canonical4b\n</tool_call>"
        6 -> "<tool_call>$flat4b"
        7 -> "<tool_call>${canonical4b.replace("repair check", "Repair check")}\n</arg_value>\n</tool_call>"
        8 -> "<tool_call>$canonical4b}\n</tool_call>"
        else -> error("No 4B sample for run $run")
    }

    @Test
    fun `captured 4B name-keyed doc write dispatches across chunk sizes`() {
        val raw = captured4b(3)
        for (size in 1..raw.length) {
            val a = assembler()
            val events = collect(a, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("doc_write", tool.name, "chunk size $size")
            assertEquals("""{"title":"F1B-QA-REPAIR-8153","content":"repair check line one"}""", tool.argumentsJson)
            assertEquals("", bodyText(events))
            assertEquals(0, a.droppedMalformed)
            assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason)
        }
    }

    @Test
    fun `captured 4B standard call dispatches and nameless call is still dropped`() {
        val ok = collect(assembler(), captured4b(4).chunked(5))
        assertEquals("doc_write", toolCalls(ok).single().name)
        val a = assembler()
        val bad = collect(a, captured4b(2).chunked(5))
        assertTrue(toolCalls(bad).isEmpty())
        assertEquals(malformedNotice, bodyText(bad))
    }

    @Test
    fun `captured 4B flat doc write without closing tag dispatches at STOP only`() {
        val raw = captured4b(6)
        for (size in listOf(1, 3, 17, raw.length)) {
            val a = assembler()
            val events = collect(a, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("doc_write", tool.name, "chunk size $size")
            assertEquals("""{"title":"F1B-QA-REPAIR-8153","content":"repair check line one"}""", tool.argumentsJson)
            assertEquals("", bodyText(events))
        }
        val cancelled = collect(assembler(), raw.chunked(4), FinishReason.CANCELLED)
        assertTrue(toolCalls(cancelled).isEmpty())
        val bare = collect(assembler(), listOf("""<tool_call>{"name":"doc_write"}</tool_call>"""))
        assertTrue(toolCalls(bare).isEmpty())
    }

    @Test
    fun `captured 4B call with stray closing tag dispatches but tags inside values are kept`() {
        val raw = captured4b(7)
        for (size in listOf(1, 2, 9, raw.length)) {
            val a = assembler()
            val events = collect(a, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("""{"title":"F1B-QA-REPAIR-8153","content":"Repair check line one"}""", tool.argumentsJson, "chunk size $size")
            assertEquals("", bodyText(events))
            assertEquals(0, a.droppedMalformed)
        }
        val argsWithTag = """{"title":"t","content":"a}</arg_value>: \"quoted\""}"""
        val callWithTag = """{"name":"doc_write","arguments":$argsWithTag}"""
        for (suffix in listOf("", "</arg_value>")) {
            val rawWithTag = "<tool_call>$callWithTag$suffix</tool_call>"
            assertEquals(argsWithTag, toolCalls(collect(assembler(), rawWithTag.chunked(1))).single().argumentsJson)
        }
        val textAfter = """<tool_call>{"name":"doc_write","arguments":{"title":"t","content":"c"}} trailing</x></tool_call>"""
        assertTrue(toolCalls(collect(assembler(), listOf(textAfter))).isEmpty())
    }

    @Test
    fun `captured 4B call with one surplus closing brace dispatches`() {
        val raw = captured4b(8)
        for (size in listOf(1, 4, 11, raw.length)) {
            val a = assembler()
            val events = collect(a, raw.chunked(size))
            val tool = toolCalls(events).single()
            assertEquals("""{"title":"F1B-QA-REPAIR-8153","content":"repair check line one"}""", tool.argumentsJson, "chunk size $size")
            assertEquals("", bodyText(events))
            assertEquals(0, a.droppedMalformed)
        }
        val tooMany = """<tool_call>{"name":"doc_write","arguments":{"title":"t","content":"c"}}}}}</tool_call>"""
        assertTrue(toolCalls(collect(assembler(), listOf(tooMany))).isEmpty())
    }

    @Test
    fun `name-keyed call requires one offered tool key with object arguments`() {
        val calls = listOf(
            """<tool_call>{"unknown":{"a":1}}</tool_call>""",
            """<tool_call>{"doc_write":"text"}</tool_call>""",
            """<tool_call>{"doc_write":{},"datetime":{}}</tool_call>""",
        )
        for (call in calls) {
            val a = assembler()
            val events = collect(a, listOf(call))
            assertTrue(toolCalls(events).isEmpty(), call)
            assertEquals(1, a.droppedMalformed, call)
        }
    }

    @Test
    fun `unclosed 4B envelopes wait for STOP and are not recovered on interruption`() {
        for (body in listOf(flat4b, keyed4b)) {
            val raw = "<tool_call>$body"
            val a = assembler()
            a.start()
            assertTrue(raw.chunked(1).flatMap(a::onToken).none { it is StreamChunk.ToolCallDelta }, raw)
            assertEquals(docArgs4b, toolCalls(a.finish(FinishReason.STOP, 1, 1)).single().argumentsJson)
            for (reason in listOf(FinishReason.CANCELLED, FinishReason.LENGTH, FinishReason.ERROR)) {
                assertMalformed4b(raw, reason)
            }
        }
    }

    @Test
    fun `tail repair consumes exactly one observed suffix at an explicit close`() {
        for (body in listOf(
            "$canonical4b}}", "$canonical4b</x>", "$canonical4b</arg_value></arg_value>",
            "$canonical4b}</arg_value>", "$canonical4b trailing</arg_value>",
            "${canonical4b.dropLast(1)}</arg_value>",
            "${canonical4b.replace("repair check", "repair\ncheck")}}",
            "$flat4b}", "$keyed4b</arg_value>",
            """{"name":"datetime","arguments":{}}}""",
            """{"name":"doc_write","arguments":{"title":"only"}}</arg_value>""",
            """{"name":"doc_write","arguments":$docArgs4b,"arguments":$docArgs4b}}""",
        )) {
            assertMalformed4b("<tool_call>$body</tool_call>")
        }
        for (suffix in listOf("}", "</arg_value>")) {
            assertMalformed4b("<tool_call>$canonical4b$suffix")
            assertMalformed4b("<tool_call>$canonical4b$suffix<tool_call>")
        }
    }

    @Test
    fun `4B envelopes reject missing fields extra fields and ambiguous JSON`() {
        for (body in listOf(
            """{"name":"datetime","title":"t","content":"c"}""",
            """{"name":"doc_write","title":"t"}""",
            """{"name":"doc_write","title":"t","content":42}""",
            """{"name":"doc_write","title":"t","content":" "}""",
            """{"name":"doc_write","title":"t","content":"c","path":"notes"}""",
            """{"name":"doc_write","title":"t","content":"c","arguments":null}""",
            """{"name":"doc_write","title":"t","content":"c","title":"other"}""",
            """{"doc_write":{"content":"title\n{\"title\":\"title\",\"content\":\"text\"}"}}""",
            """{"calculate":{},"calculate":{}}""",
            """{"calculate":{"nested":{"x":1,"x":2}}}""",
            """{"calculate":{"expression":oops}}""",
            keyed4b.dropLast(1), flat4b.dropLast(1), flat4b.replace("repair check", "repair\ncheck"),
        )) {
            assertMalformed4b("<tool_call>$body</tool_call>")
        }
        for (body in listOf(flat4b, keyed4b, "$canonical4b}")) {
            assertMalformed4b("<tool_call>$body</tool_call>", a = assembler(tools = offeredTools - docWrite))
        }
    }

    @Test
    fun `a keyed call for another offered tool preserves its object arguments`() {
        val args = """{"expression":"1:2","metadata":[3,true,null,{}]}"""
        val raw = """<tool_call>{"calculate":$args}</tool_call>"""
        val tool = toolCalls(collect(assembler(), raw.chunked(1))).single()
        assertEquals("calculate", tool.name)
        assertEquals(args, tool.argumentsJson)
    }

    @Test
    fun `nameless tool code is rejected even when only doc write is offered`() {
        // Minimized from raw-4bfix2-run14 and 4B-5.
        val code = "<tool_call>\n<tool_code>\n$docArgs4b\n</tool_code>"
        for (raw in listOf(code, "$code</tool_call>",
            "<tool_call><tool_name=doc_write><title>t</title><content>c</content></doc_write></tool_call>",
        )) {
            assertMalformed4b(raw, a = assembler(tools = listOf(docWrite)))
        }
    }

    @Test
    fun `4B fallbacks do not promote bare JSON or plain examples into tool calls`() {
        for (raw in listOf(flat4b, keyed4b, "$canonical4b}", "$canonical4b</arg_value>",
            "JSON example: $flat4b", "<tool_code>$docArgs4b</tool_code>",
        )) {
            val a = assembler(tools = listOf(docWrite))
            val events = collect(a, raw.chunked(1))
            assertTrue(events.none { it is StreamChunk.ToolCallDelta }, raw)
            assertEquals(raw, bodyText(events))
            assertEquals(0, a.droppedMalformed)
        }
    }

    private fun flatTailDoc(
        title: String = "双语标题 / Bilingual title",
        content: String = "中文内容。 English content.",
    ) = """{"name":"doc_write","title":${JsonPrimitive(title)},"content":${JsonPrimitive(content)}}"""

    @Test
    fun `flat doc write recovers captured wrapper residue at STOP across chunk sizes`() {
        val title = "  花园笔记 / Garden notes  "
        val content = "第一行。\n\nAn English paragraph."
        val thought = "已核对格式"
        val wire = "<think>$thought</think>\n\n<tool_call>\n${flatTailDoc(title, content)}\\n</content>\n</p>"
        for (size in listOf(1, wire.length)) {
            val samples = mutableListOf<DroppedCallSample>()
            val a = LocalToolCallAssembler(tools = plainDocTools, malformedSink = MalformedCallSink { samples.add(it) })
            val streamed = a.start() + wire.chunked(size).flatMap(a::onToken)
            assertTrue(streamed.none { it is StreamChunk.ToolCallDelta })
            val finished = a.finish(FinishReason.STOP, 10, 4)
            val calls = toolCalls(finished)
            assertEquals(1, calls.size, "chunk size $size")
            val call = calls.single()
            assertEquals("doc_write", call.name)
            assertEquals(mapOf("title" to JsonPrimitive(title), "content" to JsonPrimitive(content)),
                Json.parseToJsonElement(call.argumentsJson).jsonObject.toMap())
            assertEquals(call.argumentsJson, finished.filterIsInstance<StreamChunk.ToolCallDelta>().single().argsDelta)
            assertEquals(FinishReason.TOOL_CALLS, finished.filterIsInstance<StreamChunk.Finish>().single().reason)
            assertEquals("", bodyText(streamed + finished))
            assertEquals(thought, reasoningText(streamed + finished))
            assertEquals(0, a.droppedMalformed)
            assertTrue(samples.isEmpty())
        }
    }

    @Test
    fun `flat doc write accepts real LF CRLF and reordered repeated wrapper residue`() {
        val doc = flatTailDoc()
        val expected = Json.parseToJsonElement(doc).jsonObject - "name"
        for (tail in listOf("\n</content>\n</p>", "\r\n</content>\r\n</doc_write>", "</p>\\n</p></doc_write>")) {
            val wire = "<tool_call>\r\n$doc$tail"
            val events = collect(assembler(tools = plainDocTools), wire.chunked(1))
            assertEquals(1, toolCalls(events).size, tail)
            assertEquals(expected, Json.parseToJsonElement(toolCalls(events).single().argumentsJson).jsonObject.toMap())
            assertEquals("", bodyText(events))
        }
    }

    @Test
    fun `flat doc write ignores braces tags and escapes inside strings but validates external residue`() {
        val content = "  } </content> </p> { \"quotes\" and C:\\synthetic\\draft\nnext line\r\n  "
        val wire = "<tool_call>${flatTailDoc(content = content)}\\n</doc_write>"
        val calls = toolCalls(collect(assembler(tools = plainDocTools), wire.chunked(1)))
        assertEquals(1, calls.size)
        assertEquals(JsonPrimitive(content), Json.parseToJsonElement(calls.single().argumentsJson).jsonObject["content"])
        assertMalformed4b("${wire}bad", a = assembler(tools = plainDocTools))
    }

    @Test
    fun `flat doc write rejects unknown residue and more than four tokens`() {
        val doc = flatTailDoc()
        for (tail in listOf(
            "</p> trailing text", "\\n</unknown>", "\\n</arg_value>", "\\n{}", "\\r</p>",
            "</p>\\n</p></content></doc_write>",
            // This opener cannot delimit a valid call, so it remains part of the rejected residue.
            "</unknown><tool_call>\\n</p>",
        )) {
            for (close in listOf("", "</tool_call>")) {
                assertMalformed4b("<tool_call>$doc$tail$close", a = assembler(tools = plainDocTools))
            }
        }
    }

    @Test
    fun `flat doc write residue requires exactly three unambiguous string fields and the offered schema`() {
        for (body in listOf(
            flatTailDoc(title = " "), flatTailDoc(content = "\t"), flatTailDoc().dropLast(1),
            """{"name":"doc_write","title":"t","content":"c","extra":"x"}""",
            """{"title":"t","content":"c"}""",
            """{"name":"datetime","title":"t","content":"c"}""",
            """{"name":"doc_write","title":"t","content":"c","content":"d"}""",
            """{"name":"doc_write","title":"t","content":oops}""",
            """{"name":"doc_write","title":"t","content":"raw${'\n'}line"}""",
            canonical4b, keyed4b,
        )) {
            assertMalformed4b("<tool_call>$body\\n</p>", a = assembler(tools = plainDocTools))
        }
        val wire = "<tool_call>${flatTailDoc()}\\n</p>"
        for (tools in listOf(offeredTools - docWrite, offeredTools, listOf(
            plainDocSchema.copy(parametersJson = plainDocSchema.parametersJson.replaceFirst("string", "integer")),
        ))) {
            assertMalformed4b(wire, a = assembler(tools = tools))
        }
    }

    @Test
    fun `flat doc write residue cannot use a non STOP finish or a thought interruption as evidence`() {
        val wire = "<tool_call>${flatTailDoc()}\\n</p>"
        for (reason in listOf(FinishReason.LENGTH, FinishReason.ERROR)) {
            assertMalformed4b(wire, reason, assembler(tools = plainDocTools))
        }
        for (interrupted in listOf(
            wire.replace("</p>", "<think>synthetic thought</think></p>"),
            "$wire<think></think></tool_call>",
            "$wire<think></think><tool_call>",
        )) {
            assertMalformed4b(interrupted, a = assembler(tools = plainDocTools))
        }
    }

    @Test
    fun `flat doc write residue uses explicit close or next opener as a boundary`() {
        val doc = "<tool_call>${flatTailDoc()}\\n</content>\n</p>"
        val next = """<tool_call>{"name":"datetime","arguments":{}}</tool_call>"""
        for ((wire, names) in listOf(
            "$doc</tool_call>" to listOf("doc_write"),
            "$doc$next" to listOf("doc_write", "datetime"),
        )) {
            for (size in listOf(1, wire.length)) {
                val a = assembler(tools = plainDocTools)
                val streamed = a.start() + wire.chunked(size).flatMap(a::onToken)
                assertEquals(names, toolCalls(streamed).map { it.name })
                val finished = a.finish(FinishReason.STOP, 10, 4)
                assertTrue(toolCalls(finished).isEmpty())
                assertEquals(0, a.droppedMalformed)
                assertEquals("", bodyText(streamed + finished))
            }
        }
    }

    @Test
    fun `failed flat doc write residue still reports the exact malformed capture`() {
        val raw = "\n${flatTailDoc()}\\n</p>bad"
        val samples = mutableListOf<DroppedCallSample>()
        val a = LocalToolCallAssembler(tools = plainDocTools, malformedSink = MalformedCallSink { samples.add(it) })
        assertMalformed4b("<tool_call>$raw", a = a)
        assertEquals(listOf(DroppedCallSample(raw, DroppedCallReason.UNTERMINATED_AT_STOP,
            DroppedCallFormat.JSON, false, FinishReason.STOP, raw.length, false)), samples)
    }

    private val plainDocSchema = ToolSchema("doc_write", "write",
        """{"type":"object","properties":{"title":{"type":"string"},"content":{"type":"string"}},"required":["title","content"]}""")
    private val plainDocTools = offeredTools - docWrite + plainDocSchema
    private val plainDocTitle = "双语样稿 Bilingual draft"
    private val plainDocContent = "第一行。\n\nShe wrote \"hello\" in the sample."

    private fun plainDoc(
        title: String = plainDocTitle,
        content: String = plainDocContent,
    ) = "\ndoc_write\ntitle=$title\ncontent=$content\n</content>\n</doc_write>"

    private fun assertPlainDocArgs(tool: ContentBlock.ToolCall, content: String) {
        assertEquals("doc_write", tool.name)
        assertEquals(mapOf("title" to JsonPrimitive(plainDocTitle), "content" to JsonPrimitive(content)),
            Json.parseToJsonElement(tool.argumentsJson).jsonObject.toMap())
    }

    @Test
    fun `plain doc write recovers only at STOP without an outer boundary across chunk sizes`() {
        val thought = "核对 synthetic outline"
        for (prefix in listOf("", "<think>$thought</think>\n\n")) {
            val wire = "$prefix<tool_call>" + plainDoc(title = "  $plainDocTitle \t") + "\n \t"
            for (size in listOf(1, wire.length)) {
                val samples = mutableListOf<DroppedCallSample>()
                val a = LocalToolCallAssembler(tools = plainDocTools, malformedSink = MalformedCallSink { samples.add(it) })
                val events = a.start() + wire.chunked(size).flatMap(a::onToken)
                assertTrue(events.none { it is StreamChunk.ToolCallDelta })
                val finished = a.finish(FinishReason.STOP, 10, 4)
                val calls = toolCalls(finished)
                assertEquals(1, calls.size, "chunk size $size, preceded by thought: ${prefix.isNotEmpty()}")
                val tool = calls.single()
                assertPlainDocArgs(tool, plainDocContent)
                assertEquals(tool.argumentsJson, finished.filterIsInstance<StreamChunk.ToolCallDelta>().single().argsDelta)
                assertEquals(FinishReason.TOOL_CALLS, finished.filterIsInstance<StreamChunk.Finish>().single().reason)
                assertEquals("", bodyText(events + finished))
                assertEquals(if (prefix.isEmpty()) "" else thought, reasoningText(events + finished))
                assertEquals(0, a.droppedMalformed)
                assertTrue(samples.isEmpty())
            }
        }
    }

    @Test
    fun `plain doc write preserves CRLF inside the body and strips CRLF framing`() {
        val wire = ("<tool_call>" + plainDoc() + "\n  ").replace("\n", "\r\n")
        for (size in listOf(1, wire.length)) {
            val events = collect(assembler(tools = plainDocTools), wire.chunked(size))
            val calls = toolCalls(events)
            assertEquals(1, calls.size)
            assertPlainDocArgs(calls.single(), plainDocContent.replace("\n", "\r\n"))
        }
    }

    @Test
    fun `plain doc write preserves content exactly through its final terminator pair`() {
        val content = "  <b>\"quotes\"</b> and C:\\sample\\draft\n\n</content>\n</doc_write>\n" +
            "content=in the body\ntitle=also in the body\nExample: <tool_call> unfinished\n\t "
        val wire = "<tool_call>" + plainDoc(content = content)
        for (size in listOf(1, wire.length)) {
            val events = collect(assembler(tools = plainDocTools), wire.chunked(size))
            val calls = toolCalls(events)
            assertEquals(1, calls.size)
            assertPlainDocArgs(calls.single(), content)
            assertEquals("", bodyText(events))
        }
    }

    @Test
    fun `plain doc write uses explicit close or the next opener as its boundary`() {
        val doc = "<tool_call>" + plainDoc() + "\n"
        val next = """<tool_call>{"name":"datetime","arguments":{}}</tool_call>"""
        for ((wire, names) in listOf(
            "$doc</tool_call>" to listOf("doc_write"),
            "$doc$next" to listOf("doc_write", "datetime"),
        )) {
            for (size in listOf(1, wire.length)) {
                val a = assembler(tools = plainDocTools)
                val streamed = a.start() + wire.chunked(size).flatMap(a::onToken)
                val calls = toolCalls(streamed)
                assertEquals(names, calls.map { it.name })
                assertPlainDocArgs(calls.first(), plainDocContent)
                val finished = a.finish(FinishReason.STOP, 10, 4)
                assertTrue(toolCalls(finished).isEmpty())
                assertEquals(0, a.droppedMalformed)
                assertEquals("", bodyText(streamed + finished))
            }
        }
    }

    @Test
    fun `plain doc write rejects deviations from the exact grammar`() {
        val good = plainDoc()
        for (bad in listOf(
            good.removeSuffix("\n</doc_write>"),
            good.replace("\n</content>", ""),
            plainDoc(title = " \t"),
            plainDoc(title = "one\ntwo"),
            plainDoc(title = "one\rtwo"),
            plainDoc(content = " \t\n \n"),
            "\ndoc_write\ncontent=c\ntitle=t\n</content>\n</doc_write>",
            good.replace("\ncontent=", "\nx=extra\ncontent="),
            "$good trailing",
            good.replaceFirst("doc_write", "video_script_write"),
            good.replaceFirst("doc_write\n", "doc_write \n"),
            good.replaceFirst("\n</doc_write>", "\n\n</doc_write>"),
        )) {
            for (close in listOf("", "</tool_call>")) {
                assertMalformed4b("<tool_call>$bad$close", a = assembler(tools = plainDocTools))
            }
        }
    }

    @Test
    fun `plain doc write requires an offered schema with both string properties`() {
        val wire = "<tool_call>" + plainDoc()
        for (tools in listOf(offeredTools - docWrite, offeredTools, listOf(
            plainDocSchema.copy(parametersJson = plainDocSchema.parametersJson.replaceFirst("string", "integer")),
        ))) {
            assertMalformed4b(wire, a = assembler(tools = tools))
        }
    }

    @Test
    fun `bare plain doc write remains visible text`() {
        val raw = plainDoc()
        val a = assembler(tools = plainDocTools)
        val events = collect(a, raw.chunked(1))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(raw, bodyText(events))
        assertEquals(0, a.droppedMalformed)
    }

    @Test
    fun `plain doc write cannot use a non STOP finish or a thinking interruption as evidence`() {
        val wire = "<tool_call>" + plainDoc()
        for (reason in listOf(FinishReason.LENGTH, FinishReason.ERROR)) {
            assertMalformed4b(wire, reason, assembler(tools = plainDocTools))
        }
        val next = """<tool_call>{"name":"datetime","arguments":{}}</tool_call>"""
        for (bad in listOf(
            wire.replace("\n</content>", "<think>reflecting</think>\n</content>"),
            "$wire<think></think></tool_call>",
            "$wire<think></think>$next",
        )) {
            assertMalformed4b(bad, a = assembler(tools = plainDocTools))
        }
    }

    @Test
    fun `failed plain doc write still reports the exact malformed capture`() {
        val raw = plainDoc().removeSuffix("\n</doc_write>")
        val samples = mutableListOf<DroppedCallSample>()
        val a = LocalToolCallAssembler(tools = plainDocTools, malformedSink = MalformedCallSink { samples.add(it) })
        assertMalformed4b("<tool_call>$raw", a = a)
        assertEquals(listOf(DroppedCallSample(raw, DroppedCallReason.UNTERMINATED_AT_STOP,
            DroppedCallFormat.OTHER, false, FinishReason.STOP, raw.length, false)), samples)
    }

    private fun assertMalformed4b(
        raw: String,
        reason: FinishReason = FinishReason.STOP,
        a: LocalToolCallAssembler = assembler(),
    ) {
        val events = collect(a, raw.chunked(1), reason)
        assertTrue(toolCalls(events).isEmpty(), raw)
        assertTrue(events.none { it is StreamChunk.ToolCallDelta }, raw)
        assertEquals(malformedNotice, bodyText(events), raw)
        assertEquals(1, a.droppedMalformed, raw)
        assertEquals(reason, events.filterIsInstance<StreamChunk.Finish>().single().reason, raw)
    }

    @Test
    fun `tagged calls require offered tool names and object arguments`() {
        val calls = listOf(
            """<tool_call>{"name":"unknown","arguments":{}}</tool_call>""",
            """<tool_call>{"name":"doc_write"}</tool_call>""",
            """<tool_call>{"name":"doc_write","arguments":null}</tool_call>""",
            """<tool_call>{"name":"doc_write","arguments":[]}</tool_call>""",
            """<tool_call>{"name":"doc_write","arguments":"[]"}</tool_call>""",
            "<tool_call><function=unknown></function></tool_call>",
        )
        for (raw in calls) {
            val events = collect(assembler(), raw.chunked(1))
            assertTrue(toolCalls(events).isEmpty(), raw)
            assertEquals(malformedNotice, bodyText(events))
        }
        val noTools = collect(assembler(tools = emptyList()), capturedDocWrite(2).single().chunked(1))
        assertTrue(toolCalls(noTools).isEmpty())
        assertEquals(malformedNotice, bodyText(noTools))
    }

    @Test
    fun `unterminated JSON string is dropped with one notice`() {
        val assembler = assembler()
        val raw = "\n<tool_call>{\"name\":\"doc_write\",\"arguments\":{\"content\":\"line one\nline two}</tool_call>"
        val events = collect(assembler, raw.chunked(1))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(1, assembler.droppedMalformed)
        assertEquals(malformedNotice, events.filterIsInstance<StreamChunk.TextDelta>().single().text)
    }

    @Test
    fun `JSON repair preserves escapes and closes nested containers at a tool marker`() {
        val content = "quote \" brace } bracket ] slash \\ literal \\n\n\r\tend"
        val encoded = JsonPrimitive(content).toString().replace("\\n\\r\\tend", "\n\r\tend")
        val raw = """<tool_call>{"name":"doc_write","arguments":{"paragraphs":[{"content":$encoded}""" +
            "\n</think> \n</tool_call>"
        val tool = toolCalls(collect(assembler(), raw.chunked(1))).single()
        val expected = """{"paragraphs":[{"content":${JsonPrimitive(content)}}]}"""
        assertEquals(expected, tool.argumentsJson)
    }

    @Test
    fun `bare JSON repair still requires a complete object for an offered tool`() {
        val docWrite = ToolSchema("doc_write", "write", "{}")
        val datetime = ToolSchema("datetime", "time", "{}")
        val raw = """{"name":"doc_write","arguments":{"content":"one${'\n'}two"}}"""
        val tool = toolCalls(collect(assembler(tools = listOf(docWrite)), "$raw\n</think>".chunked(1))).single()
        assertEquals("doc_write", tool.name)
        assertEquals("""{"content":"one\ntwo"}""", tool.argumentsJson)

        val unoffered = collect(assembler(tools = listOf(datetime)), raw.chunked(1))
        assertTrue(toolCalls(unoffered).isEmpty())
        assertEquals(raw, bodyText(unoffered))

        val incomplete = raw.dropLast(1)
        val events = collect(assembler(tools = listOf(docWrite)), incomplete.chunked(1))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(incomplete, bodyText(events))
    }

    @Test
    fun `raw-newline JSON example in plain text is not repaired`() {
        val tools = listOf(ToolSchema("doc_write", "write", "{}"))
        val raw = "Example: " + """{"name":"doc_write","arguments":{"content":"first${'\n'}second"}}"""
        val events = collect(assembler(tools = tools), raw.chunked(1))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(raw, bodyText(events))
    }

    @Test
    fun `partial capture after an implicit close is dropped silently at STOP`() {
        val assembler = assembler()
        assembler.start()
        assertTrue(toolCalls(assembler.onToken("<tool_call>{\"name\":\"datetime\",\"arguments\":{}}")).isEmpty())
        val events = assembler.onToken("<tool_call>{\"name\":")
        assertEquals("datetime", toolCalls(events).single().name)
        val finish = assembler.finish(FinishReason.STOP, 1, 1)
        assertTrue(toolCalls(finish).isEmpty())
        assertEquals("", bodyText(events + finish))
        assertEquals(0, assembler.droppedMalformed)
    }

    @Test
    fun `captured bare datetime object dispatches only when offered`() {
        val raw = "{\n  \"name\": \"datetime\",\n  \"arguments\": {\n    \"timezone\": \"Asia/Shanghai\"\n  }\n}"
        val datetime = ToolSchema("datetime", "time", "{}")
        val calculate = ToolSchema("calculate", "math", "{}")
        for (size in 1..raw.length) {
            val chunks = ("<think>\n\n</think>\n\n$raw").chunked(size)
            val recognized = collect(assembler(tools = listOf(datetime)), chunks)
            assertEquals("datetime", toolCalls(recognized).single().name)
            assertEquals("{\"timezone\":\"Asia/Shanghai\"}", toolCalls(recognized).single().argumentsJson)
            assertEquals("", bodyText(recognized))
            val unrecognized = collect(assembler(tools = listOf(calculate)), chunks)
            assertTrue(toolCalls(unrecognized).isEmpty())
            assertEquals(raw, bodyText(unrecognized).trim())
        }
    }

    @Test
    fun `bare parameters object must stand alone and finish normally`() {
        val tools = listOf(ToolSchema("datetime", "time", "{}"))
        val raw = """{"name":"datetime","parameters":{}}"""
        assertEquals("datetime", toolCalls(collect(assembler(tools = tools), raw.chunked(1))).single().name)
        for (text in listOf("$raw explanation", "$raw$raw", "```json\n$raw\n```", "Example: $raw")) {
            val events = collect(assembler(tools = tools), text.chunked(1))
            assertTrue(toolCalls(events).isEmpty())
            assertEquals(text, bodyText(events))
        }
        val assembler = assembler(tools = tools)
        assembler.start()
        assertTrue(assembler.onToken(raw).isEmpty())
        val cancelled = assembler.finish(FinishReason.CANCELLED, 10, 1)
        assertTrue(toolCalls(cancelled).isEmpty())
        assertEquals(raw, bodyText(cancelled))
    }

    @Test
    fun `captured datetime with no top-level name is safely discarded`() {
        // raw-tool-call-datetime-1.txt
        val raw = "<think>\n用户询问当前时间，我应该使用 datetime 工具来获取当前时间。\n</think>\n\n" +
            "<tool_call>{\"arguments\":{\"name\":\"datetime\"}}\n</tool_call>\n"
        val assembler = assembler("rt-1-bad")
        val events = collect(assembler, raw.chunked(1))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(malformedNotice, bodyText(events))
        assertEquals(1, assembler.droppedMalformed)
    }

    @Test
    fun `calculate with arguments is parsed`() {
        val a = assembler("rt-2")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        // raw-calculate.txt（think 内容略）
        events += a.onToken("<think>\n推理过程\n</think>\n\n")
        events += a.onToken("<tool_call>{\"name\":\"calculate\",\"arguments\":{\"expression\":\"123 * 456\"}}</tool_call>")
        events += a.finish(FinishReason.STOP, 400, 60)
        val tool = events.filterIsInstance<StreamChunk.BlockEnd>().map { it.block }
            .filterIsInstance<ContentBlock.ToolCall>().single()
        assertEquals("calculate", tool.name)
        assertEquals("{\"expression\":\"123 * 456\"}", tool.argumentsJson)
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertFalse(text.contains("<tool_call>"), "工具调用标记不得泄漏到正文")
    }

    @Test
    fun `hermes newline-wrapped tool call is parsed`() {
        val a = assembler("rt-3")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken("<tool_call>\n{\"name\":\"datetime\",\"arguments\":{}}\n</tool_call>")
        events += a.finish(FinishReason.STOP, 10, 5)
        val tool = events.filterIsInstance<StreamChunk.BlockEnd>().map { it.block }
            .filterIsInstance<ContentBlock.ToolCall>().single()
        assertEquals("datetime", tool.name)
        assertEquals("{}", tool.argumentsJson)
    }

    @Test
    fun `real s2 bug malformed video call does not leak as body`() {
        // s2-bug-repro.txt：f16 构建对「写俳句」误调 video_script_write，JSON 含孤立字符串 ,"" 非法。
        // 旧逻辑把整段 <tool_call> 作为正文显示（S2 缺陷）；现在不得泄漏。
        val a = assembler("rt-4")
        val events = mutableListOf<StreamChunk>()
        events += a.start()
        events += a.onToken(
            "<tool_call>{\"name\":\"video_script_write\",\"arguments\":{\"project\":\"auto\"," +
                "\"sentences\":[{\"text\":\"秋雨打窗叶落零\",\"\"},{\"text\":\"凉风过处云千缕\",\"\"}," +
                "{\"text\":\"寒蝉唱晚月微明\"}]}} </tool_call>"
        )
        events += a.finish(FinishReason.STOP, 5819, 58)
        val text = events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertFalse(text.contains("<tool_call>"), "S2 缺陷：畸形工具调用不得作为正文显示")
        assertFalse(text.contains("video_script_write"))
        assertEquals(1, a.droppedMalformed)
        assertTrue(events.filterIsInstance<StreamChunk.BlockEnd>().none { it.block is ContentBlock.ToolCall })
    }

    private fun toolCalls(events: List<StreamChunk>) = events.filterIsInstance<StreamChunk.BlockEnd>()
        .map { it.block }.filterIsInstance<ContentBlock.ToolCall>()

    private fun bodyText(events: List<StreamChunk>) =
        events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }

    @Test
    fun `qwen xml form with parameters is parsed`() {
        val xml = "<tool_call>\n<function=calculate>\n<parameter=expression>\n123 * 456\n</parameter>\n</function>\n</tool_call>"
        val events = collect(assembler("x-1"), xml.chunked(3))
        val tool = toolCalls(events).single()
        assertEquals("calculate", tool.name)
        assertEquals("{\"expression\":\"123 * 456\"}", tool.argumentsJson)
        assertFalse(bodyText(events).contains("<"), "XML 标记不得作为正文显示")
        assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason)
    }

    @Test
    fun `qwen xml form without parameters gives empty object`() {
        val events = collect(assembler("x-2"), listOf("<tool_call>\n<function=datetime>\n</function>\n</tool_call>"))
        val tool = toolCalls(events).single()
        assertEquals("datetime", tool.name)
        assertEquals("{}", tool.argumentsJson)
    }

    @Test
    fun `qwen xml multiline string and typed values`() {
        val xml = "<tool_call><function=doc_write><parameter=path>\nnotes/a.md\n</parameter>" +
            "<parameter=content>\nline1\nline2\n</parameter><parameter=overwrite>\ntrue\n</parameter>" +
            "<parameter=n>\n3\n</parameter></function></tool_call>"
        val tool = toolCalls(collect(assembler("x-3"), xml.chunked(5))).single()
        assertEquals("doc_write", tool.name)
        assertEquals("{\"path\":\"notes/a.md\",\"content\":\"line1\\nline2\",\"overwrite\":true,\"n\":3}", tool.argumentsJson)
    }

    @Test
    fun `truncated qwen xml call is dropped not shown`() {
        val a = assembler("x-4")
        val events = collect(a, listOf("好的。", "<tool_call>\n<function=calculate>\n<parameter=expression>\n1+"))
        assertEquals("好的。", bodyText(events))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(1, a.droppedMalformed)
    }

    @Test
    fun `malformed qwen xml inside closed tool_call is dropped`() {
        val a = assembler("x-5")
        val events = collect(a, listOf("<tool_call><function=calculate><parameter=expression>1+1</function></tool_call>"))
        assertTrue(toolCalls(events).isEmpty())
        assertEquals(1, a.droppedMalformed)
    }

    @Test
    fun `object tool name is dropped without aborting later calls`() {
        val a = assembler("x-6")
        val raw = "<tool_call>{\"name\":{}}</tool_call>" +
            "<tool_call>{\"name\":\"datetime\",\"arguments\":{}}</tool_call>"
        val events = collect(a, raw.chunked(3))
        assertEquals("datetime", toolCalls(events).single().name)
        assertEquals("", bodyText(events))
        assertEquals(1, a.droppedMalformed)
    }

    @Test
    fun `qwen xml preserves a document string that looks like a JSON object`() {
        val schema = ToolSchema("doc_write", "write", """{"properties":{"content":{"type":"string"}}}""")
        val content = """{"hello": "world"}"""
        val raw = "<tool_call><function=doc_write><parameter=content>\n$content\n</parameter></function></tool_call>"
        val tool = toolCalls(collect(assembler(tools = listOf(schema)), raw.chunked(3))).single()
        assertEquals(JsonPrimitive(content), Json.parseToJsonElement(tool.argumentsJson).jsonObject["content"])
    }

    @Test
    fun `implicit close requires a closing function tag for XML`() {
        val openFunction = "<tool_call><function=datetime>"
        val completeFunction = "$openFunction</function>"
        val nextCall = "<tool_call>{\"name\":\"calculate\",\"arguments\":{}}</tool_call>"
        for ((suffix, expected) in listOf("" to listOf("datetime"), nextCall to listOf("datetime", "calculate"))) {
            val complete = collect(assembler(), (completeFunction + suffix).chunked(1))
            assertEquals(expected, toolCalls(complete).map { it.name })
            val incomplete = collect(assembler(), (openFunction + suffix).chunked(1))
            assertTrue(toolCalls(incomplete).isEmpty())
            assertEquals(malformedNotice, bodyText(incomplete))
        }
    }

    @Test
    fun `escaped JSON doc write preserves balanced and unmatched literal think tags`() {
        val title = "Draft \"notes\""
        for (markup in listOf("<think>literal text</think>", "<think>literal text")) {
            val content = "# Notes\n\n> \"quoted\" $markup\n\nPath: `notes\\draft.md`\n"
            val args = """{"title":${JsonPrimitive(title)},"content":${JsonPrimitive(content)}}"""
            val escapedArgs = args.replace("<", "\\u003c").replace(">", "\\u003e")
            val wire = "<tool_call>\n" + """{"name":"doc_write","arguments":$escapedArgs}""" + "\n</tool_call>"
            // One-character chunks split every tag and every JSON escape, including each Unicode escape.
            for (size in 1..wire.length) {
                val a = assembler(tools = listOf(docWrite))
                val events = collect(a, wire.chunked(size))
                val label = "chunk size $size"
                val tool = toolCalls(events).single()
                assertEquals("doc_write", tool.name, label)
                assertEquals(args, tool.argumentsJson, label)
                assertEquals(args, events.filterIsInstance<StreamChunk.ToolCallDelta>().single().argsDelta, label)
                assertEquals("", bodyText(events), label)
                assertEquals("", reasoningText(events), label)
                assertEquals(0, a.droppedMalformed, label)
                assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason, label)
            }
        }
    }

    @Test
    fun `raw think opener interrupts JSON and Qwen XML captures instead of completing a write`() {
        val json = """<tool_call>{"name":"doc_write","arguments":{"title":"Draft","content":"Partial """
        val xml = "<tool_call><function=doc_write><parameter=title>Draft</parameter><parameter=content>Partial"
        for ((prefix, tail) in listOf(json to "\"}}</tool_call>", xml to "</parameter></function></tool_call>")) {
            // Even an empty thought is a stream boundary. A visible tail cannot rejoin the capture.
            for (thought in listOf("reflecting", "")) {
                for (suffix in listOf("</think>$tail", "</think>", "")) {
                    val wire = "$prefix<think>$thought$suffix"
                    for (size in 1..wire.length) {
                        val a = assembler(tools = listOf(docWrite))
                        val events = collect(a, wire.chunked(size))
                        val label = "chunk size $size, thought '$thought', tail '$suffix'"
                        assertTrue(toolCalls(events).isEmpty(), label)
                        assertTrue(events.none { it is StreamChunk.ToolCallDelta }, label)
                        assertEquals(malformedNotice, bodyText(events), label)
                        assertEquals(thought, reasoningText(events), label)
                        assertEquals(1, a.droppedMalformed, label)
                        assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason, label)
                    }
                }
            }
        }
    }

    @Test
    fun `visible newline handling across reasoning keeps token batching semantics`() {
        val call = "<tool_call>$canonical4b</tool_call>"
        val thought = "<think>reflecting</think>"
        for ((chunks, visible) in listOf(
            listOf("$call\n${thought}Done") to "\nDone",
            listOf(call, "\n${thought}Done") to "\nDone",
            listOf(call, "<thi", "nk>reflecting</thi", "nk>\nDone") to "\nDone",
            listOf(call, "\n<thi", "nk>reflecting</thi", "nk>Done") to "Done",
        )) {
            val events = collect(assembler(), chunks)
            assertEquals("doc_write", toolCalls(events).single().name)
            assertEquals(visible, bodyText(events))
            assertEquals("reflecting", reasoningText(events))
        }
    }

    @Test
    fun `many thought pairs in one token do not rejoin an interrupted capture`() {
        val prefix = """<tool_call>{"name":"doc_write","arguments":{"title":"Draft","content":"Partial"""
        val thought = "<think>reflecting</think>"
        val events = collect(assembler(), listOf(prefix + thought.repeat(4096) + "\"}}</tool_call>"))
        assertTrue(toolCalls(events).isEmpty())
        assertTrue(events.none { it is StreamChunk.ToolCallDelta })
        assertEquals(malformedNotice, bodyText(events))
        assertEquals("reflecting".repeat(4096), reasoningText(events))
    }

    @Test
    fun `ordinary parsing resumes after an explicit close of an interrupted JSON or XML call`() {
        val json = """<tool_call>{"name":"datetime","arguments":{}}"""
        val xml = "<tool_call><function=datetime></function>"
        val next = """<tool_call>{"name":"calculate","arguments":{"expression":"1+1"}}</tool_call>"""
        val tools = offeredTools - docWrite
        for (first in listOf(json, xml)) {
            val wire = "$first<think>reflecting</think>\n</tool_call>\n$next"
            for (size in 1..wire.length) {
                val a = assembler(tools = tools)
                val events = collect(a, wire.chunked(size))
                val label = "chunk size $size, prefix $first"
                assertEquals(listOf("calculate"), toolCalls(events).map { it.name }, label)
                assertEquals("""{"expression":"1+1"}""", toolCalls(events).single().argumentsJson, label)
                assertEquals("calculate", events.filterIsInstance<StreamChunk.ToolCallDelta>().single().name, label)
                assertEquals("reflecting", reasoningText(events), label)
                assertEquals("", bodyText(events), label)
                assertEquals(1, a.droppedMalformed, label)
                assertEquals(FinishReason.TOOL_CALLS, events.filterIsInstance<StreamChunk.Finish>().single().reason, label)
            }
        }
    }

    @Test
    fun `an apparent opener does not recover an unclosed interrupted capture`() {
        val prior = """<tool_call>{"name":"datetime","arguments":{}}"""
        val candidate = """<tool_call>{"name":"calculate","arguments":{}}</tool_call>"""
        val fractured = candidate.replace("<tool_call>", "<tool_<think>paused</think>call>")
        val jsonScalar = """<tool_call>{"name":"datetime","arguments":{"note":"unfinished"""
        val xmlParam = "<tool_call><function=datetime><parameter=note>unfinished"
        val malformed = "<tool_call>{unfinished}"
        val cases = listOf(
            "$prior<think>reflecting</think>$candidate",
            "$prior<think>reflecting $candidate</think>",
            "$prior<think>reflecting</think>$fractured",
            "$jsonScalar<think>reflecting</think>$candidate",
            "$xmlParam<think>reflecting</think>$candidate",
            "$malformed<think>reflecting</think>$candidate",
        )
        for (wire in cases) {
            for (size in 1..wire.length) {
                val a = assembler(tools = offeredTools - docWrite)
                val events = collect(a, wire.chunked(size))
                val label = "chunk size $size, wire $wire"
                assertTrue(toolCalls(events).isEmpty(), label)
                assertTrue(events.none { it is StreamChunk.ToolCallDelta }, label)
                assertEquals(malformedNotice, bodyText(events), label)
                assertEquals(1, a.droppedMalformed, label)
                assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason, label)
            }
        }
    }

    private fun reasoningText(events: List<StreamChunk>) =
        events.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text }

    @Test
    fun `offered calls in actual thinking are never dispatched even when thought tags split`() {
        val thought = "Drafting <tool_call>$canonical4b</tool_call>"
        for (closer in listOf("</think>", "")) {
            val wire = "<think>$thought$closer"
            for (size in 1..wire.length) {
                val a = assembler(tools = listOf(docWrite))
                val events = collect(a, wire.chunked(size))
                val label = "chunk size $size, closer '$closer'"
                assertTrue(toolCalls(events).isEmpty(), label)
                assertTrue(events.none { it is StreamChunk.ToolCallDelta }, label)
                assertEquals(thought, events.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text }, label)
                assertEquals("", bodyText(events), label)
                assertEquals(0, a.droppedMalformed, label)
                assertEquals(FinishReason.STOP, events.filterIsInstance<StreamChunk.Finish>().single().reason, label)
            }
        }
    }

    @Test
    fun `literal tool tags inside either argument format are not stream delimiters`() {
        val content = "Example: \"<tool_call>\" and \"</tool_call>\""
        val xml = "<function=doc_write><parameter=content>$content</parameter></function>"
        val json = """{"name":"doc_write","arguments":{"content":${JsonPrimitive(content)}}}"""
        for (body in listOf(xml, json)) {
            val events = collect(assembler(), "<tool_call>$body</tool_call>".chunked(2))
            val tool = toolCalls(events).single()
            assertEquals(JsonPrimitive(content), Json.parseToJsonElement(tool.argumentsJson).jsonObject["content"])
            assertEquals("", bodyText(events))
        }
    }
}
