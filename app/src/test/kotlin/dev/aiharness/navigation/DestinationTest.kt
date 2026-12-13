package dev.aiharness.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 导航结构不变量。
 *
 * 底部 tab 已移除；这里锁定一级入口和二级页，以及抽屉/菜单改造后
 * 聊天页不再挂到会话列表下的语义，防止后续又退回底部导航结构。
 */
class DestinationTest {

    @Test
    fun `目的地数量固定且路由互异`() {
        assertEquals(26, Destination.entries.size)
        val routes = Destination.entries.map { it.route }
        assertEquals(routes.size, routes.toSet().size)
    }

    @Test
    fun `十个一级入口没有父页面`() {
        listOf(
            Destination.SESSIONS,
            Destination.PROVIDERS,
            Destination.CHAT,
            Destination.WORKSPACE,
            Destination.TODO,
            Destination.MAIL,
            Destination.AUTOMATION,
            Destination.INTERPRET,
            Destination.ASSISTANTS,
            Destination.SETTINGS,
        ).forEach {
            assertNull(it.parentTab, "${it.route} 应由抽屉或菜单直接到达")
            assertFalse(it.isDetail)
        }
    }

    @Test
    fun `二级页各自挂在正确的父页面下`() {
        assertEquals("automation", Destination.AUTOMATION_RULE.parentTab)
        assertEquals("mail", Destination.MAIL_READ.parentTab)
        assertEquals("mail", Destination.MAIL_COMPOSE.parentTab)
        assertEquals("providers", Destination.MODELS.parentTab)
        assertEquals("workspace", Destination.DOCUMENT.parentTab)
        assertEquals("workspace", Destination.MEETING.parentTab)
        assertEquals("assistants", Destination.ASSISTANT_EDIT.parentTab)
        assertEquals("settings", Destination.DEVICE.parentTab)
        assertEquals("settings", Destination.DEEPSEEK_TOOLS.parentTab)
        assertEquals("settings", Destination.LAB.parentTab)
        assertEquals("settings", Destination.MODEL_DOWNLOADS.parentTab)
        assertEquals("settings", Destination.SETTINGS_CATEGORY.parentTab)
        assertEquals("settings", Destination.COMPONENT_GALLERY.parentTab)
        assertEquals(Destination.SETTINGS_CATEGORY.route, Destination.SETTINGS_CHOICE.parentTab)
        assertEquals("settings/ocr", Destination.OCR_REVIEW.parentTab)
        assertEquals(Destination.OCR_REVIEW, Destination.fromRoute("ocr-review"))
        assertEquals("settings/storage-space", Destination.WORKSPACE_FILES.parentTab)
        assertEquals(Destination.WORKSPACE_FILES, Destination.fromRoute("workspace/files"))
        assertFalse(Destination.WORKSPACE_FILES.drawerTab)
        assertEquals(16, Destination.entries.count { it.isDetail })
    }

    @Test
    fun `fromRoute 接受真实参数路由与无参前缀`() {
        assertEquals(Destination.CHAT, Destination.fromRoute("chat"))
        assertEquals(Destination.CHAT, Destination.fromRoute("chat/abc"))
        assertEquals(Destination.MODELS, Destination.fromRoute("models/provider-1"))
        assertEquals(Destination.SETTINGS, Destination.fromRoute("settings"))
        assertEquals(Destination.SETTINGS_CATEGORY, Destination.fromRoute("settings/{category}"))
        assertEquals(Destination.SETTINGS_CATEGORY, Destination.fromRoute("settings/voice"))
        assertEquals(Destination.SETTINGS_CHOICE, Destination.fromRoute("settings/appearance/choice/theme"))
        assertEquals(Destination.SETTINGS_CHOICE, Destination.fromRoute(Destination.SETTINGS_CHOICE.route))
        assertEquals(Destination.TODO, Destination.fromRoute("todo"))
        assertEquals(Destination.AUTOMATION, Destination.fromRoute("automation"))
        assertEquals(Destination.INTERPRET, Destination.fromRoute("interpret"))
        assertEquals(Destination.AUTOMATION_RULE, Destination.fromRoute("automation/fixture"))
        assertEquals(Destination.MAIL, Destination.fromRoute("mail"))
        assertEquals(Destination.MAIL_READ, Destination.fromRoute("mail/read/fixture/INBOX/123"))
        assertEquals(Destination.MAIL_COMPOSE, Destination.fromRoute("mail/compose/fixture?folder=INBOX&messageId=123"))
        assertEquals(Destination.MODEL_DOWNLOADS, Destination.fromRoute("model-downloads"))
        assertEquals(Destination.COMPONENT_GALLERY, Destination.fromRoute("component-gallery"))
        assertNull(Destination.fromRoute("Settings"))
        assertNull(Destination.fromRoute(null))
    }

    @Test
    fun `设置根页、分类和组件预览标 M0 其余标后续里程碑`() {
        val initialDestinations = setOf(Destination.SETTINGS, Destination.SETTINGS_CATEGORY, Destination.SETTINGS_CHOICE, Destination.COMPONENT_GALLERY)
        assertEquals(initialDestinations, Destination.entries.filter { it.milestone == "M0" }.toSet())
        Destination.entries.filterNot { it in initialDestinations }.forEach {
            assertTrue(it.milestone.matches(Regex("M[1-5]")), "${it.route} 里程碑标注非法：${it.milestone}")
        }
    }

    @Test
    fun `每个目的地都有标签资源与图标`() {
        Destination.entries.forEach {
            assertTrue(it.labelRes != 0, "${it.route} 缺标签资源")
            assertTrue(it.icon.name.isNotBlank(), "${it.route} 缺图标")
        }
    }

    @Test
    fun `聊天页与首页共用抽屉菜单按钮而设置页仍然返回`() {
        assertEquals(setOf(Destination.SESSIONS, Destination.CHAT, Destination.WORKSPACE, Destination.TODO, Destination.MAIL, Destination.AUTOMATION, Destination.INTERPRET),
            Destination.entries.filter { it.drawerTab }.toSet())
        listOf(Destination.PROVIDERS, Destination.ASSISTANTS, Destination.SETTINGS).forEach {
            assertFalse(it.drawerTab, "${it.route} 应显示返回箭头（drawerTab=false）")
        }
    }
}
