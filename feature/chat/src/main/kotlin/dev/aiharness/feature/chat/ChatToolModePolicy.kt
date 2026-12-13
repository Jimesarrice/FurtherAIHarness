package dev.aiharness.feature.chat

import dev.aiharness.agent.PromptAssembler
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.engine.PromptMode

/** A missing override follows the mode defaults. Saving an empty set selects no tools. */
object ToolModeSelection {
    fun decode(raw: String): Set<String>? = when {
        raw.isBlank() -> null
        raw == "[]" -> emptySet()
        else -> raw.split(',', '\n').map(String::trim).filter(String::isNotEmpty).toSet()
    }

    fun encode(names: Set<String>?): String = when {
        names == null -> ""
        names.isEmpty() -> "[]"
        else -> names.sorted().joinToString(",")
    }

    fun forMode(settings: AppSettings, mode: PromptMode): Set<String>? = decode(when (mode) {
        PromptMode.STANDARD -> settings.standardTools
        PromptMode.MINIMAL -> settings.minimalTools
        PromptMode.GEEK -> settings.geekTools
        PromptMode.AUTO -> error("Resolve the prompt mode for the model first")
    })
}

object ChatToolModePolicy {
    fun isDevelopment(name: String): Boolean =
        name.startsWith("script_") || name.startsWith("termux_") || name.startsWith("apk_")

    fun isAuthoring(name: String): Boolean = name == "skill_create" || name == "mcp_add"

    private val attachmentReaders = setOf("doc_parse", "image_ocr")

    fun isMinimalCandidate(name: String, compactTools: Set<String> = emptySet()): Boolean =
        name in PromptAssembler.MINIMAL_TOOLS || name in attachmentReaders || name in compactTools &&
            !name.startsWith("mcp_") && name != dev.aiharness.core.session.TASK_LIST_TOOL_NAME &&
            name !in dev.aiharness.core.engine.TodoToolNames.all

    internal fun isAttachmentReader(name: String): Boolean = name in attachmentReaders

    /** Host extraction reads the user's actual attachments. Engine allowlists still limit model calls. */
    internal fun allowsAttachmentRead(name: String, mode: PromptMode, selected: Set<String>?): Boolean =
        isAttachmentReader(name) && allowsBase(name, mode, selected, local = true, compact = false,
            engineTools = null, assistantTools = emptySet())

    fun isDefaultBase(name: String): Boolean = name in ChatDefaultTools.TOOLS || isDevelopment(name)

    internal fun allowsBase(
        name: String,
        mode: PromptMode,
        selected: Set<String>?,
        local: Boolean,
        compact: Boolean,
        engineTools: Set<String>?,
        assistantTools: Set<String>,
    ): Boolean {
        if (selected != null && name !in selected || engineTools != null && name !in engineTools) return false
        if (local && name == "video_sfx_write") return false
        return when {
            compact && engineTools != null -> true
            mode == PromptMode.MINIMAL -> name in if (local) PromptAssembler.LOCAL_MINIMAL_TOOLS else PromptAssembler.MINIMAL_TOOLS
            // Explicit Geek selections have historically been able to select registered host tools.
            mode == PromptMode.GEEK && selected != null -> true
            else -> isDefaultBase(name) || !local && name in assistantTools
        }
    }
}
