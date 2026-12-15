// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Runs on the sync worker. Only the database operations share the recorder's
 * writer. JSON conversion and all transport operations stay outside it. */
internal class ListeningSync(private val journal: ListeningJournal) {
    constructor(context: Context) : this((context.applicationContext as? CodaApplication)?.listening
        ?: ListeningJournal(context.applicationContext))

    fun synchronize(files: SyncFiles, force: Boolean) {
        val epoch = journal.generation
        val own = files.deviceID
        val ownName = ListeningSnapshotCodec.fileName(own)
        val name = files.deviceName
        val identity = Hashing.sha256Hex("$own\u0000$name")
        val names = files.listeningNames().distinct()
        val snapshot = runBlocking { journal.export(identity, force || ownName !in names) }
        if (snapshot != null) {
            val data = ListeningSnapshotCodec.encode(own, name, snapshot.stamp, snapshot.events.asSequence())
            if (epoch != journal.generation) return
            files.checkActive()
            files.writeListening(ownName, data)
            runBlocking { journal.uploaded(identity, snapshot.stamp) }
        }
        var failures = 0
        for (file in names) {
            if (epoch != journal.generation) return
            val device = ListeningSnapshotCodec.fileDevice(file) ?: continue
            if (device.equals(own, true)) continue
            files.checkActive()
            try {
                val json = files.readListening(file)
                val fingerprint = Hashing.sha256Hex(json.toString())
                if (runBlocking { journal.hasSnapshot(device, fingerprint) }) continue
                val remote = ListeningSnapshotCodec.decode(json, device, own)
                files.checkActive()
                runBlocking { journal.importSnapshot(remote, fingerprint, epoch) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (failure: Exception) {
                if (failure is ICloudException || failure is SecurityException) throw failure
                // A damaged document must not prevent imports from other devices.
                failures++
            }
        }
        if (failures != 0) throw IOException("有 ${failures} 台设备的听歌记录未能导入")
    }
}
