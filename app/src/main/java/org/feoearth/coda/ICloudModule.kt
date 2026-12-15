// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/** IO-only. One transfer per process; synchronizing the final swap with dlopen avoids
 * a check/use race without blocking existing cloud operations on the network. */
internal object ICloudModule {
    private val transfers = Mutex()
    private var mapped = false
    @Volatile var ready = false
        private set

    private fun files(context: Context): ICloudModuleFiles {
        val asset = ICloudRelease.current(context)
        return ICloudModuleFiles(File(context.noBackupFilesDir, "icloud-module"), asset)
    }

    private fun pending(app: Context, enabled: Boolean) {
        val prefs = app.getSharedPreferences("coda", 0)
        if (prefs.getBoolean("icloud-module-pending", false) != enabled &&
            !prefs.edit().putBoolean("icloud-module-pending", enabled).commit()) {
            throw IOException("Could not persist deferred module operation")
        }
    }

    @Synchronized
    fun finishPending(app: Context) {
        if (mapped || Build.VERSION.SDK_INT < ICloudRelease.MIN_API) return
        try {
            files(app).reconcile(false)
            pending(app, false)
        } catch (_: Exception) {
            CodaLogger.event(LogModule.SYNC, "icloud.module.deferred", LogLevel.WARN)
        }
    }

    @Synchronized
    fun status(app: Context): ModuleStatus = files(app).status(mapped)

    suspend fun install(app: Context, progress: (Long) -> Unit): ModuleStatus = transfers.withLock {
        val storage = synchronized(this) { files(app).also { it.prepareDownload() } }
        ICloudModuleDownload.fetch(storage.asset, storage.partial, progress)
        val job = currentCoroutineContext()
        synchronized(this) {
            job.ensureActive()
            if (mapped) pending(app, true)
            storage.install(mapped)
            storage.status(mapped)
        }
    }

    suspend fun remove(app: Context): ModuleStatus = transfers.withLock {
        synchronized(this) {
            if (app.iCloudFolder() != null) iCloudFailure("connected")
            val storage = files(app)
            if (mapped) pending(app, true)
            storage.remove(mapped)
            storage.status(mapped)
        }
    }

    @Synchronized
    fun load(app: Context) {
        if (Build.VERSION.SDK_INT < ICloudRelease.MIN_API) iCloudFailure("unsupported")
        if (ready) return
        if (mapped) iCloudFailure("module_restart")
        try {
            val library = files(app).forLoad()
            System.load(library.absolutePath)
            mapped = true
            if (ICloudNative.interfaceVersion() != ICloudRelease.JNI) iCloudFailure("module_load")
            ready = true
        } catch (failure: ICloudException) {
            throw failure
        } catch (_: LinkageError) {
            iCloudFailure("module_load")
        } catch (_: Exception) {
            iCloudFailure("module_invalid")
        }
    }
}
