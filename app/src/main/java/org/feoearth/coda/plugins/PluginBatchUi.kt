// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp

@Composable
internal fun PluginBatchPage(batch: PluginBatch, modifier: Modifier, inset: Dp, bottom: Dp) {
    LaunchedEffect(batch.id) { pluginResult(null, PluginStage.Review, "shown") }
    val pages = rememberSaveableStateHolder()
    val decision = batch.current
    pages.SaveableStateProvider(decision?.let { "review:${it.item.manifest.id}" } ?: "list") {
        if (decision == null) BatchOverview(batch, modifier, inset, bottom)
        else PluginForm(modifier, inset, bottom) { ReviewPackage(batch, decision) }
    }
}

@Composable
private fun BatchOverview(batch: PluginBatch, modifier: Modifier, inset: Dp, bottom: Dp) {
    val selected = batch.selected
    SettingsList(modifier, inset, bottom) {
        item {
            SettingsSection {
                val all = selected.size == batch.items.size
                SettingsLine(stringResource(if (all) R.string.install_clear else R.string.install_all),
                    "${selected.size} / ${batch.items.size}", accent = true) {
                    batch.decisions.forEach { it.included = !all }
                }
            }
        }
        itemsIndexed(batch.decisions, key = { _, choice -> choice.item.manifest.id }) { index, choice ->
            SettingsSection {
                SettingsToggle(choice.item.manifest.name, choice.included, { choice.included = it },
                    subtitle = packageSummary(choice.item))
                SettingsDivider()
                SettingsLine(stringResource(R.string.install_adjust), value = stringResource(
                    if (choice.enable) R.string.install_enabled else R.string.install_disabled),
                    enabled = choice.included, kind = SettingsRowKind.Page) { batch.editing = index }
            }
        }
        if (selected.isNotEmpty()) {
            item { InstallSummary(selected) }
            item {
                PluginDisclosure(stringResource(R.string.install_customize)) {
                    BulkPermissions(batch)
                    SettingsSection {
                        SettingsLine(stringResource(R.string.install_individual), kind = SettingsRowKind.Page) {
                            batch.choose(InstallMode.Individual)
                        }
                        SettingsLine(stringResource(R.string.install_enable_selected)) { batch.choose(InstallMode.Enable) }
                    }
                }
            }
        }
        item { ConfirmPackages(batch) }
    }
}

@Composable
private fun BulkPermissions(batch: PluginBatch) {
    val context = LocalContext.current
    val editable = batch.selected.filter { it.item.identical == null }
    val names = editable.flatMap { it.item.manifest.permissions }.distinct()
    if (names.isEmpty()) return
    SettingsSection(stringResource(R.string.network_bulk), footer = stringResource(R.string.network_bulk_note)) {
        if ("net" in names) SettingsLine(stringResource(R.string.install_public_network), accent = true,
            subtitle = stringResource(R.string.install_public_note)) { batch.grantDeclaredNetwork() }
        names.forEachIndexed { i, name ->
            val group = editable.filter { name in it.item.manifest.permissions }
            val count = group.count { name in it.grants.permissions }
            if (i > 0) SettingsDivider()
            val subtitle = when (name) {
                "files.pick" -> stringResource(R.string.network_files_note)
                "ui.web" -> stringResource(R.string.network_bulk_web)
                "net" -> stringResource(R.string.network_bulk_scope)
                else -> null
            }
            SettingsToggle("${context.permissionLabel(name)}  $count/${group.size}", count == group.size,
                { batch.permit(name, it) }, subtitle)
        }
    }
}

@Composable
private fun packageSummary(item: PreparedPlugin): String {
    val context = LocalContext.current
    val separator = stringResource(R.string.network_separator)
    val signature = stringResource(if (item.staged.signedBy == null) R.string.install_unsigned else R.string.install_signed)
    val old = item.previous
    return buildList {
        add("${old?.let { it.manifest.version + " → " }.orEmpty()}${item.manifest.version} · $signature")
        if (old != null && !item.samePublisher) add(context.getString(R.string.install_origin_changed))
        if (item.additions.isNotEmpty()) add(context.getString(R.string.install_added,
            item.additions.joinToString(separator) { context.getString(it) }))
        if (item.takeover.isNotEmpty()) add(context.getString(R.string.install_other_owner))
        item.manifest.sources.mapNotNull { it.enableNotice }.distinct().forEach(::add)
    }.joinToString("\n")
}

@Composable
private fun ReviewPackage(batch: PluginBatch, choice: PluginDecision) {
    val item = choice.item
    val pkg = item.staged
    val m = item.manifest
    val single = batch.items.size == 1
    val context = LocalContext.current
    SettingsSection(if (single) null else "${batch.editing + 1} / ${batch.items.size}") {
        SettingsLine(m.name, subtitle = packageSummary(item))
        if (!single || item.previous?.enabled == false) {
            SettingsToggle(stringResource(R.string.install_enable_after), choice.enable, { choice.enable = it })
        }
        if (choice.enable && item.takeover.isNotEmpty()) {
            SettingsToggle(stringResource(R.string.install_takeover), choice.confirmedOwner, { choice.confirmedOwner = it },
                subtitle = item.takeover.entries.joinToString("\n") { context.getString(R.string.install_owner, it.key, it.value) })
        }
    }
    InstallSummary(listOf(choice))
    if (item.identical == null && choice.enable) {
        PluginDisclosure(stringResource(R.string.install_customize)) {
            PluginPermissionEditor(m, PluginHub.activeFeatures(m), choice.grants) { choice.grants = it }
        }
    }
    PluginDisclosure(stringResource(R.string.install_package_details)) {
        PluginSources(m, if (choice.enable) item.modes else null)
        PluginIdentity(m, pkg.digest, pkg.signedBy, pkg.origin, pkg.indexUrl)
        item.previous?.let { old ->
            val changes = remember(item) { pluginChanges(old.manifest, m) }
            if (changes.isNotEmpty()) SettingsSection(stringResource(R.string.install_diff)) {
                changes.forEach { SettingsLine(it) }
            }
        }
    }
    if (single) ConfirmPackages(batch)
    else SettingsSection {
        SettingsLine(stringResource(if (batch.mode == InstallMode.Individual) R.string.install_continue else R.string.network_done),
            accent = true, enabled = !choice.enable || item.takeover.isEmpty() || choice.confirmedOwner) { batch.next() }
        SettingsDivider()
        SettingsLine(stringResource(R.string.install_skip)) { batch.next(skip = true) }
        SettingsLine(stringResource(R.string.network_cancel)) { batch.result.complete(null) }
    }
}

@Composable
private fun ConfirmPackages(batch: PluginBatch) {
    val issue = batch.issue
    val count = batch.selected.size
    val active = batch.selected.count { it.enable }
    val update = batch.updating
    val only = stringResource(if (update) R.string.install_update_only else R.string.install_only)
    val title = when {
        active == 0 -> only
        active == count -> stringResource(if (update) R.string.install_update_on else R.string.install_on)
        else -> stringResource(if (update) R.string.install_update_some else R.string.install_some, count, active)
    }
    SettingsSection(footer = issue?.let { stringResource(it.message, it.name.orEmpty()) }) {
        SettingsLine(title, value = if (count > 1 && (active == count || active == 0))
            stringResource(R.string.network_address_count, count) else null,
            enabled = issue == null, accent = true) { batch.confirm() }
        if (active > 0) {
            SettingsDivider()
            SettingsLine(only, subtitle = stringResource(R.string.install_inactive_note)) {
                batch.confirm(installOnly = true)
            }
        }
        SettingsDivider()
        SettingsLine(stringResource(R.string.network_cancel)) { batch.result.complete(null) }
    }
}
