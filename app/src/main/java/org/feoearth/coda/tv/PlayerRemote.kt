// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*

/** Only observe target changes in the app shell. Playback ticks belong to the visible controls. */
internal fun TvRemoteSessionState.controlTarget() = activeTv?.takeIf { connected || connecting }

@Stable
internal class PlayerRemote(
    val client: TvRemoteClient,
    private val presentPlayer: () -> Unit,
    private val presentSettings: () -> Unit,
) {
    var requested by mutableStateOf(false)
    var pairingTarget by mutableStateOf<DiscoveredTv?>(null)
        private set

    fun open(tv: SavedTvEndpoint) {
        if (client.session.value.controlTarget()?.deviceId != tv.deviceId) client.connect(tv)
        requested = true
        presentPlayer()
    }

    fun devices(pair: DiscoveredTv? = null) {
        pairingTarget = pair
        presentSettings()
    }

    fun consumePairingTarget() { pairingTarget = null }
}

internal val LocalPlayerRemote = staticCompositionLocalOf<PlayerRemote?> { null }
internal val LocalRemoteTarget = compositionLocalOf<SavedTvEndpoint?> { null }

@Composable
internal fun rememberRemoteTarget(client: TvRemoteClient?): SavedTvEndpoint? {
    if (client == null) return null
    val session = client.session.collectAsState()
    val playback = CodaConnectRouter.state.collectAsState()
    val target by remember(session, playback) {
        derivedStateOf { session.value.controlTarget() ?: playback.value.activeTv }
    }
    return target
}
