package dev.aiharness.core.ui.components

import android.content.res.Resources
import android.util.Log
import android.util.Xml
import androidx.annotation.RawRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.DarkExtendedColors
import org.xmlpull.v1.XmlPullParser

/** Only bundled, single-path 24 × 24 SVGs are accepted. No network or bitmap decoding is needed. */
enum class SettingsIcon(@RawRes internal val resource: Int, internal val teal: Boolean = false) {
    Sliders(R.raw.settings_icon_sliders),
    Setup(R.raw.settings_icon_setup, teal = true),
    Cloud(R.raw.settings_icon_cloud),
    Download(R.raw.settings_icon_download),
    Assistant(R.raw.settings_icon_assistant),
    Chat(R.raw.settings_icon_chat),
    Mic(R.raw.settings_icon_mic, teal = true),
    Media(R.raw.settings_icon_media),
    Image(R.raw.settings_icon_image),
    Interpret(R.raw.settings_icon_interpret, teal = true),
    Clock(R.raw.settings_icon_clock, teal = true),
    Scan(R.raw.settings_icon_scan, teal = true),
    Tools(R.raw.settings_icon_tools),
    Key(R.raw.settings_icon_key),
    Shield(R.raw.settings_icon_shield, teal = true),
    Folder(R.raw.settings_icon_folder),
    Storage(R.raw.settings_icon_storage),
    Trash(R.raw.settings_icon_trash),
    Appearance(R.raw.settings_icon_appearance),
    Glass(R.raw.settings_icon_glass, teal = true),
    Palette(R.raw.settings_icon_palette),
    Motion(R.raw.settings_icon_motion, teal = true),
    Spark(R.raw.settings_icon_spark),
    Prompt(R.raw.settings_icon_prompt),
    Code(R.raw.settings_icon_code),
    Diagnostics(R.raw.settings_icon_diagnostics, teal = true),
    Info(R.raw.settings_icon_info),
    Search(R.raw.settings_icon_search),
    Network(R.raw.settings_icon_network),
    Link(R.raw.settings_icon_link),
    Bell(R.raw.settings_icon_bell),
    Calendar(R.raw.settings_icon_calendar),
    Location(R.raw.settings_icon_location),
    Person(R.raw.settings_icon_person),
    File(R.raw.settings_icon_file),
}

/** Supplies SVGs to existing grouped rows only within settings pages. */
val LocalSettingsRowIcon = staticCompositionLocalOf<((title: String, tag: String) -> SettingsIcon)?> { null }

private val settingsVectors = mutableMapOf<SettingsIcon, ImageVector>()

internal fun settingsSvgVector(resources: Resources, icon: SettingsIcon): ImageVector = synchronized(settingsVectors) {
    settingsVectors.getOrPut(icon) {
        try {
            parseSettingsSvg(resources, icon)
        } catch (exception: Exception) {
            Log.e("SettingsRowIcon", "Unable to read bundled icon ${icon.name}", exception)
            AppIcons.Settings
        }
    }
}

private fun parseSettingsSvg(resources: Resources, icon: SettingsIcon): ImageVector =
    resources.openRawResource(icon.resource).use { input ->
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(input, Charsets.UTF_8.name())
        }
        check(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "svg")
        check(parser.getAttributeValue(null, "viewBox") == "0 0 24 24")
        check(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "path")
        val data = checkNotNull(parser.getAttributeValue(null, "d"))
        val width = checkNotNull(parser.getAttributeValue(null, "stroke-width")).toFloat()
        val path = PathParser().parsePathString(data).toNodes()
        check(path.isNotEmpty() && width > 0f)
        check(parser.nextTag() == XmlPullParser.END_TAG && parser.name == "path")
        check(parser.nextTag() == XmlPullParser.END_TAG && parser.name == "svg")
        ImageVector.Builder(icon.name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = path,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
    }

@Composable
private fun rememberSettingsVector(icon: SettingsIcon): ImageVector {
    val resources = LocalResources.current
    return remember(resources, icon) { settingsSvgVector(resources, icon) }
}

@Composable
fun SettingsRowGlyph(icon: SettingsIcon, modifier: Modifier = Modifier) {
    Icon(rememberSettingsVector(icon), contentDescription = null, modifier = modifier)
}

@Composable
fun SettingsRowIcon(icon: SettingsIcon, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = AppTheme.extendedColors == DarkExtendedColors
    val ink = when {
        !icon.teal -> scheme.onPrimaryContainer
        dark -> Color(0xFF83D9CB)
        else -> Color(0xFF08766C)
    }
    val tile = when {
        !icon.teal -> scheme.primaryContainer
        dark -> Color(0xFF203B3A)
        else -> Color(0xFFE5F3F0)
    }
    Box(
        modifier = modifier.size(30.dp).background(tile, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            rememberSettingsVector(icon), contentDescription = null,
            modifier = Modifier.size(18.dp).testTag("settings-svg-${icon.name}"), tint = ink,
        )
    }
}
