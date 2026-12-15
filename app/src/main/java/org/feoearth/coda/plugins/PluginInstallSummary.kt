// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/** Summarize the actual selected grants, including per-plugin edits. Never list host names on the first screen. */
@Composable
internal fun InstallSummary(selected: List<PluginDecision>) {
    val context = LocalContext.current
    val separator = stringResource(R.string.network_separator)
    val proposed = selected.filter { it.enable && (it.item.previous == null || it.grants != it.item.defaults) }
    val updates = selected.filter { it.item.previous != null }
    val permissions = buildSet {
        for (choice in proposed) {
            val grants = choice.grants
            grants.permissions.mapTo(this, ::permissionResource)
            if (grants.loginPage) add(R.string.network_login_page)
            if ("*" in grants.hosts) add(R.string.network_all_domains)
            if (grants.addresses.values.any { it.localIp != null }) add(R.string.install_local)
            if (grants.addresses.values.any { it.credentials }) add(R.string.network_credentials)
            for (feature in PluginHub.activeFeatures(choice.item.manifest) - grants.deniedFeatures) {
                featureNames[feature]?.let { add(it) }
            }
        }
    }
    val notes = buildList {
        if (proposed.isNotEmpty()) add(R.string.install_trust)
        if (proposed.any { it.grants.dynamicMedia }) add(R.string.install_media_note)
        if (proposed.any { choice -> choice.grants.addresses.values.any {
                it.cleartext == true || it.audio == true && !it.target.isHttps
            } }) add(R.string.install_http_note)
        if (proposed.any { "ui.web" in it.grants.permissions }) add(R.string.install_web_note)
        if (updates.any { it.item.identical == null && it.item.previous?.logins?.isNotEmpty() == true })
            add(R.string.install_accounts_note)
        if (selected.any { it.item.manifest.services.isNotEmpty() && it.item.identical == null })
            add(R.string.install_service_note)
    }
    SettingsSection(footer = notes.joinToString("\n") { context.getString(it) }.ifEmpty { null }) {
        if (proposed.isNotEmpty()) {
            SettingsLine(stringResource(R.string.install_allow), subtitle = permissions.joinToString(separator) {
                context.getString(it)
            }.ifEmpty { context.getString(R.string.network_none) })
        }
        if (updates.isNotEmpty()) {
            val changedPublisher = updates.any { !it.item.samePublisher && it.item.identical == null }
            SettingsLine(stringResource(R.string.install_update), subtitle = stringResource(
                if (changedPublisher) R.string.install_changed_publisher else R.string.install_update_note))
        }
        if (selected.none { it.enable }) SettingsLine(stringResource(R.string.install_inactive_note))
    }
    val interactive = selected.filter { choice ->
        choice.enable && choice.item.previous == null && choice.item.manifest.extensions.interactiveLogin &&
            "ui.web" in choice.grants.permissions && "net" in choice.grants.permissions &&
            choice.item.manifest.sources.any { "auth@1" in it.requires }
    }
    if (interactive.isNotEmpty()) SettingsSection {
        SettingsToggle(stringResource(R.string.network_login_page), interactive.all { it.grants.loginPage },
            change = { allowed -> interactive.forEach { it.grants = it.grants.copy(loginPage = allowed) } },
            subtitle = interactive.joinToString(separator) { it.item.manifest.name } + "\n" +
                stringResource(R.string.network_login_note))
    }
    if (proposed.any { "net" in it.grants.permissions }) ReviewNetworkPolicy()
}
