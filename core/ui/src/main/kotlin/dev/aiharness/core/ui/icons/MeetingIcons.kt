package dev.aiharness.core.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

object MeetingIcons {
    val Pause = icon("Pause", "M6,5h4v14H6z M14,5h4v14h-4z")
    val Stop = icon("Stop", "M5,5h14v14H5z")
    val Play = icon("Play", "M8,4v16l12,-8z")
    val Transcript = icon("Transcript", "M4,5h16v2H4z M4,11h16v2H4z M4,17h10v2H4z")
    val Calendar = icon("Calendar", "M7,2h2v3h6V2h2v3h2c1,0 2,1 2,2v13c0,1 -1,2 -2,2H5c-1,0 -2,-1 -2,-2V7c0,-1 1,-2 2,-2h2z M5,10v10h14V10z M7,12h3v3H7z")
    val Checklist = icon("Checklist", "M8,5h12v2H8z M8,11h12v2H8z M8,17h12v2H8z M3,5h2v2H3z M3,11h2v2H3z M3,17h2v2H3z")
    val Export = icon("Export", "M11,3h2v11l4,-4 1.5,1.5L12,18l-6.5,-6.5L7,10l4,4z M4,18h2v3h12v-3h2v5H4z")
    val Rename = icon("Rename", "M4,16L15,5l4,4L8,20H4z M16,4l2,-2 4,4 -2,2z")

    private fun icon(name: String, pathData: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(pathData = addPathNodes(pathData), fill = SolidColor(Color.Black))
        .build()
}
