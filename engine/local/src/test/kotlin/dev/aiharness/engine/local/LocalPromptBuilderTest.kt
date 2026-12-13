package dev.aiharness.engine.local

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.ToolSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ChatML 提示词构造。
 *
 * 口径：MiniCPM-V 家族用 ChatML；4.7 根目录 GGUF 的嵌入模板硬禁思考，
 * 所以 v0 直接拼 plain ChatML，不走 jinja。thinking 变体的前缀由参数显式给。
 * 文本提示词忽略消息里的历史图片路径。
 */
class LocalPromptBuilderTest {

    @Test
    fun singleUserTurn() {
        val out = LocalPromptBuilder.build(listOf(ChatMessage(Role.USER, "你好")))
        assertEquals("<|im_start|>user\n你好<|im_end|>\n<|im_start|>assistant\n", out)
    }

    @Test
    fun gemmaFoldsSystemInstructionsIntoFirstUserTurn() {
        val history = listOf(
            ChatMessage(Role.SYSTEM, "Keep answers short."),
            ChatMessage(Role.USER, "  你好  "),
            ChatMessage(Role.ASSISTANT, "你好！"),
            ChatMessage(Role.USER, "Continue."),
        )
        assertEquals(
            "<start_of_turn>user\nKeep answers short.\n\n你好<end_of_turn>\n" +
                "<start_of_turn>model\n你好！<end_of_turn>\n" +
                "<start_of_turn>user\nContinue.<end_of_turn>\n<start_of_turn>model\n",
            LocalPromptBuilder.buildGemma3n(history),
        )
    }

    @Test
    fun gemmaKeepsReadableHistoryWithoutToolProtocol() {
        val history = listOf(
            ChatMessage(Role.USER, "Get the time"),
            ChatMessage(Role.ASSISTANT, "I checked the clock.", toolCalls = listOf(ToolCallRef("call-1", "datetime", "{}"))),
            ChatMessage(Role.TOOL, "13:07", toolCallId = "call-1"),
            ChatMessage(Role.ASSISTANT, "It is 13:07."),
            ChatMessage(Role.USER, "Thanks"),
        )
        assertEquals(
            "<start_of_turn>user\nGet the time<end_of_turn>\n" +
                "<start_of_turn>model\nI checked the clock.\n\nIt is 13:07.<end_of_turn>\n" +
                "<start_of_turn>user\nThanks<end_of_turn>\n<start_of_turn>model\n",
            LocalPromptBuilder.buildGemma3n(history),
        )
    }

    @Test
    fun systemUserAssistantHistory() {
        val msgs = listOf(
            ChatMessage(Role.SYSTEM, "你是助手"),
            ChatMessage(Role.USER, "1+1"),
            ChatMessage(Role.ASSISTANT, "2"),
            ChatMessage(Role.USER, "再加1"),
        )
        assertEquals(
            "<|im_start|>system\n你是助手<|im_end|>\n" +
                "<|im_start|>user\n1+1<|im_end|>\n" +
                "<|im_start|>assistant\n2<|im_end|>\n" +
                "<|im_start|>user\n再加1<|im_end|>\n" +
                "<|im_start|>assistant\n",
            LocalPromptBuilder.build(msgs),
        )
    }

    @Test
    fun singleToolResultIsWrappedAndTrimmed() {
        val msgs = listOf(
            ChatMessage(Role.USER, "天气"),
            ChatMessage(Role.TOOL, "  {\"t\":20}\n", toolCallId = "call_1"),
        )
        assertEquals(
            "<|im_start|>user\n天气<|im_end|>\n" +
                "<|im_start|>user\n<tool_response>\n{\"t\":20}\n</tool_response><|im_end|>\n" +
                "<|im_start|>assistant\n",
            LocalPromptBuilder.build(msgs),
        )
    }

    @Test
    fun consecutiveToolResultsShareOneUserTurn() {
        val msgs = listOf(
            ChatMessage(Role.USER, "Get the time and weather"),
            ChatMessage(Role.TOOL, "13:07", toolCallId = "c1"),
            ChatMessage(Role.TOOL, "20 C", toolCallId = "c2"),
            ChatMessage(Role.USER, "Thanks"),
        )
        assertEquals(
            "<|im_start|>user\nGet the time and weather<|im_end|>\n" +
                "<|im_start|>user\n<tool_response>\n13:07\n</tool_response>\n" +
                "<tool_response>\n20 C\n</tool_response><|im_end|>\n" +
                "<|im_start|>user\nThanks<|im_end|>\n",
            LocalPromptBuilder.build(msgs, addGenerationPrompt = false),
        )
    }

    @Test
    fun systemOnlyRenderIsTheCachePrefixOfToolHistory() {
        val system = ChatMessage(Role.SYSTEM, " You are an assistant. \n")
        val tools = listOf(ToolSchema("datetime", "Get the time", """{"type":"object"}"""))
        val msgs = listOf(
            system,
            ChatMessage(Role.USER, "What time is it?"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef("c1", "datetime", "{}"))),
            ChatMessage(Role.TOOL, "13:07", toolCallId = "c1"),
        )
        val prefix = LocalPromptBuilder.build(listOf(system), addGenerationPrompt = false, tools = tools)
        val full = LocalPromptBuilder.build(msgs, thinkingSuffix = LocalPromptBuilder.ASSISTANT_NO_THINKING, tools = tools)
        assertEquals("<|im_start|>system\n${system.content}\n\n${LocalPromptBuilder.toolGuide(tools)}<|im_end|>\n", prefix)
        assertTrue(full.startsWith(prefix + "<|im_start|>user\n"))
    }

    @Test
    fun noGenerationPrompt() {
        val out = LocalPromptBuilder.build(listOf(ChatMessage(Role.USER, "x")), addGenerationPrompt = false)
        assertEquals("<|im_start|>user\nx<|im_end|>\n", out)
        assertFalse(out.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun emptyMessages() {
        assertEquals("<|im_start|>assistant\n", LocalPromptBuilder.build(emptyList()))
        assertEquals("", LocalPromptBuilder.build(emptyList(), addGenerationPrompt = false))
    }

    @Test
    fun thinkingPrefixes() {
        assertEquals("<|im_start|>assistant\n", LocalPromptBuilder.ASSISTANT_PLAIN)
        assertEquals(
            "<|im_start|>assistant\n<think>\n\n</think>\n\n",
            LocalPromptBuilder.ASSISTANT_NO_THINKING,
        )
        assertEquals("<|im_start|>assistant\n<think>\n", LocalPromptBuilder.ASSISTANT_THINKING)
    }

    @Test
    fun thinkingLevelMapsToSuffix() {
        assertEquals(
            LocalPromptBuilder.ASSISTANT_NO_THINKING,
            LocalPromptBuilder.thinkingSuffix(ThinkingLevel.OFF),
        )
        assertEquals(null, LocalPromptBuilder.thinkingSuffix(ThinkingLevel.LOW))
        assertEquals(null, LocalPromptBuilder.thinkingSuffix(ThinkingLevel.MEDIUM))
        assertEquals(null, LocalPromptBuilder.thinkingSuffix(ThinkingLevel.MAX))
    }

    @Test
    fun thinkingSuffixReplacesDefaultPrefix() {
        val msgs = listOf(ChatMessage(Role.USER, "想一想"))
        val head = "<|im_start|>user\n想一想<|im_end|>\n"
        assertEquals(
            head + LocalPromptBuilder.ASSISTANT_THINKING,
            LocalPromptBuilder.build(msgs, thinkingSuffix = LocalPromptBuilder.ASSISTANT_THINKING),
        )
        assertEquals(
            head + LocalPromptBuilder.ASSISTANT_NO_THINKING,
            LocalPromptBuilder.build(msgs, thinkingSuffix = LocalPromptBuilder.ASSISTANT_NO_THINKING),
        )
        // 显式空串也是「替代」，不是「回退默认」
        assertEquals(head, LocalPromptBuilder.build(msgs, thinkingSuffix = ""))
    }

    @Test
    fun imagePathsNeverLeakIntoPrompt() {
        val msgs = listOf(ChatMessage(Role.USER, "看图", imagePaths = listOf("/sdcard/a.jpg")))
        val out = LocalPromptBuilder.build(msgs)
        assertFalse(out.contains("/sdcard/a.jpg"))
        assertFalse(out.contains("<image>"))
        assertFalse(out.contains("<|vision"))
        assertEquals("<|im_start|>user\n看图<|im_end|>\n<|im_start|>assistant\n", out)
    }

    @Test
    fun gemmaVisionKeepsFoldedSystemAndIncludesAnImageOnlyUserTurn() {
        val history = listOf(
            ChatMessage(Role.SYSTEM, "Look carefully."),
            ChatMessage(Role.USER, "", imagePaths = listOf("/tmp/ignored.jpg")),
        )
        assertEquals(
            "<start_of_turn>user\nLook carefully.\n\n<__media__><end_of_turn>\n<start_of_turn>model\n",
            LocalPromptBuilder.buildVision(history, 1, true, LocalPromptBuilder.ASSISTANT_PLAIN, emptyList()),
        )
    }

    @Test
    fun multilineAndUnicodeContentIsVerbatim() {
        val content = "第一行\n第二行\n emoji 🌍 与 <|im_start|> 字面量"
        val out = LocalPromptBuilder.build(listOf(ChatMessage(Role.USER, content)), addGenerationPrompt = false)
        assertEquals("<|im_start|>user\n$content<|im_end|>\n", out)
    }

    @Test
    fun toolGuideMentionsEverySkillAndProtocol() {
        val tools = listOf(
            ToolSchema("deepseek_search", "搜索网页", """{"type":"object"}"""),
            ToolSchema("deepseek_balance", "查询余额", """{"type":"object"}"""),
        )
        val guide = LocalPromptBuilder.toolGuide(tools)
        assertTrue(guide.contains("deepseek_search"))
        assertTrue(guide.contains("deepseek_balance"))
        assertTrue(guide.contains("<tool_call>"))
        assertTrue(guide.contains("several tool calls"))
        assertTrue(guide.contains("Do not write tool results yourself"))
    }

    @Test
    fun toolGuideRequiresDirectDocWriteFieldsOnlyWhenOffered() {
        val docWrite = ToolSchema("doc_write", "write", "{}")
        val datetime = ToolSchema("datetime", "time", "{}")
        val rule = "For doc_write, put title and content as separate string fields directly in arguments."
        assertTrue(LocalPromptBuilder.toolGuide(listOf(docWrite)).contains(rule))
        assertFalse(LocalPromptBuilder.toolGuide(listOf(datetime)).contains(rule))
    }

    @Test
    fun toolGuideMergesIntoExistingSystemMessage() {
        val tools = listOf(ToolSchema("deepseek_balance", "查询余额", """{"type":"object"}"""))
        val out = LocalPromptBuilder.build(
            listOf(ChatMessage(Role.SYSTEM, "你是助手"), ChatMessage(Role.USER, "余额")),
            tools = tools,
        )
        assertEquals(1, out.split("<|im_start|>system").size - 1)
        assertTrue(out.contains("你是助手"))
        assertTrue(out.contains("deepseek_balance"))
        assertTrue(out.contains("<|im_start|>assistant\n"))
    }

    @Test
    fun toolsAddSystemWhenHistoryHasNone() {
        val tools = listOf(ToolSchema("deepseek_search", "搜索", """{"type":"object"}"""))
        val out = LocalPromptBuilder.build(listOf(ChatMessage(Role.USER, "hi")), tools = tools)
        assertTrue(out.startsWith("<|im_start|>system\nYou may use the following tools."))
        assertTrue(out.contains("deepseek_search"))
        assertTrue(out.contains("<|im_start|>user\nhi<|im_end|>"))
    }

    @Test
    fun noToolsLeavesPromptByteIdentical() {
        val msgs = listOf(ChatMessage(Role.USER, "你好"))
        assertEquals(
            LocalPromptBuilder.build(msgs),
            LocalPromptBuilder.build(msgs, tools = emptyList()),
        )
    }

    @Test
    fun assistantToolCallRoundTripUsesQwenHistory() {
        val msgs = listOf(
            ChatMessage(Role.USER, "What time is it?"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef("c1", "datetime", "{}"))),
            ChatMessage(Role.TOOL, "2026-11-21T13:07:26+08:00 (Asia/Shanghai)", toolCallId = "c1"),
        )
        assertEquals(
            "<|im_start|>user\nWhat time is it?<|im_end|>\n" +
                "<|im_start|>assistant\n<think>\n\n</think>\n\n" +
                "<tool_call>\n<function=datetime>\n</function>\n</tool_call><|im_end|>\n" +
                "<|im_start|>user\n<tool_response>\n2026-11-21T13:07:26+08:00 (Asia/Shanghai)\n" +
                "</tool_response><|im_end|>\n<|im_start|>assistant\n",
            LocalPromptBuilder.build(msgs),
        )
    }

    @Test
    fun assistantHistoryFormatsParametersAndSeparatesMultipleCalls() {
        val msgs = listOf(
            ChatMessage(Role.USER, "Look it up and check the time"),
            ChatMessage(
                Role.ASSISTANT,
                "  I'll check.  ",
                reasoning = " Call both tools. ",
                toolCalls = listOf(
                    ToolCallRef("c1", "lookup", """{"query":"上海\n天气","live":true,"limit":2,"filters":{"days":[1,2]},"cursor":null}"""),
                    ToolCallRef("c2", "datetime", "{}"),
                ),
            ),
        )
        val user = "<|im_start|>user\nLook it up and check the time<|im_end|>\n"
        val calls = "I'll check.\n\n<tool_call>\n<function=lookup>\n" +
            "<parameter=query>\n上海\n天气\n</parameter>\n<parameter=live>\nTrue\n</parameter>\n" +
            "<parameter=limit>\n2\n</parameter>\n<parameter=filters>\n{\"days\": [1, 2]}\n</parameter>\n" +
            "<parameter=cursor>\nNone\n</parameter>\n</function>\n</tool_call>\n" +
            "<tool_call>\n<function=datetime>\n</function>\n</tool_call><|im_end|>\n"
        assertEquals(
            user + "<|im_start|>assistant\n<think>\nCall both tools.\n</think>\n\n" + calls,
            LocalPromptBuilder.build(msgs, addGenerationPrompt = false),
        )
        assertEquals(
            user + "<|im_start|>assistant\n" + calls + "<|im_start|>user\nThanks<|im_end|>\n",
            LocalPromptBuilder.build(msgs + ChatMessage(Role.USER, "Thanks"), addGenerationPrompt = false),
        )
    }

    @Test
    fun everyTurnIsClosedExactlyOnce() {
        val msgs = listOf(
            ChatMessage(Role.SYSTEM, "s"),
            ChatMessage(Role.USER, "u"),
            ChatMessage(Role.ASSISTANT, "a"),
        )
        val out = LocalPromptBuilder.build(msgs, addGenerationPrompt = false)
        assertEquals(3, out.split("<|im_start|>").size - 1)
        assertEquals(3, out.split("<|im_end|>").size - 1)
        assertTrue(out.endsWith("<|im_end|>\n"))
    }
}