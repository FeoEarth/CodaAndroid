// SPDX-License-Identifier: AGPL-3.0-or-later
// Unified cache accounting, LRU limit coordination, and safe category cleanup.
package org.feoearth.coda

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import coil3.imageLoader
import java.io.File
import java.io.IOException

internal data class StorageUsageSnapshot(
    val downloads: Long,
    val offlineMetadata: Long,
    val musicCache: Long,
    val qishuiCache: Long,
    val imageCache: Long,
    val lyricCache: Long,
    val otherCache: Long,
    val capacity: StorageCapacity,
    val packageBytes: Long?,
    val automaticLimitBytes: Long,
) {
    val totalDownloads: Long get() = downloads + offlineMetadata
    val totalMusicCache: Long get() = musicCache + qishuiCache
    val appBytes: Long get() = packageBytes ?: (totalDownloads + totalMusicCache + imageCache + lyricCache + otherCache)
}

internal object CacheCoordinator {
    private const val PREF_ENABLE_AUDIO_CACHE = "enable-audio-cache"
    private const val PREF_AUTO_AUDIO_CACHE = "automatic-audio-cache"
    private const val PREF_AUDIO_CACHE_MB = "audio-cache-megabytes"

    private fun lyricCache(context: Context): LyricCache = LyricCache.obtain(context)

    fun isAudioCacheEnabled(context: Context): Boolean =
        Library(context).preferences.getBoolean(PREF_ENABLE_AUDIO_CACHE, true)

    fun setAudioCacheEnabled(context: Context, enabled: Boolean) {
        Library(context).preferences.edit().putBoolean(PREF_ENABLE_AUDIO_CACHE, enabled).apply()
        applyAudioCacheLimit(context)
    }

    fun audioCacheLimitMegabytes(context: Context): Int {
        val prefs = Library(context).preferences
        return if (prefs.getBoolean(PREF_AUTO_AUDIO_CACHE, true)) 0
        else prefs.getInt(PREF_AUDIO_CACHE_MB, 5000)
    }

    fun setAudioCacheLimitMegabytes(context: Context, megabytes: Int) {
        Library(context).preferences.edit().apply {
            putBoolean(PREF_AUTO_AUDIO_CACHE, megabytes <= 0)
            if (megabytes > 0) putInt(PREF_AUDIO_CACHE_MB, megabytes)
        }.apply()
        applyAudioCacheLimit(context)
    }

    fun applyAudioCacheLimit(context: Context) {
        CodaLogger.event(LogModule.CACHE, "audio.trim")
        val enabled = isAudioCacheEnabled(context)
        val qishui = QishuiAudioCache.obtain(context.cacheDir)
        val streaming = StreamingAudioCache.obtain(context)
        if (!enabled) {
            qishui.trim(0L)
            streaming.trimToCurrentLimit()
        } else {
            val manual = audioCacheLimitMegabytes(context)
            val totalBudget = if (manual > 0) {
                manual.toLong() * 1_000_000L
            } else {
                val usable = allocatableBytes(context, context.filesDir)
                StreamingAudioCache.automaticBytes(usable, streaming.bytes() + qishui.bytes())
            }
            val qishuiLimit = minOf(256L * 1024 * 1024, (totalBudget / 4L).coerceAtLeast(0L))
            qishui.trim(qishuiLimit)
            streaming.trimToCurrentLimit()
        }
    }

    /**
     * Enforces global cache caps across all evictable caches (Media3 + Qishui audio,
     * online lyric matches, and stale temp files) without touching downloaded assets.
     */
    fun enforceGlobalLimits(context: Context, reconcileOffline: Boolean = true) {
        runCatching { applyAudioCacheLimit(context) }
        if (reconcileOffline) runCatching { OfflineMetadataStore.obtain(context).cleanupTempFiles() }
        runCatching { clearTemporaryCache(context, reconcileOffline = reconcileOffline) }
    }

    fun measureUsage(context: Context): StorageUsageSnapshot {
        fun File.bytes() = takeIf(File::exists)?.walkTopDown()?.filter(File::isFile)?.sumOf(File::length) ?: 0L
        val images = (context.imageLoader.diskCache?.size ?: 0L) + MotionCovers.directory(context).bytes()
        val qishui = QishuiAudioCache.obtain(context.cacheDir).bytes()
        val officialAudio = StreamingAudioCache.obtain(context).bytes()
        val lyricCacheBytes = lyricCache(context).onlineCacheBytes()
        val downloads = File(context.filesDir, "offline").bytes()
        val offlineMeta = OfflineMetadataStore.obtain(context).bytes()
        val knownCacheDirs = setOf("official-audio", "qishui-audio", "image_cache", MotionCovers.DIRECTORY)
        val otherCache = context.cacheDir.listFiles().orEmpty()
            .filter { it.name !in knownCacheDirs }
            .sumOf { entry -> if (entry.isFile) entry.length() else entry.bytes() }
            .coerceAtLeast(0L)
        val capacity = storageCapacity(context, context.filesDir)
        val autoLimit = StreamingAudioCache.automaticBytes(capacity.available, officialAudio + qishui)
        return StorageUsageSnapshot(
            downloads = downloads,
            offlineMetadata = offlineMeta,
            musicCache = officialAudio,
            qishuiCache = qishui,
            imageCache = images,
            lyricCache = lyricCacheBytes,
            otherCache = otherCache,
            capacity = capacity,
            packageBytes = packageStorageBytes(context),
            automaticLimitBytes = autoLimit,
        )
    }

    fun clearMusicCache(context: Context) {
        CodaLogger.event(LogModule.CACHE, "music.clear")
        StreamingAudioCache.obtain(context).clear()
        QishuiAudioCache.obtain(context.cacheDir).clear()
    }

    fun clearImageCache(context: Context): Boolean = try {
        CodaLogger.event(LogModule.CACHE, "image.clear")
        val loader = context.imageLoader
        FluidTexture.trimMemory(hidden = false)
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        MotionCovers.clear(context)
    } catch (_: IOException) {
        false
    }

    fun clearLyricCache(context: Context) {
        CodaLogger.event(LogModule.CACHE, "lyrics.clear")
        // Clears only evictable online lyric matches; preserves user imports and OfflineMetadataStore!
        lyricCache(context).clearOnlineMatches()
    }

    fun clearTemporaryCache(context: Context, reconcileOffline: Boolean = true) {
        CodaLogger.event(LogModule.CACHE, "temporary.clear")
        val protectedDirs = setOf(
            "official-audio",
            "qishui-audio",
            "image_cache",
            MotionCovers.DIRECTORY,
            "amll",
            "home-scenes",
        )
        val cutoff = System.currentTimeMillis() - 600_000L
        context.cacheDir.listFiles().orEmpty().forEach { entry ->
            if (entry.name in protectedDirs) return@forEach
            if (entry.isFile && entry.lastModified() < cutoff) entry.delete()
            else if (entry.isDirectory) {
                entry.walkBottomUp().forEach { child ->
                    if (child == entry) return@forEach
                    if (child.isFile && child.lastModified() < cutoff) child.delete()
                    else if (child.isDirectory && child.listFiles().orEmpty().isEmpty()) child.delete()
                }
            }
        }
        if (reconcileOffline) {
            val activeSnapshot = DownloadManager.obtainOrNull()?.activeTaskSnapshot()
            if (activeSnapshot != null) {
                OfflineStore.obtain(context).reconcileAndCleanupResiduals(activeSnapshot.first, activeSnapshot.second)
            } else {
                OfflineMetadataStore.obtain(context).cleanupTempFiles()
            }
        }
    }

    private fun allocatableBytes(context: Context, directory: File): Long {
        directory.mkdirs()
        runCatching {
            if (android.os.Build.VERSION.SDK_INT < 26) return@runCatching null
            val storage = context.getSystemService(StorageManager::class.java) ?: return@runCatching null
            val uuid = storage.getUuidForPath(directory)
            storage.getAllocatableBytes(uuid)
        }.getOrNull()?.let { return it }
        return runCatching { StatFs(directory.path).availableBytes }.getOrDefault(0L)
    }

    private fun storageCapacity(context: Context, directory: File): StorageCapacity {
        directory.mkdirs()
        val total = runCatching { StatFs(directory.path).totalBytes }.getOrDefault(0L)
        return StorageCapacity(total, allocatableBytes(context, directory))
    }

    private fun packageStorageBytes(context: Context): Long? = try {
        // API 26+ supplies the package's volume directly. Enumerating mounted volumes can
        // fail when the system cannot provide a volume list. Keep the file totals in that case.
        if (android.os.Build.VERSION.SDK_INT < 26) null else context.applicationInfo.storageUuid?.let { volume ->
            val stats = context.getSystemService(StorageStatsManager::class.java)
                .queryStatsForPackage(volume, context.packageName, Process.myUserHandle())
            (stats.appBytes + stats.dataBytes).takeIf { it > 0L }
        }
    } catch (_: IOException) {
        null
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
