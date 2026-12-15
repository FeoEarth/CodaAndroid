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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncCollectionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("coda", 0)
    private val domain = SyncDomain.Accounts
    private val first = "00000000-0000-4000-8000-000000000001"
    private val second = "00000000-0000-4000-8000-000000000002"
    private val account = "private.example:private-account"
    private val files = Folder()
    private val source = Items()

    private inner class Folder : SyncFiles {
        override var deviceID = first
        override val deviceName = "Phone"
        private var counter = 0L
        val rows = mutableMapOf<String, JSONObject>()
        var writes = 0
        fun remote(n: Long, value: String?, id: String = account, owner: String = second) {
            val revision = SettingRevision(n, owner).encode()
            val entry = JSONObject().put("revision", revision).put("value", value?.let(::item))
            rows[owner] = JSONObject().put("revision", revision)
                .put("payload", JSONObject().put("entries", JSONObject().put(id, entry)))
        }
        fun own() = rows.getValue(deviceID).getJSONObject("payload").getJSONObject("entries")
        override fun records(domain: SyncDomain) = rows.values.toList()
        override fun publish(domain: SyncDomain, payload: JSONObject?) {
            writes++
            rows[deviceID] = deviceRecord(payload)
        }
        override fun observe(revision: SettingRevision) { counter = maxOf(counter, revision.counter) }
        override fun nextRevision() = SettingRevision(++counter, deviceID)
        override fun checkActive() {}
        override fun hasPackage(digest: String) = false
        override fun readPackage(digest: String): JSONObject = error("unexpected")
        override fun writePackage(digest: String, data: JSONObject, force: Boolean) = error("unexpected")
        override fun prunePackages(keep: Set<String>) = error("unexpected")
        override fun listeningNames() = emptyList<String>()
        override fun readListening(name: String): JSONObject = error("unexpected")
        override fun writeListening(name: String, data: JSONObject) = error("unexpected")
    }

    private class Items : SyncItemSource {
        val local = mutableMapOf<String, JSONObject>()
        var result = SyncApply.Applied
        var attempts = 0
        var removals = 0
        var finished = 0
        var yieldToRemote = true
        var uploaded = emptySet<String>()
        override fun items() = local.toMap()
        override fun digest(value: JSONObject) = syncDigest(value)
        override fun yields(local: JSONObject, remote: JSONObject) = yieldToRemote
        override fun apply(id: String, value: JSONObject, files: SyncFiles): SyncApply {
            attempts++
            if (result == SyncApply.Applied) local[id] = value
            return result
        }
        override fun remove(id: String): SyncApply {
            removals++
            local.remove(id)
            return SyncApply.Applied
        }
        override fun finish() { finished++ }
        override fun upload(items: Map<String, JSONObject>, files: SyncFiles, force: Boolean) { uploaded = items.keys }
    }

    private fun item(text: String) = JSONObject().put("credential", text)
    private fun connect(directory: String = "folder") {
        prefs.edit().putString("sync-directory", directory).putString("sync-device", files.deviceID)
            .putBoolean(domain.switchKey, true).commit()
    }
    private fun sync(force: Boolean = false) = SyncCollections(app, domain, source).synchronize(files, force)

    @Test fun firstContactProtectsExistingLocalItemsAndNewLocalEditsBeatObservedRevisions() {
        connect()
        source.local[account] = item("mine")
        files.remote(10, null)
        sync()
        assertEquals(0, source.removals)
        assertTrue(files.own().getJSONObject(account).getJSONObject("revision").getLong("counter") > 10)
        files.remote(50, "theirs")
        source.local[account] = item("later")
        sync()
        assertEquals("later", files.own().getJSONObject(account).getJSONObject("value").getString("credential"))
        assertTrue(files.own().getJSONObject(account).getJSONObject("revision").getLong("counter") > 50)
        files.remote(80, null)
        sync()
        assertEquals(1, source.removals)
        assertEquals(1, source.finished)
        assertTrue(source.local.isEmpty())
        assertFalse(files.own().getJSONObject(account).has("value"))
    }

    @Test fun unexpectedAbsenceRestoresTheItemAndExplicitRemovalPublishesOnlyATombstone() {
        connect()
        files.remote(5, "private-secret")
        sync()
        source.local.clear()
        sync()
        assertEquals(2, source.attempts)
        assertEquals(1, files.writes)
        source.local.clear()
        SyncRemovals.record(app, domain, account)
        assertFalse(prefs.all.toString().contains("private"))
        sync()
        assertEquals(2, source.attempts)
        assertFalse(files.own().getJSONObject(account).has("value"))
        assertFalse(prefs.all.toString().contains("private"))
        sync()
        assertEquals(2, files.writes)
    }

    @Test fun rejectedAndDeferredEntriesAreRetriedIndependently() {
        connect()
        files.remote(1, "first")
        source.result = SyncApply.Rejected
        sync()
        sync()
        assertEquals(1, source.attempts)
        sync(force = true)
        assertEquals(2, source.attempts)
        files.remote(2, "second")
        source.result = SyncApply.Later
        sync()
        assertEquals(3, source.attempts)
        assertEquals(0, files.writes)
        source.result = SyncApply.Applied
        sync()
        assertEquals(4, source.attempts)
        assertEquals(1, source.finished)
        assertEquals(setOf(account), source.uploaded)
    }

    @Test fun withdrawalRemovesOnlyOwnValuesAndClearsLocalHistory() {
        connect()
        source.local["keep"] = item("kept")
        source.local[account] = item("removed")
        sync()
        source.local.remove(account)
        SyncRemovals.record(app, domain, account)
        sync()
        prefs.edit().putBoolean(domain.switchKey, false).commit()
        SyncCollections(app, domain, source).withdraw(files)
        assertTrue(source.uploaded.isEmpty())
        assertEquals(setOf("keep"), source.local.keys)
        assertEquals(setOf(account), files.own().keys().asSequence().toSet())
        assertFalse(files.own().getJSONObject(account).has("value"))
        SyncRemovals.record(app, domain, "keep")
        connect()
        files.remote(80, null, id = "keep")
        sync()
        assertTrue("keep" in source.local)
    }

    @Test fun deviceAndDirectoryChangesDoNotCarryDeletionsAndFirstContactHonoursVersionPreference() {
        connect()
        source.local[account] = item("v2")
        source.yieldToRemote = false
        files.remote(4, "v1")
        sync()
        assertEquals(0, source.attempts)
        source.local.clear()
        SyncRemovals.record(app, domain, account)
        files.rows.clear()
        connect("different")
        files.remote(7, "restored")
        sync()
        assertEquals(1, source.attempts)
        source.local.clear()
        SyncRemovals.record(app, domain, account)
        files.deviceID = "00000000-0000-4000-8000-000000000003"
        connect("different")
        sync()
        assertEquals(2, source.attempts)
    }

    @Test fun equalCountersUseDeviceOrderAndMalformedRemoteValuesNeverDelete() {
        connect()
        val third = "00000000-0000-4000-8000-000000000003"
        files.remote(10, "winner", owner = third)
        files.remote(10, "other")
        sync()
        assertEquals("winner", source.local.getValue(account).getString("credential"))
        files.remote(12, "bad")
        files.rows.getValue(second).getJSONObject("payload").getJSONObject("entries")
            .getJSONObject(account).put("value", "invalid")
        sync()
        assertEquals(0, source.removals)
        assertEquals(1, files.writes)
        files.own().getJSONObject(account).put("value", false)
        assertThrows(java.io.IOException::class.java) { sync() }
        assertEquals(1, files.writes)
    }

    @Test fun disabledDomainNeverReadsOrPublishesAccountData() {
        connect()
        prefs.edit().putBoolean(domain.switchKey, false).commit()
        files.remote(5, "remote")
        source.local["local"] = item("do not publish")
        assertThrows(java.util.concurrent.CancellationException::class.java) { sync() }
        assertEquals(0, source.attempts)
        assertEquals(0, files.writes)
    }

    @Test fun reauthorizingTheSameCloudPathIsolatesHistoryAndPendingDeletions() {
        prefs.edit().putString("sync-cloud-scope", "one").commit()
        connect("icloud:/Coda")
        source.local[account] = item("before")
        source.local["other"] = item("keep")
        sync()
        source.local.remove(account)
        SyncRemovals.record(app, domain, account)
        files.rows.clear()
        files.remote(50, "new account")
        files.remote(60, null, "other", "00000000-0000-4000-8000-000000000003")
        prefs.edit().putString("sync-cloud-scope", "two").commit()
        sync()
        assertEquals("new account", source.local.getValue(account).getString("credential"))
        assertTrue("other" in source.local)
    }

    @Test fun cloudAuthorizationChangesDoNotResetSafHistory() {
        connect("content://documents/tree/selected")
        source.local[account] = item("local")
        sync()
        prefs.edit().putString("sync-cloud-scope", "other").commit()
        files.remote(50, null)
        sync()
        assertTrue(source.local.isEmpty())
    }
}
