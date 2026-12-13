package dev.aiharness.ui.mail

import dev.aiharness.engine.mail.MailAccount
import dev.aiharness.engine.mail.MailKey
import dev.aiharness.engine.mail.MailMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class MailWorkspaceEntry(val path: String, val name: String, val isDirectory: Boolean)

/** In-memory editor only; it does not expose any send operation. */
internal data class MailDraftState(
    val account: MailAccount? = null,
    val recipient: String = "",
    val subject: String = "",
    val body: String = "",
    val replyQuote: String? = null,
    val attachments: List<MailWorkspaceEntry> = emptyList(),
)

internal class MailDraftModel(
    private val account: suspend (String) -> MailAccount?,
    private val read: suspend (String, MailKey) -> MailMessage?,
    private val files: suspend (String) -> List<MailWorkspaceEntry>,
) {
    private val mutableState = MutableStateFlow(MailDraftState())
    val state = mutableState.asStateFlow()
    private var editing: Pair<String, MailKey?>? = null

    suspend fun open(accountId: String, reply: MailKey?) {
        if (editing == (accountId to reply)) return
        val sender = account(accountId)
        val original = reply?.let { read(accountId, it) }
        mutableState.value = if (sender == null || (reply != null && original == null)) MailDraftState() else {
            MailDraftState(
                account = sender,
                recipient = original?.let { it.replyTo?.ifBlank { it.from } ?: it.from }.orEmpty(),
                subject = original?.subject?.let { if (it.startsWith("Re:", ignoreCase = true)) it else "Re: $it" }.orEmpty(),
                replyQuote = original?.body?.take(12_000)?.lineSequence()?.joinToString("\n") { "> $it" },
            )
        }
        if (mutableState.value.account != null) editing = accountId to reply
    }

    fun editTo(value: String) { mutableState.value = state.value.copy(recipient = value.take(5_200)) }
    fun editSubject(value: String) { mutableState.value = state.value.copy(subject = value.take(1_000)) }
    fun editBody(value: String) { mutableState.value = state.value.copy(body = value.take(32_000)) }
    suspend fun filesAt(directory: String) = files(directory)

    /**
     * Arguments for mail_send (reply == null) or mail_reply. They go through the same prepareApproval validation as a model
     * call. A reply names only the original message and the new text; the tool derives recipient, subject and quote.
     * Returns null while there is no loaded sender or the body is blank.
     */
    fun arguments(reply: MailKey?): String? {
        val current = state.value
        val sender = current.account ?: return null
        if (current.body.isBlank()) return null
        val paths = current.attachments.map { it.path }
        return buildJsonObject {
            put("account_id", sender.id)
            if (reply != null) {
                put("folder", reply.folder)
                put("message_id", reply.id)
            } else {
                putJsonArray("to") { current.recipient.split(RECIPIENT_SEPARATORS).map(String::trim).filter(String::isNotEmpty).forEach { add(it) } }
                put("subject", current.subject)
            }
            put("body", current.body)
            if (paths.isNotEmpty()) putJsonArray("attachment_paths") { paths.forEach { add(it) } }
        }.toString()
    }

    private companion object {
        val RECIPIENT_SEPARATORS = Regex("[,;，；\\s]+")
    }

    fun addAttachment(entry: MailWorkspaceEntry) {
        val current = state.value
        if (entry.isDirectory || current.attachments.size >= 5 || current.attachments.any { it.path == entry.path }) return
        mutableState.value = current.copy(attachments = current.attachments + entry)
    }

    fun removeAttachment(path: String) {
        mutableState.value = state.value.copy(attachments = state.value.attachments.filterNot { it.path == path })
    }
}
