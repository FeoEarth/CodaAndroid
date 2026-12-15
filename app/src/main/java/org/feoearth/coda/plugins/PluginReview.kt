// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

private val pluginCapabilityNames = mapOf(
    "search@1" to "搜索", "songs@1" to "歌曲信息", "playback.audio@1" to "播放音源",
    "reports@1" to "听歌上报", "lyrics@1" to "歌词", "auth@1" to "登录",
    "library@1" to "我的音乐", "catalog@1" to "歌单、专辑与歌手",
    "recommendations@1" to "推荐", "explore@1" to "发现", "mutations@1" to "收藏与编辑",
    "covers@1" to "封面（仅识别）", "coda.home@1" to "首页", "coda.charts@1" to "排行榜",
    "coda.browse@1" to "浏览", "coda.comments@1" to "评论", "coda.cloud@1" to "云盘",
    "coda.stats@1" to "听歌统计", "coda.settingsSync@1" to "设置同步（仅识别）",
)

internal fun pluginPermissionName(name: String): String = when (name) {
    "net" -> "访问网络和 Cookie"
    "storage" -> "在本机保存数据"
    "secrets" -> "保存并读取插件凭证"
    "ui.web" -> "打开网页登录窗口"
    "files.pick" -> "读取你选择的文件"
    else -> name
}

internal fun pluginCapabilities(ids: Collection<String>) =
    ids.joinToString("、") { pluginCapabilityNames[it] ?: it }

@Composable
internal fun PluginNote(text: String, warning: Boolean = false) {
    Text(text, fontSize = 13.sp, lineHeight = 19.sp,
        color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun PluginIdentity(
    manifest: PluginManifest,
    digest: String,
    signedBy: String?,
    origin: String,
    indexUrl: String?,
) {
    SettingsSection("插件信息") {
        SettingsLine(manifest.name, manifest.version, subtitle = listOfNotNull(manifest.id, manifest.author).joinToString(" · "))
        manifest.description?.let { SettingsLine("说明", subtitle = it) }
        if (manifest.secrets.isNotEmpty()) SettingsLine(stringResource(R.string.network_permission_secrets),
            subtitle = manifest.secrets.joinToString(stringResource(R.string.network_separator)))
        SettingsDivider()
        SettingsLine("来源", subtitle = origin)
        indexUrl?.let { SettingsLine("插件源", subtitle = it) }
        manifest.updateURL?.let { SettingsLine("更新地址", subtitle = it) }
        SettingsDivider()
        SettingsLine("签名", subtitle = signedBy?.let { "签名密钥 $it" } ?: "未签名")
    }
    if (manifest.services.isNotEmpty()) SettingsSection(stringResource(R.string.install_service)) {
        manifest.services.forEach { SettingsLine(it.protocol, subtitle = it.description) }
    }
    SelectionContainer {
        Text("SHA-256  $digest", fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

internal fun pluginChanges(old: PluginManifest, next: PluginManifest): List<String> = buildList {
    fun change(label: String, before: Set<String>, after: Set<String>) {
        (after - before).takeIf { it.isNotEmpty() }?.let { add("新增$label　${it.joinToString("、")}") }
        (before - after).takeIf { it.isNotEmpty() }?.let { add("移除$label　${it.joinToString("、")}") }
    }
    change("权限", old.permissions.map(::pluginPermissionName).toSet(), next.permissions.map(::pluginPermissionName).toSet())
    change("域名", old.hosts, next.hosts)
    change("网络目标", old.extensions.network.declared, next.extensions.network.declared)
    change("本地地址", old.extensions.network.local, next.extensions.network.local)
    change("明文音频", old.extensions.network.audio, next.extensions.network.audio)
    val hints = next.extensions.network.inferred - old.extensions.network.inferred
    if (hints.isNotEmpty()) add("脚本新增地址提示　${hints.joinToString("、")}")
    change("签名服务", old.services.map { it.description }.toSet(), next.services.map { it.description }.toSet())
    change("密钥名称", old.secrets, next.secrets)
    change("平台", old.sources.map { it.id }.toSet(), next.sources.map { it.id }.toSet())
    next.sources.forEach { source ->
        val before = old.sources.firstOrNull { it.id == source.id } ?: return@forEach
        change("${source.id} 功能", before.requires, source.requires)
    }
    if (old.extensions.interactiveLogin != next.extensions.interactiveLogin) {
        add(if (next.extensions.interactiveLogin) "新增交互登录页面" else "移除交互登录页面")
    }
    if (old.updateURL != next.updateURL) add("更新地址已更改")
}
