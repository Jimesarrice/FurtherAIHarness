package dev.aiharness.core.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * 应用图标集（**刻意不依赖 material-icons-extended**）。
 *
 * 为什么不用官方扩展图标库：实测 material-icons-extended-android 1.7.8 的 AAR 有 **35.7MB**，
 * 而 material-icons-core 只有 0.8MB。M0 空壳只用到 8 个图标，却因此把 classes.dex 撑到 42MB、
 * APK 22MB、dex 文件 18 个 —— 这与计划书 §7「冷启动 <2s」直接冲突（dex 加载与校验是冷启动大头）。
 * 后续每加一个图标就在这里加一条路径，而不是把整库拉进来。
 *
 * 路径全部是 24×24 视口的自有几何，用 PathParser 解析成 ImageVector，
 * 因此 [dev.aiharness.core.ui] 之外无需任何 drawable 资源，枚举里也能直接持有。
 * 填充色给黑色即可：Compose 的 Icon 会用 tint 覆盖。
 */
object AppIcons {

    private fun build(
        name: String,
        vararg paths: Pair<String, PathFillType>,
    ): ImageVector {
        val builder = ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        paths.forEach { (data, fillType) ->
            builder.addPath(
                pathData = PathParser().parsePathString(data).toNodes(),
                pathFillType = fillType,
                fill = SolidColor(Color.Black),
            )
        }
        return builder.build()
    }

    private val nz = PathFillType.NonZero
    private val eo = PathFillType.EvenOdd

    /** 会话：对话气泡 + 三个点（点用 EvenOdd 挖空）。 */
    val Chat: ImageVector = build(
        "Chat",
        "M4,3 L20,3 A2,2 0 0 1 22,5 L22,15 A2,2 0 0 1 20,17 L11,17 L6,21 L6,17 L4,17 " +
            "A2,2 0 0 1 2,15 L2,5 A2,2 0 0 1 4,3 Z " +
            "M6.7,10 A1.3,1.3 0 1 1 9.3,10 A1.3,1.3 0 1 1 6.7,10 Z " +
            "M10.7,10 A1.3,1.3 0 1 1 13.3,10 A1.3,1.3 0 1 1 10.7,10 Z " +
            "M14.7,10 A1.3,1.3 0 1 1 17.3,10 A1.3,1.3 0 1 1 14.7,10 Z" to eo,
    )

    /** 供应商：云（第三方云端 API）。 */
    val Cloud: ImageVector = build(
        "Cloud",
        "M19.35,10.04 C18.67,6.59 15.64,4 12,4 C9.11,4 6.6,5.64 5.35,8.04 " +
            "C2.34,8.36 0,10.91 0,14 C0,17.31 2.69,20 6,20 L19,20 " +
            "C21.76,20 24,17.76 24,15 C24,12.36 21.95,10.22 19.35,10.04 Z" to nz,
    )

    /** 模型：芯片（外框 + 内核挖空 + 八根引脚）。 */
    val Memory: ImageVector = build(
        "Memory",
        "M7,7 L17,7 L17,17 L7,17 Z M10,10 L14,10 L14,14 L10,14 Z " +
            "M9,4 L10.5,4 L10.5,7 L9,7 Z M13.5,4 L15,4 L15,7 L13.5,7 Z " +
            "M9,17 L10.5,17 L10.5,20 L9,20 Z M13.5,17 L15,17 L15,20 L13.5,20 Z " +
            "M4,9 L7,9 L7,10.5 L4,10.5 Z M4,13.5 L7,13.5 L7,15 L4,15 Z " +
            "M17,9 L20,9 L20,10.5 L17,10.5 Z M17,13.5 L20,13.5 L20,15 L17,15 Z" to eo,
    )

    /** 工作区：文件夹（文档/会议/资料库）。 */
    val Folder: ImageVector = build(
        "Folder",
        "M10,4 L4,4 C2.9,4 2.01,4.9 2.01,6 L2,18 C2,19.1 2.9,20 4,20 L20,20 " +
            "C21.1,20 22,19.1 22,18 L22,8 C22,6.9 21.1,6 20,6 L12,6 L10,4 Z" to nz,
    )

    /** 助手：机器人（头 + 双眼挖空 + 双耳 + 天线）。 */
    val Assistant: ImageVector = build(
        "Assistant",
        "M7,8 L17,8 A2,2 0 0 1 19,10 L19,16 A2,2 0 0 1 17,18 L7,18 " +
            "A2,2 0 0 1 5,16 L5,10 A2,2 0 0 1 7,8 Z " +
            "M8.3,13 A1.2,1.2 0 1 1 10.7,13 A1.2,1.2 0 1 1 8.3,13 Z " +
            "M13.3,13 A1.2,1.2 0 1 1 15.7,13 A1.2,1.2 0 1 1 13.3,13 Z " +
            "M3,11 L5,11 L5,15 L3,15 Z M19,11 L21,11 L21,15 L19,15 Z " +
            "M11.25,3.8 L12.75,3.8 L12.75,8 L11.25,8 Z " +
            "M10.8,2.6 A1.2,1.2 0 1 1 13.2,2.6 A1.2,1.2 0 1 1 10.8,2.6 Z" to eo,
    )

    /**
     * 设置：三条滑轨 + 三个旋钮。
     * 轨与环分两条路径：轨用 NonZero 实心，环用 EvenOdd 挖出中心孔，
     * 且轨在旋钮处**断开留缺口**，避免实心轨穿过环心把孔填死。
     */
    val Settings: ImageVector = build(
        "Settings",
        "M3,6 L6,6 L6,8 L3,8 Z M12,6 L21,6 L21,8 L12,8 Z " +
            "M3,11 L12,11 L12,13 L3,13 Z M18,11 L21,11 L21,13 L18,13 Z " +
            "M3,16 L4,16 L4,18 L3,18 Z M10,16 L21,16 L21,18 L10,18 Z" to nz,
        "M6,7 A3,3 0 1 1 12,7 A3,3 0 1 1 6,7 Z M7.6,7 A1.4,1.4 0 1 1 10.4,7 A1.4,1.4 0 1 1 7.6,7 Z " +
            "M12,12 A3,3 0 1 1 18,12 A3,3 0 1 1 12,12 Z M13.6,12 A1.4,1.4 0 1 1 16.4,12 A1.4,1.4 0 1 1 13.6,12 Z " +
            "M4,17 A3,3 0 1 1 10,17 A3,3 0 1 1 4,17 Z M5.6,17 A1.4,1.4 0 1 1 8.4,17 A1.4,1.4 0 1 1 5.6,17 Z" to eo,
    )

    /** 设备体检：手机（外框 + 屏幕挖空 + home 点挖空）。 */
    val Device: ImageVector = build(
        "Device",
        "M7,2 L17,2 A2,2 0 0 1 19,4 L19,20 A2,2 0 0 1 17,22 L7,22 " +
            "A2,2 0 0 1 5,20 L5,4 A2,2 0 0 1 7,2 Z " +
            "M7,5 L17,5 L17,17 L7,17 Z " +
            "M10.8,19.5 A1.2,1.2 0 1 1 13.2,19.5 A1.2,1.2 0 1 1 10.8,19.5 Z" to eo,
    )

    /** 二级页入口箭头。 */
    val ChevronRight: ImageVector = build(
        "ChevronRight",
        "M8.59,16.59 L13.17,12 L8.59,7.41 L10,6 L16,12 L10,18 Z" to nz,
    )

    val ChevronDown: ImageVector = build("ChevronDown", "M6,9 L7.4,7.6 L12,12.2 L16.6,7.6 L18,9 L12,15 Z" to nz)
    val ChevronUp: ImageVector = build("ChevronUp", "M6,15 L7.4,16.4 L12,11.8 L16.6,16.4 L18,15 L12,9 Z" to nz)
    val Branch: ImageVector = build(
        "Branch",
        "M7,2 A3,3 0 1 1 7,8 A3,3 0 1 1 7,2 Z M17,2 A3,3 0 1 1 17,8 A3,3 0 1 1 17,2 Z M7,16 A3,3 0 1 1 7,22 A3,3 0 1 1 7,16 Z M6,7 H8 V17 H6 Z M16,7 H18 C18,13 12,15 8,16 V14 C13,13 16,11 16,7 Z" to nz,
    )

    /** 返回箭头（二级页顶栏）。 */
    val Back: ImageVector = build(
        "Back",
        "M20,11 L7.83,11 L13.42,5.41 L12,4 L4,12 L12,20 L13.42,18.59 L7.83,13 L20,13 Z" to nz,
    )

    /** 侧边栏：三条横杠。 */
    val Menu: ImageVector = build(
        "Menu",
        "M3,6 L21,6 L21,8 L3,8 Z M3,11 L21,11 L21,13 L3,13 Z M3,16 L21,16 L21,18 L3,18 Z" to nz,
    )

    /** 更多：竖向三个点。 */
    val MoreVert: ImageVector = build(
        "MoreVert",
        "M10,3 A2,2 0 1 1 14,3 A2,2 0 1 1 10,3 Z " +
            "M10,10 A2,2 0 1 1 14,10 A2,2 0 1 1 10,10 Z " +
            "M10,17 A2,2 0 1 1 14,17 A2,2 0 1 1 10,17 Z" to nz,
    )

    /** 搜索：圆环 + 手柄。 */
    val Search: ImageVector = build(
        "Search",
        "M10.5,3 A7.5,7.5 0 1 1 10.5,18 A7.5,7.5 0 1 1 10.5,3 Z " +
            "M10.5,5.2 A5.3,5.3 0 1 0 10.5,15.8 A5.3,5.3 0 1 0 10.5,5.2 Z" to eo,
        "M16.2,15 L21,19.8 L19.8,21 L15,16.2 Z" to nz,
    )

    /** 新建：加号。 */
    val Plus: ImageVector = build(
        "Plus",
        "M11,4 L13,4 L13,11 L20,11 L20,13 L13,13 L13,20 L11,20 L11,13 L4,13 L4,11 L11,11 Z" to nz,
    )

    /** 关闭：叉号。 */
    val Close: ImageVector = build(
        "Close",
        "M6.4,5 L12,10.6 L17.6,5 L19,6.4 L13.4,12 L19,17.6 L17.6,19 L12,13.4 L6.4,19 L5,17.6 " +
            "L10.6,12 L5,6.4 Z" to nz,
    )

    /** 删除会话：垃圾桶。 */
    val Delete: ImageVector = build(
        "Delete",
        "M9,3 L15,3 L16.2,5 L21,5 L21,7 L3,7 L3,5 L7.8,5 Z" to nz,
        "M5,8 L19,8 L18,21 L6,21 Z " +
            "M9,10 L9.8,10 L9.8,19 L9,19 Z M11.6,10 L12.4,10 L12.4,19 L11.6,19 Z " +
            "M14.2,10 L15,10 L15,19 L14.2,19 Z" to eo,
    )

    /** 发送：纸飞机。 */
    val Send: ImageVector = build(
        "Send",
        "M3,20 L21,12 L3,4 L3,10 L15,12 L3,14 Z" to nz,
    )

    /** 复制：两层文档。 */
    val Copy: ImageVector = build(
        "Copy",
        "M16,1 L4,1 C2.9,1 2,1.9 2,3 L2,17 L4,17 L4,3 L16,3 Z" to nz,
        "M19,5 L8,5 C6.9,5 6,5.9 6,7 L6,21 C6,22.1 6.9,23 8,23 L19,23 " +
            "C20.1,23 21,22.1 21,21 L21,7 C21,5.9 20.1,5 19,5 Z " +
            "M9,7 L9,21 L19,21 L19,7 Z" to eo,
    )

    /** 朗读：扬声器 + 两道声波。 */
    val VolumeUp: ImageVector = build(
        "VolumeUp",
        "M3,9 L6,9 L11,4 L11,20 L6,15 L3,15 Z" to nz,
        "M13,8 L14,9 C15.5,10.5 15.5,13.5 14,15 L13,16 L11.8,14.8 L12.8,13.8 " +
            "C13.6,13 13.6,11 12.8,10.2 L11.8,9.2 Z" to nz,
        "M16,5 L17.2,6.2 C20.2,9.2 20.2,14.8 17.2,17.8 L16,19 L14.8,17.8 L16,16.6 " +
            "C18.2,14.4 18.2,9.6 16,7.4 L14.8,6.2 Z" to nz,
    )

    /** 分享：三个节点 + 连线。 */
    val Share: ImageVector = build(
        "Share",
        "M18,16.08 C17.24,16.08 16.56,16.38 16.04,16.85 L8.91,12.7 " +
            "C8.96,12.47 9,12.24 9,12 C9,11.76 8.96,11.53 8.91,11.3 " +
            "L15.96,7.19 C16.5,7.69 17.21,8 18,8 C19.66,8 21,6.66 21,5 " +
            "C21,3.34 19.66,2 18,2 C16.34,2 15,3.34 15,5 C15,5.24 15.04,5.47 15.09,5.7 " +
            "L8.04,9.81 C7.5,9.31 6.79,9 6,9 C4.34,9 3,10.34 3,12 C3,13.66 4.34,15 6,15 " +
            "C6.79,15 7.5,14.69 8.04,14.19 L15.16,18.34 C15.11,18.55 15.08,18.77 15.08,19 " +
            "C15.08,20.61 16.39,21.92 18,21.92 C19.61,21.92 20.92,20.61 20.92,19 " +
            "C20.92,17.39 19.61,16.08 18,16.08 Z" to nz,
    )

    /** 重新生成：环形箭头。 */
    val Refresh: ImageVector = build(
        "Refresh",
        "M17.65,6.35 C16.2,4.9 14.21,4 12,4 C7.58,4 4,7.58 4,12 C4,16.42 7.58,20 12,20 " +
            "C15.73,20 18.84,17.45 19.73,14 L17.65,14 C16.82,16.33 14.59,18 12,18 " +
            "C8.69,18 6,15.31 6,12 C6,8.69 8.69,6 12,6 C13.66,6 15.14,6.69 16.22,7.78 " +
            "L13,11 L20,11 L20,4 L17.65,6.35 Z" to nz,
    )

    /** 勾选：勾号。 */
    val Check: ImageVector = build(
        "Check",
        "M9,16.17 L4.83,12 L3.41,13.41 L9,19 L21,7 L19.59,5.59 Z" to nz,
    )

    /** 警告：三角形内的感叹号。 */
    val Warning: ImageVector = build(
        "Warning",
        "M12,3 L23,21 L1,21 Z M11,9 L13,9 L13,15 L11,15 Z M11,17 L13,17 L13,19 L11,19 Z" to eo,
    )

    /** 全部图标，供单测遍历（尺寸/视口/路径非空）。 */
    /** 语音输入：麦克风。 */
    val Mic: ImageVector = build(
        "Mic",
        "M12,14 C13.66,14 14.99,12.66 14.99,11 L15,5 C15,3.34 13.66,2 12,2 C10.34,2 9,3.34 9,5 L9,11 " +
            "C9,12.66 10.34,14 12,14 Z M17.3,11 C17.3,14 14.76,16.1 12,16.1 C9.24,16.1 6.7,14 6.7,11 L5,11 " +
            "C5,14.41 7.72,17.23 11,17.72 L11,21 L13,21 L13,17.72 C16.28,17.24 19,14.42 19,11 Z" to nz,
    )

    /** 同声传译：文/A 翻译符号。 */
    val Translate: ImageVector = build(
        "Translate",
        "M12.87,15.07 L10.33,12.56 L10.36,12.53 C12.1,10.59 13.34,8.36 14.07,6 L17,6 L17,4 L10,4 L10,2 L8,2 L8,4 " +
            "L1,4 L1,5.99 L12.17,5.99 C11.5,7.92 10.44,9.75 9,11.35 C8.07,10.32 7.3,9.19 6.69,8 L4.69,8 " +
            "C5.42,9.63 6.42,11.17 7.67,12.56 L2.58,17.58 L4,19 L9,14 L12.11,17.11 Z " +
            "M18.5,10 L16.5,10 L12,22 L14,22 L15.12,19 L19.87,19 L21,22 L23,22 Z M15.88,17 L17.5,12.67 L19.12,17 Z" to nz,
    )

    /** 会议：两个人像。 */
    val Meeting: ImageVector = build(
        "Meeting",
        "M16,11 C17.66,11 18.99,9.66 18.99,8 C18.99,6.34 17.66,5 16,5 C14.34,5 13,6.34 13,8 C13,9.66 14.34,11 16,11 Z " +
            "M8,11 C9.66,11 10.99,9.66 10.99,8 C10.99,6.34 9.66,5 8,5 C6.34,5 5,6.34 5,8 C5,9.66 6.34,11 8,11 Z " +
            "M8,13 C5.67,13 1,14.17 1,16.5 L1,19 L15,19 L15,16.5 C15,14.17 10.33,13 8,13 Z " +
            "M16,13 C15.71,13 15.38,13.02 15.03,13.05 C16.19,13.89 17,15.02 17,16.5 L17,19 L23,19 L23,16.5 " +
            "C23,14.17 18.33,13 16,13 Z" to nz,
    )

    val Image = build("Image", "M3,3 H21 V21 H3 Z M5,5 V19 H19 V5 Z M6,17 L10,12 L13,15 L16,11 L18,17 Z" to eo)
    val Camera = build("Camera", "M3,6 H7 L9,3 H15 L17,6 H21 V21 H3 Z M5,8 V19 H19 V8 H16 L14,5 H10 L8,8 Z M12,9 A4.5,4.5 0,1 0,12.01 9 Z M12,11 A2.5,2.5 0,1 0,12.01 11 Z" to eo)
    val Scan = build("Scan", "M3,3 H9 V5 H5 V9 H3 Z M15,3 H21 V9 H19 V5 H15 Z M3,15 H5 V19 H9 V21 H3 Z M19,15 H21 V21 H15 V19 H19 Z M7,8 H17 V10 H7 Z M7,12 H17 V14 H7 Z M7,16 H14 V18 H7 Z" to nz)

    val all: List<ImageVector> = listOf(
        Chat, Cloud, Memory, Folder, Assistant, Settings, Device, ChevronRight, Back,
        Menu, MoreVert, Search, Plus, Close, Delete, Send,
        Copy, VolumeUp, Share, Refresh, Check, Warning, Mic, Translate, Meeting,
    )
}