// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val featureNames = mapOf(
    "search" to R.string.network_search, "playback" to R.string.network_playback, "lyrics" to R.string.network_lyrics, "mutations" to R.string.network_mutations,
    "reports" to R.string.network_reports, "upload" to R.string.network_upload, "prefetch" to R.string.network_prefetch,
    "automatic" to R.string.network_automatic, "probe" to R.string.network_probe, "download" to R.string.network_download,
)

internal fun permissionResource(name: String): Int = when (name) {
    "net" -> R.string.network_permission_net
    "storage" -> R.string.network_permission_storage
    "secrets" -> R.string.network_permission_secrets
    "ui.web" -> R.string.network_permission_web
    "files.pick" -> R.string.network_permission_files
    else -> error("Unknown manifest permission")
}

internal fun Context.permissionLabel(name: String) = getString(permissionResource(name))

@Composable
internal fun PluginDisclosure(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsSection {
        SettingsLine(title, stringResource(if (expanded) R.string.network_collapse else R.string.install_expand),
            subtitle = subtitle, accent = true) { expanded = !expanded }
    }
    if (expanded) content()
}

@Composable
internal fun PluginPermissionEditor(
    manifest: PluginManifest,
    features: Set<String>,
    grants: PluginGrants,
    blocked: List<String> = emptyList(),
    update: (PluginGrants) -> Unit,
) {
    val context = LocalContext.current
    val connected = "net" in grants.permissions
    SettingsSection(stringResource(R.string.network_manifest), footer = if ("net" in manifest.permissions)
        stringResource(R.string.network_manifest_note) else null) {
        if (manifest.permissions.isEmpty()) SettingsLine(stringResource(R.string.network_manifest_empty))
        manifest.permissions.forEach { name ->
            val subtitle = when (name) {
                "ui.web" -> stringResource(R.string.network_web_note)
                "files.pick" -> stringResource(R.string.network_files_note)
                else -> null
            }
            SettingsToggle(context.permissionLabel(name), name in grants.permissions, change = { allow ->
                update(grants.withPermission(name, allow))
            }, subtitle = subtitle)
        }
        if ((manifest.extensions.interactiveLogin || grants.loginPage) &&
            "ui.web" in grants.permissions && connected && manifest.sources.any { "auth@1" in it.requires }) {
            val supported by produceState<Boolean?>(null) {
                if (RuntimeSafety.mode.extensions) value = withContext(Dispatchers.Default) { PluginLoginPage.supported() }
            }
            SettingsToggle(stringResource(R.string.network_login_page), grants.loginPage,
                change = { update(grants.copy(loginPage = it)) }, subtitle = stringResource(when (supported) {
                    true -> R.string.network_login_note
                    false -> R.string.network_login_unavailable
                    null -> if (RuntimeSafety.mode.extensions) R.string.network_web_check else R.string.network_login_note
                }))
        }
        if ("net" in manifest.permissions && ("playback" in features || grants.dynamicMedia)) {
            SettingsToggle(stringResource(R.string.install_dynamic_media), grants.dynamicMedia,
                change = { update(grants.copy(dynamicMedia = it)) }, subtitle = stringResource(R.string.install_media_note),
                enabled = connected && "playback" !in grants.deniedFeatures)
        }
    }
    if (features.isNotEmpty()) SettingsSection(stringResource(R.string.network_calls), footer = stringResource(R.string.network_calls_note)) {
        features.forEach { feature ->
            SettingsToggle(featureNames[feature]?.let { stringResource(it) } ?: feature, feature !in grants.deniedFeatures,
                change = { update(grants.withFeature(feature, it)) })
        }
    }
    if ("net" in manifest.permissions) {
        val status = buildList {
            if (blocked.isNotEmpty()) add(context.getString(R.string.network_pending, blocked.size))
            if ("*" in grants.hosts) add(context.getString(R.string.network_all_domains))
            if (grants.addresses.values.any { it.localIp != null }) add(context.getString(R.string.install_local))
            if (grants.addresses.values.any { it.cleartext == true }) add(context.getString(R.string.network_http_allowed))
            if (grants.addresses.values.any { it.credentials }) add(context.getString(R.string.network_credentials))
        }
        PluginDisclosure(stringResource(R.string.install_advanced_network),
            status.joinToString(stringResource(R.string.network_separator)).ifEmpty { null }) {
            AdvancedNetworkPermissions(manifest, features, grants, blocked, update)
        }
    }
}

@Composable
private fun AdvancedNetworkPermissions(
    manifest: PluginManifest, features: Set<String>, grants: PluginGrants, blocked: List<String>,
    update: (PluginGrants) -> Unit,
) {
    val enabled = "net" in grants.permissions
    ReviewNetworkPolicy()
    SettingsSection(stringResource(R.string.network_permissions), footer = stringResource(R.string.network_host_note)) {
        SettingsLine(stringResource(R.string.install_public_network), accent = true,
            subtitle = stringResource(R.string.install_public_note)) { update(grants.withDeclaredNetwork(manifest)) }
        if (manifest.hosts.isEmpty()) SettingsLine(stringResource(R.string.network_no_hosts))
        manifest.hosts.forEach { host ->
            if (host != "*" && SourceAddresses.localName(host)) {
                SettingsLine(host, subtitle = stringResource(R.string.network_host_local))
                return@forEach
            }
            SettingsToggle(if (host == "*") stringResource(R.string.network_all_domains) else host, enabled && host in grants.hosts, change = { allow ->
                val changed = grants.copy(hosts = grants.hosts.checked(host, allow))
                update(if (allow) changed else changed.copy(addresses = grants.addresses.mapValues { (_, rule) ->
                    if (setOf(host).coversHost(rule.target.host)) AddressGrant.deny(rule.origin) else rule
                }))
            }, enabled = enabled)
        }
    }
    if (enabled) NetworkAddressEditor(grants.addresses, manifest.extensions.network, blocked, "playback" in features,
        onChange = { update(grants.copy(addresses = grants.addresses.changed(it))) },
        onRemove = { update(grants.copy(addresses = grants.addresses - it)) }, initiallyExpanded = true)
}
