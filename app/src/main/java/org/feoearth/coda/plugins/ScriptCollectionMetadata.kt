// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

// Unlike comment counters, a negative or malformed count is missing information.
internal fun JSONObject.collectionNumber(vararg fields: String): Int? = fields.firstNotNullOfOrNull { key ->
    when (val value = opt(key)) {
        is Number -> value.toDouble().takeIf { it in 0.0..Int.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toInt()
        is String -> value.trim().toIntOrNull()?.takeIf { it >= 0 }
        else -> null
    }
}

internal fun JSONObject.scriptTrackCount(): Int? =
    collectionNumber("trackCount", "songCount", "totalTracks", "totalSongs", "track_count", "song_count") ?:
    listOf("tracks", "songs", "content").firstNotNullOfOrNull { optJSONObject(it)?.collectionNumber("total", "totalCount") }

internal data class ScriptCreator(val name: String?, val avatar: String?, val id: String?)

internal fun String?.withoutPlatformName(provider: MusicProvider): String? = this?.takeUnless {
    it.equals(provider.label, ignoreCase = true) || it.equals(provider.sourceId, ignoreCase = true)
}

internal fun JSONObject.scriptCreator(provider: MusicProvider): ScriptCreator {
    val creator = optJSONObject("creator") ?: optJSONObject("owner")
    val name = text("creatorName", "ownerName", "creatorNickname", "ownerNickname").withoutPlatformName(provider)
        ?: creator?.text("nickname", "nickName", "displayName", "display_name", "name").withoutPlatformName(provider)
        ?: text("creator", "owner").withoutPlatformName(provider)
    val avatar = scriptArtwork(string("creatorAvatarUrl", "ownerAvatarUrl", "creatorAvatar", "ownerAvatar"))
        ?: scriptArtwork(creator?.string("avatarUrl", "avatar", "avatar_url", "picture", "headUrl"))
    val id = (string("ownerId", "creatorId") ?: creator?.string("id", "userId", "uid"))
        ?.takeUnless { it in setOf("0", "null", "undefined", "true", "false") }
    return ScriptCreator(name, avatar, id)
}
