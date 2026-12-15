// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class ListeningSyncTest {
    private val own = "9DA1908E-3E6F-42AD-9E2C-5104D34531FF"
    private val mac = "2A7A6256-29EA-4818-B8A4-F2D3A8D9C2FC"
    private val other = "CA3CBAFD-D0D3-42F7-AD14-A39288F8F190"
    private val range = ReportPeriod.All.range(0)

    private val journal = ListeningJournal(RuntimeEnvironment.getApplication())

    @After fun closeJournal() = runBlocking { journal.close() }

    // Generated with Swift 6.0.3 and ListeningLogSnapshot.encoded() from Coda 575e364.
    private fun swift() = JSONObject(requireNotNull(javaClass.getResourceAsStream("/sync/listening-swift-v1.json"))
        .bufferedReader().use { it.readText() })

    @Test fun swiftSnapshotPreservesDatesDurationsAndRepeatedListens() {
        val snapshot = ListeningSnapshotCodec.decode(swift(), mac, own)
        val first = snapshot.events.first()
        assertEquals(1_704_067_200_125L, first.startedAt)
        assertEquals(31_625L, first.heardMs)
        assertEquals(90_000L, first.durationMs)
        assertEquals("远山", first.track.title)
        val encoded = ListeningSnapshotCodec.encode(own, "Android", 1_704_067_350_123L, snapshot.events.asSequence())
        assertEquals(725760150.123, encoded.getDouble("updatedAt"), .000001)
        assertEquals(1, encoded.getJSONArray("tracks").length())
        assertEquals(2, encoded.getJSONArray("events").length())
        assertEquals(12345L, encoded.getJSONArray("events").getJSONObject(0).getLong("t"))
        assertEquals(snapshot.events.map { it.id }, ListeningSnapshotCodec.decode(encoded, own, mac).events.map { it.id })
    }

    @Test fun rejectsMismatchedOrNewerSnapshotsAndKeepsCredentialsAndPrivateFilesOffTheWire() {
        assertNull(ListeningSnapshotCodec.fileDevice("listening-../secret.json"))
        assertThrows(IOException::class.java) { ListeningSnapshotCodec.decode(swift(), mac, mac.lowercase()) }
        assertThrows(IOException::class.java) { ListeningSnapshotCodec.decode(swift(), other, own) }
        assertThrows(IOException::class.java) { ListeningSnapshotCodec.decode(swift().put("format", 2), mac, own) }
        val event = ListeningSnapshotCodec.decode(swift(), mac, own).events.first()
        val visible = event.track.copy(artwork = "https://example.org/image?token=secret",
            providerToken = "secret", opaqueData = """{"key":"secret"}""")
        val rows = sequenceOf(event.copy(track = visible),
            event.copy(track = visible.copy(id = "12", title = "secret", privateCloud = true)),
            event.copy(track = visible.copy(id = "13", title = "secret", localUri = "content://library/1")))
        val data = ListeningSnapshotCodec.encode(own, "Android", 0, rows)
        assertFalse(data.toString().contains("secret"))
        assertEquals(1, data.getJSONArray("events").length())
    }

    @Test fun v1JournalSurvivesUpgradeAndExportsOnlyItsOwnEvents() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = ListeningSnapshotCodec.decode(swift(), mac, own)
        val first = source.events.first()
        val local = first.track.copy(title = "本机标题")
        val file = File(context.noBackupFilesDir, "listening.db")
        SQLiteDatabase.deleteDatabase(file)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE tracks(id TEXT PRIMARY KEY, snapshot TEXT NOT NULL)")
            db.execSQL("CREATE TABLE events(id TEXT PRIMARY KEY, song TEXT NOT NULL, started INTEGER NOT NULL, heard INTEGER NOT NULL, duration INTEGER NOT NULL)")
            db.execSQL("INSERT INTO tracks VALUES(?,?)", arrayOf(local.id, local.toJson().toString()))
            db.execSQL("INSERT INTO events VALUES(?,?,?,?,?)", arrayOf<Any>(first.id, local.id, first.startedAt, 33000, 90000))
            db.version = 1
        }
        val epoch = journal.generation
        journal.importSnapshot(source, "first", epoch)
        val remote = source.copy(device = other, events = listOf(first.copy(heardMs = 40_000)))
        journal.importSnapshot(remote, "second", epoch)
        val revision = journal.revision.value
        journal.importSnapshot(remote, "second", epoch)
        assertEquals(revision, journal.revision.value)
        val report = journal.read(range)
        assertTrue(report.includesOtherDevices)
        assertEquals(45_250L, report.totalMs)
        assertEquals(1, report.plays)
        assertEquals("本机标题", report.songs.single().item.title)
        val ownRows = requireNotNull(journal.export(own, false))
        assertEquals(33_000L, ownRows.events.single().heardMs)
        journal.uploaded(own, ownRows.stamp)
        journal.importSnapshot(remote.copy(updatedAt = remote.updatedAt + .0001, events = emptyList()), "empty", epoch)
        journal.importSnapshot(remote, "old", epoch)
        assertEquals(38_250L, journal.read(range).totalMs)
        assertNull(journal.export(own, false))
        assertNotNull(journal.export(own, true))
        journal.clear()
        journal.importSnapshot(remote, "late", epoch)
        assertTrue(journal.read(range).isEmpty)
        assertTrue(journal.export(own, false)!!.events.isEmpty())
    }

    @Test fun v2MigrationKeepsLocalAndImportedEventsAndUploadState() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = ListeningSnapshotCodec.decode(swift(), mac, own)
        val old = ListeningJournal(context)
        old.clear()
        old.record(source.events.first().copy(id = "local"), old.generation)
        old.importSnapshot(source, "before-upgrade", old.generation)
        old.uploaded(own, requireNotNull(old.export(own, false)).stamp)
        old.close()
        val file = File(context.noBackupFilesDir, "listening.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("DROP VIEW report_events")
            db.execSQL("CREATE VIEW report_events AS SELECT id,song,started,heard,duration FROM events")
            db.version = 2
        }
        assertEquals(31_625L, journal.read(range, device = ReportDevice.LOCAL).totalMs)
        assertEquals(36_875L, journal.read(range, device = source.device).totalMs)
        assertNull(journal.export(own, false))
    }

    @Test fun deviceFilterUsesWinningEventsAndPreservesPrivateLocalHistory() = runBlocking {
        journal.clear()
        val snapshot = ListeningSnapshotCodec.decode(swift(), mac, own)
        val event = snapshot.events.first()
        val epoch = journal.generation
        journal.record(event.copy(id = "private", track = event.track.copy(id = "local", localUri = "content://music/1"),
            heardMs = 60_000), epoch)
        journal.importSnapshot(snapshot, "first", epoch)
        val peer = snapshot.copy(device = other.lowercase(), events = listOf(event.copy(heardMs = 42_000)))
        journal.importSnapshot(peer, "second", epoch)
        val all = journal.read(range)
        assertEquals(2, all.peers.size)
        val local = journal.read(range, device = ReportDevice.LOCAL)
        assertEquals(60_000L, local.totalMs)
        assertFalse(local.includesOtherDevices)
        assertEquals(1, local.activeDays)
        val remote = journal.read(range, device = snapshot.device)
        assertEquals(5_250L, remote.totalMs)
        assertEquals(0, remote.plays)
        val otherReport = journal.read(range, device = peer.device)
        assertEquals(42_000L, otherReport.totalMs)
        assertEquals(all.totalMs, local.totalMs + remote.totalMs + otherReport.totalMs)
        assertEquals(listOf("private"), journal.export(own, true)!!.events.map { it.id })
        journal.importSnapshot(peer.copy(updatedAt = peer.updatedAt + 1, events = emptyList()), "clear", epoch)
        assertTrue(journal.read(range, device = peer.device).isEmpty)
        assertEquals(36_875L, journal.read(range, device = snapshot.device).totalMs)
        journal.clear()
        assertNull(journal.read(range, device = peer.device).device)
    }

    @Test fun queuedCheckpointsNeverShortenAnExistingListenOrHideANewerUpload() = runBlocking {
        journal.clear()
        val event = ListeningSnapshotCodec.decode(swift(), mac, own).events.first()
        val revision = journal.revision.value
        journal.record(event, journal.generation)
        journal.record(event.copy(heardMs = 5000), journal.generation)
        withTimeout(5000) { journal.revision.first { it >= revision + 2 } }
        val sent = requireNotNull(journal.export(own, false))
        assertEquals(event.heardMs, sent.events.single().heardMs)
        journal.record(event.copy(heardMs = 42000), journal.generation)
        journal.uploaded(own, sent.stamp)
        assertEquals(42_000L, journal.export(own, false)!!.events.single().heardMs)
    }

    @Test fun skipsUnchangedUploadsAndImportsHealthyPeersDespiteCorruptNeighbors() = runBlocking {
        journal.clear()
        val sync = ListeningSync(journal)
        val ownFile = "listening-$own.json"
        val broken = "listening-$other.json"
        val docs = linkedMapOf(broken to JSONObject(), "listening-$mac.json" to swift(), "preferences.json" to JSONObject())
        var writes = 0
        val files = object : SyncFiles {
            override val deviceID = own
            override val deviceName = "Android"
            override fun checkActive() = Unit
            override fun listeningNames() = docs.keys.toList()
            override fun readListening(name: String) = docs.getValue(name)
            override fun writeListening(name: String, data: JSONObject) {
                assertEquals(ownFile, name)
                docs[name] = data
                writes++
            }
            override fun records(domain: SyncDomain) = error("unexpected domain")
            override fun publish(domain: SyncDomain, payload: JSONObject?) = error("unexpected domain")
            override fun observe(revision: SettingRevision) = error("unexpected domain")
            override fun nextRevision() = error("unexpected domain")
            override fun hasPackage(digest: String) = error("unexpected domain")
            override fun readPackage(digest: String) = error("unexpected domain")
            override fun writePackage(digest: String, data: JSONObject, force: Boolean) = error("unexpected domain")
            override fun prunePackages(keep: Set<String>) = error("unexpected domain")
        }
        assertThrows(IOException::class.java) { sync.synchronize(files, false) }
        docs.remove(broken)
        assertEquals(36_875L, journal.read(range).totalMs)
        val revision = journal.revision.value
        sync.synchronize(files, false)
        assertEquals(1, writes)
        assertEquals(revision, journal.revision.value)
        docs.remove(ownFile)
        sync.synchronize(files, false)
        sync.synchronize(files, true)
        assertEquals(3, writes)
        assertEquals(0, docs.getValue(ownFile).getJSONArray("events").length())
    }
}
