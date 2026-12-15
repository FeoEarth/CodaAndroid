package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class OfflineStorageAndMigrationTest {
    @Test
    fun legacyNeteaseAndKugouDownloadsMigrateLosslesslyWithoutMovingFiles() {
        val root = Files.createTempDirectory("coda-offline-migrate").toFile()
        try {
            val neteaseTrack = Track("10086", "老歌", "歌手A", duration = 200_000L)
            val neteaseDir = File(root, "42/10086").apply { mkdirs() }
            val neteaseAudio = File(neteaseDir, "audio").apply { writeBytes(ByteArray(32_000) { 0x11 }) }
            File(neteaseDir, "metadata.json").writeText(neteaseTrack.toJson().toString(), Charsets.UTF_8)

            val kugouTrack = Track("kugou:0123456789abcdef0123456789abcdef", "酷狗曲目", "歌手B", duration = 180_000L)
            val kugouDir = File(root, "kugou-99/kugou:0123456789abcdef0123456789abcdef").apply { mkdirs() }
            val kugouAudio = File(kugouDir, "audio").apply { writeBytes(ByteArray(48_000) { 0x22 }) }
            File(kugouDir, "metadata.json").writeText(kugouTrack.toJson().toString(), Charsets.UTF_8)

            val store = OfflineStore(root)
            val records = store.records(listOf("42", "kugou-99"))
            assertEquals(2, records.size)
            assertEquals(setOf(neteaseTrack.id, kugouTrack.id), records.map(OfflineAudioRecord::trackId).toSet())
            assertTrue("Legacy Netease file must remain intact", neteaseAudio.isFile)
            assertTrue("Legacy Kugou file must remain intact", kugouAudio.isFile)
            assertEquals(neteaseAudio.canonicalPath, store.playableFile("42", neteaseTrack.id)?.canonicalPath)
            assertEquals(kugouAudio.canonicalPath, store.playableFile("kugou-99", kugouTrack.id)?.canonicalPath)

            // Reload from persisted index-v2.json
            val reloaded = OfflineStore(root)
            assertEquals(2, reloaded.records(listOf("42", "kugou-99")).size)
            assertTrue(File(root, "index-v2.json").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun leaseRejectsSameLengthCorruptedOfflineAudioAfterPreviouslyVerifiedPlayback() {
        val root = Files.createTempDirectory("coda-offline-integrity").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("corruptible-track", "Integrity", "Test", duration = 120_000L)
            val payload = ByteArray(8_192) { (it * 13).toByte() }
            val staged = store.stagingFile("integrity").apply { writeBytes(payload) }
            store.commit(
                scope = "42",
                track = track,
                stagingFile = staged,
                meta = OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg", bytes = payload.size.toLong()),
            )

            val verifiedLease = requireNotNull(store.acquireLease("42", track.id))
            store.releaseLease(verifiedLease.token)
            val file = verifiedLease.file
            val corrupted = payload.copyOf().apply {
                this[lastIndex] = (this[lastIndex].toInt() xor 0x7f).toByte()
            }
            file.writeBytes(corrupted)
            assertTrue("Corruption keeps the original size", file.length() == payload.size.toLong())
            assertTrue("Corruption changes the file signature", file.setLastModified(System.currentTimeMillis() + 5_000L))

            assertNull("A same-length file with a changed SHA-256 must not receive a playback lease", store.acquireLease("42", track.id))
            assertEquals(OfflineAudioState.Missing, store.allRecords().single().state)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recordRestoresCompleteStateWhenMissingIndexPersistenceFails() {
        val root = Files.createTempDirectory("coda-offline-record-persist").toFile()
        var failPersistence = false
        try {
            val store = OfflineStore(root, onBeforePersistIndex = {
                if (failPersistence) throw IOException("injected index write failure")
            })
            val track = Track("record-persist", "Record", "Test")
            val staged = store.stagingFile("record-persist").apply { writeBytes(ByteArray(8_192) { 7 }) }
            store.commit(
                scope = "record-scope",
                track = track,
                stagingFile = staged,
                meta = OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg", bytes = 8_192L),
            )
            val index = File(root, "index-v2.json")
            val persistedCompleteIndex = index.readText(Charsets.UTF_8)
            val audio = requireNotNull(store.playableFile("record-scope", track.id))
            assertTrue(audio.delete())

            failPersistence = true
            try {
                store.record("record-scope", track.id)
                fail("A failed Missing-state index write must be reported")
            } catch (error: IOException) {
                assertEquals("injected index write failure", error.message)
            }

            assertEquals(OfflineAudioState.Complete, store.allRecords().single().state)
            assertEquals("The disk index must remain unchanged after a failed write", persistedCompleteIndex,
                index.readText(Charsets.UTF_8))

            failPersistence = false
            assertNull(store.record("record-scope", track.id))
            assertEquals(OfflineAudioState.Missing, store.allRecords().single().state)
            assertNotEquals(persistedCompleteIndex, index.readText(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun qualityReplacementProtectsActivePlaybackLeaseAndUnlinksOldFileOnRelease() {
        val root = Files.createTempDirectory("coda-offline-lease").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("qq:001abc", "晴天", "周杰伦", duration = 269_000L)
            val scope = requireNotNull(OfflineScope.forAccount(MusicProvider.QQ, "888"))
            assertTrue(OfflineScope.isPlugin(scope))
            assertEquals(MusicProvider.QQ, OfflineScope.providerOf("qq-888"))

            val stage1 = store.stagingFile("t1").apply { writeBytes(ByteArray(12_000) { 1 }) }
            val meta1 = OfflineAudioQualityMeta(AudioQuality.Standard, bitrate = 128_000, mime = "audio/mpeg", bytes = stage1.length(), durationMs = 269_000L)
            val rec1 = store.commit(scope, track, stage1, meta1, collections = setOf("playlist:1"))
            val lease = requireNotNull(store.acquireLease(scope, track.id))
            val oldFile = lease.file
            assertTrue(oldFile.isFile)
            assertTrue(store.hasActiveLease(oldFile))

            // Upgrade quality while playback holds a lease on the old file
            val stage2 = store.stagingFile("t2").apply { writeBytes(ByteArray(40_000) { 2 }) }
            val meta2 = OfflineAudioQualityMeta(AudioQuality.Lossless, bitrate = 920_000, mime = "audio/flac", sampleRate = 44_100, bitDepth = 16, bytes = stage2.length(), durationMs = 269_000L)
            val rec2 = store.commit(scope, track, stage2, meta2)

            assertNotEquals(rec1.assetId, rec2.assetId)
            assertEquals(AudioQuality.Lossless, store.record(scope, track.id)?.meta?.quality)
            assertEquals(setOf("playlist:1"), store.record(scope, track.id)?.collections)
            assertTrue("Leased old file must remain readable during playback", oldFile.isFile)
            assertTrue("New upgraded file must be committed", store.playableFile(scope, track.id)?.isFile == true)

            // Releasing the lease unlinks the replaced old file cleanly
            store.releaseLease(lease.token)
            assertFalse("Replaced file should be deleted after lease release", oldFile.exists())
            assertTrue("New upgraded file must stay intact", store.playableFile(scope, track.id)?.isFile == true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun collectionReferencesPreventPrematureDeletionAndScopeIsolationWorksAcrossAllFivePlatforms() {
        val root = Files.createTempDirectory("coda-offline-refs").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("qishui:998877", "夜曲", "歌手", duration = 220_000L)
            val scopeA = requireNotNull(OfflineScope.forAccount(MusicProvider.Qishui, "u1"))
            val scopeB = requireNotNull(OfflineScope.forAccount(MusicProvider.Qishui, "u2"))
            assertTrue(OfflineScope.isPlugin(scopeA))
            assertNotEquals(scopeA, scopeB)
            assertEquals(MusicProvider.Qishui, OfflineScope.providerOf("qishui-u1"))
            assertEquals(MusicProvider.Bodian, OfflineScope.providerOf("bodian-b1"))

            val staged = store.stagingFile("q1").apply { writeBytes(ByteArray(8_192) { 3 }) }
            store.commit(scopeA, track, staged, OfflineAudioQualityMeta(AudioQuality.HiRes, mime = "audio/flac", sampleRate = 96_000, bitDepth = 24, bytes = 8_192L, durationMs = 220_000L), setOf("col-a"))
            assertTrue(store.retainCollection(scopeA, track.id, "col-b"))

            // Account isolation: scopeB cannot see scopeA's download
            assertNull(store.record(scopeB, track.id))
            assertNotNull(store.record(scopeA, track.id))

            // Releasing col-a retains the file because col-b still references it
            assertFalse(store.releaseCollection(scopeA, track.id, "col-a"))
            assertNotNull(store.playableFile(scopeA, track.id))

            // Releasing last reference col-b removes the download
            assertTrue(store.releaseCollection(scopeA, track.id, "col-b"))
            assertNull(store.playableFile(scopeA, track.id))
        } finally {
            root.deleteRecursively()
        }
    }
}
