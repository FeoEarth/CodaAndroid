// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class PlatformArea { Home, Library, Search }
internal data class PlatformNotice(
    @field:androidx.annotation.StringRes val title: Int,
    @field:androidx.annotation.StringRes val detail: Int,
    @field:androidx.annotation.StringRes val action: Int,
    val target: SettingsPage, val plugin: String? = null, val pluginName: String? = null,
)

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
        platforms.isEmpty() && wide -> PlatformNotice(R.string.nav_local_music, R.string.nav_tablet_prompt, R.string.nav_add_plugin, SettingsPage.Plugins)
        platforms.isEmpty() -> when (area) {
            PlatformArea.Home -> PlatformNotice(R.string.nav_home_online, R.string.nav_home_prompt, R.string.nav_add_plugin, SettingsPage.Plugins)
            PlatformArea.Search -> PlatformNotice(R.string.nav_search_online, R.string.nav_search_prompt, R.string.nav_add_plugin, SettingsPage.Plugins)
            PlatformArea.Library -> PlatformNotice(R.string.nav_local_music, R.string.nav_local_prompt, R.string.nav_add_plugin, SettingsPage.Plugins)
        }
        order.isEmpty() -> PlatformNotice(R.string.nav_no_platform, R.string.nav_check_platform, R.string.nav_manage_plugins, SettingsPage.Plugins)
        directory.localLibraryOnly -> PlatformNotice(R.string.nav_disabled_platform, R.string.nav_enable_platform, R.string.nav_accounts, SettingsPage.Overview)
        blocked != null -> PlatformNotice(R.string.nav_unauthorized, R.string.nav_permissions_prompt, R.string.nav_permissions, SettingsPage.PluginPermissions, blocked.id, blocked.manifest.name)
        area == PlatformArea.Search -> PlatformNotice(R.string.nav_no_search, R.string.nav_search_unavailable, R.string.nav_manage_plugins, SettingsPage.Plugins)
        guests -> PlatformNotice(R.string.nav_guest, R.string.nav_guest_prompt, R.string.nav_accounts, SettingsPage.Overview)
        else -> PlatformNotice(R.string.nav_signed_out, R.string.nav_sign_in_prompt, R.string.nav_accounts, SettingsPage.Overview)
    }
}

@Composable
internal fun PlatformPrompt(accounts: MusicAccounts, area: PlatformArea, fallback: () -> Unit, wide: Boolean = false) {
    if (!RuntimeSafety.mode.extensions) {
        MutedText(stringResource(R.string.nav_paused))
        return
    }
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val open = LocalPluginAction.current
    val notice = platformNotice(area, installed, accounts.directory, accounts.browsingProviders.isNotEmpty(), wide)
    Text(stringResource(notice.title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    MutedText(if (notice.pluginName == null) stringResource(notice.detail) else stringResource(notice.detail, notice.pluginName))
    CodaAction(prominent = true, onClick = { open?.invoke(notice.plugin, notice.target) ?: fallback() }) { Text(stringResource(notice.action)) }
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
