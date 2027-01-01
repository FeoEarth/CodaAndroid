// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class SettingsRowKind { Plain, Page, Link, Menu }

internal val LocalSettingsCardColor = staticCompositionLocalOf<Color?> { null }

@Composable
internal fun settingsBackground(wide: Boolean): Color =
    resolveSettingsThemeColors(MaterialTheme.colorScheme, wide).background

@Composable
internal fun settingsCardColor(wide: Boolean): Color =
    resolveSettingsThemeColors(MaterialTheme.colorScheme, wide).card

@Composable
internal fun SettingsHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.semantics { heading() }, fontSize = 13.sp, lineHeight = 18.sp,
        fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsSection(
    title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) SettingsHeading(title, Modifier.padding(horizontal = 16.dp))
        Surface(shape = RoundedCornerShape(16.dp), color = cardColor,
            contentColor = colors.onSurface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
        if (footer != null) Text(footer, Modifier.padding(horizontal = 16.dp),
            fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun SettingsLine(
    title: String, value: String? = null, icon: ImageVector? = null, subtitle: String? = null,
    enabled: Boolean = true, accent: Boolean = false, kind: SettingsRowKind = SettingsRowKind.Plain,
    mark: Painter? = null, trailing: @Composable (() -> Unit)? = null, action: (() -> Unit)? = null,
) {
    val tv = LocalTvEnvironment.current.active
    val colors = MaterialTheme.colorScheme
    val text = if (accent) colors.primary else colors.onSurface
    val foreground = if (enabled) text else text.copy(alpha = .38f)
    val links = if (tv && kind == SettingsRowKind.Page) LocalTvSettingsLinks.current else null
    val click = if (action == null) {
        if (tv && trailing == null) Modifier.semantics(mergeDescendants = true) {}.tvReadableBlock() else Modifier
    } else if (tv) Modifier.tvFocusableSurface(
        shape = ContinuousGlassShape(14.dp), scaleFocused = 1f, enabled = enabled,
        focusRequester = links?.requester(title),
        onClick = { links?.opened(title); action() },
    ) else Modifier.clickable(null,
        pressIndication(PressFeedback.Row, colors.onSurface), enabled = enabled, role = Role.Button, onClick = action)
    Row(Modifier.fillMaxWidth().then(click).heightIn(min = if (tv) 52.dp else 48.dp).padding(horizontal = 16.dp, vertical = if (tv) 11.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (icon != null || mark != null) Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
            if (mark != null) Icon(mark, null, Modifier.size(19.dp), tint = foreground)
            else if (icon != null) Icon(icon, null, Modifier.size(19.dp), tint = foreground)
        }
        val stacked = value != null && (LocalDensity.current.fontScale >= 1.3f || value.length > 14)
        SettingsLabel(title, subtitle, foreground, Modifier.weight(1f), if (stacked) value else null)
        if (value != null && !stacked) Text(value, Modifier.widthIn(max = 120.dp), fontSize = 14.sp,
            lineHeight = 19.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.End)
        trailing?.invoke()
        when (kind) {
            SettingsRowKind.Page -> Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(17.dp),
                tint = colors.onSurfaceVariant.copy(alpha = .64f))
            SettingsRowKind.Link -> Icon(SettingsIcons.ExternalLink, null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            SettingsRowKind.Menu -> Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(17.dp), tint = colors.onSurfaceVariant)
            SettingsRowKind.Plain -> Unit
        }
    }
}

@Composable
internal fun <T> SettingsChoice(
    title: String, selected: T, options: List<T>, label: (T) -> String,
    subtitle: String? = null, mark: Painter? = null, choose: (T) -> Unit,
) {
    val menu = rememberCodaMenuState()
    Box {
        SettingsLine(title, label(selected), subtitle = subtitle, mark = mark, kind = SettingsRowKind.Menu) { menu.open() }
        CodaMenu(menu, title) {
            options.forEach { option ->
                CodaMenuItem(label(option), selected = selected == option) {
                    menu.dismiss()
                    choose(option)
                }
            }
        }
    }
}

@Composable
internal fun SettingsToggle(
    title: String, checked: Boolean, change: (Boolean) -> Unit, subtitle: String? = null,
    icon: ImageVector? = null, enabled: Boolean = true, mark: Painter? = null,
) {
    val tv = LocalTvEnvironment.current.active
    val colors = MaterialTheme.colorScheme
    val foreground = colors.onSurface.copy(alpha = if (enabled) 1f else .38f)
    val interaction = remember { MutableInteractionSource() }
    val toggle = if (tv) Modifier.tvFocusableSurface(
        shape = ContinuousGlassShape(14.dp), scaleFocused = 1f, enabled = enabled,
        interactionSource = interaction, toggleState = checked, onClick = { change(!checked) },
    ) else Modifier.toggleable(checked, interactionSource = interaction,
        indication = pressIndication(PressFeedback.Row, colors.onSurface),
        enabled = enabled, role = Role.Switch, onValueChange = change)
    Row(Modifier.fillMaxWidth().then(toggle)
        .heightIn(min = if (tv) 52.dp else 48.dp).padding(horizontal = 16.dp, vertical = if (tv) 11.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (icon != null || mark != null) Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
            if (mark != null) Icon(mark, null, Modifier.size(19.dp), tint = foreground)
            else if (icon != null) Icon(icon, null, Modifier.size(19.dp), tint = foreground)
        }
        SettingsLabel(title, subtitle, foreground, Modifier.weight(1f))
        SettingsSwitch(checked, enabled, interaction, change)
    }
}

@Composable
private fun SettingsLabel(title: String, subtitle: String?, foreground: Color, modifier: Modifier, value: String? = null) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontSize = 16.sp, lineHeight = 21.sp, color = foreground)
        if (value != null) Text(value, fontSize = 14.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (subtitle != null) Text(subtitle, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SettingsDivider(withIcon: Boolean = false) {
    HorizontalDivider(Modifier.padding(start = if (withIcon) 49.dp else 16.dp), thickness = Dp.Hairline,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
}

internal object SettingsIcons {
    val Playback by lazy { icon("Play circle", "M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0 M10 7.8l6.4 4.2-6.4 4.2Z") }
    val Lyrics by lazy { icon("Lyrics", "M5 18h-.5A2.5 2.5 0 0 1 2 15.5v-10A2.5 2.5 0 0 1 4.5 3h15A2.5 2.5 0 0 1 22 5.5v10a2.5 2.5 0 0 1-2.5 2.5H11l-6 4Z M7 8h10 M7 13h6") }
    val AutoMix by lazy { icon("AutoMix", "M7 5a2 2 0 1 1-4 0a2 2 0 1 1 4 0 M5 7v1a4 4 0 0 0 4 4h6a4 4 0 0 1 4 4v1 M21 19a2 2 0 1 1-4 0a2 2 0 1 1 4 0") }
    val WavePlus by lazy { icon("Waveform add", "M2 10v4 M5.5 6v12 M9 3v18 M12.5 7v10 M16 9v3 M19 14v7 M15.5 17.5h7") }
    val Plugins by lazy { icon("Puzzle", "M4 4h5a3 3 0 1 1 6 0h5v5a3 3 0 1 1 0 6v5h-5a3 3 0 1 0-6 0H4v-5a3 3 0 1 1 0-6Z") }
    val Transfer by lazy { icon("Transfer", "M3 7h17l-4-4 M21 17H4l4 4") }
    val Sync by lazy { icon("Cloud", "M7 18H6A4.5 4.5 0 0 1 5 9a7 7 0 0 1 13.5 1A4 4 0 0 1 18 18Z") }
    val Logs by lazy { icon("List", "M4 4H20Q22 4 22 6V18Q22 20 20 20H4Q2 20 2 18V6Q2 4 4 4Z M6 8h.1 M6 12h.1 M6 16h.1 M10 8h8 M10 12h8 M10 16h8") }
    val About by lazy { icon("Info", "M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0 M12 7v.5 M10.5 11H12v6 M10.5 17h3") }
    val Attention by lazy { icon("Warning", "M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0 M12 7v6 M12 16.5v.5") }
    val Commit by lazy { icon("Commit", "M6 7a2.5 2.5 0 1 1 0-5a2.5 2.5 0 1 1 0 5 M6 7v10 M6 22a2.5 2.5 0 1 1 0-5a2.5 2.5 0 1 1 0 5 M18 10a2.5 2.5 0 1 1 0-5a2.5 2.5 0 1 1 0 5 M18 10c0 6-9 2-12 7") }
    val Devices = icon("Devices", "M5 17H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h13a2 2 0 0 1 2 2v1 M9 17h2 M10 17v3 M7 20h5 M16 10h4a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2h-4a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2Z M18 18h.01")
    val Diagnostics = icon("Diagnostics", "M2 12h5l3-9 4 18 3-9h5")
    val Document = icon("Document", "M14 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9Z M14 3v6h6 M8 13h8 M8 17h8")
    val FileAdd = icon("Add file", "M14 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9Z M14 3v6h6 M12 11v6 M9 14h6")
    val LinkAdd = icon("Add link", "M9 15l-1.4 1.4a3 3 0 0 1-4.2-4.2l4-4a3 3 0 0 1 4.2 0 M11 9l4-4a3 3 0 0 1 4.2 4.2l-1.3 1.3 M8 13l5-5 M17 14v7 M13.5 17.5h7")
    val Link = icon("Link", "M10 13l4-4 M9 16l-2 2a3 3 0 0 1-4.2-4.2l4-4a3 3 0 0 1 4 0 M15 8l2-2a3 3 0 0 1 4.2 4.2l-4 4a3 3 0 0 1-4 0")
    val ExternalLink = icon("Open link", "M6 18 18 6 M7 6h11v11")
    val Indexes = icon("Indexes", "M3 12h5l2 3h4l2-3h5v7a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1Z M3 12l3-5h12l3 5 M7 4h10")
    val Storage = icon("Storage", "M5 9l2-5h10l2 5 M5 9h14a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2Z M7 15h.01 M11 15h.01")
    val Code = icon("Repository", "M8 6l-6 6 6 6 M16 6l6 6-6 6 M14 4l-4 16")
    val Import = icon("Import", "M12 3v11 M8 10l4 4 4-4 M5 12v7a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-7")
    val Refresh = icon("Refresh", "M20 8a8 8 0 0 0-14-3L3 8 M3 3v5h5 M4 16a8 8 0 0 0 14 3l3-3 M16 16h5v5")
    val Remove = icon("Remove", "M3 6h18 M5 6l1 13a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2l1-13 M9 6V3h6v3 M10 10v7 M14 10v7")
    val Version = icon("Version", "M10 3 8 21 M16 3l-2 18 M4 9h16 M3 15h16")
    val Build = icon("Build", "M5 21l-2-2 10-10 2 2Z M11 7l5 5 3-3-5-5H9Z M18 9l3 3")
    val Person = icon("Developer", "M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z M4 21v-2a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4v2")
    val Web = icon("Website", "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z M3 12h18 M12 3a14 14 0 0 1 0 18 14 14 0 0 1 0-18Z")
    val Box = icon("Release", "M12 3 3 8v8l9 5 9-5V8Z M3 8l9 5 9-5 M12 13v8 M7.5 5.5l9 5")
    val Image = icon("Cover", "M4 4h16a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1Z M3 16l5-5 4 4 3-3 6 6 M16 8h.01")

    private fun icon(name: String, path: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(PathParser().parsePathString(path).toNodes(), stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.7f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    }.build()
}
