// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import java.io.IOException

/** Snapshot of local capabilities. Checking a remote queue must not call a plugin,
 * query a song, open a media address or grant an offline file from another device. */
internal data class HandoffProvider(
    val catalog: Boolean,
    val audio: Boolean,
    val automatic: Boolean,
    val foreign: Boolean,
    val search: Boolean,
    val catalogOnly: Boolean,
    val revision: String,
)

internal data class HandoffSources(
    val platforms: Map<MusicProvider, HandoffProvider>,
    val mode: PlaybackSourceMode,
    val alternates: Boolean,
    val custom: List<CustomAudioSource>,
) {
    fun validate(checkpoint: QueueCheckpoint) {
        val queue = checkpoint.arrangement
        if (checkpoint.position < 0 || !queue.permutation.isQueuePermutation(queue.slots.size) ||
            queue.slots.none { it.id == checkpoint.currentId } ||
            queue.slots.mapTo(hashSetOf(), QueueSlot::id).size != queue.slots.size) {
            throw IOException("接续队列或播放位置无效")
        }
        for (slot in queue.slots) {
            val track = slot.track
            val provider = track.playbackProvider
            if (provider == null || track.privateCloud || track.localUri != null || slot.offlineScope != null ||
                slot.intent == PlaybackIntent.Download || track.remoteKey.isBlank()) {
                throw IOException("接续队列包含仅本机可用的歌曲")
            }
            val source = platforms[provider]?.takeIf { it.catalog }
                ?: throw IOException("请在本机启用 ${provider.label} 插件并检查账号状态")
            if (!canRoute(slot, provider, source)) {
                throw IOException("${provider.label} 暂无可用的完整音源，请检查插件和音源设置")
            }
        }
    }

    private fun canRoute(slot: QueueSlot, owner: MusicProvider, source: HandoffProvider): Boolean {
        if (mode != PlaybackSourceMode.ThirdParty && source.audio && !source.foreign) return true
        if (!slot.track.canMatchPlaybackSource()) return false
        if (mode != PlaybackSourceMode.Official && custom.isNotEmpty()) return true
        return platforms.any { (provider, candidate) ->
            if (!candidate.audio || !candidate.automatic) return@any false
            if (candidate.foreign) return@any mode != PlaybackSourceMode.Official
            mode != PlaybackSourceMode.ThirdParty && provider != owner &&
                alternates && source.catalogOnly && slot.intent != PlaybackIntent.Version &&
                (candidate.search || playbackVersions.version(slot.track, provider) != null)
        }
    }

    companion object {
        fun capture(preferences: SharedPreferences, mode: PlaybackSourceMode, lx: LxSource): HandoffSources {
            val disabled = readPlatformDirectory(preferences).disabled
            val catalogs = PluginHub.providers().toSet()
            val platforms = PluginHub.providers(matching = true).filter {
                it !in disabled && !PlaybackAccounts.version(it).expired && !it.previewOnly()
            }.associateWith { provider ->
                HandoffProvider(
                    catalog = provider in catalogs,
                    audio = provider.providesAudio(),
                    automatic = PluginHub.allowed(provider, "automatic"),
                    foreign = provider.foreignAudio(),
                    search = PluginHub.supports(provider, "search@1", "searchSongs"),
                    catalogOnly = PluginHub.metadata(provider, "playback.audio@1")?.optBoolean("getAudioSource") != true,
                    revision = PluginHub.revision(provider),
                )
            }
            val custom = if (RuntimeSafety.mode.extensions) lx.sources.value.filter { it.enabled } else emptyList()
            return HandoffSources(platforms, mode, preferences.getBoolean("alternate-streams", true), custom)
        }
    }
}
