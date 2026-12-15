package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class DownloadedLibraryTest {
    private val artist = TrackArtist("周杰伦", 101)
    private val single = Track("1001", "晴天", artist.name, "叶惠美", albumId = 100, artists = listOf(artist))
    private val duet = Track("1002", "同一首歌", "周杰伦 / 嘉宾", "叶惠美", albumId = 100,
        artists = listOf(artist, TrackArtist("嘉宾", 102)))
    private val playlist = "netease:playlists:200"

    @Test fun independentlyDownloadedSongsContributeToAlbumsArtistsAndPlatforms() {
        val otherArtist = TrackArtist("另一位歌手", 103)
        val sameNamedAlbum = duet.copy(id = "1003", artist = otherArtist.name, albumId = 101, artists = listOf(otherArtist))
        val qq = single.copy(id = "qq:xyz")
        val library = DownloadedLibrary(listOf(record(single), record(duet), record(sameNamedAlbum), record(qq, "qq-42")), emptyList())
        assertEquals(4, library.count(DownloadCategory.Songs))
        assertEquals(3, library.count(DownloadCategory.Albums))
        assertEquals(4, library.count(DownloadCategory.Artists))
        assertEquals(0, library.count(DownloadCategory.Playlists))
        assertEquals(2, library.count(DownloadCategory.Platforms))
        assertEquals(400L, library.bytes)
        val netease = library.groups(DownloadCategory.Platforms).single { it.title == MusicProvider.Netease.label }
        assertEquals(listOf("1001", "1002", "1003"), netease.records.map { it.trackId })
        assertEquals(listOf(duet.id), library.groups(DownloadCategory.Artists).single { it.title == "嘉宾" }.records.map { it.trackId })
    }

    @Test fun originalOrderAndAudioOwnershipComeFromTheSavedCollection() {
        val records = listOf(record(single, owners = setOf(playlist, OfflineStore.MANUAL_OWNER)), record(duet, owners = setOf(playlist)),
            record(single.copy(id = "1004")), record(single, scope = "77", owners = setOf(playlist)))
        val saved = DownloadCollectionRecord(playlist, "另一份顺序", MusicProvider.Netease, CatalogKind.Playlists,
            listOf(duet.id, "1004", single.id, duet.id), scope = "42")
        val legacy = saved.copy(scope = null, title = "旧集合")
        val library = DownloadedLibrary(records, listOf(legacy, saved))
        val groups = library.groups(DownloadCategory.Playlists)
        assertEquals(2, groups.size)
        assertEquals(2, groups.map { it.key }.toSet().size)
        val actual = groups.single { it.title == saved.title }
        assertEquals(listOf(duet.id, single.id), actual.records.map { it.trackId })
        assertEquals(200L, actual.bytes)
        assertEquals(listOf("77" to single.id), groups.single { it.title == legacy.title }.records.map { it.downloadKey })
        assertTrue(library.groups(DownloadCategory.Albums).none { it.savedId != null })
    }

    @Test fun exactMetadataNeverMergesDistinctAlbumOrArtistIdsByName() {
        val alias = single.copy(id = "1004", albumId = null, artists = emptyList())
        val sameName = single.copy(id = "1005", albumId = 101, artists = listOf(artist.copy(id = 102)))
        val unambiguous = DownloadedLibrary(listOf(record(single), record(alias)), emptyList())
        assertEquals(1, unambiguous.count(DownloadCategory.Albums))
        assertEquals(1, unambiguous.count(DownloadCategory.Artists))
        val ambiguous = DownloadedLibrary(listOf(record(single), record(alias), record(sameName)), emptyList())
        assertEquals(3, ambiguous.count(DownloadCategory.Albums))
        assertEquals(3, ambiguous.count(DownloadCategory.Artists))
    }

    @Test fun filteringAndSortingKeepTheUnfilteredSavedOrderAvailable() {
        val a = record(single.copy(title = "Alpha", aliases = listOf("夏天")), bytes = 123, downloadedAt = 50)
        val b = record(duet.copy(title = "Beta"), bytes = 20, downloadedAt = 80)
        val original = listOf(b, a)
        assertEquals(original, DownloadSort.Original.tracks(original, ""))
        assertEquals(listOf(a, b), DownloadSort.Title.tracks(original, "叶惠美 网易云音乐"))
        assertEquals(listOf(a), DownloadSort.Size.tracks(original, "ＡＬＰＨＡ 夏天"))
        assertEquals(listOf(b), DownloadSort.Original.tracks(original, "嘉宾"))
        assertEquals(listOf(b, a), DownloadSort.Recent.tracks(original, ""))
    }

    @Test fun releasingASelectionPreservesSharedFilesAndTheOtherAccountAfterReload() = inDirectory { root ->
        val store = OfflineStore(root)
        val primary = put(store, "42", single, setOf(playlist, "other"))
        val other = put(store, "77", single, setOf(playlist))
        val sole = put(store, "42", duet, setOf(playlist))
        val lease = requireNotNull(store.acquireLease("42", duet.id))
        assertFalse(store.releaseCollection("42", single.id, "unowned"))
        assertEquals(1, store.releaseCollectionAll(listOf("42"), playlist, setOf(duet.id)))
        assertTrue(lease.file.isFile)
        assertNull(store.record("42", duet.id))
        assertEquals(setOf(playlist, "other"), store.record("42", single.id)?.collections)
        store.releaseLease(lease.token)
        assertFalse(File(root, sole.relativePath).exists())
        assertEquals(0, store.releaseCollectionAll(listOf("42"), playlist))
        val reload = OfflineStore(root)
        assertEquals(primary.relativePath, reload.record("42", single.id)?.relativePath)
        assertEquals(setOf("other"), reload.record("42", single.id)?.collections)
        assertEquals(other.relativePath, reload.record("77", single.id)?.relativePath)
        assertEquals(setOf(playlist), reload.record("77", single.id)?.collections)
    }

    @Test fun songRemovalRechecksCollectionsAndOnlyReleasesTheManualClaim() = inDirectory { root ->
        val store = OfflineStore(root)
        val manual = put(store, "42", single, setOf(OfflineStore.MANUAL_OWNER))
        val other = put(store, "77", single, setOf(OfflineStore.MANUAL_OWNER))
        assertTrue(store.retainCollection("42", single.id, playlist))
        assertTrue(store.releaseManualDownload(manual))
        val shared = requireNotNull(store.record("42", single.id))
        assertEquals(setOf(playlist), shared.collections)
        assertFalse(shared.hasManualDownload)
        assertFalse(store.releaseManualDownload(shared))
        assertTrue(store.releaseManualDownload(other))
        val reload = OfflineStore(root)
        assertEquals(manual.relativePath, reload.record("42", single.id)?.relativePath)
        assertNull(reload.record("77", single.id))
        assertFalse(File(root, other.relativePath).exists())
    }

    @Test fun staleSongPromptCannotEraseReplacementOrUnexpectedlyRemoveLastCopy() = inDirectory { root ->
        val store = OfflineStore(root)
        val owners = setOf(OfflineStore.MANUAL_OWNER, playlist)
        val prior = put(store, "42", single, owners)
        val replacement = put(store, "42", single, owners)
        assertFalse(store.releaseManualDownload(prior))
        store.releaseCollection("42", single.id, playlist)
        assertFalse(store.releaseManualDownload(replacement))
        assertEquals(replacement.relativePath, store.record("42", single.id)?.relativePath)
    }

    @Test fun songIndexPrefersWorkingReplacementAndIgnoresFinishedTasks() {
        val paused = DownloadTaskRecord("p", "42", single, AudioQuality.Standard, false, status = DownloadStatus.Paused)
        val queued = paused.copy(id = "q", status = DownloadStatus.Queued)
        val running = paused.copy(id = "r", status = DownloadStatus.Downloading, replaceExisting = true)
        val complete = paused.copy(track = duet, status = DownloadStatus.Complete)
        val cancelled = complete.copy(status = DownloadStatus.Cancelled)
        val tasks = listOf(paused, queued, running, complete, cancelled)
        assertEquals(mapOf(single.id to running), indexDownloadTasks(tasks))
        assertEquals(mapOf(single.id to running), indexDownloadTasks(tasks.reversed()))
        assertEquals(queued, indexDownloadTasks(listOf(paused, queued))[single.id])
    }

    @Test fun failedIndexWriteDoesNotUnlinkTheLastRetainedFile() = inDirectory { root ->
        var fail = false
        val store = OfflineStore(root, onBeforePersistIndex = { if (fail) throw IOException("storage full") })
        val stored = put(store, "42", single, setOf(playlist))
        fail = true
        assertThrows(IOException::class.java) { store.releaseCollection("42", single.id, playlist) }
        assertEquals(setOf(playlist), store.record("42", single.id)?.collections)
        assertTrue(File(root, stored.relativePath).isFile)
        assertNotNull(OfflineStore(root).playableFile("42", single.id))
    }

    @Test fun savingAlreadyDownloadedTracksPersistsClaimsOnceAndReusesEveryFile() = inDirectory { root ->
        var writes = 0
        val store = OfflineStore(root, onBeforePersistIndex = { writes++ })
        val songs = (1..24).map { index -> put(store, "42", single.copy(id = "track-$index"), setOf(OfflineStore.MANUAL_OWNER)) }
        val baseline = writes
        fun audioFiles() = root.walkTopDown().filter { it.isFile && it.name.startsWith("audio-") }
            .associate { it.relativeTo(root).path to it.length() }
        val files = audioFiles()
        val retained = store.retainOwnersBatch(songs.associate { it.downloadKey to setOf(playlist) })
        assertEquals(1, writes - baseline)
        assertEquals(24, files.size)
        assertEquals(files, audioFiles())
        assertEquals(songs.map { it.relativePath }, retained.values.map { it.relativePath })
        assertTrue(retained.values.all { it.collections == setOf(OfflineStore.MANUAL_OWNER, playlist) })
    }

    @Test fun twoCollectionsRetainOnePendingTransferAndLegacyJobsRemainReadable() {
        val job = DownloadTaskRecord("task", "42", single, AudioQuality.Standard, false, retainedBy = setOf(playlist, "other"))
        val only = job.copy(id = "task2", track = duet, retainedBy = setOf(playlist))
        val otherAccount = only.copy(scope = "77", id = "task3")
        val change = removeDownloadClaims(listOf(job, only, otherAccount), setOf("42"), selected = null, collectionId = playlist)
        assertEquals(listOf(only), change.cancelled)
        assertEquals(listOf(job.copy(retainedBy = setOf("other")), otherAccount), change.remaining)
        assertEquals(job, DownloadTaskRecord.fromJson(job.toJson()))
        val old = JSONObject(job.toJson().toString()).put("collectionId", playlist).apply { remove("retainedBy") }
        assertEquals(setOf(playlist), DownloadTaskRecord.fromJson(old)?.retainedBy)
        old.remove("collectionId")
        assertEquals(setOf(OfflineStore.MANUAL_OWNER), DownloadTaskRecord.fromJson(old)?.retainedBy)
    }

    @Test fun scopedRemovalPrunesOnlyTheMatchingStoredOrder() {
        val saved = DownloadCollectionRecord(playlist, "我的歌单", MusicProvider.Netease, CatalogKind.Playlists,
            listOf(duet.id, single.id), scope = "42")
        val other = saved.copy(scope = "77")
        val legacy = saved.copy(scope = null)
        val claims = listOf(("42" to duet.id) to setOf(playlist), ("77" to single.id) to setOf(playlist))
        val remaining = pruneDownloadCollections(listOf(saved, other, legacy), claims, setOf("42"),
            selected = mapOf("42" to setOf(single.id)), collectionId = playlist)
        assertEquals(listOf(saved.copy(trackIds = listOf(duet.id)), other, legacy), remaining)
    }

    @Test fun backStackAndQueueKeepTheOfflineContext() {
        val root = PhoneDestination(PhoneTab.Library, PhonePage.Downloads)
        val albums = root.copy(downloadRoute = DownloadLibraryRoute.Category(DownloadCategory.Albums))
        val item = root.copy(downloadRoute = DownloadLibraryRoute.Collection(DownloadCategory.Albums, "album-id"))
        val tasks = root.copy(downloadRoute = DownloadLibraryRoute.Tasks)
        assertEquals(albums, item.parent())
        assertEquals(root, albums.parent())
        assertEquals(root, tasks.parent())
        assertEquals(3, item.depth)
        assertEquals(4, listOf(root, albums, item, tasks).map { it.pageStateKey }.toSet().size)
        val slot = QueueSlot(QueueSlot.newId(), single, intent = PlaybackIntent.Download, offlineScope = "42")
        val arrangement = QueueArrangement(listOf(slot), listOf(0), shuffled = false)
        assertEquals(arrangement, PlaybackQueueCodec.decode(PlaybackQueueCodec.encode(arrangement)))
    }

    private fun record(track: Track, scope: String = "42", owners: Set<String> = setOf(OfflineStore.MANUAL_OWNER),
        bytes: Long = 100, downloadedAt: Long = 0,
    ) = OfflineAudioRecord(track.id, scope, track, "test/${track.id}", OfflineAudioQualityMeta(AudioQuality.Standard, bytes = bytes),
        collections = owners, downloadedAt = downloadedAt)

    private fun put(store: OfflineStore, scope: String, track: Track, owners: Set<String>): OfflineAudioRecord {
        val staging = store.stagingFile("$scope-${track.id}").apply { writeBytes(ByteArray(8192) { 4 }) }
        return store.commit(scope, track, staging, OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg"), owners)
    }

    private inline fun inDirectory(test: (File) -> Unit) {
        val dir = Files.createTempDirectory("coda-downloaded-library").toFile()
        try { test(dir) } finally { dir.deleteRecursively() }
    }
}
