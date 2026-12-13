package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.engine.cloud.AnthropicAdapter
import dev.aiharness.engine.cloud.AnthropicConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 设备侧 Anthropic 兼容适配器实测（不需要 UI/解锁）。
 *
 * 密钥通过 instrumentation 参数传入，不落源码：
 *   adb shell am instrument -w -e class dev.aiharness.device.AnthropicAdapterDeviceTest \
 *     -e apiKey "..." -e baseUrl "https://api.nonelinear.com.cn/anthropic/v1" \
 *     -e modelId "claude-haiku-5.5" \
 *     dev.aiharness.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class AnthropicAdapterDeviceTest {

    @Test
    fun realAnthropicCompatibleStream() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val apiKey = args.getString("apiKey")
        assumeTrue("缺少 apiKey 参数，跳过", !apiKey.isNullOrBlank())
        val baseUrl = args.getString("baseUrl") ?: "https://api.nonelinear.com.cn/anthropic/v1"
        val modelId = args.getString("modelId") ?: "claude-haiku-5.5"

        val adapter = AnthropicAdapter(
            AnthropicConfig(baseUrl = baseUrl, apiKeyProvider = { apiKey })
        )
        val chunks = adapter.stream(
            GenerateRequest(
                model = modelId,
                messages = listOf(ChatMessage(Role.USER, "只回复 OK")),
                sampling = SamplingParams(maxTokens = 32),
                thinkingLevel = ThinkingLevel.OFF,
            )
        ).toList()

        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().lastOrNull()?.reason
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().lastOrNull()?.usage
        println("ANTHROPIC_DEVICE_OK text=$text finish=$finish usage=$usage")
        assertTrue("正文应包含 OK：$text", text.contains("OK"))
        assertTrue("应以 STOP 收尾：$finish", finish == FinishReason.STOP)
        assertTrue("应产出 usage", usage != null)
    }
}
