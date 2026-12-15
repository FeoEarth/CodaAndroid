// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LibraryFavoritesTest {
    private val provider = MusicProvider.of("demo")
    private val stamp = LibrarySession(provider, "account", 1, "installation-1")
    private fun created() = JSONObject("""{"id":"00027","isOwned":true,"title":"新歌单","data":{"key":"opaque"}}""")

    @Test fun sdkVoidIsValidButFalseAndErrorsNeverConfirmChanges() {
        listOf(null, JSONObject.NULL, true, JSONObject("""{"ok":true}"""), JSONObject("""{"code":200}"""))
            .forEach(::checkLibraryMutation)
        for (bad in listOf(false, "error", 0, JSONArray(), JSONObject(), JSONObject("""{"success":false}"""),
            JSONObject("""{"ok":true,"error":"private"}"""), JSONObject("""{"code":403,"success":true}"""),
            JSONObject("""{"code":200,"result":false}"""))) {
            val failure = assertThrows(PluginFailure::class.java) { checkLibraryMutation(bad) }
            assertFalse(failure.message.orEmpty().contains("private"))
        }
    }

    @Test fun addingRequiresTheReturnedOwnerAndRealIdNeverTheNameOrSyntheticHandle() {
        val entry = requireNotNull(createdPlaylist(created(), provider, stamp.account))
        assertTrue(entry.editablePlaylist)
        assertEquals("00027", entry.playlistHandle)
        assertEquals("00027", entry.scriptItem().getString("id"))
        assertEquals("opaque", entry.scriptItem().getJSONObject("data").getString("key"))
        assertNull(createdPlaylist(null, provider, stamp.account))
        assertNull(createdPlaylist(JSONObject("""{"title":"新歌单"}"""), provider, stamp.account))
        for (value in listOf(created().put("ownerId", "another"), created().put("id", false),
            created().put("id", "0"), created().put("id", "@liked"), created().put("isLiked", true),
            created().put("isDaily", true), created().put("type", "chart"), created().put("success", false), created().put("isOwned", false))) {
            assertThrows(PluginFailure::class.java) { createdPlaylist(value, provider, stamp.account) }
        }
    }

    @Test fun foreignOrSubscribedLikesAreNeitherPersonalFavoritesNorWritable() {
        fun likes() = created().put("isLiked", true)
        fun entry(item: JSONObject) = item.scriptEntry(provider, CatalogKind.Playlists).forLibraryAccount(stamp.account)
        assertTrue(entry(likes().put("ownerId", stamp.account)).likedList)
        assertTrue(entry(likes().apply { remove("isOwned") }).likedList)
        for (invalid in listOf(likes().put("ownerId", "another"), likes().put("isSubscribed", true),
            likes().put("isDaily", true), likes().put("type", "chart"), likes().put("type", "radio"))) {
            val result = entry(invalid)
            assertFalse(result.likedList)
            assertFalse(result.editablePlaylist)
        }
    }

    @Test fun nestedPagesCannotConfirmAbsenceUntilTheLastPage() {
        val entry = requireNotNull(createdPlaylist(created(), provider, stamp.account))
        val page = JSONObject("""{"items":[{"id":"one"}],"hasMore":true}""")
        val detail = JSONObject().put("songs", page)
        assertNull(membershipSnapshot(provider, detail, entry).contains("demo:two"))
        page.put("hasMore", false).put("total", 2)
        assertNull(membershipSnapshot(provider, detail, entry).contains("demo:two"))
        page.put("total", 1)
        assertEquals(false, membershipSnapshot(provider, detail, entry).contains("demo:two"))
    }

    @Test fun malformedOrPartialPlaylistsCannotMasqueradeAsAnEmptyLibrary() {
        val entry = requireNotNull(createdPlaylist(created(), provider, stamp.account))
        val song = JSONObject("""{"id":"id-with:colon"}""")
        val detail = JSONObject().put("songs", JSONArray().put(song)).put("playlist", created().put("trackCount", 3))
        val snapshot = membershipSnapshot(provider, detail, entry)
        assertEquals(true, snapshot.contains("demo:id-with:colon"))
        assertNull(snapshot.contains("demo:unseen"))
        assertEquals(false, membershipSnapshot(provider, JSONArray(), null).contains("demo:missing"))
        for (bad in listOf(null, false, JSONObject(), JSONObject("""{"items":[],"error":"bad"}"""),
            JSONArray().put(song).put(false), detail.put("playlist", created().put("id", "another")))) {
            assertThrows(PluginFailure::class.java) { membershipSnapshot(provider, bad, entry) }
        }
    }

    @Test fun memberReadsCoalesceAndAMutationRetiresOlderResponses() = runBlocking {
        val cache = PlaylistMembership(this) { it == stamp }
        val started = CompletableDeferred<Unit>()
        val delayed = CompletableDeferred<Unit>()
        var requests = 0
        val readers = List(5) {
            async {
                cache.load(stamp, "list") {
                    requests++
                    started.complete(Unit)
                    delayed.await()
                    MembershipSnapshot(emptySet(), true)
                }
            }
        }
        started.await()
        cache.changed(stamp, "list", "song", true)
        delayed.complete(Unit)
        readers.awaitAll()
        assertEquals(1, requests)
        assertEquals(true, cache.read(stamp, "list", "song"))
        assertNull(cache.read(stamp, null, "song"))
        cache.load(stamp, "list") { error("cache miss") }
        assertEquals(true, cache.read(stamp, "list", "song"))
    }

    @Test fun memberQueriesAreBoundedAndPartialRemovalsStayKnown() = runBlocking {
        val cache = PlaylistMembership(this) { it == stamp }
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var running = 0
        var peak = 0
        val readers = List(10) { i ->
            async {
                cache.load(stamp, i.toString()) {
                    peak = maxOf(peak, ++running)
                    if (running == 3) full.complete(Unit)
                    release.await()
                    running--
                    MembershipSnapshot(setOf("held"), false)
                }
            }
        }
        full.await()
        release.complete(Unit)
        readers.awaitAll()
        assertEquals(3, peak)
        cache.changed(stamp, "1", "held", false)
        assertEquals(false, cache.read(stamp, "1", "held"))
        assertNull(cache.read(stamp, "1", "unseen"))
    }

    @Test fun aManualQueryCanResolveAnUnknownMemberWithoutChangingTheStar() = runBlocking {
        val cache = PlaylistMembership(this) { it == stamp }
        cache.load(stamp, null) { MembershipSnapshot(emptySet(), true) }
        cache.load(stamp, "list") { MembershipSnapshot(setOf("other"), false) }
        assertNull(cache.read(stamp, "list", "song"))
        cache.load(stamp, "list", force = true) { MembershipSnapshot(setOf("song"), true) }
        assertEquals(true, cache.read(stamp, "list", "song"))
        assertEquals(false, cache.read(stamp, null, "song"))
    }

    @Test fun aRejectedLikePreservesBothMembershipAndRecommendationSeeds() = runBlocking {
        val cache = PlaylistMembership(this) { it == stamp }
        val writer = LibraryWriter(this) { it == stamp }
        val song = Track("demo:1", "Song", "Artist", sourceId = "demo", remoteId = "1")
        cache.changed(stamp, null, song.favoriteHandle, true, likedTrack = song)
        val result = writer.execute(stamp) {
            checkLibraryMutation(false)
            cache.changed(stamp, null, song.favoriteHandle, false)
            FavoriteResult(true, "removed")
        }
        assertFalse(result.success)
        assertFalse(writer.busy)
        assertEquals(true, cache.read(stamp, null, song.favoriteHandle))
        assertEquals(listOf(song), cache.likedLibrary(stamp)?.candidates)
        cache.changed(stamp, null, song.favoriteHandle, false)
        assertEquals(false, cache.read(stamp, null, song.favoriteHandle))
        assertTrue(cache.likedLibrary(stamp)?.candidates?.isEmpty() == true)
    }

    @Test fun retiringTheFallbackLikesListKeepsOrdinaryPlaylistMembership() = runBlocking {
        val cache = PlaylistMembership(this) { it == stamp }
        cache.changed(stamp, "ordinary", "song", true)
        cache.changed(stamp, null, "song", true)
        val started = CompletableDeferred<Unit>()
        val oldRead = async {
            cache.load(stamp, null, force = true) {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        started.await()
        cache.invalidateLikes(stamp)
        oldRead.await()
        assertNull(cache.read(stamp, null, "song"))
        assertEquals(true, cache.read(stamp, "ordinary", "song"))
    }

    @Test fun membershipIsScopedToAccountGenerationAndInstallation() = runBlocking {
        var active = stamp
        val cache = PlaylistMembership(this) { it == active }
        cache.load(stamp, null) { MembershipSnapshot(setOf("song"), true) }
        assertEquals(true, cache.read(stamp, null, "song"))
        for (next in listOf(stamp.copy(account = "other"), stamp.copy(generation = 2), stamp.copy(revision = "new"))) {
            active = next
            assertNull(cache.read(stamp, null, "song"))
            assertNull(cache.read(next, null, "song"))
        }
        cache.invalidate(provider)
        active = stamp
        assertNull(cache.read(stamp, null, "song"))
    }

    @Test fun repeatTapCannotWriteTwiceAndAnExpiredCompletionIsNotSuccess() = runBlocking {
        var current = true
        val writer = LibraryWriter(this) { current }
        val album = CatalogEntry(123, "专辑", "", null, CatalogKind.Albums, provider)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val first = async {
            writer.execute(stamp, album) {
                started.complete(Unit)
                finish.await()
                FavoriteResult(true, "updated")
            }
        }
        started.await()
        assertTrue(writer.busy)
        assertTrue(writer.pending(album.copy(title = "更新后的标题")))
        assertFalse(writer.pending(album.copy(kind = CatalogKind.Artists)))
        assertFalse(writer.execute(stamp) { error("duplicate") }.success)
        current = false
        finish.complete(Unit)
        assertFalse(first.await().success)
        assertFalse(writer.busy)
        assertFalse(writer.pending(album))
    }

    @Test fun confirmedSubscriptionSurvivesLaggingListsWithoutDuplicatingRemoteMetadata() {
        val entry = CatalogEntry(123, "歌单", "", null, CatalogKind.Playlists, provider, remoteId = "playlist")
        val other = entry.copy(remoteId = "other")
        val added = listOf(other).withSubscription(entry, true, false)
        assertEquals(listOf(other, entry), added)
        val remote = entry.copy(id = 456, trackCount = 37)
        assertEquals(listOf(remote), listOf(remote).withSubscription(entry, true, false))
        assertEquals(listOf(other), added.withSubscription(remote, false, false))
        val artist = entry.copy(kind = CatalogKind.Artists, title = "Group")
        val alias = artist.copy(id = 456, title = "GROUP")
        assertFalse(alias.sameSubscription(artist, false))
        assertTrue(alias.sameSubscription(artist, true))
        assertFalse(alias.copy(provider = MusicProvider.of("other")).sameSubscription(artist, true))
        assertFalse(alias.copy(kind = CatalogKind.Albums).sameSubscription(artist.copy(kind = CatalogKind.Albums), true))
    }
}
