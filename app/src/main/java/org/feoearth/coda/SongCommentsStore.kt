// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda's SongCommentsStore.swift.
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal class SongCommentsStore(
    val session: SongCommentsSession,
    initialSort: SongCommentSort,
    parent: CoroutineScope,
    private val available: () -> List<MusicProvider>,
    private val missing: (MusicProvider) -> Boolean,
    private val selectSource: (MusicProvider) -> Unit,
    private val locate: suspend () -> Track?,
    private val isCurrent: () -> Boolean,
    private val script: ScriptComments = ScriptComments(session),
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private var loadJob: Job? = null
    private var generation = 0L
    private val usedCursors = mutableSetOf<String>()
    private val deletedComments = mutableSetOf<String>()
    private var likesDuringLoad: MutableMap<String, Boolean>? = null
    private var cursor by mutableStateOf<String?>(null)
    private var pendingRefresh by mutableStateOf<CommentsPage?>(null)

    val provider = session.provider
    val needsLogin get() = script.needsLogin
    val providers get() = available()
    private var target by mutableStateOf<Track?>(null)
    val supportsPost get() = target != null && script.post
    val supportsLike get() = target != null && script.like
    val canWrite get() = session.accountId != null && target != null
    val isUnavailable get() = isMissing(provider)
    fun isMissing(provider: MusicProvider) = missing(provider)

    fun select(option: MusicProvider): Boolean {
        if (option == provider || option !in providers || isSubmitting || !scope.isActive || !isCurrent()) return false
        selectSource(option)
        close()
        return true
    }

    val hasMore get() = cursor != null
    val hasPendingRefresh get() = pendingRefresh != null
    var sort by mutableStateOf(initialSort)
        private set
    var comments by mutableStateOf<List<SongComment>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isRefreshing by mutableStateOf(false)
        private set
    var isLoadingMore by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var refreshError by mutableStateOf<String?>(null)
        private set
    var loadMoreError by mutableStateOf<String?>(null)
        private set
    var busyCommentIDs by mutableStateOf<Set<String>>(emptySet())
        private set
    var isSubmitting by mutableStateOf(false)
        private set
    var actionError by mutableStateOf<String?>(null)
        private set
    var draft by mutableStateOf("")
        private set
    var replyingTo by mutableStateOf<SongComment?>(null)
        private set
    var sent by mutableIntStateOf(0)
        private set

    fun close() = scope.cancel()

    fun open() {
        if (!isLoading && !hasPendingRefresh) reload()
    }

    fun select(option: SongCommentSort): Boolean {
        if (!isCurrent() || sort == option || isSubmitting) return false
        sort = option
        clearList()
        reload()
        return true
    }

    fun reload(pull: Boolean = false) {
        if (!isCurrent() || !scope.isActive) return
        generation += 1
        loadJob?.cancel()
        pendingRefresh = null
        errorMessage = null
        refreshError = null
        loadMoreError = null
        isLoadingMore = false
        isLoading = true
        isRefreshing = pull || comments.isNotEmpty()
        loadPage(null)
    }

    fun applyRefresh(): Boolean {
        val page = pendingRefresh ?: return false
        if (!isCurrent()) return false
        if (isLoadingMore) {
            generation += 1
            loadJob?.cancel()
            likesDuringLoad = null
            isLoadingMore = false
        }
        pendingRefresh = null
        loadMoreError = null
        replaceFirstPage(page)
        return true
    }

    fun loadMore() {
        val next = cursor ?: return
        if (!isCurrent() || isLoading || isLoadingMore) return
        loadMoreError = null
        isLoadingMore = true
        loadPage(next)
    }

    private fun loadPage(offset: String?) {
        val request = generation
        val requestedSort = sort
        val likes = mutableMapOf<String, Boolean>()
        likesDuringLoad = likes
        loadJob = scope.launch {
            try {
                if (script.needsLogin && session.accountId == null)
                    throw IllegalStateException("登录${provider.label}后查看评论")
                val song = target ?: locate()
                if (generation != request || !isCurrent()) return@launch
                if (song == null) {
                    errorMessage = "${provider.label}没有找到这首歌"
                    return@launch
                }
                check(song.playbackProvider == provider) {
                    "账号或插件授权已变更"
                }
                target = song
                val page = runInterruptible(Dispatchers.IO) { script.read(song, requestedSort, offset) }
                if (generation != request || !isCurrent()) return@launch
                val seen = mutableSetOf<String>()
                if (offset != null) comments.mapTo(seen, SongComment::id)
                val incoming = page.rows.asSequence().filter { it.id !in deletedComments && seen.add(it.id) }
                    .map { row -> likes[row.id]?.let { row.withLike(it) } ?: row }.toList()
                if (offset == null) {
                    val firstPage = page.copy(rows = incoming)
                    // Keep the currently paginated snapshot while the reader is away from the top.
                    if (comments.isNotEmpty()) pendingRefresh = firstPage else replaceFirstPage(firstPage)
                } else {
                    usedCursors += offset
                    comments = comments + incoming
                    cursor = page.next?.takeIf { incoming.isNotEmpty() && it !in usedCursors }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != request || !isCurrent()) return@launch
                val message = error.localizedMessage ?: "评论加载失败"
                when {
                    offset != null -> loadMoreError = message
                    comments.isNotEmpty() -> refreshError = message
                    else -> errorMessage = message
                }
            } finally {
                if (generation == request) {
                    isLoading = false
                    isRefreshing = false
                    isLoadingMore = false
                    likesDuringLoad = null
                }
            }
        }
    }

    private fun replaceFirstPage(page: CommentsPage) {
        usedCursors.clear()
        comments = page.rows
        cursor = page.next?.takeIf { page.rows.isNotEmpty() }
    }

    private fun clearList() {
        comments = emptyList()
        cursor = null
        usedCursors.clear()
    }

    fun toggleLike(comment: SongComment) {
        if (!supportsLike) return
        val liked = !(comments.firstOrNull { it.id == comment.id } ?: comment).liked
        write(comment.id, { track ->
            script.write(track, "likeComment", comment.id, liked)
        }) {
            likesDuringLoad?.set(comment.id, liked)
            fun updateLike(row: SongComment) = if (row.id == comment.id) row.withLike(liked) else row
            comments = comments.map(::updateLike)
            pendingRefresh = pendingRefresh?.let { it.copy(rows = it.rows.map(::updateLike)) }
        }
    }

    fun edit(text: String) {
        if (!isSubmitting && text.length <= 500) draft = text
    }

    fun reply(comment: SongComment) {
        if (supportsPost && canWrite && !isSubmitting && isCurrent()) replyingTo = comment
    }

    fun cancelReply() {
        if (!isSubmitting) replyingTo = null
    }

    fun dismissActionError() {
        actionError = null
    }

    fun send() {
        val text = draft.trim().takeIf { it.isNotEmpty() && it.length <= 500 } ?: return
        if (!supportsPost) return
        val replyId = replyingTo?.id
        write(null, { track ->
            script.write(track, "postComment", text, replyId)
        }) {
            draft = ""
            replyingTo = null
            if (sort != SongCommentSort.Latest) {
                sort = SongCommentSort.Latest
                clearList()
            }
            sent += 1
            reload()
        }
    }

    fun canDelete(comment: SongComment): Boolean = canWrite && comment.user.userId == session.accountId &&
        script.delete

    fun delete(comment: SongComment) {
        if (!canDelete(comment)) return
        write(comment.id, { track ->
            script.write(track, "deleteComment", comment.id)
        }) {
            deletedComments += comment.id
            if (comments.any { it.id == comment.id }) {
                comments = comments.filterNot { it.id == comment.id }
                cursor = cursor?.let {
                    val current = CommentCursor.decode(it)
                    current.copy(offset = (current.offset - 1).coerceAtLeast(0)).encode()
                }
            }
            if (replyingTo?.id == comment.id) replyingTo = null
            reload()
        }
    }

    private fun write(commentId: String?, request: (Track) -> Unit, apply: () -> Unit) {
        val song = target ?: return
        if (!canWrite || !scope.isActive || !isCurrent()) return
        if (commentId == null) {
            if (isSubmitting) return
            isSubmitting = true
        } else {
            if (commentId in busyCommentIDs || commentId in deletedComments) return
            busyCommentIDs += commentId
        }
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) { request(song) }
                if (isCurrent()) apply()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent()) actionError = error.localizedMessage ?: "评论操作失败"
            } finally {
                if (commentId == null) isSubmitting = false else busyCommentIDs -= commentId
            }
        }
    }
}

private fun SongComment.withLike(value: Boolean): SongComment = if (liked == value) this else
    copy(liked = value, likedCount = (likedCount.toLong() + if (value) 1 else -1).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
