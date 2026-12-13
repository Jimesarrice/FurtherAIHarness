package dev.aiharness.core.ui.icons

import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 自有图标集的几何自检。
 *
 * 为什么需要：PathParser 对写错的路径字符串**不报错**，只是解析出空的/残缺的节点列表，
 * 界面上表现为「图标空白」或「缺一块」，肉眼在深色主题下很难发现。
 * 这里把「路径非空 + 全部落在 24×24 视口内 + 只用绝对指令」变成可复跑断言。
 */
class AppIconsTest {

    @Test
    fun `图标集齐全且名字互异`() {
        assertEquals(25, AppIcons.all.size)
        val names = AppIcons.all.map { it.name }
        assertEquals(names.size, names.toSet().size, "图标名重复：$names")
        assertTrue(
            names.containsAll(
                listOf(
                    "Chat", "Cloud", "Memory", "Folder", "Assistant", "Settings", "Device",
                    "ChevronRight", "Back", "Menu", "MoreVert", "Search", "Plus", "Close",
                    "Delete", "Send", "Copy", "VolumeUp", "Share", "Refresh", "Check", "Warning",
                )
            )
        )
    }

    @Test
    fun `尺寸与视口统一为 24`() {
        AppIcons.all.forEach { icon ->
            assertEquals(24.dp, icon.defaultWidth, "${icon.name} 宽度不是 24dp")
            assertEquals(24.dp, icon.defaultHeight, "${icon.name} 高度不是 24dp")
            assertEquals(24f, icon.viewportWidth, "${icon.name} 视口宽不是 24")
            assertEquals(24f, icon.viewportHeight, "${icon.name} 视口高不是 24")
        }
    }

    @Test
    fun `每个图标都有非空路径`() {
        AppIcons.all.forEach { icon ->
            assertTrue(icon.root.any(), "${icon.name} 没有任何路径")
            val paths = icon.root.paths()
            assertTrue(paths.isNotEmpty(), "${icon.name} 组里没有路径")
            paths.forEach { p ->
                assertTrue(p.pathData.isNotEmpty(), "${icon.name} 存在空路径（路径字符串可能写错）")
                assertTrue(p.pathData.size >= 3, "${icon.name} 路径节点过少：${p.pathData.size}")
            }
        }
    }

    @Test
    fun `所有路径只用绝对指令且端点落在视口内`() {
        AppIcons.all.forEach { icon ->
            icon.root.paths().forEach { path ->
                path.pathData.forEach { node ->
                    when (node) {
                        is PathNode.MoveTo -> check(icon.name, node.x, node.y)
                        is PathNode.LineTo -> check(icon.name, node.x, node.y)
                        is PathNode.CurveTo -> {
                            check(icon.name, node.x1, node.y1)
                            check(icon.name, node.x2, node.y2)
                            check(icon.name, node.x3, node.y3)
                        }
                        is PathNode.ArcTo -> check(icon.name, node.arcStartX, node.arcStartY)
                        is PathNode.Close -> Unit
                        else -> throw AssertionError(
                            "${icon.name} 出现了未预期的相对/简写指令 ${node::class.simpleName}；" +
                                "本图标集约定只用绝对指令，便于边界自检",
                        )
                    }
                }
            }
        }
    }

    private fun check(name: String, x: Float, y: Float) {
        // 允许 0.01 浮点容差：Cloud 的 x=0 与 x=24 正好贴边。
        assertTrue(x in -0.01f..24.01f, "$name 的 x=$x 超出视口")
        assertTrue(y in -0.01f..24.01f, "$name 的 y=$y 超出视口")
    }

    /**
     * VectorGroup 的 children 是私有的，但它实现了 Iterable<VectorNode>
     * （javap 实证：public iterator()/getSize()/get(int)），所以走 Iterable 扩展即可，
     * 不需要反射。本图标集的 root 是扁平的（路径直接挂在根组下），无需递归。
     */
    private fun VectorGroup.paths(): List<VectorPath> = filterIsInstance<VectorPath>()
}