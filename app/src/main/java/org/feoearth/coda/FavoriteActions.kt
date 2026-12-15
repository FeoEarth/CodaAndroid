// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A tap on unknown membership only requests information. A stale checkmark
 * must never turn an intended addition into a removal, or vice versa. */
internal enum class FavoriteIntent { Query, Changed, Add, Remove }

internal fun favoriteIntent(displayed: Boolean?, actual: Boolean?): FavoriteIntent = when {
    displayed == null || actual == null -> FavoriteIntent.Query
    displayed != actual -> FavoriteIntent.Changed
    actual -> FavoriteIntent.Remove
    else -> FavoriteIntent.Add
}

internal fun FavoriteResult.completesFavorite(intent: FavoriteIntent) =
    success && intent == FavoriteIntent.Add

internal fun FavoriteResult.finishCreation(created: () -> Unit, added: (String) -> Unit) {
    if (entry != null) created()
    if (completesFavorite(FavoriteIntent.Add)) added(message)
}

internal class FavoriteActions(
    private val scope: CoroutineScope, private val model: CodaModel,
    private val provider: MusicProvider?, private val match: FavoriteMatch.Found?,
    private val added: (String) -> Unit,
) {
    private val library get() = model.scriptLibrary
    var pending by mutableStateOf<String?>(null)
        private set
    val working get() = pending != null
    var feedback by mutableStateOf<FavoriteResult?>(null)
    private var retry by mutableStateOf<(() -> Unit)?>(null)
    val canRetry get() = retry != null
    fun retry() { retry?.invoke() }

    private fun perform(key: String, repeat: (() -> Unit)?, operation: suspend (Track) -> FavoriteResult) {
        if (working || library.busy || match == null || provider == null) return
        pending = key
        feedback = null
        retry = null
        scope.launch {
            try {
                if (model.musicAccounts.switching || model.musicAccounts.requestContext(provider).accountID != match.account.id ||
                    !FavoriteMatching.current(provider, match)) {
                    feedback = FavoriteResult(false, "账号或授权已变更，请重新展开平台")
                    return@launch
                }
                val result = operation(match.track)
                feedback = result
                if (!result.success) retry = repeat
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = FavoriteResult(false, "操作失败，请检查登录状态和平台权限")
                retry = repeat
            } finally {
                pending = null
            }
        }
    }

    fun select(entry: CatalogEntry?, displayed: Boolean?) {
        perform(entry?.let { "list:${it.playlistHandle}" } ?: "likes", { select(entry, displayed) }) { song ->
            if (entry != null && !library.canEdit(entry))
                return@perform FavoriteResult(false, "歌单已变更，请重新选择")
            val actual = if (entry == null) library.liked(song) else library.contains(entry, song)
            when (val intent = favoriteIntent(displayed, actual)) {
                FavoriteIntent.Query -> {
                    // An incomplete snapshot can contain other songs but cannot
                    // answer this tap. Explicit retries must bypass that cache.
                    val included = if (entry == null) library.loadLiked(song, force = actual == null)
                        else library.loadMembership(entry, song, force = actual == null)
                    when (included) {
                        null -> FavoriteResult(false, "无法确认收藏状态，请检查网络或权限")
                        true -> FavoriteResult(true, "已在歌单中，再次点按可移除")
                        false -> FavoriteResult(true, "尚未收藏，再次点按可添加")
                    }
                }
                FavoriteIntent.Changed -> FavoriteResult(true, "收藏状态已更新，请重新选择")
                FavoriteIntent.Add, FavoriteIntent.Remove -> {
                    val add = intent == FavoriteIntent.Add
                    val result = if (entry == null) library.setLiked(song, add)
                        else library.setMembership(entry, song, add)
                    if (result.completesFavorite(intent)) added(result.message)
                    result
                }
            }
        }
    }

    fun create(title: String, privateList: Boolean, created: () -> Unit) {
        // Creation may have succeeded even if adding the song failed.
        // Never replay the creation merely to retry an addition.
        perform("create", null) { song ->
            val result = library.createAndAdd(song, title.trim(), privateList)
            result.finishCreation(created, added)
            result
        }
    }
}

@Composable
internal fun rememberFavoriteActions(
    model: CodaModel, provider: MusicProvider?, match: FavoriteMatch.Found?, added: (String) -> Unit,
): FavoriteActions {
    val scope = rememberCoroutineScope()
    val onAdded by rememberUpdatedState(added)
    return remember(model, provider, match) { FavoriteActions(scope, model, provider, match) { onAdded(it) } }
}

@Composable
internal fun FavoriteFeedback(actions: FavoriteActions) {
    val result = actions.feedback
    if (result != null) {
        LaunchedEffect(result) {
            if (result.success) {
                delay(2500)
                if (actions.feedback === result) actions.feedback = null
            }
        }
        if (actions.canRetry) FavoriteRetry(result.message, actions::retry)
        else Text(result.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = if (result.success) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
    }
}
