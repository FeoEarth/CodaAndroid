package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

internal enum class SongCommentSort(val title: String) {
    Hot("热门"), Latest("最新"),
}

internal data class SongComment(
    val id: String,
    val user: Author,
    val content: String,
    val time: Long?,
    val likedCount: Int,
    val liked: Boolean,
    val beReplied: List<Reply>,
) {
    data class Author(val userId: String? = null, val nickname: String, val avatarUrl: String? = null)
    data class Reply(val user: Author?, val content: String?)
}

internal data class CommentsPage(val rows: List<SongComment>, val next: String?, val total: Int? = null)

internal fun JSONArray?.objects(): List<JSONObject> = this?.let { array ->
    (0 until array.length()).mapNotNull(array::optJSONObject)
}.orEmpty()

internal fun JSONObject.string(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    when (val value = opt(key)) {
        is String -> value
        is Number -> value.toString()
        is Boolean -> value.toString()
        else -> null
    }?.trim()?.takeIf(String::isNotEmpty)
}

/** Text-only accessor for provider values that are about to become user-visible metadata. */
internal fun JSONObject.text(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    (opt(key) as? String).safeDisplayText()
}

/** Alias that makes the user-visible intent explicit at provider parsing call sites. */
internal fun JSONObject.displayText(vararg keys: String): String? = text(*keys)

/** Reject serialized containers and control characters at a display boundary. */
internal fun String?.safeDisplayText(): String? {
    val value = this?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) return null
    if (value.startsWith('{') && value.endsWith('}') && runCatching { JSONObject(value) }.isSuccess) return null
    if (value.startsWith('[') && value.endsWith(']') && runCatching { JSONArray(value) }.isSuccess) return null
    return value
}

internal fun JSONObject.commentCount(vararg keys: String): Int? =
    string(*keys)?.toLongOrNull()?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()

internal fun JSONObject.commentFlag(vararg keys: String): Boolean? = keys.firstNotNullOfOrNull { key ->
    when (string(key)?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
}

internal fun commentAvatar(raw: String?): String? {
    val address = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val secure = when {
        address.startsWith("//") -> "https:$address"
        address.startsWith("http://", ignoreCase = true) -> "https://" + address.substring(7)
        else -> address
    }
    return runCatching { URI(secure.replace("{size}", "%7Bsize%7D")) }.getOrNull()
        ?.takeIf { it.scheme.equals("https", ignoreCase = true) && it.host != null && it.userInfo == null }
        ?.toASCIIString()
}

private val kugouAvatarSize = Regex("/(stdmusic|softhead|custom)/[0-9]+/")
private val qqImageSize = Regex("(T00[12])R[0-9]+x[0-9]+(M000)")

internal fun commentAvatarThumbnail(url: String): String {
    val image = url.toHttpUrlOrNull() ?: return url
    val path = when {
        image.host == "kugou.com" || image.host.endsWith(".kugou.com") ->
            kugouAvatarSize.replaceFirst(image.encodedPath, "/${'$'}1/96/").replace("%7Bsize%7D", "96", ignoreCase = true)
        image.host == "y.gtimg.cn" || image.host.endsWith(".qpic.cn") ->
            qqImageSize.replaceFirst(image.encodedPath, "${'$'}1${'$'}2")
        else -> return coverUrl(url, 96)
    }
    return image.newBuilder().encodedPath(path).build().toString()
}

// Provider timestamps arrive as epoch seconds, epoch milliseconds or local dates.
internal fun commentTime(value: String?): Long? {
    val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    text.toDoubleOrNull()?.let { raw ->
        if (!raw.isFinite() || raw <= 0) return null
        val millis = if (raw < 10_000_000_000) raw * 1_000 else raw
        return millis.toLong().takeIf { it in 1..253_402_300_799_999 }
    }
    val inChina = ZoneId.of("Asia/Shanghai")
    return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(text.replace(' ', 'T')).atZone(inChina).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDate.parse(text).atStartOfDay(inChina).toInstant().toEpochMilli() }.getOrNull()
}

internal fun commentAuthor(userId: String?, nickname: String?, avatarUrl: String? = null): SongComment.Author? {
    val id = userId?.takeIf { it != "0" && it.isNotBlank() }
    val name = nickname.safeDisplayText()?.takeUnless { it == id }.orEmpty()
    val avatar = commentAvatar(avatarUrl)
    if (id == null && name.isEmpty() && avatar == null) return null
    return SongComment.Author(id, name, avatar)
}

internal fun JSONObject.commentReplies(
    vararg fields: String, user: (JSONObject) -> SongComment.Author?,
): List<SongComment.Reply> = fields.firstNotNullOfOrNull { key ->
    optJSONArray(key)?.objects() ?: optJSONObject(key)?.let(::listOf)
}.orEmpty().map { row ->
    val content = listOf("content", "comment_content", "commentContent", "commentcontent", "text")
        .firstNotNullOfOrNull { (row.opt(it) as? String).safeDisplayText() }
    SongComment.Reply(user(row), content)
}

internal fun commentRow(
    id: String?, user: SongComment.Author?, content: String?, likes: Int,
    liked: Boolean = false, time: Long? = null, replies: List<SongComment.Reply> = emptyList(), fallbackName: String,
): SongComment? {
    val text = content.safeDisplayText() ?: return null
    val key = id?.takeIf(String::isNotBlank) ?: "missing:${listOf(user, text, time).hashCode()}"
    val author = user?.copy(nickname = user.nickname.ifBlank { fallbackName }) ?: SongComment.Author(nickname = fallbackName)
    return SongComment(key, author, text, time, likes.coerceAtLeast(0), liked, replies)
}
