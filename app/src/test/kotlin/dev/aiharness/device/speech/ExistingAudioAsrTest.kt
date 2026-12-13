package dev.aiharness.device.speech

import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.PreToolDecision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ExistingAudioAsrTest {
    private val path = """{"path":"sample.wav"}"""

    @Test fun systemSuccessAtSixtySecondsUsesOnlyExistingAudio() = runTest {
        val pcm = ShortArray(60 * 16_000)
        val tool = ExistingAudioAsr({ pcm }, { error("short") }, { assertSame(pcm, it); text("系统") },
            { error("Qwen should not run") }, { error("SenseVoice should not run") }, { error("fallback") }).definition
        val out = Json.parseToJsonElement(tool.executor.execute(path).content).jsonObject
        assertEquals("SYSTEM_ON_DEVICE", out["route"]!!.jsonPrimitive.content)
        assertEquals("系统", out["text"]!!.jsonPrimitive.content)
    }

    @Test fun fallbackUsesSameSnapshotAndReportsBothFailures() = runTest {
        val pcm = shortArrayOf(4, 5)
        val tool = ExistingAudioAsr({ pcm }, { false }, {
            assertSame(pcm, it); ExistingAudioAsr.Recognition.Failed("system_unavailable")
        }, {
            assertSame(pcm, it); assertArrayEquals(shortArrayOf(4, 5), it)
            ExistingAudioAsr.Recognition.Failed("assets_not_ready")
        }, { error("SenseVoice should not run") }, { false }).definition
        val res = tool.executor.execute(path)
        val out = Json.parseToJsonElement(res.content).jsonObject
        assertTrue(res.isError)
        assertEquals("LOCAL_QWEN", out["route"]!!.jsonPrimitive.content)
        assertEquals("system_unavailable", out["system_failure"]!!.jsonPrimitive.content)
        assertEquals("assets_not_ready", out["failure_reason"]!!.jsonPrimitive.content)
        assertArrayEquals(shortArrayOf(0, 0), pcm)
    }

    @Test fun fallbackSuccessReportsQwenAndRecordingSource() = runTest {
        val pcm = shortArrayOf(42)
        val tool = ExistingAudioAsr({ pcm }, { error("short") }, {
            ExistingAudioAsr.Recognition.Failed("system_unavailable")
        }, { assertSame(pcm, it); text("端侧") }, { error("SenseVoice") }, { error("fallback") }).definition
        val res = tool.executor.execute(path)
        val out = Json.parseToJsonElement(res.content).jsonObject
        assertFalse(res.isError)
        assertEquals("LOCAL_QWEN", out["route"]!!.jsonPrimitive.content)
        assertEquals("system_unavailable", out["system_failure"]!!.jsonPrimitive.content)
        assertEquals("端侧", out["text"]!!.jsonPrimitive.content)
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), res.localSources)
    }

    @Test fun sixtySecondsPlusOneSampleSkipsSystemAndHonorsPreference() = runTest {
        for (fast in listOf(false, true)) {
            val tool = ExistingAudioAsr({ ShortArray(60 * 16_000 + 1) }, { fast }, { error("system") },
                { check(!fast); text("Qwen") }, { check(fast); text("SenseVoice") }, { error("fallback") }).definition
            val out = Json.parseToJsonElement(tool.executor.execute(path).content).jsonObject
            assertEquals(if (fast) "LOCAL_SENSEVOICE" else "LOCAL_QWEN", out["route"]!!.jsonPrimitive.content)
            assertFalse(out.containsKey("system_failure"))
        }
    }

    @Test fun unauthorizedAndUndeclaredArgumentsNeverReachRecognition() = runTest {
        var loadCount = 0
        val tool = ExistingAudioAsr({ loadCount++; throw SecurityException() }, { false }, { error("system") },
            { error("qwen") }, { error("fast") }, { error("fallback") }).definition
        assertTrue(tool.executor.execute(path).content.contains("audio_not_authorized"))
        assertTrue(tool.executor.execute("""{"path":"sample.wav","stream":true}""").isError)
        assertEquals(1, loadCount)
        assertEquals("asr_transcribe", tool.name)
        assertTrue(tool.schema.description.isNotBlank())
        assertFalse(tool.schema.parametersJson.contains("stream"))
        assertEquals(1, tool.approvalLevel!!.invoke(path))
        assertTrue(ApprovalGate(mode = { ApprovalMode.FULL }).decide(tool, path) is PreToolDecision.Deny)
    }

    @Test fun qwenUnavailableUsesInstalledSenseVoiceOnTheSamePcm() = runTest {
        for ((size, reason) in listOf(1 to "assets_not_ready", 60 * 16_000 + 1 to "decode_failed")) {
            val pcm = ShortArray(size).apply { this[0] = 42 }
            val tool = ExistingAudioAsr(
                { pcm }, { false }, { failure("system_file_only_not_guaranteed") },
                { assertSame(pcm, it); failure(reason) },
                { assertSame(pcm, it); assertEquals(42.toShort(), it[0]); text("SenseVoice") },
                { withVad -> assertEquals(size > 30 * 16_000, withVad); true },
            ).definition
            val res = tool.executor.execute(path)
            val out = Json.parseToJsonElement(res.content).jsonObject
            assertFalse(res.isError)
            assertEquals("LOCAL_SENSEVOICE", out.getValue("route").jsonPrimitive.content)
            assertEquals(reason, out.getValue("qwen_failure").jsonPrimitive.content)
            assertEquals("SenseVoice", out.getValue("text").jsonPrimitive.content)
            assertEquals(0.toShort(), pcm[0])
        }
    }

    @Test fun systemPermissionDenialAndQwenBusyOrSilenceDoNotTriggerFallback() = runTest {
        val denied = ExistingAudioAsr(
            { shortArrayOf(1) }, { false }, { throw SecurityException() },
            { error("Qwen") }, { error("SenseVoice") }, { error("fallback") },
        ).definition
        assertTrue(denied.executor.execute(path).content.contains("audio_not_authorized"))

        for (reason in listOf("local_inference_busy", "empty_result", "audio_not_authorized")) {
            val tool = ExistingAudioAsr(
                { shortArrayOf(1) }, { false }, { failure("system_unavailable") },
                { failure(reason) }, { error("SenseVoice") }, { error("fallback") },
            ).definition
            assertTrue(tool.executor.execute(path).content.contains(reason))
        }
    }

    @Test fun cancellationClearsAudioWithoutStartingSenseVoice() = runTest {
        val pcm = shortArrayOf(42)
        val tool = ExistingAudioAsr(
            { pcm }, { false }, { failure("system_unavailable") },
            { throw CancellationException() }, { error("SenseVoice") }, { error("fallback") },
        ).definition
        kotlin.test.assertFailsWith<CancellationException> { tool.executor.execute(path) }
        assertArrayEquals(shortArrayOf(0), pcm)
    }

    private fun text(value: String) = ExistingAudioAsr.Recognition.Text(value)
    private fun failure(reason: String) = ExistingAudioAsr.Recognition.Failed(reason)
}
