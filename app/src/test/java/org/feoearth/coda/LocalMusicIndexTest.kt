// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.common.util.UnstableApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.StringWriter
import java.util.UUID
import kotlin.system.measureTimeMillis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class LocalMusicIndexTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
    private val name = "local-${UUID.randomUUID()}.db"
    private lateinit var db: LocalMusicIndex

    @Before fun prepare() {
        prefs.edit().remove(Library.LOCAL).commit()
        db = LocalMusicIndex(context, name)
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private fun probe(n: Int, fingerprint: String = "sha$n", title: String = "星空 $n", disc: Int = 1): LocalProbe {
        val file = LocalFile("file:$n", "content://audio/$n", "音轨 $n.flac", "Music", 100, 200)
        return LocalProbe(file, LocalTags(mapOf(LocalField.Title to title, LocalField.Artist to "Singer$n",
            LocalField.Album to "深蓝", LocalField.AlbumArtist to "群星", LocalField.Number to "$n/9999",
            LocalField.Disc to "$disc/2", LocalField.Genre to "流行", LocalField.Gain to "-7.25 dB",
            LocalField.Isrc to "US-AA1-22-12345"), 120_000, "audio/flac", 96000, 24, 2), fingerprint)
    }

    private fun replace(vararg rows: LocalProbe, source: String = "tree") : ScanDelta {
        db.beginScan()
        db.stage(rows.toList())
        return db.finishScan(source, true)
    }

    @Test @Config(sdk = [26, 35])
    fun legacyReferencesSurviveIdempotentMigrationAndReopen() {
        val old = Track("local:content://audio/42", "曲名", "艺术家", album = "原专辑", duration = 10_000,
            localUri = "content://audio/42", localFilename = "old.flac", aliases = listOf("原名"))
        val raw = JSONArray().put(old.toJson()).put("broken").put(old.toJson()).toString()
        prefs.edit().putString(Library.LOCAL, raw).commit()
        db.open()
        assertEquals(1, db.skippedLegacy())
        assertEquals(old, db.page(LocalQuery()).songs.single().track.copy(localInfo = null))
        db.edit(old.id, mapOf(LocalField.Title to "新曲名"))
        db.close()
        db = LocalMusicIndex(context, name).open()
        assertEquals("新曲名", db.resolve(listOf(old)).single().title)
        assertEquals(old.id, db.page(LocalQuery(search = "新曲")).songs.single().track.id)
        assertEquals(raw, prefs.getString(Library.LOCAL, ""))
        assertEquals(1, db.searchCount("艺术"))
    }

    @Test fun movesKeepReferencesAndCopiesRemainDistinct() {
        db.open()
        replace(probe(1))
        val song = db.page(LocalQuery()).songs.single().track
        val list = db.createPlaylist("歌单", listOf(song.id, song.id))
        db.edit(song.id, mapOf(LocalField.Title to "保留"))
        val move = replace(probe(2, "sha1"))
        assertEquals(1, move.moved)
        val moved = db.resolve(listOf(song)).single()
        assertEquals(song.localInfo?.fileId, moved.localInfo?.fileId)
        assertEquals("content://audio/2", moved.localUri)
        assertEquals("保留", moved.title)
        assertEquals(listOf(moved, moved), db.page(LocalQuery(LocalShelf.Playlists, list)).songs.map { it.track })
        replace(probe(2, "sha1"), probe(3, "sha1"))
        val tracks = db.page(LocalQuery()).songs.map { it.track }
        assertEquals(2, tracks.map { it.id }.distinct().size)
        assertEquals(2, tracks.map { it.localInfo?.fileId }.distinct().size)
        assertEquals(1, tracks.map { it.localInfo?.recording }.distinct().size)
        assertEquals(2, db.page(LocalQuery(LocalShelf.Duplicates)).groups.single().count)
        db.edit(song.id, null)
        assertEquals("星空 2", db.find(song.id)?.track?.title)
        replace()
        assertEquals(2, db.page(LocalQuery(LocalShelf.Missing)).songs.size)
        assertEquals(0, replace(probe(4, "sha1")).moved)
        assertFalse(db.find(song.id)!!.available)
        db.beginScan()
        db.stage(listOf(probe(5)))
        db.finishScan(MANUAL_AUDIO, false, song.id)
        assertEquals("content://audio/5", db.find(song.id)?.track?.localUri)
    }

    @Test fun stagedPartialResultsNeverInvalidateAnExistingSourceAndAlternativeGrantWins() {
        db.open()
        val media = probe(1)
        replace(media, source = DEVICE_AUDIO)
        val track = db.page(LocalQuery()).songs.single().track
        assertTrue(db.current(media.file))
        assertFalse(db.current(media.file.copy(modified = 0)))
        assertFalse(db.current(media.file.copy(size = 1)))
        db.beginScan()
        db.stage(listOf(probe(2)))
        assertEquals(track, db.page(LocalQuery()).songs.single().track)
        val other = media.file.copy(uri = "content://tree/granted")
        replace(LocalProbe(other))
        db.revoke(DEVICE_AUDIO)
        assertEquals(other.uri, db.find(track.id)?.track?.localUri)
        assertTrue(db.find(track.id)!!.available)
        db.revoke("tree")
        assertFalse(db.find(track.id)!!.available)
        assertTrue(db.page(LocalQuery(), playableOnly = true).songs.isEmpty())
        replace(media, source = DEVICE_AUDIO)
        assertEquals(track.id, db.page(LocalQuery()).songs.single().track.id)
    }

    @Test fun pagedUnicodeSearchAndDiscOrderingUseSeparateRecordingAndAlbumKeys() {
        db.open()
        replace(probe(1, disc = 2), probe(2), probe(3, title = "ＡＢＣ 100%_"))
        val group = db.page(LocalQuery(LocalShelf.Albums)).groups.single()
        assertEquals("群星", group.subtitle)
        val album = LocalQuery(LocalShelf.Albums, group.key)
        assertTrue(db.page(album, limit = 2).more)
        assertEquals(listOf(2, 3, 1), (0..2).map { db.page(album, it, 1).songs.single().track.localInfo!!.number })
        assertFalse(db.page(album, 2, 1).more)
        assertEquals(1, db.searchCount("空 siNger2"))
        assertEquals(1, db.searchCount("abc %_"))
        assertEquals(0, db.searchCount("' OR 1=1 --"))
        assertEquals(3, db.searchCount("流行"))
        assertEquals(3, db.page(LocalQuery(LocalShelf.Artists)).groups.size)
        assertEquals(3, db.page(LocalQuery(LocalShelf.Folders)).groups.single().count)
        val first = db.page(album).songs.first().track
        assertEquals(-7.25, first.localInfo!!.gainDb!!, .001)
        assertEquals("USAA12212345", first.isrc)
        assertEquals(first, Track.fromJson(JSONObject(first.toJson().toString())))
        assertEquals(first, first.mediaItem().track())
        assertEquals(1, first.mediaItem().mediaMetadata.discNumber)
        assertFalse(LyricRequest(first, LyricChoice()).onlineAllowed)
        assertFalse(first.canMatchPlaybackSource())
    }

    @Test fun cueClipAndPlaylistRoundTripRetainOrderAndNeverOpenPlaylistUris() {
        db.open()
        replace(probe(1))
        val cue = """
            TITLE "双曲"
            PERFORMER "歌手"
            FILE "音轨 1.flac" WAVE
              TRACK 01 AUDIO
                TITLE "第一首"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "第二首"
                INDEX 00 00:58:00
                INDEX 01 01:00:15
        """.trimIndent()
        assertEquals(2, LocalPlaylists.importCue(db, cue).imported)
        val first = db.page(LocalQuery(search = "第一")).songs.single().track
        val next = db.page(LocalQuery(search = "第二")).songs.single().track
        assertEquals(first.localUri, next.localUri)
        assertNotEquals(first.id, next.id)
        assertEquals(60_200L, first.duration)
        assertEquals(59_800L, next.duration)
        assertEquals(60_200L, first.mediaItem().clippingConfiguration.endPositionMs)
        assertEquals(60_200L, next.mediaItem().clippingConfiguration.startPositionMs)
        assertNull(next.isrc)
        LocalPlaylists.importCue(db, cue)
        assertEquals(next, db.find(next.id)?.track)
        val list = db.createPlaylist("A", listOf(next.id, first.id, next.id))
        val text = StringWriter().also { LocalPlaylists.export(db, list, it) }.toString()
        assertFalse(text.contains("content://"))
        val result = LocalPlaylists.importM3u(db, text + "https://invalid.example/x\nfile:///x\n", "B")
        assertEquals(LocalImportResult(3, 2), result)
        val saved = db.page(LocalQuery(LocalShelf.Playlists)).groups.first { it.title == "B" }
        val query = LocalQuery(LocalShelf.Playlists, saved.key)
        assertEquals(listOf(next, first, next), db.page(query).songs.map { it.track })
        db.removeMember(saved.key, 0)
        assertEquals(listOf(first, next), db.page(query).songs.map { it.track })
        db.deletePlaylist(saved.key)
        assertEquals(1, db.page(LocalQuery(LocalShelf.Playlists)).groups.size)
    }

    @Test fun sharedDocumentLocatorsRespectAuthorityAndVolume() {
        val authority = "com.android.externalstorage.documents"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "primary:Music")
        val id = "primary:Music/one.mp3"
        val key = documentLocator(DocumentsContract.buildDocumentUriUsingTree(tree, id))
        assertEquals(key, documentLocator(DocumentsContract.buildDocumentUri(authority, id)))
        assertEquals(key, mediaLocator("external_primary", "Music/", "one.mp3", Uri.EMPTY))
        assertNotEquals(key, mediaLocator("abcd-1234", "Music/", "one.mp3", Uri.EMPTY))
        assertNotEquals(key, documentLocator(DocumentsContract.buildDocumentUri("other", id)))
        assertEquals("android.permission.READ_EXTERNAL_STORAGE", audioPermission(26))
        assertEquals("android.permission.READ_EXTERNAL_STORAGE", audioPermission(32))
        assertEquals("android.permission.READ_MEDIA_AUDIO", audioPermission(33))
        assertEquals("android.permission.READ_MEDIA_AUDIO", audioPermission(37))
    }

    @Test fun measurePagedIndexAndUnchangedPass() {
        db.open()
        val n = if (java.lang.Boolean.getBoolean("coda.runBenchmarks")) 10_000 else 256
        val build = measureTimeMillis {
            db.beginScan()
            (1..n).chunked(128).forEach { batch -> db.stage(batch.map { probe(it) }) }
            assertEquals(n, db.finishScan("tree", true).added)
        }
        val revision = db.page(LocalQuery(), limit = 1).songs.single().track.localInfo!!.revision
        val unchanged = measureTimeMillis {
            db.beginScan()
            (1..n).chunked(128).forEach { batch -> db.stage(batch.map {
                val file = probe(it).file
                check(db.current(file))
                LocalProbe(file)
            }) }
            assertEquals(ScanDelta(0, 0, 0, 0), db.finishScan("tree", true))
        }
        assertEquals(revision, db.page(LocalQuery(), limit = 1).songs.single().track.localInfo!!.revision)
        val search = measureTimeMillis {
            repeat(20) { assertEquals(1, db.page(LocalQuery(search = "星空 Singer$n"), limit = 20).songs.size) }
        }
        val page = measureTimeMillis {
            repeat(10) { assertEquals(40, db.page(LocalQuery(), n - 40, 40).songs.size) }
        }
        println("Robolectric rows=$n buildMs=$build unchangedMs=$unchanged queries20Ms=$search lastPage10Ms=$page")
    }
}
