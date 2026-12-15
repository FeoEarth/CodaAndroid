// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

internal val HttpPolicy.modeLabel: Int get() = when (this) {
    HttpPolicy.Strict -> R.string.simple_network_strict
    HttpPolicy.Granted -> R.string.network_auto
    HttpPolicy.Compatible -> R.string.network_http_compatible
}

internal val HttpPolicy.modeNote: Int get() = when (this) {
    HttpPolicy.Strict -> R.string.network_strict_note
    HttpPolicy.Granted -> R.string.simple_network_auto_note
    HttpPolicy.Compatible -> R.string.network_compatible_note
}

// Review never changes global policy. Explain overrides that affect this decision.
@Composable
internal fun ReviewNetworkPolicy() {
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    if (options.http == HttpPolicy.Granted && options.audio) return
    SettingsSection {
        if (options.http != HttpPolicy.Granted) {
            SettingsLine(stringResource(options.http.modeLabel), subtitle = stringResource(options.http.modeNote))
        }
        if (options.http != HttpPolicy.Strict && !options.audio) SettingsLine(stringResource(R.string.network_audio_blocked))
    }
}

@Composable
internal fun NetworkAddressEditor(
    addresses: AddressBook, targets: NetworkTargets = NetworkTargets(), pending: List<String> = emptyList(),
    canPlay: Boolean, onChange: (AddressGrant) -> Unit, onRemove: (String) -> Unit,
    initiallyExpanded: Boolean = false,
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    val suggestion = remember(input) { networkOrigin(input) }
    var draft by remember { mutableStateOf<String?>(null) }
    val entries = remember(pending, targets, addresses, draft) {
        (pending + targets.all + addresses.keys + listOfNotNull(draft)).distinct()
    }
    var expanded by remember(initiallyExpanded) { mutableStateOf(initiallyExpanded) }
    var selected by remember { mutableStateOf<String?>(null) }
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    SettingsSection(stringResource(R.string.network_addresses), footer = if (expanded)
        stringResource(R.string.network_address_scope) else null) {
        if (!initiallyExpanded) {
            SettingsLine(stringResource(if (expanded) R.string.network_collapse_addresses else R.string.network_manage_addresses),
                stringResource(R.string.network_address_count, entries.size), accent = true) { expanded = !expanded }
        }
        if (expanded) {
            for (origin in entries) {
                val url = remember(origin) { networkOrigin(origin) } ?: continue
                val rule = addresses[origin]
                val label = when {
                    origin in pending -> stringResource(R.string.network_recently_blocked)
                    origin in targets.local -> stringResource(R.string.network_declared_local)
                    origin in targets.audio -> stringResource(R.string.network_declared_audio)
                    origin in targets.declared -> stringResource(R.string.network_declared)
                    origin in targets.inferred -> stringResource(R.string.network_hint)
                    rule == null -> stringResource(R.string.network_select_scope)
                    else -> stringResource(R.string.network_saved)
                }
                if (!initiallyExpanded || origin != entries.first()) SettingsDivider()
                SettingsLine(origin, if (selected == origin) stringResource(R.string.network_collapse) else stringResource(R.string.network_edit), subtitle = buildList {
                    add(label)
                    if (rule != null) {
                        rule.publicAccess?.let { add(if (it) context.getString(R.string.network_public_allowed) else context.getString(R.string.network_public_denied)) }
                        rule.localIp?.let { add(context.getString(R.string.network_local_ip, it)) }
                        rule.cleartext?.let { add(if (it) context.getString(R.string.network_http_allowed) else context.getString(R.string.network_http_denied)) }
                        rule.audio?.let { add(if (it) context.getString(R.string.network_audio_allowed) else context.getString(R.string.network_audio_denied)) }
                        if (rule.credentials) add(context.getString(R.string.network_credentials))
                    }
                    if ((rule?.localIp != null || SourceAddresses.localName(url.host)) && !options.local ||
                        !url.isHttps && options.http == HttpPolicy.Strict) add(context.getString(R.string.network_blocked_globally))
                    else if (!url.isHttps && canPlay && !options.audio) add(context.getString(R.string.network_audio_blocked))
                }.joinToString(" · ")) { selected = origin.takeUnless { selected == origin } }
                if (selected == origin) key(origin) {
                    AddressOptions(url, rule, canPlay, options.local, { next ->
                        if (next == AddressGrant(origin)) onRemove(origin) else onChange(next)
                    }) {
                        onRemove(origin)
                        draft = null
                        selected = null
                    }
                }
            }
            SettingsInput(input, { input = it }, stringResource(R.string.network_input))
            SettingsLine(stringResource(R.string.network_add_address), accent = true, enabled = suggestion != null,
                subtitle = suggestion?.originKey() ?: if (input.isNotBlank()) stringResource(R.string.network_invalid_address) else null) {
                val url = suggestion ?: return@SettingsLine
                val origin = url.originKey()
                draft = origin
                input = ""
                selected = origin
            }
        }
    }
}

@Composable
private fun AddressOptions(url: HttpUrl, saved: AddressGrant?, canPlay: Boolean, allowLocal: Boolean,
    onChange: (AddressGrant) -> Unit, remove: () -> Unit) {
    val rule = saved ?: AddressGrant(url.originKey())
    val scope = rememberCoroutineScope()
    val host = url.host
    val literal = SourceAddresses.literal(host)
    var answers by remember(host) { mutableStateOf<List<String>?>(null) }
    if (!SourceAddresses.localName(host) && rule.localIp == null) {
        AddressChoice(stringResource(R.string.network_public_access), rule.publicAccess, stringResource(R.string.network_public_risk)) {
            if (it == false) onChange(AddressGrant.deny(rule.origin))
            else onChange(rule.copy(publicAccess = it))
        }
    }
    if (literal == null || SourceAddresses.lan(literal)) {
        if (literal == null && rule.localIp == null) {
            SettingsLine(stringResource(R.string.network_resolve_local), accent = true, enabled = allowLocal, subtitle = when {
                !allowLocal -> stringResource(R.string.network_enable_local)
                answers?.isEmpty() == true -> stringResource(R.string.network_no_private_ip)
                else -> stringResource(R.string.network_private_ip_note)
            }) {
                scope.launch {
                    answers = withContext(Dispatchers.IO) {
                        runCatching {
                            val resolved = okhttp3.Dns.SYSTEM.lookup(host)
                            if (resolved.all(SourceAddresses::lan)) resolved.mapNotNull { it.hostAddress }.distinct().take(8)
                            else emptyList()
                        }.getOrDefault(emptyList())
                    }
                }
            }
        }
        for (ip in (listOfNotNull(rule.localIp, host.takeIf { literal != null }) + answers.orEmpty()).distinct()) {
            SettingsToggle(stringResource(R.string.network_pin, ip), rule.localIp == ip, { enabled ->
                onChange(rule.copy(localIp = ip.takeIf { enabled }, publicAccess = false, credentials = false))
            }, enabled = allowLocal || rule.localIp == ip, subtitle = stringResource(
                if (allowLocal) R.string.simple_network_pin_note else R.string.network_enable_local))
        }
    }
    if (!url.isHttps) {
        AddressChoice(stringResource(R.string.network_cleartext), rule.cleartext, stringResource(R.string.network_cleartext_note)) {
            onChange(rule.copy(cleartext = it, credentials = it == true && rule.credentials))
        }
        if (rule.cleartext == true) {
            var confirm by remember(rule) { mutableStateOf(false) }
            SettingsToggle(stringResource(R.string.network_allow_credentials), rule.credentials,
                { if (it) confirm = true else onChange(rule.copy(credentials = false)) },
                subtitle = stringResource(R.string.network_credential_risk))
            if (confirm) LiquidGlassAlertDialog(
                onDismissRequest = { confirm = false }, title = stringResource(R.string.network_allow_credentials),
                message = rule.origin + "\n" + stringResource(R.string.network_credential_risk), scrollContent = true,
                actions = listOf(
                    LiquidDialogAction(stringResource(R.string.network_cancel), LiquidDialogActionRole.Cancel) { confirm = false },
                    LiquidDialogAction(stringResource(R.string.network_allow)) {
                        confirm = false
                        onChange(rule.copy(credentials = true))
                    },
                ),
            )
        }
    }
    if (canPlay) AddressChoice(stringResource(R.string.network_stream), rule.audio,
        if (url.isHttps) stringResource(R.string.network_stream_note) else stringResource(R.string.network_stream_risk)) {
        onChange(rule.copy(audio = it))
    }
    SettingsLine(stringResource(R.string.network_deny_address), accent = true) { onChange(AddressGrant.deny(rule.origin)) }
    if (saved != null) SettingsLine(stringResource(R.string.network_delete), accent = true, action = remove)
}

@Composable
private fun AddressChoice(title: String, value: Boolean?, detail: String, change: (Boolean?) -> Unit) {
    val context = LocalContext.current
    SettingsChoice(title, value, listOf(null, true, false), {
        when (it) {
            null -> context.getString(R.string.network_inherit)
            true -> context.getString(R.string.network_allow)
            false -> context.getString(R.string.network_deny)
        }
    }, subtitle = detail, choose = change)
}
