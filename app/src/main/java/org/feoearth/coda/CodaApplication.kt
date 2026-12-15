// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import java.io.File
import kotlinx.coroutines.launch

class CodaApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    internal val vehicle by lazy { VehicleCoordinator(this) }
    internal val music by lazy { LocalMusicRepository(this) }
    internal val listening by lazy { ListeningJournal(this) }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        instance = this
        if (android.os.Process.myUid() == applicationInfo.uid) {
            RuntimeSafety.install(this)
            NetworkSettings.install(this)
            AndroidSourceNetworks.install(this)
            // Media3's built-in logger can include complete request URLs. Diagnostics use
            // the player's typed state, error and AnalyticsListener callbacks instead.
            androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
            CodaLogger.initialize(this)
            if (!RuntimeSafety.pendingRecovery) startRuntime()
        }
    }

    internal fun startRuntime() {
        if (RuntimeSafety.mode.extensions) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching { PluginHub.configure(this@CodaApplication) }
            }
        }
        music.start()
        vehicle.start()
    }

    companion object {
        internal fun currentOrNull() = if (::instance.isInitialized) instance else null
        internal lateinit var instance: CodaApplication
            private set
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setJobSchedulerJobIdRange(0, DownloadUidtScheduler.UIDT_SESSION_JOB_ID - 1)
            .build()

    override fun newImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = { SharedHttp.imageClient }))
        }
        .memoryCache {
            MemoryCache.Builder()
                .maxSizePercent(context, 0.20)
                .strongReferencesEnabled(true)
                .weakReferencesEnabled(true)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(context.cacheDir, "image_cache"))
                .maxSizeBytes(128L * 1024 * 1024)
                .build()
        }
        .build()
}
