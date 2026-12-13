package dev.aiharness.navigation

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons

/**
 * 导航目的地。
 *
 * 2026 UI 重构后不再有底部 tab：会话历史与工作区进入左侧抽屉，
 * 供应商/助手/设置进入右上角省略号菜单。聊天页是抽屉直接可达的一级体验，
 * 因此不再标记父 tab；其余带 [parentTab] 的页面显示返回箭头。
 *
 * [drawerTab] 标记抽屉中的一级页面。
 *
 * [fromRoute] 同时接受模式串（Navigation 返回的 destination.route）与无参前缀，
 * 因此「模型页属于供应商」这类判断不会因参数占位符失效。
 */
enum class Destination(
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
    val milestone: String,
    val parentTab: String? = null,
    val drawerTab: Boolean = false,
) {
    SESSIONS("sessions", R.string.nav_home, AppIcons.Chat, "M1", drawerTab = true),
    PROVIDERS("providers", R.string.nav_providers, AppIcons.Cloud, "M1"),
    MODELS("models/{providerId}", R.string.nav_models, AppIcons.Memory, "M1", "providers"),
    CHAT("chat/{sessionId}", R.string.nav_chat, AppIcons.Chat, "M1", drawerTab = true),
    WORKSPACE("workspace", R.string.nav_workspace, AppIcons.Folder, "M3", drawerTab = true),
    WORKSPACE_FILES("workspace/files", R.string.s7_storage_workspace_files, AppIcons.Folder, "M3", "settings/storage-space"),
    TODO("todo", R.string.nav_todo, AppIcons.Check, "M3", drawerTab = true),
    MAIL("mail", R.string.mail_title, AppIcons.Chat, "M5", drawerTab = true),
    INTERPRET("interpret", R.string.interpret_title, AppIcons.Chat, "M5", drawerTab = true),
    AUTOMATION("automation", R.string.automation_title, AppIcons.Settings, "M5", drawerTab = true),
    AUTOMATION_RULE("automation/{ruleId}", R.string.automation_title, AppIcons.Settings, "M5", "automation"),
    MAIL_READ("mail/read/{accountId}/{folder}/{messageId}", R.string.mail_read_title, AppIcons.Chat, "M5", "mail"),
    MAIL_COMPOSE("mail/compose/{accountId}?folder={folder}&messageId={messageId}", R.string.mail_compose, AppIcons.Send, "M5", "mail"),
    DOCUMENT("document/{documentId}", R.string.nav_workspace, AppIcons.Folder, "M3", "workspace"),
    MEETING("meeting/{meetingId}", R.string.nav_workspace, AppIcons.Folder, "M3", "workspace"),
    ASSISTANTS("assistants", R.string.nav_assistants, AppIcons.Assistant, "M2"),
    ASSISTANT_EDIT("assistant/{assistantId}", R.string.nav_assistants, AppIcons.Assistant, "M2", "assistants"),
    SETTINGS("settings", R.string.nav_settings, AppIcons.Settings, "M0"),
    SETTINGS_CATEGORY("settings/{category}", R.string.nav_settings, AppIcons.Settings, "M0", "settings"),
    SETTINGS_CHOICE("settings/{category}/choice/{key}", R.string.nav_settings, AppIcons.Settings, "M0", SETTINGS_CATEGORY.route),
    OCR_REVIEW("ocr-review", R.string.settings_ocr_title, AppIcons.Folder, "M5", "settings/ocr"),
    COMPONENT_GALLERY("component-gallery", R.string.nav_settings, AppIcons.Settings, "M0", "settings"),
    MODEL_DOWNLOADS("model-downloads", R.string.nav_models, AppIcons.Memory, "M5", "settings"),
    DEVICE("device", R.string.nav_device, AppIcons.Device, "M4", "settings"),
    DEEPSEEK_TOOLS("deepseek-tools", R.string.nav_deepseek_tools, AppIcons.Cloud, "M5", "settings"),
    LAB("lab", R.string.nav_lab, AppIcons.Device, "M4", "settings"),
    ;

    /** 模式串的静态前缀（"models/{providerId}" → "models"）。 */
    val routePrefix: String = route.substringBefore('{').trimEnd('/')

    /** 带返回箭头的二级页；一级页使用左上角抽屉按钮。 */
    val isDetail: Boolean get() = parentTab != null

    companion object {
        private val routesByPrefix = entries.sortedWith(
            compareByDescending<Destination> { it.routePrefix.length }.thenByDescending { it.route != it.routePrefix },
        )

        fun fromRoute(route: String?): Destination? {
            val r = route ?: return null
            val segments = r.split('/')
            if (segments.size == 4 && segments[0] == SETTINGS.route && segments[2] == "choice" &&
                segments[1].isNotBlank() && segments[3].isNotBlank()) {
                return SETTINGS_CHOICE
            }
            return entries.firstOrNull { it.route == r } ?: routesByPrefix.firstOrNull { d ->
                d != SETTINGS_CHOICE && (d.routePrefix == r || r.startsWith(d.routePrefix + "/"))
            }
        }
    }
}
