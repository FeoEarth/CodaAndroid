// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.feoearth.coda.transfer.recordingKey
import java.io.File

/** One lookup at a time. The same album can outlive a song without keeping a screen or Activity. */
internal class MotionCoverStore(
    private val cache: MotionCoverCache,
    private val source: MotionCoverSource,
) {
    private val revision = MutableStateFlow(0L)
    val generation = revision.asStateFlow()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val network = Mutex()
    private data class Flight(val album: String, val result: Deferred<File?>)
    private val active = mutableMapOf<String, Flight>()

    suspend fun video(track: Track, debounceMs: Long = 600): File? = withContext(Dispatchers.IO) {
        val ticket = revision.value
        val album = MotionCoverMatcher.albumKey(track) ?: return@withContext null
        val song = track.recordingKey()
        synchronized(cache) {
            cache.cached(album)?.let { return@withContext it }
            if (cache.suppressed(album, song)) return@withContext null
        }
        delay(debounceMs)
        val caller = currentCoroutineContext()
        val task = synchronized(active) {
            caller.ensureActive()
            if (revision.value != ticket) return@withContext null
            // The currently presented album owns the connection. Never queue earlier albums
            // behind a slow download after the listener has already moved on.
            active.values.filter { it.album != album }.forEach { it.result.cancel() }
            active[song]?.result?.takeUnless { it.isCancelled } ?: scope.async(start = CoroutineStart.LAZY) {
                network.withLock { resolve(track, album, song, ticket) }
            }.also { task ->
                val flight = Flight(album, task)
                active[song] = flight
                task.invokeOnCompletion { synchronized(active) { active.remove(song, flight) } }
            }
        }
        task.await()?.takeIf { ticket == revision.value }
    }

    private suspend fun resolve(track: Track, album: String, song: String, ticket: Long): File? {
        val job = currentCoroutineContext().job
        fun <T> onDisk(block: MotionCoverCache.() -> T): T = synchronized(cache) {
            job.ensureActive()
            if (ticket != revision.value) throw CancellationException()
            cache.block()
        }
        try {
            // A previous song of the same album may just have finished downloading.
            onDisk { cached(album) }?.let { return it }
            if (onDisk { suppressed(album, song) }) return null
            return withTimeout(120_000L) {
                when (val match = source.find(track)) {
                    MotionMatch.NoVideo, MotionMatch.Unmatched -> {
                        val matched = match == MotionMatch.NoVideo
                        onDisk { miss(album, song, matched) }
                        CodaLogger.event(LogModule.CACHE, if (matched) "motion.absent" else "motion.unmatched")
                        null
                    }
                    is MotionMatch.Video -> {
                        val part = onDisk { if (existing(match.albumId) == null) stage() else null }
                        try {
                            if (part != null) source.download(match.playlist, part)
                            currentCoroutineContext().ensureActive()
                            onDisk { commit(album, match.albumId, part) }
                        } finally {
                            part?.delete()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            onDisk { failed(song) }
            val kind = when (error) {
                is MotionPageChanged -> "motion.page_changed"
                is MotionMediaInvalid -> "motion.invalid"
                is TimeoutCancellationException -> "motion.timeout"
                else -> "motion.failed"
            }
            CodaLogger.event(LogModule.CACHE, kind, LogLevel.WARN)
            return null
        }
    }

    fun stop() {
        val tasks = synchronized(active) { active.values.toList().also { active.clear() } }
        tasks.forEach { it.result.cancel() }
    }

    fun clear(): Boolean {
        stop()
        return synchronized(cache) {
            revision.value++
            cache.clear()
        }
    }

    fun reject(file: File) {
        synchronized(cache) {
            revision.value++
            cache.reject(file)
        }
        CodaLogger.event(LogModule.PLAYBACK, "motion.decode", LogLevel.WARN)
    }
}

internal object MotionCovers {
    const val DIRECTORY = "motion-covers"
    fun directory(context: Context) = File(context.cacheDir, DIRECTORY)
    @Volatile private var store: MotionCoverStore? = null

    @Synchronized fun obtain(context: Context): MotionCoverStore = store ?: MotionCoverStore(
        MotionCoverCache(directory(context)), MotionCoverHttp(context.applicationContext)
    ).also { store = it }

    fun stop() = store?.stop()
    fun clear(context: Context) = obtain(context).clear()
}
