// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class PlatformArea { Home, Library, Search }
internal data class PlatformNotice(val title: String, val detail: String, val action: String,
    val target: SettingsPage, val plugin: String? = null)

// A guest or signed-out platform still belongs in the account UI.
internal val PlatformDirectory.localLibraryOnly: Boolean get() = order.all { it in disabled }

/** An empty result set is not evidence of logout or a failed installation. */
internal fun platformNotice(
    area: PlatformArea, installed: List<PluginRecord>, directory: PlatformDirectory, guests: Boolean, wide: Boolean = false,
): PlatformNotice {
    val platforms = installed.filter { record -> record.manifest.sources.any { source ->
        source.requires.any { it !in setOf("playback.audio@1", "lyrics@1", "covers@1", "coda.settingsSync@1") && !it.startsWith("x.") }
    } }
    val order = directory.order
    val blocked = platforms.firstOrNull { record ->
        order.any { record.owns(it.sourceId) && it !in directory.disabled } &&
            ("net" in record.manifest.permissions && "net" !in record.grants.permissions ||
                area == PlatformArea.Search && "search" in record.grants.deniedFeatures)
    }
    return when {
        platforms.isEmpty() && wide -> PlatformNotice("本地音乐", "可播放本地文件和已下载歌曲。添加平台插件以浏览在线内容。", "添加平台插件", SettingsPage.Plugins)
        platforms.isEmpty() -> when (area) {
            PlatformArea.Home -> PlatformNotice("在线推荐", "连接音乐平台即可浏览歌单和排行榜。", "添加平台插件", SettingsPage.Plugins)
            PlatformArea.Search -> PlatformNotice("在线搜索", "连接音乐平台即可搜索歌曲、歌手和专辑。", "添加平台插件", SettingsPage.Plugins)
            PlatformArea.Library -> PlatformNotice("本地音乐", "可播放本地文件和已下载歌曲。", "添加平台插件", SettingsPage.Plugins)
        }
        order.isEmpty() -> PlatformNotice("没有启用的平台", "请检查插件启用状态及来源模式。", "管理插件", SettingsPage.Plugins)
        directory.localLibraryOnly -> PlatformNotice("平台已停用", "在账号管理中启用平台即可继续。", "账号与平台", SettingsPage.Overview)
        blocked != null -> PlatformNotice("尚未授权", "请检查${blocked.manifest.name}的网络和功能权限。", "权限管理", SettingsPage.PluginPermissions, blocked.id)
        area == PlatformArea.Search -> PlatformNotice("没有可用的在线搜索", "当前平台未提供搜索能力。", "管理插件", SettingsPage.Plugins)
        guests -> PlatformNotice("正在使用游客模式", "登录后可查看插件支持的个人歌单和收藏。", "账号与平台", SettingsPage.Overview)
        else -> PlatformNotice("尚未登录", "登录已有平台或在账号管理中启用游客浏览。", "账号与平台", SettingsPage.Overview)
    }
}

@Composable
internal fun PlatformPrompt(accounts: MusicAccounts, area: PlatformArea, fallback: () -> Unit, wide: Boolean = false) {
    if (!RuntimeSafety.mode.extensions) {
        MutedText("当前运行模式已暂停插件，本地音乐仍可使用。")
        return
    }
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val open = LocalPluginAction.current
    val notice = platformNotice(area, installed, accounts.directory, accounts.browsingProviders.isNotEmpty(), wide)
    Text(notice.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    MutedText(notice.detail)
    CodaAction(prominent = true, onClick = { open?.invoke(notice.plugin, notice.target) ?: fallback() }) { Text(notice.action) }
}

internal fun PlatformArea.includesOperation(operation: String): Boolean {
    val capability = operation.substringAfter(" · ").substringBeforeLast('.')
    return when (this) {
        PlatformArea.Home -> capability in discoveryCapabilities && capability != "search@1"
        PlatformArea.Search -> capability == "search@1"
        PlatformArea.Library -> capability == "library@1"
    }
}

/** A failure is relevant only to the affected surface and current installation revision. */
@Composable
internal fun signingRecovery(failed: List<MusicProvider>, area: PlatformArea): PluginRecord? {
    if (failed.isEmpty()) return null
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    for (record in installed) {
        val sources = record.manifest.services.map { it.source }.filter { id ->
            record.owns(id) && failed.any { it.sourceId == id }
        }
        if (sources.isEmpty()) continue
        val state by remember(record.installation, record.revision) { PluginHub.health(record) }.collectAsStateWithLifecycle()
        if (state.recovery.any { (operation, destination) ->
            destination == SettingsPage.PluginService && operation.substringBefore(" · ") in sources &&
                area.includesOperation(operation)
        }) return record
    }
    return null
}

/** Show a single contextual link next to an existing retry action, never a per-provider toast. */
@Composable
internal fun PlatformRecovery(failed: List<MusicProvider>, modifier: Modifier = Modifier, area: PlatformArea = PlatformArea.Search) {
    val open = LocalPluginAction.current ?: return
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val service = signingRecovery(failed, area)
    val record = service ?: installed.firstOrNull { item -> failed.any { item.owns(it.sourceId) } } ?: return
    val state by remember(record.installation, record.revision) { PluginHub.health(record) }.collectAsStateWithLifecycle()
    val failure = state.problems.entries.lastOrNull { entry ->
        area.includesOperation(entry.key) && failed.any { entry.key.startsWith("${it.sourceId} · ") } &&
            (service == null || state.recovery[entry.key] == SettingsPage.PluginService)
    }
    val destination = failure?.let { state.recovery[it.key] }
    val page = when {
        "net" in record.manifest.permissions && "net" !in record.grants.permissions -> SettingsPage.PluginPermissions
        destination == SettingsPage.PluginService && record.manifest.services.isEmpty() -> SettingsPage.PluginDiagnostics
        else -> destination ?: SettingsPage.PluginDiagnostics
    }
    TextButton(modifier = modifier, onClick = { open(record.id, page) }) {
        Text(listOfNotNull(record.manifest.name, failure?.value, page.title).joinToString(" · "))
    }
}
