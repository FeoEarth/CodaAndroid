// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

@Immutable
internal data class CoverFlowArtworkTarget(
    val data: Any,
    val cacheKey: String,
)

/**
 * Unified Coil request specification and cache key builder for Cover Flow.
 *
 * Ensures [CoverFlowCardFace], [CoverFlowFlipOverlay], and [CoverFlowPrefetchQueue] all
 * hit the exact same Coil memory/disk cache entry without creating a separate cache layer.
 */
internal object CoverFlowArtworkSpec {
    const val ARTWORK_PX = 768
    const val PREFETCH_BEHIND = 6
    const val PREFETCH_AHEAD = 7
    const val MAX_PREFETCH_CONCURRENCY = 3

    fun resolve(rawArtwork: String, offlineFile: File?): CoverFlowArtworkTarget {
        if (offlineFile != null) {
            return CoverFlowArtworkTarget(
                data = offlineFile,
                cacheKey = "coda:coverflow:file:${offlineFile.absolutePath}:$ARTWORK_PX",
            )
        }
        val normalized = coverUrl(rawArtwork, ARTWORK_PX)
        return CoverFlowArtworkTarget(
            data = normalized,
            cacheKey = "coda:coverflow:url:$normalized:$ARTWORK_PX",
        )
    }

    fun resolve(context: Context, rawArtwork: String): CoverFlowArtworkTarget {
        val offlineFile = OfflineMetadataStore.obtain(context).artworkFile(rawArtwork)
        return resolve(rawArtwork, offlineFile)
    }

    fun buildRequest(context: Context, target: CoverFlowArtworkTarget): ImageRequest =
        ImageRequest.Builder(context)
            .data(target.data)
            .size(Size(ARTWORK_PX, ARTWORK_PX))
            .precision(Precision.INEXACT)
            .memoryCacheKey(target.cacheKey)
            .diskCacheKey(target.cacheKey)
            .crossfade(false)
            .build()

    fun buildRequest(context: Context, rawArtwork: String): ImageRequest =
        buildRequest(context, resolve(context, rawArtwork))

    /**
     * Returns deduplicated artwork keys around [centerIndex], prioritized outward from center
     * (`center`, `center + 1`, `center - 1`, `center + 2`, `center - 2`, ...).
     */
    fun prioritizedWindow(
        items: List<CoverFlowItem>,
        centerIndex: Int,
        behind: Int = PREFETCH_BEHIND,
        ahead: Int = PREFETCH_AHEAD,
    ): List<String> {
        if (items.isEmpty()) return emptyList()
        val center = centerIndex.coerceIn(0, items.lastIndex)
        val minIndex = (center - behind).coerceAtLeast(0)
        val maxIndex = (center + ahead).coerceAtMost(items.lastIndex)
        val maxOffset = maxOf(center - minIndex, maxIndex - center)
        val ordered = LinkedHashSet<String>()
        for (offset in 0..maxOffset) {
            if (offset == 0) {
                items[center].artwork?.takeIf { it.isNotBlank() }?.let(ordered::add)
            } else {
                val right = center + offset
                if (right <= maxIndex) items[right].artwork?.takeIf { it.isNotBlank() }?.let(ordered::add)
                val left = center - offset
                if (left >= minIndex) items[left].artwork?.takeIf { it.isNotBlank() }?.let(ordered::add)
            }
        }
        return ordered.toList()
    }
}

/**
 * Bounded-concurrency, deduplicated, stale-cancelling prefetch coordinator.
 * Holds no bitmap or byte cache of its own; delegates storage entirely to Coil.
 */
internal class CoverFlowPrefetchQueue(
    private val scope: CoroutineScope,
    maxConcurrency: Int = CoverFlowArtworkSpec.MAX_PREFETCH_CONCURRENCY,
    private val isCached: (String) -> Boolean,
    private val load: suspend (CoverFlowArtworkTarget) -> Unit,
) {
    private val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
    private val inFlight = LinkedHashMap<String, Job>()

    /**
     * Updates the desired prefetch window with the exact targets used by visible card painters.
     * - Cancels in-flight tasks whose keys are no longer in the window.
     * - Skips keys already present in Coil's memory cache or already in-flight.
     * - Enforces [maxConcurrency] via [Semaphore].
     */
    fun updateWindow(desiredTargets: List<CoverFlowArtworkTarget>) {
        val desiredSet = desiredTargets.mapTo(HashSet(desiredTargets.size)) { it.cacheKey }

        // Cancel stale in-flight requests outside the new window.
        val iterator = inFlight.entries.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (key !in desiredSet) {
                job.cancel()
                iterator.remove()
            } else if (!job.isActive) {
                iterator.remove()
            }
        }

        // Launch missing requests in center-out priority order.
        for (target in desiredTargets) {
            val cacheKey = target.cacheKey
            if (inFlight.containsKey(cacheKey)) continue
            if (isCached(cacheKey)) continue
            val job = scope.launch {
                try {
                    semaphore.withPermit {
                        if (!isCached(cacheKey)) {
                            load(target)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort prefetch; on-screen painter handles retries/fallback.
                }
            }
            inFlight[cacheKey] = job
            job.invokeOnCompletion {
                if (inFlight[cacheKey] === job) {
                    inFlight.remove(cacheKey)
                }
            }
        }
    }

    fun cancelAll() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    internal val activeCount: Int get() = inFlight.size
}

@Composable
internal fun rememberCoverFlowPrefetchQueue(context: Context): CoverFlowPrefetchQueue {
    val scope = rememberCoroutineScope()
    val appContext = remember(context) { context.applicationContext }
    val queue = remember(appContext, scope) {
        val loader = appContext.imageLoader
        CoverFlowPrefetchQueue(
            scope = scope,
            maxConcurrency = CoverFlowArtworkSpec.MAX_PREFETCH_CONCURRENCY,
            isCached = { cacheKey -> loader.memoryCache?.get(MemoryCache.Key(cacheKey)) != null },
            load = { target ->
                val request = CoverFlowArtworkSpec.buildRequest(appContext, target)
                loader.execute(request)
            },
        )
    }
    DisposableEffect(queue) {
        onDispose { queue.cancelAll() }
    }
    return queue
}
