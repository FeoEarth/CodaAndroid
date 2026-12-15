// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.util.UnstableApi
import java.net.URI

/** Only opaque, content-bound identifiers cross the session. Reopen under a fresh lease at selection. */
@UnstableApi
internal class LocalPlaybackSources(
    private val store: OfflineStore,
    private val cache: StreamingAudioCache,
    private val scripts: LxSource,
    private val probe: (URI, Long) -> OfficialAudio?,
    private val decodes: (AudioSpecification) -> Boolean,
    private val platforms: () -> List<MusicProvider> = { emptyList() },
    private val versions: PlaybackVersionIndex = playbackVersions,
) {
    data class Copy(val key: String, val stream: ResolvedPlayback, val lease: String? = null, val pin: String? = null)

    fun options(track: Track): List<PlaybackSourceOption> {
        val rows = mutableListOf<PlaybackSourceOption>()
        visit(track, null) { copy ->
            val facts = copy.stream.facts()
            val provider = facts.platform ?: track.playbackProvider ?: return@visit
            val selection = PlaybackSelection.Platform(provider, facts.verifiedQuality, facts.resourceIdentity, copy.key)
            rows += PlaybackSourceOption(if (facts.cached) "播放缓存" else "已下载的文件", selection, facts)
        }
        return rows
    }

    /** The caller owns the returned binding until transferred to the resolver. */
    fun acquire(track: Track, key: String): Copy {
        var result: Copy? = null
        visit(track, key) { result = it }
        return result ?: throw TrackUnavailable("本地音频已变更或不可用")
    }

    private fun visit(track: Track, wanted: String?, consume: (Copy) -> Unit) {
        if (track.localUri != null || track.privateCloud) return
        val output = PlaybackOutput.snapshot()
        fun usable(audio: OfficialAudio): Boolean {
            val spec = audio.specification ?: return false
            if (audio.quality == null || !audio.isFullFor(track, requireProof = true) ||
                recoverableSpatialResult { decodes(spec) } != true) return false
            return playbackResourceCompatibleWithOutput(audio, output.capabilities,
                formatCanBeSpatialized = output.canBeSpatialized(spec), decoderSupported = true)
        }
        val origin = PlaybackOrigin(track)
        val preference = PlaybackPreference(AudioQuality.Standard, highest = true)
        for (record in store.allRecords()) {
            if (record.trackId != track.id || !record.deviceOwned) continue
            val key = Hashing.sha256Hex("download|${record.assetId}|${record.meta.sha256}")
            if (wanted != null && wanted != key) continue
            val lease = store.acquireLease(record.scope, track.id, markPlayed = false) ?: continue
            var retained = false
            try {
                if (lease.record.assetId != record.assetId || lease.record.meta.sha256 != record.meta.sha256) continue
                val audio = recoverableSpatialResult { probe(lease.file.toURI(), track.duration) } ?: continue
                if (!usable(audio)) continue
                val resolved = resolveOfflineLease(lease, audio, preference, origin, scripts.sources.value,
                    scripts::sourceRevision) ?: continue
                consume(Copy(key, resolved.copy(accepted = listOfNotNull(audio.quality)), lease.token))
                if (wanted != null) {
                    retained = true
                    return
                }
            } finally {
                if (!retained) store.releaseLease(lease.token)
            }
        }
        if (!cache.isEnabled()) return
        fun offer(stream: ResolvedPlayback): Boolean {
            val cacheKey = requireNotNull(stream.cacheKey)
            val key = Hashing.sha256Hex("cache|$cacheKey")
            if (wanted != null && wanted != key || !usable(stream.audio)) return false
            if (wanted == null) {
                consume(Copy(key, stream))
                return false
            }
            val pin = cache.acquirePin(cacheKey) ?: return false
            if (!cache.isCompletelyCached(cacheKey)) {
                cache.releasePin(pin)
                return false
            }
            consume(Copy(key, stream, pin = pin))
            return true
        }
        // Only consider recording matches that were already established, never run a search here.
        for (provider in (listOfNotNull(track.playbackProvider) + platforms()).distinct()) {
            val matches = if (provider == track.playbackProvider) listOf(track) else versions.candidates(track, provider)
            if (matches.isEmpty() || PlaybackAccounts.version(provider).expired) continue
            val account = PlaybackStreams.accountRevision(provider)
            val scope = officialAudioCacheScope(provider, account) ?: continue
            for (match in matches) {
                for ((key, audio) in cache.pickerEntries(scope, match, provider, account)) {
                    if (audio.provesCompleteAudio(track) && offer(ResolvedPlayback(PlaybackOrigin(match), audio,
                            cacheKey = key, account = account.id, accountRevision = account, offline = true,
                            accepted = listOfNotNull(audio.quality), preference = preference))) return
                }
            }
        }
        for (source in scripts.sources.value) {
            if (!source.enabled || scripts.isIsolated(source.id)) continue
            val revision = scripts.sourceRevision(source.id) ?: continue
            for ((platform, tokens) in source.capabilities) {
                val provider = CustomSourceScript.provider(platform) ?: continue
                val scope = customAudioCacheScope(source.id, revision, provider) ?: continue
                val matches = if (provider == track.playbackProvider) listOf(track.id)
                    else versions.candidates(track, provider).map { it.id } + tokens.mapNotNull {
                        scripts.cachedTier(track, source.id, revision, provider, it)?.matchedTrackId
                    }
                for (id in matches.distinct()) {
                    val hits = cache.pickerEntries(scope, track, provider, PlaybackAccount(null, ""),
                        source.id, revision, id)
                    for ((key, audio) in hits) {
                        val selection = PlaybackOrigin(track, PlaybackAttempt.Custom, scriptId = source.id,
                            customProvider = provider, requestedToken = audio.requestedToken,
                            resourceIdentity = audio.resourceIdentity, matchedTrackId = id)
                        if (offer(ResolvedPlayback(selection, audio, cacheKey = key, offline = true,
                                accepted = listOfNotNull(audio.quality), preference = preference))) return
                    }
                }
            }
        }
    }
}
