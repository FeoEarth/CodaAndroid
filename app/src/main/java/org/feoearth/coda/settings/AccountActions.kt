// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*

/**
 * Only a displayed directory with two distinct platform cards can own an edit session.
 * Moving a platform keeps the session. Closing the menu or losing the second platform
 * forgets it immediately, including when the plugin is later installed again.
 */
@Composable
internal fun rememberPlatformReorder(directory: PlatformDirectory, visible: Boolean = true): MutableState<Boolean>? {
    if (!visible || !directory.canReorder) return null
    return remember { mutableStateOf(false) }
}

@Composable
internal fun PlatformReorderButton(editing: MutableState<Boolean>?, done: String = "完成") {
    if (editing == null) return
    TextButton(onClick = { editing.value = !editing.value }) { Text(if (editing.value) done else "排序") }
}

@Composable
internal fun PlatformLoginAction(
    title: String, provider: MusicProvider?, busy: Boolean,
    login: (MusicProvider) -> Unit, addPlugin: () -> Unit,
) {
    if (!RuntimeSafety.mode.extensions) {
        SettingsLine(title, icon = PlayerIcons.AddAccount, enabled = false, subtitle = PAUSED_SETTING)
        SettingsLine("管理平台插件", icon = SettingsIcons.Plugins, action = addPlugin)
    } else if (provider != null) {
        SettingsLine(title, icon = PlayerIcons.AddAccount, enabled = !busy, accent = true) { login(provider) }
    } else {
        SettingsLine("添加平台插件", icon = SettingsIcons.FileAdd, accent = true, action = addPlugin)
    }
}
