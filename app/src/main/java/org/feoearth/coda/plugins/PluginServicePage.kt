// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun PluginServicePage(record: PluginRecord, accounts: MusicAccounts, workspace: PluginWorkspace) {
    record.manifest.services.forEach { service ->
        key(record.installation, record.digest, record.revision, record.grants, record.selected, service, record.services[service.id]) {
            ServiceSettings(record, service, accounts, workspace)
        }
    }
}

@Composable
private fun ServiceSettings(
    record: PluginRecord, spec: ServiceSpec, accounts: MusicAccounts, workspace: PluginWorkspace,
) {
    val intake = workspace.intake
    val services = PluginHub.services
    val saved = record.services[spec.id]
    val preferred = services.recommendations[spec]
    val source = record.manifest.sources.single { it.id == spec.source }
    val network = "net" in record.grants.permissions && record.allowsHost(spec.target.host)
    val supportsLogin = "auth@1" in source.requires
    val account = record.active(spec.source)?.takeIf { supportsLogin && record.login(spec.source, it) != null }
    var endpoint by remember { mutableStateOf(saved?.endpoint ?: preferred ?: spec.preset.orEmpty()) }
    val url = remember(endpoint) { signerEndpoint(endpoint)?.toString() }
    val draft = remember(endpoint) {
        ServiceDraft(url, saved, services.recommendations.hasMigration(spec, url))
    }
    val same = draft.same
    val challenges = same?.challenges?.state?.collectAsStateWithLifecycle()?.value.orEmpty()
    val required = challenges.isNotEmpty()
    val status = draft.status(required)
    val idle = intake.progress == null
    val networkAllowed = remember(record, url) {
        network && (url == null || record.allowsService(same ?: ServiceBinding(spec, record.digest, url, null)))
    }
    val canGrant = url != null && record.owns(spec.source) && networkAllowed

    SettingsSection("${source.name} · ${spec.protocol}", footer = when {
        url == null -> stringResource(R.string.signing_invalid)
        saved != null && same == null -> stringResource(R.string.signing_switch)
        else -> null
    }) {
        if (saved != null) {
            SettingsLine(stringResource(R.string.signing_saved_address),
                stringResource(when {
                    saved.token != null -> R.string.signing_token_stored
                    services.recommendations.hasMigration(spec, saved.endpoint) -> R.string.signing_bundled
                    else -> R.string.signing_no_token
                }),
                subtitle = saved.endpoint, enabled = idle, accent = same == null,
                action = if (same == null) ({ endpoint = saved.endpoint }) else null)
            SettingsDivider()
        }
        listOfNotNull(preferred, spec.preset).distinct().forEach { address ->
            SettingsLine(stringResource(if (address == preferred) R.string.signing_recommended else R.string.signing_preset),
                value = if (url == address) stringResource(R.string.signing_selected) else null,
                subtitle = address, enabled = idle, accent = true) { endpoint = address }
            SettingsDivider()
        }
        SettingsInput(endpoint, { endpoint = it }, stringResource(R.string.signing_address),
            enabled = idle, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
    }
    key(draft) { ServiceTokenInput(draft, challenges, idle) }
    SettingsSection(stringResource(R.string.signing_access), footer = if (supportsLogin || draft.grants.isNotEmpty())
        stringResource(R.string.signing_risk) else null) {
        SettingsLine(stringResource(R.string.signing_target), subtitle = spec.target.toString())
        SettingsDivider()
        SettingsToggle(stringResource(R.string.signing_anonymous), draft.anonymous, { draft.anonymous = it },
            subtitle = stringResource(R.string.signing_anonymous_note), enabled = idle && (canGrant || draft.anonymous))
        if (supportsLogin && account == null) {
            SettingsDivider()
            SettingsLine(stringResource(R.string.signing_account), subtitle = stringResource(R.string.signing_login))
        }
        (listOfNotNull(account) + same?.accounts.orEmpty()).distinct().forEach { id ->
            val name = accounts.saved.firstOrNull { it.provider.sourceId == spec.source && it.id == id }?.nickname
            SettingsDivider()
            SettingsToggle(listOfNotNull(name, id).joinToString(" · "), id in draft.grants,
                change = { draft.grants = if (it) draft.grants + id else draft.grants - id },
                enabled = idle && ((canGrant && id == account) || id in draft.grants),
                subtitle = stringResource(if (id == account) R.string.signing_current else R.string.signing_inactive))
        }
    }
    if (!record.owns(spec.source) || !networkAllowed) SettingsSection {
        if (!record.owns(spec.source)) SettingsLine(stringResource(R.string.signing_enable), action = { workspace.open(record.id) })
        else SettingsLine(stringResource(R.string.signing_permissions),
            subtitle = stringResource(R.string.signing_allow, spec.target.host), accent = true) {
            workspace.open(record.id, SettingsPage.PluginPermissions)
        }
    }

    val save = stringResource(R.string.signing_save)
    val unchanged = status == ServiceDraft.Status.Unchanged
    val hint = status.hint?.let { stringResource(it) }
    SettingsSection(footer = when {
        hint != null -> hint
        unchanged && !draft.anonymous && draft.grants.isEmpty() -> stringResource(R.string.signing_no_access)
        unchanged && !required -> stringResource(R.string.signing_retry)
        else -> null
    }) {
        if (draft.switching) {
            SettingsToggle(stringResource(R.string.signing_confirm_switch), draft.confirmed,
                { draft.confirmed = it }, subtitle = url, enabled = idle)
            SettingsDivider()
        }
        SettingsLine(if (unchanged) stringResource(R.string.signing_saved) else save, subtitle = url,
            enabled = idle && status == ServiceDraft.Status.Ready, accent = true) {
            // Reject a click delivered before the new URL has recomposed the draft.
            if (intake.progress != null || signerEndpoint(endpoint)?.toString() != draft.address) return@SettingsLine
            val command = draft.prepare(services, record, spec) ?: return@SettingsLine
            intake.change(save, after = { draft.input("") }, command = command)
        }
    }
    ServiceDiagnostics(record, spec, url, networkAllowed, intake)
}

@Composable
private fun ServiceTokenInput(draft: ServiceDraft, challenges: Map<String?, Boolean>, idle: Boolean) {
    val stored = draft.same?.token != null
    val required = challenges.isNotEmpty()
    val edit = draft.edit
    SettingsSection(footer = when (edit) {
        TokenEdit.Clear -> stringResource(if (draft.supportsBundled) R.string.signing_restore_note else R.string.signing_clear_note)
        TokenEdit.Replace -> stringResource(if (draft.supportsBundled && !stored && !required)
            R.string.signing_bundled_note else R.string.signing_token_note)
        TokenEdit.Keep -> null
    }) {
        if (required) {
            val reason = stringResource(if (challenges.containsValue(true)) R.string.diag_token_rejected else R.string.diag_token_required)
            val scopes = listOfNotNull(
                if (null in challenges) stringResource(R.string.signing_anonymous) else null,
                if (challenges.keys.any { it != null }) stringResource(R.string.signing_account) else null,
            ).joinToString(" / ")
            SettingsLine("HTTP 401 · $reason", subtitle = "$scopes\n${stringResource(R.string.signing_required_note)}")
            SettingsDivider()
        }
        if (stored) {
            val labels = TokenEdit.entries.associateWith {
                stringResource(if (it == TokenEdit.Clear && draft.supportsBundled) R.string.signing_restore_bundled else it.label)
            }
            SettingsChoice(stringResource(R.string.signing_saved_token), edit, TokenEdit.entries, { labels.getValue(it) }) {
                if (idle && it != draft.edit) draft.choose(it)
            }
        }
        if (edit == TokenEdit.Replace) SettingsInput(draft.token, draft::input,
            stringResource(when {
                required || stored -> R.string.signing_required
                draft.supportsBundled -> R.string.signing_manual_override
                else -> R.string.signing_optional
            }),
            enabled = idle && draft.address != null,
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password), visual = PasswordVisualTransformation())
    }
}

@Composable
private fun ServiceDiagnostics(record: PluginRecord, spec: ServiceSpec, url: String?, network: Boolean, intake: PluginIntake) {
    val selected = PluginHub.services.selection(record, spec)
    val state by remember(record.revision, record.installation) { PluginHub.health(record) }.collectAsStateWithLifecycle()
    val last = state.events.lastOrNull { it.serviceId == spec.id }
    val remove = stringResource(R.string.signing_remove)
    SettingsSection {
        SettingsLine(stringResource(R.string.signing_route), subtitle = "POST ${spec.route}")
        if (selected != null && selected.endpoint == url) {
            SettingsDivider()
            SettingsLine(stringResource(R.string.signing_last), stringResource(when {
                last == null || selected !== record.services[spec.id] -> R.string.signing_unknown
                last.stage == "完成" && last.reason == null && last.status in 200..299 -> R.string.signing_success
                else -> R.string.signing_failed
            }), subtitle = last?.let { event ->
                listOfNotNull(event.status?.let { "HTTP $it" }, event.reason).joinToString(" · ").ifEmpty { null }
            })
            SettingsDivider()
            SettingsLine(stringResource(R.string.signing_tls), enabled = network && intake.progress == null,
                subtitle = stringResource(R.string.signing_tls_note)) { intake.verifyService(record, selected) }
        }
        record.services[spec.id]?.takeIf { it.endpoint == url }?.let { saved ->
            SettingsDivider()
            SettingsLine(remove, subtitle = stringResource(R.string.signing_remove_note, saved.endpoint),
                enabled = intake.progress == null) {
                intake.change(remove) { PluginHub.services.remove(record, spec) }
            }
        }
    }
}
