package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RealtimeDictationRecipientTest {
    @Test
    fun `builds the exact Beijing workspace realtime endpoint`() {
        val target = target("sample-ws-7")
        assertEquals(
            "wss://sample-ws-7.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
            target.endpoint.toASCIIString(),
        )
        assertEquals("sample-ws-7.cn-beijing.maas.aliyuncs.com", target.endpoint.host)
        assertEquals(-1, target.endpoint.port)
        assertNull(target.endpoint.rawUserInfo)
        assertNull(target.endpoint.rawFragment)
    }

    @Test
    fun `displays the same target origin model and realtime route`() {
        val target = target("sample-ws-7")
        assertEquals("wss://sample-ws-7.cn-beijing.maas.aliyuncs.com", target.origin)
        assertEquals("qwen3-asr-flash-realtime", target.model)
        assertEquals(RealtimeDictationRecipient.Route.REALTIME, target.route)
    }

    @Test
    fun `compares exact workspace targets by value`() {
        val first = target("sample-1")
        val same = target("sample-1")
        val different = target("sample-2")
        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertNotEquals(first, different)
        assertNotEquals(first.origin, different.origin)
    }

    @Test
    fun `accepts one and sixty three characters without changing the label`() {
        for (label in listOf("a", "9", "a${"-".repeat(61)}9")) {
            assertEquals("$label.cn-beijing.maas.aliyuncs.com", target(label).endpoint.host)
        }
    }

    @Test
    fun `rejects missing noncanonical and non ASCII labels`() {
        for (label in listOf(
            null, "", "x".repeat(64), "-", "-sample", "sample-", "sample_ws", "Sample", "SAMPLE",
            " sample", "sample ", "sam ple", "sample\n", "sample\r", "sample\t", "sample\u0000",
            "sämple", "ｓample", "sample。host", "sample－ws", "sample ",
        )) {
            assertNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
        }
    }

    @Test
    fun `rejects URL authority delimiter and encoding variants`() {
        for (label in listOf(
            "wss://sample.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
            "https://dashscope.aliyuncs.com", "//sample", "sample.cn-beijing.maas.aliyuncs.com",
            "sample.", "sample.other", "sample:443", "sample@other", "sample:pass@other", "[::1]",
            "sample/other", "sample\\other", "sample?model=other", "sample#other",
            "%73ample", "sample%2eother", "sample%40other", "sample%2fother", "sample%3fmodel=other",
        )) {
            assertNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
        }
    }

    @Test
    fun `string representation redacts the workspace and target`() {
        assertEquals("RealtimeDictationRecipient(redacted)", target("sample-ws-7").toString())
    }

    private fun target(label: String): RealtimeDictationRecipient =
        checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
}
