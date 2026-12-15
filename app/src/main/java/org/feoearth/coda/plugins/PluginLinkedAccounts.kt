// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*

@Composable
internal fun PluginLinkedAccounts(record: PluginRecord, model: CodaModel) {
    var login by remember { mutableStateOf<MusicProvider?>(null) }
    for (source in record.manifest.sources) {
        val profile = record.logins.filter { it.source == source.id }
        val provider = MusicProvider.of(source.id)
        val enabled = record.owns(source.id) && record.modes[source.id] == SourceMode.Enabled
        val canLogin = enabled && MusicPlatformCapabilities.supports(provider, PlatformCapability.Login)
        if (!canLogin && profile.isEmpty()) continue
        val active = record.active(source.id)
        SettingsSection("${source.name} · 账号", footer = when {
            !enabled -> "请先启用此来源。"
            profile.isNotEmpty() && active == null -> "插件账号已保留。选择一个账号，允许当前版本恢复该会话。"
            else -> null
        }) {
            profile.forEach { item ->
                val current = active == item.account
                SettingsLine(item.name, if (current) "当前账号" else "使用", enabled = enabled && !current && !model.musicAccounts.busy,
                    subtitle = item.account, accent = !current) { model.switchMusicAccount(provider, item.account) }
            }
            if (canLogin) SettingsLine(if (profile.isEmpty()) "登录账号" else "添加账号", accent = true,
                enabled = !model.musicAccounts.busy) { login = provider }
        }
    }
    login?.let { provider ->
        AccountSignInDialog(model, provider, addOnly = true) { login = null }
    }
}
