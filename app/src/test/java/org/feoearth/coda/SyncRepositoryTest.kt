// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRepositoryTest {
    private val first = "621CEF2E-E570-44CE-92D4-33406D580111"
    private val second = "621CEF2E-E570-44CE-92D4-33406D580222"
    private val queue = "621CEF2E-E570-44CE-92D4-33406D580333"
    private val storage = MemoryStorage()
    private val domain = SyncDomain.Plugins

    /** Directory and generation checks mirror the guarantees required from both storage providers. */
    private class MemoryStorage(name: String = "selected") : SyncStorage {
        override val root = SyncEntry(name, true, "")
        private val nodes = mutableMapOf<String, SyncEntry>()
        val files = mutableMapOf<String, ByteArray>()
        private var generation = 0
        var afterWrite: () -> Unit = {}

        override fun list(parent: SyncEntry): List<SyncEntry> {
            check(parent.directory)
            return nodes.values.filter { it.key.substringBeforeLast('/') == parent.key }
        }

        override fun mkdir(parent: SyncEntry, name: String): SyncEntry {
            val path = "${parent.key}/$name"
            check(parent.directory && path !in nodes)
            return SyncEntry(name, true, path).also { nodes[path] = it }
        }

        override fun read(entry: SyncEntry, limit: Int): ByteArray {
            val bytes = files[entry.key] ?: throw IOException("missing")
            if (bytes.size > limit) throw IOException("too large")
            return bytes.copyOf()
        }

        override fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray) {
            val path = "${parent.key}/$name"
            if (nodes[path] != expected) throw IOException("stale")
            check(parent.directory && expected?.directory != true)
            nodes[path] = SyncEntry(name, false, path, (++generation).toString(), data.size.toLong(), modified = 1L)
            files[path] = data.copyOf()
            afterWrite()
        }

        override fun delete(entry: SyncEntry) {
            check(!entry.directory && nodes[entry.key] == entry)
            files.remove(entry.key)
            nodes.remove(entry.key)
        }

        fun json(path: String) = JSONObject(files.getValue(path).decodeToString())
    }

    private fun repo(
        device: String, folder: MemoryStorage = storage, create: Boolean = false, active: () -> Boolean = { true },
    ): SyncRepository {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(device, 0)
        prefs.edit().putString("sync-device", device).commit()
        return SyncRepository(folder, SyncClock(prefs), create, active)
    }

    @Test fun twoDevicesKeepIndependentRecordsAndAdvanceTheLogicalClock() {
        val a = repo(first, create = true)
        a.publish(domain, JSONObject().put("entries", JSONObject()))
        val path = "/Coda/Devices/$first/plugins.json"
        val record = storage.json(path)
        assertEquals("Coda", storage.json("/Coda/repository.json").getString("application"))
        assertEquals(1, record.getInt("schemaVersion"))
        assertEquals(first, record.getJSONObject("revision").getString("deviceID"))
        assertTrue(kotlin.math.abs(record.getDouble("updatedAt") + 978307200 - System.currentTimeMillis() / 1000.0) < 60)
        val b = repo(second)
        assertEquals(1, b.records(domain).size)
        assertEquals(first, b.devices.single().id)
        b.publish(domain, null)
        val newer = storage.json("/Coda/Devices/$second/plugins.json")
        val counter = newer.getJSONObject("revision").getLong("counter")
        assertTrue(counter > record.getJSONObject("revision").getLong("counter"))
        assertFalse(newer.has("payload"))
        assertEquals(record.toString(), storage.json(path).toString())
        assertEquals(2, repo(first).records(domain).size)
        assertTrue(repo(second).nextRevision().counter > counter)
    }

    @Test fun rootsAreNotNestedAndUnknownManifestsAreNeverReplaced() {
        val direct = MemoryStorage("Coda")
        repo(first, direct, create = true)
        assertEquals(setOf("/repository.json"), direct.files.keys)
        val other = MemoryStorage("Renamed")
        other.replace(other.root, "repository.json", null, direct.files.getValue("/repository.json"))
        repo(second, other).publish(domain, null)
        assertTrue("/Devices/$second/plugins.json" in other.files)
        for (bad in listOf("""{"application":"Other","schemaVersion":1}""",
            """{"application":"Coda","schemaVersion":2}""", "{")) {
            direct.files["/repository.json"] = bad.toByteArray()
            assertThrows(IOException::class.java) { repo(first, direct, create = true) }
            assertEquals(bad, direct.files.getValue("/repository.json").decodeToString())
        }
        assertThrows(IOException::class.java) { repo(first) }
        assertTrue(storage.files.isEmpty())
    }

    @Test fun damagedAndMismatchedRecordsCannotImpersonateAnotherDeviceOrAdvanceItsClock() {
        repo(first, create = true).publish(domain, JSONObject())
        repo(second).publish(domain, JSONObject())
        val path = "/Coda/Devices/$first/plugins.json"
        val forged = storage.json(path).put("revision", SettingRevision(999, second).encode())
        for (bad in listOf(forged.toString(), "corrupt", forged.put("schemaVersion", 2).toString())) {
            storage.files[path] = bad.toByteArray()
            val reader = repo(second)
            assertEquals(second, reader.records(domain).single().getJSONObject("revision").getString("deviceID"))
            assertTrue(reader.devices.isEmpty())
            assertTrue(reader.nextRevision().counter < 999)
            assertThrows(IOException::class.java) { repo(first).records(domain) }
        }
    }

    @Test fun packageLookupIsSharedButUpdatesAndPruningAreRestrictedToTheOwner() {
        val digest = "a".repeat(64)
        val older = JSONObject().put("main.js", "YQ==")
        val replacement = JSONObject().put("main.js", "Yg==")
        val a = repo(first, create = true)
        a.writePackage(digest, older, false)
        a.writePackage(digest, replacement, false)
        val b = repo(second)
        assertFalse(b.hasPackage(digest))
        assertEquals("YQ==", b.readPackage(digest).getString("main.js"))
        b.writePackage(digest, older, false)
        b.writePackage(digest, replacement, true)
        val path = "/Coda/Devices/$second/Packages/$digest.json"
        assertEquals("Yg==", storage.json(path).getString("main.js"))
        b.prunePackages(setOf(digest))
        assertTrue(path in storage.files)
        b.prunePackages(emptySet())
        assertFalse(path in storage.files)
        assertFalse(b.hasPackage(digest))
        assertTrue(repo(first).hasPackage(digest))
        assertThrows(IllegalArgumentException::class.java) { a.writePackage("../escape", older, true) }
        assertThrows(IllegalArgumentException::class.java) { a.readPackage("../escape") }
        assertThrows(IOException::class.java) { a.readPackage("f".repeat(64)) }
    }

    @Test fun immutableQueuesAndListeningFilesStayWithinTheSelectedTree() {
        val a = repo(first, create = true)
        val data = JSONObject().put("index", 12)
        a.writeQueue(queue, data, null)
        assertThrows(IOException::class.java) { a.writeQueue(queue, JSONObject(), null) }
        assertThrows(IllegalArgumentException::class.java) { a.writeQueue("../escape", data, null) }
        a.writeListening("listening-$first.json", data)
        assertThrows(IllegalArgumentException::class.java) { a.writeListening("listening-$second.json", data) }
        assertThrows(IllegalArgumentException::class.java) { a.readListening("../accounts.json") }
        val b = repo(second)
        assertEquals(12, b.queue(first, queue).getInt("index"))
        assertThrows(IOException::class.java) { b.queue(second, queue) }
        assertEquals(listOf("listening-$first.json"), b.listeningNames())
        assertEquals(12, b.readListening(b.listeningNames().single()).getInt("index"))
        val separate = repo(first, MemoryStorage(), create = true)
        assertTrue(separate.listeningNames().isEmpty())
        assertFalse(separate.hasQueue(queue))
    }

    @Test fun staleOrCancelledWritersCannotOverwriteTheCurrentPointer() {
        val current = repo(first, create = true)
        current.publish(domain, JSONObject())
        var active = true
        val stale = repo(first, active = { active })
        stale.records(domain)
        current.publish(domain, JSONObject().put("latest", true))
        assertThrows(IOException::class.java) { stale.publish(domain, null) }
        active = false
        assertThrows(CancellationException::class.java) { stale.publish(domain, null) }
        assertTrue(repo(first).ownRecord(domain)!!.getJSONObject("payload").getBoolean("latest"))
    }

    @Test fun clockRejectsCoercedValuesAndUnknownDeviceMetadata() {
        for (bad in listOf("1", 1.75, true, 0, -1, Long.MAX_VALUE)) {
            assertNull(SettingRevision.decode(JSONObject().put("counter", bad).put("deviceID", first)))
        }
        val writer = repo(first, create = true)
        writer.publish(domain, null)
        val path = "/Coda/Devices/$first/plugins.json"
        val record = storage.json(path)
        storage.files[path] = record.put("updatedAt", "42").toString().toByteArray()
        assertThrows(IOException::class.java) { repo(first).records(domain) }
        storage.files[path] = (record.put("updatedAt", 42).toString() + "garbage").toByteArray()
        assertThrows(IOException::class.java) { repo(first).records(domain) }
        assertThrows(IllegalArgumentException::class.java) {
            writer.writeRecord(domain, record.put("revision", SettingRevision(3, second).encode()))
        }
    }

    @Test fun duplicateDeviceDirectoriesAreRejectedEvenWhenCaseDiffers() {
        repo(first, create = true).publish(domain, null)
        val devices = storage.list(storage.list(storage.root).single()).single { it.name == "Devices" }
        storage.mkdir(devices, first.lowercase())
        assertThrows(IOException::class.java) { repo(second).records(domain) }
    }

    @Test fun packageReadSkipsADamagedCopyAndFindsAHealthyReplica() {
        val digest = "b".repeat(64)
        val packageData = JSONObject().put("plugin.json", "e30=")
        repo(first, create = true).writePackage(digest, packageData, false)
        repo(second).writePackage(digest, packageData, false)
        val path = "/Coda/Devices/$first/Packages/$digest.json"
        for (bad in listOf("corrupt", "{}", """{"plugin.json":true}""", """{"plugin.json":"??!!"}""")) {
            storage.files[path] = bad.toByteArray()
            assertEquals("e30=", repo(second).readPackage(digest).getString("plugin.json"))
        }
    }

    @Test fun withdrawalIsIdempotentAndOnlyDeletesTheLocalListeningSnapshot() {
        val local = "listening-$first.json"
        val remote = "listening-$second.json"
        repo(first, create = true).writeListening(local, JSONObject())
        repo(second).writeListening(remote, JSONObject())
        val writer = repo(first)
        writer.withdrawListening()
        writer.withdrawListening()
        assertEquals(listOf(remote), writer.listeningNames())
        assertTrue("/Coda/$remote" in storage.files)
    }

    @Test fun switchingConnectionsAfterAQueueWriteStopsOldQueueCleanup() {
        var active = true
        val writer = repo(first, create = true, active = { active })
        writer.writeQueue(queue, JSONObject(), null)
        storage.afterWrite = { active = false }
        assertThrows(CancellationException::class.java) {
            writer.writeQueue(second, JSONObject(), null)
        }
        assertTrue(repo(first).hasQueue(queue))
    }
}
