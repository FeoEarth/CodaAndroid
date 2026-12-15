// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SourceNetworkSettings(report: (String) -> Unit) {
    val context = LocalContext.current
    val routes = AndroidSourceNetworks.routes
    val state by routes.status.collectAsStateWithLifecycle()
    val link = state.link ?: return
    // VPN and VPN-owned proxies are automatic. Only an independent resolver needs a decision.
    val proxy = link.proxy?.takeUnless { link.vpnProxy } ?: return
    val scope = rememberCoroutineScope()
    var confirming by remember(link) { mutableStateOf(false) }
    fun trust(allow: Boolean) {
        scope.launch {
            if (!withContext(Dispatchers.IO) { routes.trust(link, allow) }) report(context.getString(R.string.network_proxy_changed))
        }
    }
    Spacer(Modifier.height(24.dp))
    SettingsSection(stringResource(R.string.network_compatibility), footer = stringResource(R.string.network_compatibility_note)) {
        val endpoint = proxy.toString().removePrefix("/")
        SettingsLine(stringResource(R.string.network_system_proxy), icon = SettingsIcons.Diagnostics, accent = true,
            subtitle = endpoint, value = stringResource(if (state.approved) R.string.network_untrust else R.string.network_trust)) {
            if (state.approved) trust(false) else confirming = true
        }
        if (confirming) LiquidGlassAlertDialog(
            onDismissRequest = { confirming = false }, title = stringResource(R.string.network_confirm_trust), scrollContent = true,
            message = stringResource(R.string.network_trust_note, endpoint),
            actions = listOf(
                LiquidDialogAction(stringResource(R.string.network_cancel), LiquidDialogActionRole.Cancel) { confirming = false },
                LiquidDialogAction(stringResource(R.string.network_trust_session)) { confirming = false; trust(true) },
            ),
        )
    }
}
