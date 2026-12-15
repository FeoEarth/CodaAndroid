// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncPreferenceMergeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("coda", 0)
    private val domain = SyncDomain.Preferences
    private val first = "00000000-0000-4000-8000-000000000001"
    private val second = "00000000-0000-4000-8000-000000000002"
    private val files = Folder()
    private val translation = SyncedSettings.TRANSLATION
    private val wifi = SyncedSettings.WIFI
    private val cellular = SyncedSettings.CELLULAR

    private inner class Folder : SyncFiles {
        override val deviceID = first
        override val deviceName = "Phone"
        var counter = 0L
        val rows = mutableMapOf<String, JSONObject>()
        var writes = 0
        var duringRead: () -> Unit = {}
        var failWrite = false
        fun remote(fields: JSONObject, owner: String = second, n: Long = 20) {
            rows[owner] = JSONObject().put("revision", SettingRevision(n, owner).encode())
                .put("payload", JSONObject().put("fields", fields))
        }
        fun own() = rows.getValue(deviceID).getJSONObject("payload").getJSONObject("fields")
        override fun records(domain: SyncDomain): List<JSONObject> {
            duringRead()
            return rows.values.toList()
        }
        override fun publish(domain: SyncDomain, payload: JSONObject?) {
            if (failWrite) throw IOException()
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

    private fun edit(value: Any, counter: Long = 10, owner: String = second) =
        PortableSettingsCodec.encode(value, SettingRevision(counter, owner))

    private fun sync(force: Boolean = false) {
        if (!prefs.contains("sync-directory")) prefs.edit().putString("sync-directory", "folder").commit()
        SyncPreferenceMerge(app).synchronize(files, force)
    }

    @Test fun firstSyncFillsOnlyAbsentValuesAndPreservesSwiftValuesAcrossRestart() {
        val list = edit(true).put("value", JSONObject().put("strings", JSONObject().put("_0", JSONArray().put("字"))))
        val number = edit(true).put("value", JSONObject().put("number", JSONObject().put("_0", 1.2)))
        files.remote(JSONObject().put(translation, edit(false)).put(SyncedSettings.INTENSITY, number).put("future", list))
        sync()
        assertFalse(prefs.getBoolean("lyrics-translation", true))
        assertEquals(list.toString(), files.own().getJSONObject("future").toString())
        assertEquals(number.toString(), files.own().getJSONObject(SyncedSettings.INTENSITY).toString())
        assertTrue(files.own().getJSONObject(wifi).getJSONObject("revision").getLong("counter") > 20)
        sync()
        assertEquals(1, files.writes)
        sync(force = true)
        assertEquals(2, files.writes)
        prefs.edit().putString("sync-directory", "other").commit()
        files.rows.clear()
        sync()
        assertFalse(files.own().has("future"))
    }

    @Test fun recaptureAfterReadOutranksAllEditsAndRootCounters() {
        files.remote(JSONObject().put(translation, edit(true, 51)).put(wifi, edit("lossless", 100)))
        files.duringRead = { prefs.edit().putBoolean("lyrics-translation", false).apply() }
        sync()
        assertFalse(prefs.getBoolean("lyrics-translation", true))
        assertTrue(files.own().getJSONObject(translation).getJSONObject("revision").getLong("counter") > 100)
        assertEquals("lossless", SyncedSettings(app).values()[wifi])
    }

    @Test fun equalFieldCountersUseAuthorsRegardlessOfRootRevision() {
        files.remote(JSONObject().put(wifi, edit("lossless", 4, first)), first, 200)
        files.remote(JSONObject().put(wifi, edit("master", 4, second)), second, 5)
        sync()
        assertEquals("master", SyncedSettings(app).values()[wifi])
    }

    @Test fun firstLegacyDirtyNetworkDoesNotOverwriteOtherNetwork() {
        PlaybackPreferenceStore.writeTarget(prefs, PlaybackNetwork.Wifi, PlaybackQualityTarget(AudioQuality.Higher))
        files.remote(JSONObject().put(wifi, edit("highest")).put(cellular, edit("lossless")))
        files.duringRead = { throw IOException() }
        assertThrows(IOException::class.java) { sync() }
        files.duringRead = {}
        sync()
        assertEquals("higher", SyncedSettings(app).values()[wifi])
        assertEquals("lossless", SyncedSettings(app).values()[cellular])
        assertFalse(prefs.getBoolean("sync-quality-dirty", false))
    }

    @Test fun disablingPreferencesDuringReadCancelsBeforeSettersOrPublication() {
        files.remote(JSONObject().put(translation, edit(false)))
        files.duringRead = { prefs.edit().putBoolean(domain.switchKey, false).commit() }
        assertThrows(java.util.concurrent.CancellationException::class.java) { sync() }
        assertTrue(prefs.getBoolean("lyrics-translation", true))
        assertEquals(0, files.writes)
    }

    @Test fun malformedKnownFieldDoesNotPartiallyApply() {
        files.remote(JSONObject().put(translation, edit(false)).put(SyncedSettings.APPEARANCE, edit("blue")))
        assertThrows(IOException::class.java) { sync() }
        assertTrue(prefs.getBoolean("lyrics-translation", true))
        assertEquals(0, files.writes)
    }

    @Test fun failedReadAndWriteRetainInitialLocalEditAndAppliedRemoteRevision() {
        sync()
        prefs.edit().putBoolean("lyrics-translation", false).commit()
        val stamp = files.counter + 1
        files.duringRead = { throw IOException() }
        assertThrows(IOException::class.java) { sync() }
        files.duringRead = {}
        files.remote(JSONObject().put(wifi, edit("master", 50)))
        files.failWrite = true
        assertThrows(IOException::class.java) { sync() }
        files.failWrite = false
        files.counter = 0
        files.rows.clear()
        sync()
        assertEquals(stamp, files.own().getJSONObject(translation).getJSONObject("revision").getLong("counter"))
        assertEquals(50L, files.own().getJSONObject(wifi).getJSONObject("revision").getLong("counter"))
        assertTrue(files.counter > 50)
    }
}
