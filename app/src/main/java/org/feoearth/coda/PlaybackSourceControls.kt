// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.core.content.edit
import android.content.SharedPreferences
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal class PlaybackSourceControls(
    private val context: Context, private val preferences: SharedPreferences, private val scope: CoroutineScope,
    private val scriptsProvider: () -> LxSource, private val controller: () -> MediaController?,
) {
    private val scripts get() = scriptsProvider()
    val customSources get() = scripts.sources
    val grants get() = scripts.access.grants
    private val storedPreferences = MutableStateFlow(PlaybackPreferenceStore.read(preferences, context))
    val preferenceSettings = storedPreferences.asStateFlow()

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshPreferences()
        override fun onLost(network: Network) = refreshPreferences()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refreshPreferences()
    }

    init {
        runCatching { connectivity?.observeNetworkChanges(networkCallback) }
        scope.coroutineContext[Job]?.invokeOnCompletion {
            runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        }
    }

    fun scriptAvailable(source: CustomAudioSource) = source.enabled && !scripts.isIsolated(source.id) &&
        source.capabilities.any { (platform, tiers) ->
            CustomSourceScript.provider(platform) != null && CustomSourceScript.declaredTokens(tiers).isNotEmpty()
        }

    fun currentFailure(item: String, track: Track): Boolean {
        val player = controller() ?: return false
        val media = player.currentMediaItem ?: return false
        return player.isConnected && player.playerError != null && media.playbackResourceId() == item &&
            media.track()?.id == track.id
    }

    fun sourceEnabled(provider: MusicProvider) = provider !in readPlatformDirectory(preferences).disabled

    fun refreshPreferences() { storedPreferences.value = PlaybackPreferenceStore.read(preferences, context) }

    fun setNetworkPreference(network: PlaybackNetwork, quality: AudioQuality, highest: Boolean = false) {
        val mirrorsLegacy = storedPreferences.value.activeNetwork.preferenceTarget == network.preferenceTarget
        PlaybackPreferenceStore.writeTarget(
            preferences, network, PlaybackQualityTarget(quality, highest), mirrorLegacy = mirrorsLegacy,
        )
        refreshPreferences()
    }

    val configuredMode get() = PlaybackPreferenceStore.configuredMode(preferences)

    fun setSourceMode(mode: PlaybackSourceMode) {
        if (mode == configuredMode) return
        PlaybackPreferenceStore.writeMode(preferences, mode)
        refreshPreferences()
    }

    fun setPreferSpatialAudio(enabled: Boolean) {
        PlaybackPreferenceStore.writePreferSpatial(preferences, enabled)
        refreshPreferences()
    }

    private val crossPlatform = MutableStateFlow(preferences.getBoolean("alternate-streams", true))
    val alternates = crossPlatform.asStateFlow()

    fun setAlternates(enabled: Boolean) {
        preferences.edit { putBoolean("alternate-streams", enabled) }
        crossPlatform.value = enabled
    }

    private var qualitySwitch: Job? = null
    val changingPreference get() = qualitySwitch?.isActive == true

    fun cancelQualitySwitch() { qualitySwitch?.cancel() }

    fun applyQualityPreference(report: (String?) -> Unit) {
        val item = controller()?.currentMediaItem ?: return
        if (item.playbackIntent() == PlaybackIntent.Download) return
        val track = item.track()?.takeIf { it.localUri == null } ?: return
        val slot = item.queueSlotId()
        qualitySwitch?.cancel()
        qualitySwitch = scope.launch {
            do {
                val preference = currentQualityPreference(preferences, context)
                val result = command(track, SWITCH_AUDIO_QUALITY) {
                    putString("quality", preference.quality.wire)
                    putBoolean("highest", preference.highest)
                    putBoolean("prefer-spatial", preference.preferSpatialAudio)
                    putString("source-mode", preference.sourceMode.wire)
                }
                if (controller()?.currentMediaItem?.queueSlotId() != slot) return@launch
                if (currentQualityPreference(preferences, context) == preference) {
                    report(result?.getString("notice"))
                    return@launch
                }
            } while (true)
        }
    }

    suspend fun options(
        track: Track, platforms: Boolean, detail: PlaybackSelection? = null, detailed: Boolean = false,
        requestQuality: AudioQuality? = null,
        queryGeneration: Long = 0,
    ): PlaybackSourceQueryResponse? {
        val id = controller()?.currentMediaItem?.playbackResourceId() ?: return null
        val key = playbackSourceProbeKey(id, platforms, detail, detailed, requestQuality, queryGeneration)
        val trace = CodaLogger.current()
        if (trace != null) PlaybackSourceTraces.attach(key, trace)
        return try {
            command(track, PROBE_PLAYBACK_SOURCES) {
                putBoolean("platforms", platforms)
                putBoolean("detailed", detailed)
                putString("request-tier", requestQuality?.wire)
                putLong("query-generation", queryGeneration)
                when (detail) {
                    is PlaybackSelection.Platform -> {
                        putString("platform", detail.provider.name)
                        putString("local-key", detail.localKey)
                        putString("source-tier", detail.quality?.wire)
                        putString("selected-resource-identity", detail.resourceIdentity)
                    }
                    is PlaybackSelection.Script -> {
                        putString("script", detail.id)
                        putString("platform", detail.provider?.name)
                        putString("source-tier", detail.quality?.wire)
                        putString("source-token", detail.token)
                        putBoolean("source-resource-discovery", detail.resourceDiscovery)
                        putString("selected-resource-identity", detail.resourceIdentity)
                    }
                    null -> Unit
                }
            }?.takeIf { it.containsKey("sources") }?.let { bundle ->
                PlaybackSourceQueryResponse(PlaybackSourceOption.decodeAll(bundle))
            }
        } finally {
            if (trace != null) PlaybackSourceTraces.release(key, trace)
        }
    }

    suspend fun switch(
        track: Track, selection: PlaybackSelection, preference: PlaybackPreference,
        officialTarget: PlaybackNetwork? = null,
    ): String? {
        val result = command(track, SWITCH_PLAYBACK_SOURCE) {
            when (selection) {
                is PlaybackSelection.Platform -> {
                    putString("platform", selection.provider.name)
                    putString("local-key", selection.localKey)
                    putString("source-tier", selection.quality?.wire)
                    putString("selected-resource-identity", selection.resourceIdentity)
                }
                is PlaybackSelection.Script -> {
                    putString("script", selection.id)
                    putString("platform", selection.provider?.name)
                    putString("source-tier", selection.quality?.wire)
                    putString("source-token", selection.token)
                    putBoolean("source-resource-discovery", selection.resourceDiscovery)
                    putString("selected-resource-identity", selection.resourceIdentity)
                }
            }
            putString("quality", preference.quality.wire)
            putBoolean("highest", preference.highest)
            putString("source-mode", preference.sourceMode.wire)
            putBoolean("prefer-spatial", preference.preferSpatialAudio)
        } ?: return null
        val applied = AudioQuality.parse(result.getString("applied-tier"))
        if (officialTarget != null && applied != null && selection is PlaybackSelection.Platform &&
            selection.provider == track.playbackProvider && selection.localKey == null && selection.quality == applied) {
            setNetworkPreference(officialTarget, applied)
        }
        return result.getString("notice")
    }

    private suspend fun command(track: Track, action: String, arguments: Bundle.() -> Unit): Bundle? {
        val player = controller() ?: return null
        val item = player.currentMediaItem ?: return null
        if (item.track()?.id != track.id) return null
        val id = item.playbackResourceId() ?: return null
        if (action == SWITCH_PLAYBACK_SOURCE) RuntimeAccess.selected(item.queueSlotId())
        val future = player.sendCustomCommand(SessionCommand(action, Bundle.EMPTY),
            Bundle().apply { putString("item", id); arguments() })
        return suspendCancellableCoroutine { continuation ->
            future.addListener({
                continuation.resume(runCatching { future.get().extras }.getOrNull())
            }, Runnable::run)
            continuation.invokeOnCancellation { future.cancel(false) }
        }
    }
}
