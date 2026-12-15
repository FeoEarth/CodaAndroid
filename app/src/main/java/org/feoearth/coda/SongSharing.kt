// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Public catalog links only. Never borrow a stream, artwork URL, login URI or playback provider override. */
internal object SongLinks {
    private val numeric = Regex("[1-9][0-9]{0,21}")
    private val spotify = Regex("[a-zA-Z0-9]{22}")
    private val qq = Regex("[a-zA-Z0-9]{10,20}")
    private val hash = Regex("[a-fA-F0-9]{32}")
    private val identifier = Regex("[a-zA-Z0-9._~-]{1,128}")
    private val allowedKeys = setOf("id", "songid", "song_id", "track", "track_id", "mid", "hash", "v", "i")
    private val hashRoute = Regex("(?:/song\\?id=|hash=)[a-zA-Z0-9_-]{1,64}")
    private val forbidden = Regex("(?i)(?:^|/)(?:oauth|authorize|login|token|session|callback|download|stream)(?:/|$)|\\.(?:m3u8|mp3|m4a|flac|aac|wav|ogg|mp4)$")

    fun publicUrl(raw: String?): String? {
        if (raw == null || raw.length !in 1..1024 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || !SourceAddresses.domain(url.host) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.host == "localhost") return null
        if (url.fragment?.let { !hashRoute.matches(it) } == true ||
            forbidden.containsMatchIn(url.pathSegments.joinToString("/"))) return null
        if (url.encodedPath == "/" && url.fragment == null && url.querySize == 0) return null
        for (i in 0 until url.querySize) {
            if (url.queryParameterName(i).lowercase() !in allowedKeys ||
                !identifier.matches(url.queryParameterValue(i).orEmpty())) return null
        }
        return url.toString()
    }

    fun declared(song: JSONObject): String? {
        val data = song.optJSONObject("data")
        for (key in arrayOf("shareUrl", "shareURL", "publicUrl", "webUrl")) {
            publicUrl(song.opt(key) as? String)?.let { return it }
            publicUrl(data?.opt(key) as? String)?.let { return it }
        }
        return null
    }

    fun forTrack(track: Track): String? {
        if (track.localUri != null || track.privateCloud || track.id.startsWith("cloud/") ||
            track.id.startsWith("unresolved:")) return null
        val source = track.libraryProvider?.sourceId ?: return null
        val id = track.remoteKey
        if (id.isBlank()) return null
        publicUrl(track.shareUrl)?.let { return it }
        val data = track.opaqueData?.takeIf { it.length in 3..32768 }?.let { runCatching { JSONObject(it) }.getOrNull() }
        // Also handle pre-upgrade tracks whose only copy of the public link lives in Song.data.
        data?.let { declared(it) }?.let { return it }
        return when (source) {
            "spotify" -> id.removePrefix("spotify:track:").takeIf(spotify::matches)?.let { "https://open.spotify.com/track/$it" }
            "qq" -> (data?.string("qqMid") ?: id).takeIf { qq.matches(it) && it.any(Char::isLetter) }
                ?.let { "https://y.qq.com/n/ryqq/songDetail/$it" }
            "kugou" -> (data?.string("kugouHash") ?: id).takeIf(hash::matches)?.let { "https://www.kugou.com/song/#hash=$it" }
            "qishui" -> id.takeIf(numeric::matches)?.let { "https://music.douyin.com/qishui/share/track?track_id=$it" }
            "bodian" -> id.takeIf(numeric::matches)?.let { "https://www.kuwo.cn/play_detail/$it" }
            else -> null
        }
    }
}

internal data class SongShare(val url: String?, val text: String) {
    companion object {
        fun from(track: Track): SongShare? {
            val url = SongLinks.forTrack(track)
            val text = url ?: listOf(track.title, track.artist).filter(String::isNotBlank).joinToString(" — ")
            return text.takeIf(String::isNotBlank)?.let { SongShare(url, it) }
        }
    }
}

@Composable
internal fun SongShareActions(share: SongShare, dismiss: () -> Unit) {
    val context = LocalContext.current
    val report = rememberCodaToast()
    if (share.url != null) CodaMenuItem("复制链接", icon = PlayerIcons.CopyLink) {
        dismiss()
        try {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(ClipData.newPlainText("歌曲链接", share.url))
            if (android.os.Build.VERSION.SDK_INT < 33) report("链接已复制")
        } catch (_: RuntimeException) {
            report("无法复制链接")
        }
    }
    CodaMenuItem("分享", icon = PlayerIcons.Share) {
        dismiss()
        try {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, share.text), null))
        } catch (_: RuntimeException) {
            report("没有可用的分享应用")
        }
    }
}
