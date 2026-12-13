package dev.aiharness.core.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Local provenance, set by the host rather than by the model. */
enum class LocalContentSource(val label: String) {
    SMS("短信"), MAIL("邮件"), NOTIFICATION("通知"), RECORDING("录音"), TODO("待办"), SENSITIVE_TEXT("敏感文本"),
    CONTACTS("联系人"), CALENDAR("日历"), CLIPBOARD("剪贴板"), LOCATION("位置"), APPS("已安装应用"),
    MEDIA("图片和媒体"), DOCUMENT("文件和文档"), CLOUD_FILES("云端账户"), CALL_LOG("通话记录"), FILE_PATH("文件名与路径");

    val legacy: Boolean get() = this in setOf(SMS, MAIL, NOTIFICATION, RECORDING, TODO, SENSITIVE_TEXT)

    companion object {
        /** Media on a user message is device content even in events written before S7. */
        fun attachments(images: List<String>, media: List<ChatMedia>): Set<LocalContentSource> =
            if (images.isEmpty() && media.isEmpty()) emptySet() else setOf(MEDIA)

        private val meetingPath = Regex("""(?i)(?:^|[/\s\"'=(:,])meetings/""")
        private val meetingId = Regex("""(?i)meeting-[a-z0-9][a-z0-9_-]*""")
        private val generatedMeetingId = Regex("""(?i)\bmeeting-(?:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|\d+-\d+)(?![a-z0-9_.-])""")
        // Older file indexes tagged notes named after a numeric meeting ID.
        private val legacyMeetingNote = Regex("""(?i)(?:^|[/\s\"'=(:,])meeting-\d+\.md(?=$|[\s\"'),])""")
        private val idFields = setOf("id", "id_or_title", "meeting_id", "recording_id", "document_id")

        fun isRecordingReference(arguments: String): Boolean {
            val objectArguments = ToolArguments.objectOrNull(arguments)
            return if (objectArguments != null) containsRecordingReference(objectArguments)
            else hasRecordingPath(arguments) || generatedMeetingId.containsMatchIn(arguments) ||
                legacyMeetingNote.containsMatchIn(arguments.replace('\\', '/'))
        }

        private fun containsRecordingReference(value: JsonElement, field: String? = null): Boolean = when (value) {
            is JsonObject -> value.any { (key, entry) -> containsRecordingReference(entry, key) }
            is JsonArray -> value.any { containsRecordingReference(it, field) }
            is JsonPrimitive -> value.isString && (hasRecordingPath(value.content) ||
                generatedMeetingId.containsMatchIn(value.content) || (field in idFields && meetingId.matches(value.content.trim())))
        }

        private fun hasRecordingPath(value: String) = meetingPath.containsMatchIn(value.replace('\\', '/'))

        /** Built-in result sources. Also identifies results stored before provenance was persisted. */
        fun forTool(name: String, arguments: String): Set<LocalContentSource> {
            val source = when {
                name in setOf("file_read", "file_read_binary", "file_read_range", "doc_read", "doc_parse") &&
                    isRecordingReference(arguments) -> RECORDING
                else -> ToolPrivacy.classify(name, arguments).source
            }
            return setOfNotNull(source)
        }
    }
}
