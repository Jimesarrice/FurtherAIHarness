package dev.aiharness.ui.mail

import dev.aiharness.agent.PreparedToolCall
import dev.aiharness.agent.ToolResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The UI send flow must mirror the L2 gate: preview, two confirmations, biometrics, then exactly one send. */
class MailSendModelTest {
    private class Fixture(private val result: ToolResult = ToolResult("邮件服务器已接受提交。")) {
        var executed = 0
        var declined = 0
        var prepared = 0
        var lastArguments = ""
        val model = MailSendModel { reply, arguments ->
            prepared++
            lastArguments = "$reply:$arguments"
            PreparedToolCall("摘要：合成收件人", execute = { executed++; result }, declined = { declined++ })
        }
    }

    @Test fun `send needs preview two confirmations and biometrics before executing once`() = runBlocking {
        val f = Fixture()
        f.model.begin(false, "{}")
        assertEquals(MailSendState.Preview("摘要：合成收件人", 1), f.model.state.value)
        f.model.confirm()
        assertEquals(MailSendState.Preview("摘要：合成收件人", 2), f.model.state.value)
        assertEquals(0, f.executed)
        f.model.confirm()
        assertEquals(MailSendState.Authenticating, f.model.state.value)
        assertEquals(0, f.executed)
        f.model.biometricResult(true)
        assertEquals(1, f.executed)
        val done = assertIs<MailSendState.Done>(f.model.state.value)
        assertTrue(done.success)
        assertFalse(done.uncertain)
        f.model.biometricResult(true)
        assertEquals(1, f.executed, "a finished confirmation can never send again")
    }

    @Test fun `cancelling at any stage sends nothing and declines once`() = runBlocking {
        for (confirmations in 0..2) {
            val f = Fixture()
            f.model.begin(false, "{}")
            repeat(confirmations) { f.model.confirm() }
            f.model.cancel()
            assertEquals(MailSendState.Idle, f.model.state.value)
            assertEquals(0, f.executed)
            assertEquals(1, f.declined)
            f.model.biometricResult(true)
            assertEquals(0, f.executed)
        }
    }

    @Test fun `failed biometrics send nothing`() = runBlocking {
        val f = Fixture()
        f.model.begin(false, "{}")
        f.model.confirm(); f.model.confirm()
        f.model.biometricResult(false)
        assertEquals(0, f.executed)
        assertEquals(1, f.declined)
        assertFalse(assertIs<MailSendState.Done>(f.model.state.value).success)
    }

    @Test fun `biometric result before the confirmations are finished is ignored`() = runBlocking {
        val f = Fixture()
        f.model.begin(false, "{}")
        f.model.biometricResult(true)
        f.model.confirm()
        f.model.biometricResult(true)
        assertEquals(0, f.executed)
        assertTrue(f.model.state.value is MailSendState.Preview)
    }

    @Test fun `uncertain submission is reported and never retried automatically`() = runBlocking {
        val f = Fixture(ToolResult("提交结果不明确，请先检查发件箱，不要自动重发。", isError = true))
        f.model.begin(true, "{}")
        f.model.confirm(); f.model.confirm()
        f.model.biometricResult(true)
        val done = assertIs<MailSendState.Done>(f.model.state.value)
        assertFalse(done.success)
        assertTrue(done.uncertain)
        assertEquals(1, f.executed)
        assertEquals("true:{}", f.lastArguments)
    }

    @Test fun `a second begin while a preview is open is ignored`() = runBlocking {
        val f = Fixture()
        f.model.begin(false, "{}")
        f.model.begin(false, "{}")
        assertEquals(1, f.prepared)
    }

    @Test fun `prepare failures expose only the public message and leave nothing pending`() = runBlocking {
        val model = MailSendModel { _, _ -> throw IllegalArgumentException("收件人无效") }
        model.begin(false, "{}")
        assertEquals("收件人无效", assertIs<MailSendState.Done>(model.state.value).message)
        val leaking = MailSendModel { _, _ -> throw IllegalStateException("smtp password=secret-value") }
        leaking.begin(false, "{}")
        val message = assertIs<MailSendState.Done>(leaking.state.value).message
        assertFalse(message.contains("secret-value"))
        leaking.confirm(); leaking.confirm(); leaking.biometricResult(true)
        assertTrue(leaking.state.value is MailSendState.Done)
    }
}
