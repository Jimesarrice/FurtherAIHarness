package dev.aiharness.ui.mail

import dev.aiharness.agent.PreparedToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface MailSendState {
    data object Idle : MailSendState
    data object Preparing : MailSendState
    /** [round] is 1-based; the L2 gate asks for two confirmations. */
    data class Preview(val summary: String, val round: Int) : MailSendState
    data object Authenticating : MailSendState
    data class Done(val success: Boolean, val uncertain: Boolean, val message: String) : MailSendState
}

/**
 * UI side of mail_send / mail_reply. It uses the same one-shot snapshot as the tools (prepareApproval) and mirrors the
 * ApprovalGate L2 flow: preview, two confirmations, strong biometrics, then at most one send. It never retries.
 */
internal class MailSendModel(
    private val prepare: suspend (reply: Boolean, argumentsJson: String) -> PreparedToolCall,
) {
    private val mutableState = MutableStateFlow<MailSendState>(MailSendState.Idle)
    val state: StateFlow<MailSendState> = mutableState.asStateFlow()
    private val lock = Any()
    private var pending: PreparedToolCall? = null

    suspend fun begin(reply: Boolean, argumentsJson: String) {
        synchronized(lock) {
            val current = mutableState.value
            if (current !is MailSendState.Idle && current !is MailSendState.Done) return
            mutableState.value = MailSendState.Preparing
        }
        val call = try {
            prepare(reply, argumentsJson)
        } catch (e: CancellationException) {
            mutableState.value = MailSendState.Idle
            throw e
        } catch (e: IllegalArgumentException) {
            // MailTools converts every failure into a public message; other exceptions may carry server text.
            mutableState.value = MailSendState.Done(false, false, e.message?.takeIf { it.isNotBlank() } ?: GENERIC_FAILURE)
            return
        } catch (_: Exception) {
            mutableState.value = MailSendState.Done(false, false, GENERIC_FAILURE)
            return
        }
        synchronized(lock) {
            pending = call
            mutableState.value = MailSendState.Preview(call.summary, 1)
        }
    }

    fun confirm() {
        synchronized(lock) {
            val current = mutableState.value as? MailSendState.Preview ?: return@synchronized
            mutableState.value = if (current.round < CONFIRMATIONS) current.copy(round = current.round + 1) else MailSendState.Authenticating
        }
    }

    /** Cancels at any stage, or dismisses a finished result. Nothing is sent. */
    suspend fun cancel() {
        val call = synchronized(lock) {
            if (mutableState.value is MailSendState.Preparing) return
            mutableState.value = MailSendState.Idle
            pending.also { pending = null }
        }
        call?.let { decline(it) }
    }

    suspend fun biometricResult(verified: Boolean) {
        val call = synchronized(lock) {
            if (mutableState.value !is MailSendState.Authenticating) return
            pending.also { pending = null }
        } ?: return
        if (!verified) {
            decline(call)
            mutableState.value = MailSendState.Done(false, false, DECLINED)
            return
        }
        val result = try {
            call.execute()
        } catch (e: CancellationException) {
            mutableState.value = MailSendState.Done(false, true, UNCERTAIN)
            throw e
        } catch (_: Exception) {
            mutableState.value = MailSendState.Done(false, true, UNCERTAIN)
            return
        }
        mutableState.value = MailSendState.Done(
            success = !result.isError,
            uncertain = result.isError && result.content.contains(UNCERTAIN_MARK),
            message = result.content,
        )
    }

    private suspend fun decline(call: PreparedToolCall) {
        try { call.declined() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    private companion object {
        const val CONFIRMATIONS = 2
        const val UNCERTAIN_MARK = "不明确"
        const val GENERIC_FAILURE = "邮件操作失败；请检查参数和工作区。"
        const val DECLINED = "生物识别已取消、不可用或未通过，邮件未发送。"
        const val UNCERTAIN = "提交结果不明确，请先检查发件箱，不要自动重发。"
    }
}
