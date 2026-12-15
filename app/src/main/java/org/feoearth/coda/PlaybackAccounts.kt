// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-wide publication after the vault commit. No Player calls or disk IO under this lock.
 * A state map keeps changes to different providers even if the main looper conflates emissions.
 * Epochs never enter persistent cache keys. */
internal object PlaybackAccounts {
    data class Version(val epoch: Long = 0, val changes: Long = 0, val expired: Boolean = false)

    private val versions = MutableStateFlow<Map<MusicProvider, Version>>(emptyMap())
    val updates = versions.asStateFlow()
    fun version(provider: MusicProvider?) = versions.value[provider] ?: initial
    private val initial = Version()

    private fun advance(provider: MusicProvider, boundary: Boolean, expired: Boolean) {
        val old = version(provider)
        versions.value = versions.value + (provider to Version(
            old.epoch + if (boundary) 1 else 0, old.changes + 1, expired,
        ))
    }

    @Synchronized
    fun accessChanged(provider: MusicProvider) = advance(provider, true, version(provider).expired)

    @Synchronized
    fun setExpired(provider: MusicProvider, id: String, expected: Version, expired: Boolean): Boolean {
        if (version(provider) != expected || PlaybackStreams.accountScope(provider) != id) return false
        if (expected.expired != expired) advance(provider, true, expired)
        return true
    }
}

internal fun ResolvedPlayback.authorityProvider(): MusicProvider? = when {
    deviceDownload || origin.scriptId != null || origin.track.localUri != null -> null
    origin.local -> audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.track.playbackProvider
    else -> origin.track.playbackProvider
}

/** The catalog track can be from a different provider than the bytes. Only fall
 * back to its metadata while no concrete resource has been selected. */
internal fun playbackAuthority(
    track: Track, stream: ResolvedPlayback?, intent: PlaybackIntent, scope: String?,
    attempt: PlaybackAttempt, mode: PlaybackSourceMode,
): MusicProvider? = when {
    track.localUri != null -> null
    stream != null -> stream.authorityProvider()
    intent == PlaybackIntent.Download && scope == OfflineScope.CUSTOM_SOURCE -> null
    intent == PlaybackIntent.Download -> scope?.let(OfflineScope::providerOf) ?: track.playbackProvider
    attempt == PlaybackAttempt.Custom || mode == PlaybackSourceMode.ThirdParty && !track.privateCloud -> null
    else -> track.playbackProvider
}

internal fun ResolvedPlayback.hasCurrentAuthority(): Boolean {
    val provider = authorityProvider() ?: return true
    return !PlaybackAccounts.version(provider).expired &&
        (accountRevision == null || accountRevision == PlaybackStreams.accountRevision(provider))
}

/** Applies an authority change on the player looper. The queue owns occurrences,
 * the resolver owns authority, and the session owns user intent. */
@UnstableApi
internal class PlaybackAccountCoordinator(
    private val player: ExoPlayer,
    private val queue: PlaybackQueueController,
    private val sourceSwitch: PlaybackSourceSwitch,
    private val selected: (String?) -> ResolvedPlayback?,
    private val invalidateCurrent: () -> Unit,
) {
    fun reconcile(
        changed: Set<MusicProvider>,
        boundaries: Set<MusicProvider>,
        disabled: Set<MusicProvider>,
        mode: PlaybackSourceMode,
    ) {
        val current = player.currentMediaItem
        val currentId = current?.playbackResourceId()
        fun stale(item: MediaItem): MusicProvider? {
            val track = item.track() ?: return null
            val stream = selected(item.playbackResourceId())
            val authority = playbackAuthority(track, stream, item.playbackIntent(),
                item.toQueueSlot().offlineScope,
                item.localConfiguration?.uri?.playbackAttempt() ?: PlaybackAttempt.Official, mode)
                ?: return null
            if (authority !in changed) return null
            // An unchanged session may already be serving this request.
            if (stream == null && authority !in boundaries && player.playerError == null) return null
            // Keep the already-bound response on service changes within the same account.
            // PluginMedia revokes the next range. Never cross an account switch or logout.
            if (item === current && stream?.audio?.pluginMedia != null &&
                authority !in disabled && !PlaybackAccounts.version(authority).expired &&
                stream.accountRevision?.id == PlaybackStreams.accountScope(authority) &&
                player.playerError == null && player.playbackState == Player.STATE_READY) return null
            if (stream?.accountRevision != null && stream.hasCurrentAuthority() && authority !in disabled) return null
            return authority
        }
        val invalid = current?.let(::stale)
        val wanted = queue.pendingIntent(currentId) ?: player.playWhenReady
        val position = player.contentPosition.coerceAtLeast(0)
        val ended = player.playbackState == Player.STATE_ENDED
        if (invalid != null) invalidateCurrent()
        for (provider in boundaries) {
            sourceSwitch.invalidateAccount(provider, provider == invalid)
        }
        if (invalid != null && invalid !in boundaries) sourceSwitch.invalidateAccount(invalid, true)

        // Stop before replacing a resource so the old period and its loader are
        // detached. A paused checkpoint must not start a new paid lookup.
        if (invalid != null && currentId != null &&
            player.currentMediaItem?.playbackResourceId() == currentId) {
            val track = current.track() ?: return
            val privateMismatch = track.privateCloud && track.cloudAccount != PlaybackStreams.accountScope(invalid)
            val downloadMismatch = current.playbackIntent() == PlaybackIntent.Download &&
                current.toQueueSlot().offlineScope !=
                    OfflineScope.forAccount(invalid, PlaybackStreams.accountScope(invalid))
            val resume = wanted && !ended && !privateMismatch && !downloadMismatch &&
                invalid !in disabled && !PlaybackAccounts.version(invalid).expired
            player.pause()
            player.stop()
            val index = player.currentMediaItemIndex
            if (player.currentMediaItem?.playbackResourceId() == currentId) {
                val replacement = current.withPlaybackResource(PlaybackAttempt.Official)
                queue.replaceResource(index, replacement)
                player.seekTo(index, if (current.mediaMetadata.extras?.getBoolean(PREVIEW_KEY) == true) 0 else position)
                if (resume) {
                    player.prepare()
                    player.play()
                }
            }
        }
        // Media3 can have already loaded an adjacent occurrence. Do not let its
        // buffered samples cross the account boundary on an automatic transition.
        for (index in setOf(player.previousMediaItemIndex, player.nextMediaItemIndex)) {
            if (index !in 0 until player.mediaItemCount || index == player.currentMediaItemIndex) continue
            val item = player.getMediaItemAt(index)
            if (stale(item) != null) queue.replaceResource(index, item.withPlaybackResource(PlaybackAttempt.Official))
        }
    }
}
