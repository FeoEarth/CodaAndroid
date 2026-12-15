// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest

internal fun List<SavedMusicAccount>.accountKeys() = map { Triple(it.provider, it.id, it.active) }

/** Share the same crop, thumbnail, cache identity and person placeholder across account surfaces. */
@Composable
internal fun AccountAvatar(account: SavedMusicAccount, modifier: Modifier) {
    val context = LocalContext.current
    val image = remember(context, account.provider, account.id, account.avatar) {
        val url = scriptArtwork(account.avatar) ?: return@remember null
        val key = "avatar-" + Hashing.sha256Hex(listOf(account.provider.sourceId, account.id, url).joinToString("\u0000"))
        ImageRequest.Builder(context).data(coverUrl(url, 192)).size(192)
            .memoryCacheKey(key).diskCacheKey(key).build()
    }
    Artwork(Track("account:" + account.provider.sourceId, account.nickname, "", artwork = account.avatar.takeIf { image != null }),
        modifier, pixels = 192, circular = true, imageRequest = image)
}
