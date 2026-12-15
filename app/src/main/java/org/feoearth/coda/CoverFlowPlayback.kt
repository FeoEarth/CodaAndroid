// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.5 CoverFlowPlayback.swift.
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates direct playback of albums, playlists, and tracks from Cover Flow cards
 * without mutating or bloating [CodaModel].
 */
@Stable
internal class CoverFlowPlaybackController(
    private val model: CodaModel,
    private val scope: CoroutineScope,
    private val onToast: (String) -> Unit,
) {
    var loadingTarget by mutableStateOf<CoverFlowTarget?>(null)
        private set

    private var requestedCollection by mutableStateOf<CatalogEntry?>(null)
    // A queue change from another surface can supersede the last card tapped.
    private val activeCollection by derivedStateOf {
        val current = model.current?.id
        requestedCollection?.takeIf { entry ->
            current != null && model.collectionContent(entry).tracks.any { it.id == current }
        }
    }

    private var activeJob: Job? = null

    fun isCurrent(target: CoverFlowTarget): Boolean {
        val currentTrack = model.current ?: return false
        return when (target) {
            is CoverFlowTarget.TrackItem -> currentTrack.id == target.track.id
            is CoverFlowTarget.Album -> {
                activeCollection?.matches(target.entry) == true ||
                    (currentTrack.album.isNotBlank() && currentTrack.album == target.entry.title)
            }
            is CoverFlowTarget.Playlist -> {
                activeCollection?.matches(target.entry) == true ||
                    model.collectionContent(target.entry).tracks.any { it.id == currentTrack.id } &&
                    activeCollection == null
            }
        }
    }

    fun loading(target: CoverFlowTarget) = loadingTarget == target || model.buffering && isCurrent(target)

    fun toggleOrPlay(target: CoverFlowTarget) {
        if (isCurrent(target)) {
            model.togglePlay()
            return
        }
        play(target)
    }

    fun play(target: CoverFlowTarget) {
        if (loadingTarget == target) return
        activeJob?.cancel()
        when (target) {
            is CoverFlowTarget.TrackItem -> {
                loadingTarget = null
                requestedCollection = null
                val downloads = target.downloads
                if (downloads != null && target.index in downloads.indices) {
                    model.playDownloads(downloads, target.index)
                } else if (target.index in target.tracks.indices) {
                    model.play(target.tracks, target.index, source = target.source)
                }
            }
            is CoverFlowTarget.Album -> playCollection(target, target.entry)
            is CoverFlowTarget.Playlist -> playCollection(target, target.entry)
        }
    }

    private fun playCollection(target: CoverFlowTarget, entry: CatalogEntry) {
        val cached = model.collectionContent(entry)
        if (cached.tracks.isNotEmpty()) {
            loadingTarget = null
            requestedCollection = entry
            val sourceId = entry.id.takeIf { entry.kind == CatalogKind.Playlists } ?: 0L
            model.play(cached.tracks, 0, source = sourceId)
            return
        }
        loadingTarget = target
        activeJob = scope.launch {
            try {
                model.loadCollection(entry)
                val settled = withTimeoutOrNull(15_000L) {
                    snapshotFlow { model.collectionContent(entry) }
                        .first { it.tracks.isNotEmpty() || (!it.loading && it.error != null) || (!it.loading && it.tracks.isEmpty()) }
                }
                val tracks = settled?.tracks.orEmpty()
                if (tracks.isNotEmpty()) {
                    requestedCollection = entry
                    val sourceId = entry.id.takeIf { entry.kind == CatalogKind.Playlists } ?: 0L
                    model.play(tracks, 0, source = sourceId)
                } else {
                    onToast(settled?.error ?: if (entry.kind == CatalogKind.Albums) "专辑暂无歌曲" else "歌单暂无歌曲")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onToast(error.localizedMessage ?: "加载失败")
            } finally {
                if (loadingTarget == target) loadingTarget = null
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        loadingTarget = null
    }
}

@Composable
internal fun rememberCoverFlowPlayback(model: CodaModel): CoverFlowPlaybackController {
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    return remember(model, scope, toast) { CoverFlowPlaybackController(model, scope, toast) }
}

/**
 * Corner play/pause control on the centered Cover Flow card (`CoverFlowPlayButton` in `CoverFlowPlayback.swift`).
 */
@Composable
internal fun CoverFlowPlayButton(
    target: CoverFlowTarget,
    sideDp: Dp,
    playback: CoverFlowPlaybackController,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    onPlay: () -> Unit,
) {
    val isCurrent = playback.isCurrent(target)
    val pauses = isCurrent && isPlaying
    val isLoading = playback.loading(target)
    val buttonSize = (sideDp * 0.17f).coerceIn(36.dp, 48.dp)
    val iconSize = buttonSize * 0.44f
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .padding(8.dp)
            .size(buttonSize)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f))
            .border(0.5.dp, Color.White.copy(alpha = 0.25f), CircleShape)
            .semantics { contentDescription = if (pauses) "暂停" else "播放" }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (isCurrent) playback.toggleOrPlay(target) else onPlay()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        CoverFlowPlaybackGlyph(isLoading, pauses, iconSize)
    }
}

@Composable
internal fun CoverFlowPlaybackGlyph(loading: Boolean, pauses: Boolean, size: Dp) {
    if (loading) CircularProgressIndicator(Modifier.size(size), color = Color.White, strokeWidth = 2.dp)
    else PlaybackGlyph(pauses, size, Color.White, announce = false)
}
