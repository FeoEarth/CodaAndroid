// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalFavoriteTargetsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val name = "targets-${UUID.randomUUID()}.db"
    private lateinit var db: LocalMusicIndex
    private lateinit var song: Track
    private lateinit var other: Track

    @Before fun prepare() {
        app.getSharedPreferences("coda", Context.MODE_PRIVATE).edit()
            .remove(Library.LOCAL).remove(Library.FAVORITES).commit()
        db = LocalMusicIndex(app, name).open()
        db.beginScan()
        db.stage((1..2).map { n ->
            LocalProbe(LocalFile("file:$n", "content://test/$n", "$n.flac", "Music", 500, 100),
                LocalTags(mapOf(LocalField.Title to "曲目$n"), 90000, "audio/flac"), "hash$n")
        })
        db.finishScan("test", true)
        val songs = db.page(LocalQuery()).songs
        song = songs.first().track
        other = songs.last().track
    }

    @After fun close() {
        db.close()
        app.deleteDatabase(name)
    }

    @Test fun explicitFavoritesAreIdempotentAndIndependentOfLocalPlaylistMembership() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val library = Library(app)
        val music = LocalMusicRepository(app)
        val refs = LibraryReferences(scope, library, music)
        val remote = Track("platform:1", "来自平台", "歌手")
        try {
            val playlist = db.createPlaylist("留在本机", listOf(song.id))
            refs.setLocalFavorite(song, true)
            refs.setLocalFavorite(remote, true)
            refs.setLocalFavorite(song, true)
            assertEquals(listOf(remote.id, song.id), refs.favorites.map(Track::id))
            refs.setLocalFavorite(song, false)
            refs.setLocalFavorite(song, false)
            assertEquals(setOf(remote.id), refs.favoriteIds)
            assertEquals(listOf(remote), library.tracks(Library.FAVORITES))
            assertEquals(1, db.playlistTargets(song.id, "", 0)!!.occurrences[playlist])
        } finally {
            scope.cancel()
            music.index.close()
            library.preferences.edit().remove(Library.FAVORITES).commit()
        }
    }

    @Test @Config(sdk = [26, 35])
    fun searchMembershipAndCreationSurviveReopeningAndPageChanges() {
        db.editPlaylistTarget(song.id, LocalPlaylistEdit.Create(" 夏日 100%_ "))
        val first = db.playlistTargets(song.id, "夏日 100%_", 0)!!
        val pid = first.page.groups.single().key
        assertEquals("夏日 100%_", first.page.groups.single().title)
        assertEquals(1, first.occurrences.getValue(pid))
        repeat(10) { db.createPlaylist("其他 $it", listOf(other.id)) }
        db.close()
        db = LocalMusicIndex(app, name).open()
        val newest = db.playlistTargets(song.id, "", 0)!!
        assertTrue(newest.page.more)
        assertTrue(newest.occurrences.isEmpty())
        assertEquals(first, db.playlistTargets(song.id, "", 1))
        assertTrue(db.playlistTargets(song.id, "' OR 1=1 --", 0)!!.page.groups.isEmpty())
        assertTrue(db.playlistTargets(other.id, "夏日", 0)!!.occurrences.isEmpty())
    }

    @Test fun repeatedWritesNeverDuplicateAndStaleRemovalsProtectImportedRepeats() {
        val pid = db.createPlaylist("重复", listOf(other.id))
        val add = LocalPlaylistEdit.Membership(pid, true, 0)
        val remove = LocalPlaylistEdit.Membership(pid, false, 1)
        repeat(2) { db.editPlaylistTarget(song.id, add) }
        assertEquals(1, db.playlistTargets(song.id, "", 0)!!.occurrences.getValue(pid))
        db.addMember(pid, song.id)
        assertThrows(IllegalStateException::class.java) { db.editPlaylistTarget(song.id, remove) }
        assertEquals(2, db.playlistTargets(song.id, "", 0)!!.occurrences.getValue(pid))
        repeat(2) { db.editPlaylistTarget(song.id, remove.copy(observedCount = 2)) }
        assertEquals(listOf(other.id), db.page(LocalQuery(LocalShelf.Playlists, pid)).songs.map { it.track.id })
        db.deletePlaylist(pid)
        assertThrows(IllegalStateException::class.java) { db.editPlaylistTarget(song.id, add) }
    }

    @Test fun inlineCreationOnlyDismissesAfterTheSongIsSaved() = runBlocking {
        val draft = FavoriteDraft(null)
        var closes = 0
        suspend fun save(id: String) = draft.saveLocal({ db.editPlaylistTarget(id, it) }, { closes++ })
        draft.title = "  "
        save(song.id)
        assertEquals(0, closes)
        draft.title = "  新歌单  "
        save("remote:1")
        assertNotNull(draft.error)
        assertFalse(draft.savingLocal)
        assertEquals(0, closes)
        save(song.id)
        assertNull(draft.error)
        assertEquals(1, closes)
        val saved = db.playlistTargets(song.id, "", 0)!!
        assertEquals("新歌单", saved.page.groups.single().title)
        assertEquals(1, saved.occurrences.values.single())
    }

    @Test fun creationRejectsHiddenOrNonLocalSongsWithoutLeavingEmptyLists() {
        assertThrows(IllegalArgumentException::class.java) {
            db.editPlaylistTarget(song.id, LocalPlaylistEdit.Create("   "))
        }
        db.hide(song.id)
        for (id in listOf(song.id, "remote:1")) {
            assertNull(db.playlistTargets(id, "", 0))
            assertThrows(IllegalStateException::class.java) {
                db.editPlaylistTarget(id, LocalPlaylistEdit.Create("不可用"))
            }
        }
        assertTrue(db.page(LocalQuery(LocalShelf.Playlists)).groups.isEmpty())
    }
}
