// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class SongCommentSourcesTest {
    private val provider = MusicProvider.QQ
    private val owner = MusicProvider.Netease
    private val original = Track("101", "晴天", "周杰伦", "叶惠美", duration = 269_000)
    private val target = original.copy(id = "qq:abc", sourceId = "qq", remoteId = "abc", duration = 269_500,
        opaqueData = """{"qqSongId":123}""")
    private val key = SongCommentsSession(provider, PlaybackAccount("7", "revision", PlaybackAccounts.version(provider).epoch), "7", 1)

    @Test fun sourcesRequireEnabledCommentsAndOnlyForeignSourcesNeedSearch() {
        val order = listOf(provider, MusicProvider.Kugou, owner, MusicProvider.Qishui)
        val directory = PlatformDirectory(order, disabled = setOf(MusicProvider.Kugou))
        fun available(track: Track) = commentProviders(track, directory, order,
            { it != MusicProvider.Qishui }, { it != owner })
        assertEquals(listOf(provider, owner), available(original))
        assertEquals(listOf(owner), available(original.copy(privateCloud = true)))
        assertTrue(commentProviders(original, directory, listOf(provider), { true }, { false }).isEmpty())
    }

    @Test fun guestSearchSharedAcrossTabsAndSessionChangesInvalidateMatches() = runBlocking {
        val calls = AtomicInteger()
        val guest = key.copy(accountId = null, account = PlaybackAccount(null, "guest"))
        val sources = SongCommentSources(original, this, PlaybackVersionIndex()) { _, query ->
            assertEquals("晴天 周杰伦", query)
            calls.incrementAndGet()
            listOf(target)
        }
        assertSame(original, sources.resolve(guest.copy(provider = owner)))
        assertEquals(0, calls.get())
        List(8) { async { sources.resolve(guest) } }.awaitAll().forEach { assertSame(target, it) }
        assertSame(target, sources.resolve(guest))
        assertEquals(1, calls.get())
        assertSame(target, sources.resolve(key))
        assertEquals(2, calls.get())
    }

    @Test fun aggregateVersionRetainsOpaqueDataWithoutSearch() = runBlocking {
        val index = PlaybackVersionIndex().apply { remember(original, listOf(target), true) }
        val sources = SongCommentSources(original, this, index) { _, _ -> error("unexpected search") }
        assertSame(target, sources.resolve(key))
    }

    @Test fun retryTransientFailuresButCacheAmbiguityAndWrongRecordings() = runBlocking {
        val worker = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val calls = AtomicInteger()
            val sources = SongCommentSources(original, worker, PlaybackVersionIndex()) { _, _ ->
                when (calls.incrementAndGet()) {
                    1 -> throw IOException()
                    2 -> listOf(target, target.copy(id = "qq:def", remoteId = "def"))
                    else -> listOf(target.copy(artist = "其他歌手"), target.copy(title = "晴天 (Live)"))
                }
            }
            assertTrue(runCatching { sources.resolve(key) }.exceptionOrNull() is IOException)
            assertFalse(sources.isMissing(key))
            repeat(2) { assertNull(sources.resolve(key)) }
            assertTrue(sources.isMissing(key))
            assertNull(sources.resolve(key.copy(generation = 2)))
            assertEquals(3, calls.get())
        } finally {
            worker.cancel()
        }
    }

    private fun page(id: String) = JSONObject("""{"comments":[{"id":"$id","user":{"id":"7"},"content":"test"}],"hasMore":true}""")
    private suspend fun waitFor(done: () -> Boolean) = withTimeout(5000) { while (!done()) delay(1) }

    @Test fun allOperationsUseMatchedSongAndReplyId() = runBlocking {
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        val script = ScriptComments(key, { true }, false) { member, args ->
            val song = args.first() as JSONObject
            assertEquals("abc", song.getString("id"))
            assertEquals(123, song.getJSONObject("data").getInt("qqSongId"))
            calls.add(member to args.drop(1))
            if (member == "getComments") page("c:7") else null
        }
        var selected = provider
        val store = SongCommentsStore(key, SongCommentSort.Hot, this, { listOf(owner, provider) },
            { false }, { selected = it }, { target }, { selected == provider }, script)
        try {
            store.open()
            waitFor { !store.isLoading }
            val row = store.comments.single()
            store.toggleLike(row)
            waitFor { store.busyCommentIDs.isEmpty() }
            assertTrue(store.comments.single().liked)
            store.reply(row)
            store.edit(" hello ")
            store.send()
            assertFalse(store.select(owner))
            waitFor { !store.isSubmitting && !store.isLoading }
            assertEquals(SongCommentSort.Latest, store.sort)
            store.delete(store.comments.single())
            waitFor { store.busyCommentIDs.isEmpty() && !store.isLoading }
            assertTrue(store.comments.isEmpty())
            assertTrue(calls.contains("likeComment" to listOf("c:7", true)))
            assertTrue(calls.contains("postComment" to listOf("hello", "c:7")))
            assertTrue(calls.contains("deleteComment" to listOf("c:7")))
            assertFalse(store.select(MusicProvider.Bodian))
            assertTrue(store.select(owner))
            assertEquals(owner, selected)
        } finally { store.close() }
    }

    @Test fun pageFailurePreservesRowsAndOffsetAndDuplicatesStopPaging() = runBlocking {
        val offsets = mutableListOf<Int>()
        val script = ScriptComments(key, { false }, false) { _, args ->
            offsets.add(args[2] as Int)
            if (offsets.size == 2) throw IOException("retry")
            page("c:1")
        }
        val store = SongCommentsStore(key, SongCommentSort.Latest, this, { listOf(provider) },
            { false }, {}, { target }, { true }, script)
        try {
            store.open()
            waitFor { !store.isLoading }
            store.loadMore()
            waitFor { !store.isLoadingMore }
            assertEquals("retry", store.loadMoreError)
            assertTrue(store.hasMore)
            store.loadMore()
            waitFor { !store.isLoadingMore }
            assertEquals(listOf(0, 1, 1), offsets)
            assertFalse(store.hasMore)
            assertEquals(1, store.comments.size)
        } finally { store.close() }
    }

    @Test fun deepPaginationUsesServerTimeAndRejectsInvalidPages() {
        val times = mutableListOf<Long>()
        val script = ScriptComments(key, { true }, false) { _, args ->
            times.add(args.last() as Long)
            page("c:1")
        }
        script.read(target, SongCommentSort.Hot, "4999/123")
        script.read(target, SongCommentSort.Hot, "5000/123")
        assertEquals(listOf(0L, 123L), times)
        assertThrows(PluginFailure::class.java) { scriptComments(JSONObject(), SongCommentSort.Hot, CommentCursor(0)) }
        val rows = JSONArray(List(20) { page("c:$it").getJSONArray("comments").get(0) })
        assertNotNull(scriptComments(JSONObject().put("comments", rows), SongCommentSort.Hot, CommentCursor(0)).next)
    }

    @Test fun loginGatePreventsLookupAndGuestWrites() = runBlocking<Unit> {
        val guest = key.copy(accountId = null, account = PlaybackAccount(null, "guest"))
        val script = ScriptComments(guest, { true }, true) { _, _ -> error("unexpected call") }
        var located = false
        val store = SongCommentsStore(guest, SongCommentSort.Hot, this, { listOf(provider) },
            { false }, {}, { located = true; target }, { true }, script)
        try {
            store.open()
            waitFor { !store.isLoading }
            assertFalse(located)
            assertFalse(store.canWrite)
            assertTrue(store.errorMessage.orEmpty().contains("登录"))
            assertThrows(IllegalArgumentException::class.java) { script.write(target, "postComment", "test", null) }
        } finally { store.close() }
    }

    @Test fun lateResultAfterAccountChangeCannotPublish() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var current = true
        val script = ScriptComments(key, { true }, false) { _, _ ->
            started.complete(Unit)
            runBlocking { withTimeout(5000) { release.await() } }
            page("stale")
        }
        val store = SongCommentsStore(key, SongCommentSort.Hot, this, { listOf(provider) },
            { false }, {}, { target }, { current }, script)
        try {
            store.open()
            withTimeout(5000) { started.await() }
            current = false
            release.complete(Unit)
            waitFor { !store.isLoading }
            assertTrue(store.comments.isEmpty())
            assertFalse(store.hasMore)
            store.edit("test")
            store.send()
            assertFalse(store.isSubmitting)
        } finally {
            release.complete(Unit)
            store.close()
        }
    }
}
