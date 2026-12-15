// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred

internal class LxImportReview(val source: CustomAudioSource, val grant: SourceNetworkGrant) {
    val result = CompletableDeferred<LxNetworkChoice?>()
}

/** No LX manifest grants. Only apply the scope shown in the explicit user action. */
internal data class LxNetworkChoice(val allDomains: Boolean, val scriptHttp: Boolean, val dynamicMedia: Boolean) {
    fun applyTo(sources: LxSource, id: String) {
        val grant = sources.access.grant(id)
        if (grant.mode != SourceNetworkMode.Unset) return
        if (scriptHttp && !grant.httpDenied) sources.setHttpAllowed(id, true)
        if (allDomains) sources.allowPublic(id, dynamicMedia = dynamicMedia && !grant.httpDenied)
        else sources.useStrict(id)
    }
}

internal fun SourceNetworkGrant.offerDynamicMedia(options: NetworkOptions): Boolean =
    mode == SourceNetworkMode.Unset && !httpDenied && options.http != HttpPolicy.Strict && options.audio

@Composable
internal fun LxNetworkReview(
    source: CustomAudioSource, grant: SourceNetworkGrant, working: Boolean,
    choose: (LxNetworkChoice?) -> Unit,
) {
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    val media = grant.offerDynamicMedia(options)
    val offerHttp = options.http == HttpPolicy.Granted && !grant.httpDenied && !grant.allowHttp
    var scriptHttp by remember(source.id, offerHttp) { mutableStateOf(false) }
    LiquidGlassAlertDialog(
        onDismissRequest = { if (!working) choose(null) },
        title = stringResource(R.string.network_lx_title, source.name), scrollContent = true,
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.simple_lx_any), enabled = !working) {
                choose(LxNetworkChoice(allDomains = true, scriptHttp = offerHttp && scriptHttp, dynamicMedia = media))
            },
            LiquidDialogAction(stringResource(R.string.simple_lx_per_address), enabled = !working) {
                choose(LxNetworkChoice(allDomains = false, scriptHttp = offerHttp && scriptHttp, dynamicMedia = false))
            },
            LiquidDialogAction(stringResource(R.string.network_not_now), LiquidDialogActionRole.Cancel, enabled = !working) { choose(null) },
        ),
    ) {
        Text(stringResource(R.string.simple_lx_review), fontSize = 13.sp)
        if (media) Text(stringResource(R.string.simple_lx_media_note), fontSize = 13.sp)
        if (offerHttp) {
            SettingsToggle(stringResource(R.string.simple_lx_script_http), scriptHttp, { scriptHttp = it },
                subtitle = stringResource(R.string.simple_lx_script_http_note))
        } else {
            Text(stringResource(when {
                grant.httpDenied -> R.string.network_lx_denied
                options.http == HttpPolicy.Strict -> R.string.network_lx_strict_note
                grant.allowHttp -> R.string.network_lx_http_note
                else -> R.string.network_compatible_note
            }), fontSize = 13.sp)
        }
    }
}
