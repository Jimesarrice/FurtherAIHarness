package dev.aiharness.feature.chat

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.repo.SessionDeletionPreview
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 抽屉菜单删除必须二次确认并传回原媒体指纹。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w420dp-h920dp")
class SessionDrawerDeleteTest {

    @get:Rule
    val compose = createComposeRule()

    private fun session() = SessionEntity(
        id = "s1",
        assistantId = null,
        title = "测试会话",
        modelRef = null,
        createdAt = System.currentTimeMillis(),
        updatedAt = System.currentTimeMillis(),
    )

    @Test
    fun menuDeleteRequiresFingerprintConfirmation() {
        val deleted = mutableListOf<Pair<String, String>>()
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SessionDrawer(
                        sessions = listOf(session()),
                        error = null,
                        selectedSessionId = null,
                        appName = "Further AI Harness",
                        versionName = "2.0",
                        onClose = {},
                        onNewChat = {},
                        onOpenSession = {},
                        onOpenWorkspace = {},
                        onDeleteSession = { id, fp -> deleted += id to fp },
                        previewDeletion = { SessionDeletionPreview(fingerprint = "fp", meeting = true, originals = 1, shared = 2) },
                    )
                }
            }
        }

        // 菜单操作只应打开确认对话框，尚未真正删除。
        compose.onNodeWithTag("session-more-s1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("session-delete-s1").performClick()
        compose.waitForIdle()
        // 标题来自资源，随测试语言变化，故从资源读取而非写死中文。
        val title = ApplicationProvider.getApplicationContext<Context>().getString(R.string.sessions_delete_title)
        compose.onNodeWithText(title).assertExists()
        assertTrue("二次确认前不应删除", deleted.isEmpty())

        // 确认后才调用删除回调。
        val confirm = ApplicationProvider.getApplicationContext<Context>()
            .getString(dev.aiharness.core.ui.R.string.session_trash_confirm)
        compose.onNodeWithText(confirm).performClick()
        compose.waitForIdle()
        assertEquals(listOf("s1" to "fp"), deleted)
    }
}
