// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

private const val COMMENT_LIMIT = 20

internal fun scriptComments(raw: JSONObject, sort: SongCommentSort, cursor: CommentCursor): CommentsPage {
    val hot = raw.optJSONArray("hotComments")
    val source = if (sort == SongCommentSort.Hot && hot != null && hot.length() > 0) hot else raw.optJSONArray("comments")
    if (source == null) throw PluginFailure("invalid-response", "插件未返回评论列表")
    val rows = source.objects().mapNotNull { row ->
        val id = row.string("id") ?: return@mapNotNull null
        val user = row.optJSONObject("user") ?: return@mapNotNull null
        val author = SongComment.Author(user.string("id"), user.text("nickname").orEmpty(), user.scriptCover("avatarUrl"))
        val replies = listOfNotNull(row.optJSONObject("replyTo")?.let {
            SongComment.Reply(commentAuthor(null, it.text("nickname")), it.text("content"))
        })
        SongComment(id, author, row.text("content").orEmpty(), commentTime(row.string("time")),
            row.commentCount("likedCount") ?: 0, row.optBoolean("liked"), replies)
    }
    if (source.length() > 0 && rows.isEmpty()) throw PluginFailure("invalid-response", "插件返回的评论无效")
    val more = raw.commentFlag("hasMore", "more") ?: (source.length() >= COMMENT_LIMIT)
    val next = if (more && rows.isNotEmpty())
        CommentCursor(cursor.offset + source.length(), rows.last().time ?: cursor.beforeTime).encode() else null
    return CommentsPage(rows, next, raw.commentCount("total"))
}

/** Bind the provider and its credential revision once for all reads and mutations. */
internal class ScriptComments(
    private val session: SongCommentsSession,
    private val supports: (String) -> Boolean = { PluginHub.supports(session.provider, "coda.comments@1", it) },
    val needsLogin: Boolean = PluginHub.metadata(session.provider, "coda.comments@1")?.optBoolean("needsLogin") == true,
    private val invoke: (String, Array<out Any?>) -> Any? = { member, args ->
        val adapter = session.provider.requirePlatform()
        check(adapter.revision == session.account.credentialFingerprint &&
            PlaybackStreams.accountRevision(session.provider) == session.account) { "账号或插件授权已变更" }
        adapter.call("coda.comments@1", member, *args)
    },
) {
    val post = supports("postComment")
    val like = supports("likeComment")
    val delete = supports("deleteComment")

    fun read(track: Track, sort: SongCommentSort, token: String?): CommentsPage {
        require(track.playbackProvider == session.provider)
        val cursor = CommentCursor.decode(token)
        val raw = invoke("getComments", arrayOf(track.scriptSong(), sort.name.lowercase(), cursor.offset, COMMENT_LIMIT,
            if (cursor.offset >= 5000) cursor.beforeTime else 0L))
        return scriptComments(raw as? JSONObject ?: throw PluginFailure("invalid-response", "插件未返回评论列表"), sort, cursor)
    }

    fun write(track: Track, member: String, vararg args: Any?) {
        require(track.playbackProvider == session.provider && session.accountId != null &&
            session.accountId == session.account.id && supports(member))
        checkLibraryMutation(invoke(member, arrayOf(track.scriptSong(), *args)))
    }
}

internal data class CommentCursor(val offset: Int, val beforeTime: Long = 0) {
    fun encode(): String = "$offset/$beforeTime"

    companion object {
        fun decode(value: String?): CommentCursor = CommentCursor(
            value?.substringBefore('/')?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            value?.substringAfter('/', "")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }
}
