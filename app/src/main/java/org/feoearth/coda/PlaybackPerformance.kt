// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.atomic.AtomicLong

/**
 * Collects what only a real device can measure about one playback session.
 *
 * Every timestamp is supplied by the caller, so the recorder itself stays deterministic and can be
 * driven by a unit test; nothing here estimates a buffering parameter or claims an improvement.
 * The numbers are a diagnosis aid: they say what the player actually did, so a buffering change
 * can be judged on a device instead of assumed.
 *
 * One item is opened per media item transition. Each stage is recorded on its own — the play
 * request, the source resolution, the player turning ready, the player entering the playing state
 * and the first moment audio was really output — because only the last one may be called first
 * audio: a player that reports `isPlaying` has not necessarily produced a sample yet, and an item
 * whose output was never observed is reported as unmeasured instead of being given a fake number.
 *
 * Every closed item keeps its own sample, so a session can be summarised with P50/P95 over the
 * items whose first output was really measured. Bytes are counted where they were read, so a
 * cache hit is never reported as a network transfer.
 */
internal object PlaybackPerformance {
    /** Playback states the recorder distinguishes; the service maps the player states onto these. */
    internal enum class BufferState { Idle, Buffering, Ready, Ended }

    /** What one media item cost, from the moment it became current until it was replaced. */
    internal class Item(
        val id: String, val startedAtMs: Long, val trackChange: Boolean, var trace: LogTrace? = null, val startPositionMs: Long = 0,
    ) {
        /** A user asked for playback while this item was current. */
        var playRequestedAtMs: Long? = null

        /** The source finished resolving the resource for this item. */
        var resolvedAtMs: Long? = null

        /** The player turned ready for this item. */
        var readyAtMs: Long? = null

        /** The player entered the playing state for this item; this is not audio output. */
        var playingAtMs: Long? = null

        /** The first moment audio was really output, as far as the player could prove. */
        var outputAtMs: Long? = null

        /** Evidence that this item produced audio even when its first output was never observed. */
        var audioFlowed = false
        var initialBufferingMs = 0L
        var prebufferMs = 0L
        var initialBytes = 0L
        var rebufferCount = 0
        var rebufferMs = 0L
        var playedMs = 0L

        val producedAudio: Boolean get() = audioFlowed
        // A stage that finished before the item became current cost this item nothing.
        val requestedMs: Long? get() = playRequestedAtMs?.let { (it - startedAtMs).coerceAtLeast(0L) }
        val resolvedMs: Long? get() = resolvedAtMs?.let { (it - startedAtMs).coerceAtLeast(0L) }
        val readyMs: Long? get() = readyAtMs?.let { (it - startedAtMs).coerceAtLeast(0L) }
        val playingMs: Long? get() = playingAtMs?.let { (it - startedAtMs).coerceAtLeast(0L) }
        val latencyOrigin get() = playRequestedAtMs ?: startedAtMs
        val firstOutputMs: Long? get() = outputAtMs?.let { (it - latencyOrigin).coerceAtLeast(0L) }

        /** Audio was produced, but no event ever marked where it started. */
        val unmeasuredFirstAudio: Boolean get() = audioFlowed && outputAtMs == null

        fun sample(): ItemSample = ItemSample(
            id = id, trackChange = trackChange, requestedMs = requestedMs, resolvedMs = resolvedMs,
            readyMs = readyMs, playingMs = playingMs, firstOutputMs = firstOutputMs,
            initialBufferingMs = initialBufferingMs, initialBytes = initialBytes,
            rebufferCount = rebufferCount, rebufferMs = rebufferMs, playedMs = playedMs,
        )
    }

    /** One item's own measurements, kept so a session can be summarised per item. */
    internal data class ItemSample(
        val id: String, val trackChange: Boolean,
        val requestedMs: Long?, val resolvedMs: Long?, val readyMs: Long?, val playingMs: Long?,
        val firstOutputMs: Long?, val initialBufferingMs: Long, val initialBytes: Long,
        val rebufferCount: Int, val rebufferMs: Long, val playedMs: Long,
    )

    internal data class Snapshot(
        val items: Int,
        /** The current item, or null while nothing is loaded. */
        val itemId: String?,
        /** First measured audio output of the current item; null when it was never observed. */
        val firstAudioMs: Long?,
        val trackSwitchMs: Long?,
        val playRequestedMs: Long?,
        val sourceResolvedMs: Long?,
        val readyMs: Long?,
        /** When the player entered the playing state; never reported as first audio. */
        val playingMs: Long?,
        val initialBufferingMs: Long,
        val initialBytes: Long,
        val rebufferCount: Int,
        val rebufferMs: Long,
        val playedMs: Long,
        /** Share of the session spent stalled after audio had started; null before anything played. */
        val rebufferRate: Double?,
        /** Items that played without an observable first audio output. */
        val unmeasuredFirstAudio: Int,
        val networkBytes: Long,
        val cacheBytes: Long,
        val localBytes: Long,
        val loadDurationMs: Long,
        val throughputBytesPerSecond: Long?,
        val bandwidthEstimateBytesPerSecond: Long?,
        val loadsStarted: Int,
        val loadsCompleted: Int,
        val loadsCanceled: Int,
        /** Every item measured so far, oldest first, including the one still playing. */
        val samples: List<ItemSample>,
        val firstAudioP50Ms: Long?,
        val firstAudioP95Ms: Long?,
    )

    private const val MAX_SAMPLES = 128
    private const val MAX_PENDING = 8

    private class Totals {
        var items = 0
        var rebufferCount = 0
        var rebufferMs = 0L
        var playedMs = 0L
        var initialBufferingMs = 0L
        var initialBytes = 0L
        var unmeasuredFirstAudio = 0
    }

    private val totals = Totals()
    private val samples = ArrayDeque<ItemSample>(MAX_SAMPLES)
    /** Resolutions that finished before the item they belong to became current. */
    private val pendingResolutions = LinkedHashMap<String, Long>()
    private var current: Item? = null
    private var bufferingSinceMs: Long? = null
    private var openIntervalCountedAsRebuffer = false
    private var playingSinceMs: Long? = null
    private var observedAtMs = 0L
    private var loadDurationMs = 0L
    private var loadsStarted = 0
    private var loadsCompleted = 0
    private var loadsCanceled = 0
    private var bandwidthEstimate: Long? = null

    // Rotating this holder disconnects any in-flight read racing clear or a mode change.
    private class ReadCounters {
        val networkBytes = AtomicLong()
        val cacheBytes = AtomicLong()
        val localBytes = AtomicLong()
        val networkDurationMs = AtomicLong()
    }
    @Volatile private var counters = ReadCounters()

    /** Opens a new item; [repeat] marks a replay of the item that was already playing. */
    @Synchronized
    fun startItem(id: String?, atMs: Long, repeat: Boolean = false, startPositionMs: Long = 0) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        val previous = current
        val name = anonymousSourceLabel(id)
        // A transition that lands on the item already being measured restarts nothing.
        if (previous != null && !repeat && id != null && previous.id == name) return
        if (previous != null) {
            closePlaying(previous, atMs)
            // A stall that is still open when another item takes over is the wait before that next
            // item's first audio, not a rebuffer of the track that just ended.
            val carried = bufferingSinceMs != null && previous.producedAudio
            if (carried && openIntervalCountedAsRebuffer) {
                previous.rebufferCount--
                openIntervalCountedAsRebuffer = false
            }
            if (!carried) closeBuffering(previous, atMs)
            accumulate(previous)
        }
        if (id == null) {
            current = null
            bufferingSinceMs = null
            return
        }
        current = Item(name, atMs, !repeat && previous != null && previous.producedAudio,
            PlaybackTimeline.traceFor(id), startPositionMs)
        pendingResolutions.remove(name)?.let { current!!.resolvedAtMs = it }
    }

    /** A user asked for playback; the item that is current at that moment is the one that answers. */
    @Synchronized
    fun onPlayRequested(atMs: Long, trace: LogTrace? = null) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        val item = current ?: return
        if (trace != null) item.trace = trace
        if (item.playRequestedAtMs != null || item.producedAudio) return
        item.playRequestedAtMs = atMs
        val buffering = bufferingSinceMs
        if (buffering != null) {
            item.initialBufferingMs += (atMs - buffering).coerceAtLeast(0L)
            bufferingSinceMs = atMs
        }
        item.prebufferMs += item.initialBufferingMs
        item.initialBufferingMs = 0L
        CodaLogger.event(LogModule.PERFORMANCE, "player.request", trace = item.trace, value = item.prebufferMs)
    }

    @Synchronized
    fun onPause(atMs: Long) {
        if (!CodaLogger.enabled()) return
        val item = current ?: return
        closePlaying(item, atMs)
        if (!item.producedAudio) {
            item.playRequestedAtMs = null
            item.playingAtMs = null
        }
    }

    /**
     * The source finished resolving [id]. Resolution may run ahead of the transition that makes that
     * item current, so a stage for an item that is not playing yet is kept until it starts.
     */
    @Synchronized
    fun onSourceResolved(id: String?, atMs: Long) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        if (id.isNullOrBlank()) return
        val name = anonymousSourceLabel(id)
        val item = current
        if (item != null && item.id == name) {
            if (item.resolvedAtMs == null) item.resolvedAtMs = atMs
            return
        }
        if (pendingResolutions.containsKey(name)) return
        pendingResolutions[name] = atMs
        while (pendingResolutions.size > MAX_PENDING) pendingResolutions.remove(pendingResolutions.keys.first())
    }

    /**
     * Records a player state change. [positionMs] is the position the player reported for the
     * current item: a stall that starts after the item already advanced is a rebuffer even when
     * the first audio was never observed, as happens when audio carries across a transition.
     */
    @Synchronized
    fun onState(state: BufferState, atMs: Long, positionMs: Long = 0L) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        val item = current ?: return
        if (state == BufferState.Buffering) {
            // Audio cannot keep playing while the player is buffering.
            closePlaying(item, atMs)
            // A restored cursor or seek can be minutes into a recording before the
            // first sample. Only infer continuity after playback actually started.
            if (!item.producedAudio && positionMs > item.startPositionMs &&
                (item.playingAtMs != null || item.trackChange && item.playRequestedAtMs == null)) {
                item.audioFlowed = true
            }
            if (bufferingSinceMs == null) {
                bufferingSinceMs = atMs
                openIntervalCountedAsRebuffer = item.producedAudio
                if (openIntervalCountedAsRebuffer) item.rebufferCount++
            }
        } else {
            if (state == BufferState.Ready && item.readyAtMs == null) item.readyAtMs = atMs
            closeBuffering(item, atMs)
            if (state != BufferState.Ready) closePlaying(item, atMs)
        }
    }

    /**
     * The player entered or left the playing state. Returns true when this call was the first time
     * the current item reported playing; that is a player state, never proof of audio output.
     */
    @Synchronized
    fun onPlaying(isPlaying: Boolean, atMs: Long): Boolean {
        if (!CodaLogger.enabled()) return false
        observedAtMs = atMs
        val item = current ?: return false
        if (!isPlaying) {
            closePlaying(item, atMs)
            return false
        }
        // Audio cannot start while the player is still buffering, so an interval still open here
        // ended at this moment.
        closeBuffering(item, atMs)
        val first = item.playingAtMs == null
        if (first) {
            item.playingAtMs = atMs
            CodaLogger.event(LogModule.PERFORMANCE, "player.playing", trace = item.trace,
                elapsedMs = (atMs - item.latencyOrigin).coerceAtLeast(0L))
        }
        if (playingSinceMs == null) playingSinceMs = atMs
        return first
    }

    /**
     * Audio really reached the output, as far as the player can prove. Returns true when this was
     * the first measured output of the current item; only this may be reported as first audio.
     */
    @Synchronized
    fun onAudioOutput(atMs: Long, estimatedStartMs: Long = atMs): Boolean {
        if (!CodaLogger.enabled()) return false
        observedAtMs = atMs
        val item = current ?: return false
        val first = item.outputAtMs == null
        if (first) {
            item.outputAtMs = estimatedStartMs.takeIf { it in item.latencyOrigin..atMs } ?: atMs
            CodaLogger.event(
                LogModule.PERFORMANCE, "player.first_audio", value = item.initialBytes,
                trace = item.trace, elapsedMs = item.firstOutputMs,
            )
        }
        if (!first) CodaLogger.event(LogModule.PERFORMANCE, "player.audio_resumed", trace = item.trace)
        item.audioFlowed = true
        if (playingSinceMs == null) playingSinceMs = atMs
        return first
    }

    @Synchronized
    fun onLoadStarted(atMs: Long) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        loadsStarted++
    }

    @Synchronized
    fun onLoadCompleted(bytes: Long, loadDurationMs: Long, atMs: Long) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        loadsCompleted++
        if (loadDurationMs > 0L) this.loadDurationMs += loadDurationMs
        val item = current
        if (item != null && bytes > 0L && !item.producedAudio) item.initialBytes += bytes
    }

    @Synchronized
    fun onLoadCanceled(bytes: Long, loadDurationMs: Long, atMs: Long) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        loadsCanceled++
        if (loadDurationMs > 0L) this.loadDurationMs += loadDurationMs
    }

    /** Bytes one read really produced, by where they came from; [durationMs] is time spent reading them. */
    fun onReadBytes(path: PlaybackReadPath, bytes: Long, durationMs: Long = 0L) {
        val reads = counters
        if (!CodaLogger.enabled()) return
        when (path) {
            PlaybackReadPath.Network -> {
                if (bytes > 0L) reads.networkBytes.addAndGet(bytes)
                if (durationMs > 0L) reads.networkDurationMs.addAndGet(durationMs)
            }
            PlaybackReadPath.Cache -> if (bytes > 0L) reads.cacheBytes.addAndGet(bytes)
            PlaybackReadPath.Local -> if (bytes > 0L) reads.localBytes.addAndGet(bytes)
        }
    }

    /** Bandwidth the player's meter estimated, in bytes per second. */
    @Synchronized
    fun onBandwidthEstimate(bytesPerSecond: Long, atMs: Long) {
        if (!CodaLogger.enabled()) return
        observedAtMs = atMs
        if (bytesPerSecond > 0L) bandwidthEstimate = bytesPerSecond
    }

    @Synchronized
    fun currentItem(): Item? = current

    /** Closes whatever interval is still open at [nowMs] without changing the recorded state. */
    @Synchronized
    fun snapshot(nowMs: Long = observedAtMs): Snapshot {
        val item = current
        val liveBuffering = bufferingSinceMs
        val livePlaying = playingSinceMs
        var rebufferCount = totals.rebufferCount
        var rebufferMs = totals.rebufferMs
        var playedMs = totals.playedMs
        var initialBufferingMs = totals.initialBufferingMs
        var initialBytes = totals.initialBytes
        var unmeasuredFirstAudio = totals.unmeasuredFirstAudio
        val items = samples + listOfNotNull(item?.sample())
        if (item != null) {
            val buffering = liveBuffering?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
            if (item.producedAudio) rebufferMs += buffering else initialBufferingMs += buffering
            rebufferCount += item.rebufferCount
            rebufferMs += item.rebufferMs
            playedMs += item.playedMs + (livePlaying?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L)
            initialBufferingMs += item.initialBufferingMs
            initialBytes += item.initialBytes
            if (item.unmeasuredFirstAudio) unmeasuredFirstAudio++
        }
        val stalled = rebufferMs + playedMs
        val network = counters.networkBytes.get()
        val networkDuration = counters.networkDurationMs.get()
        val measured = items.mapNotNull { it.firstOutputMs }.sorted()
        return Snapshot(
            items = totals.items + if (item != null) 1 else 0,
            itemId = item?.id,
            firstAudioMs = item?.firstOutputMs,
            trackSwitchMs = item?.firstOutputMs?.takeIf { item.trackChange },
            playRequestedMs = item?.requestedMs,
            sourceResolvedMs = item?.resolvedMs,
            readyMs = item?.readyMs,
            playingMs = item?.playingMs,
            initialBufferingMs = initialBufferingMs,
            initialBytes = initialBytes,
            rebufferCount = rebufferCount,
            rebufferMs = rebufferMs,
            playedMs = playedMs,
            rebufferRate = if (stalled > 0L) rebufferMs.toDouble() / stalled.toDouble() else null,
            unmeasuredFirstAudio = unmeasuredFirstAudio,
            networkBytes = network,
            cacheBytes = counters.cacheBytes.get(),
            localBytes = counters.localBytes.get(),
            loadDurationMs = loadDurationMs,
            throughputBytesPerSecond = if (networkDuration > 0L) network * 1_000L / networkDuration else null,
            bandwidthEstimateBytesPerSecond = bandwidthEstimate,
            loadsStarted = loadsStarted,
            loadsCompleted = loadsCompleted,
            loadsCanceled = loadsCanceled,
            samples = items,
            firstAudioP50Ms = percentile(measured, 0.50),
            firstAudioP95Ms = percentile(measured, 0.95),
        )
    }

    /** One readable block for the diagnostics report; empty until something was played. */
    @Synchronized
    fun section(): String {
        val snapshot = snapshot()
        if (snapshot.items == 0 && snapshot.loadsStarted == 0) return ""
        return buildString {
            append("播放性能（实测）\n")
            append("items=").append(snapshot.items)
            append(" item=").append(snapshot.itemId?.ifBlank { "-" } ?: "-")
            append(" requestMs=").append(snapshot.playRequestedMs?.toString() ?: "-")
            append(" resolvedMs=").append(snapshot.sourceResolvedMs?.toString() ?: "-")
            append(" readyMs=").append(snapshot.readyMs?.toString() ?: "-")
            append(" playingMs=").append(snapshot.playingMs?.toString() ?: "-")
            append(" firstAudioMs=").append(snapshot.firstAudioMs?.toString() ?: "-")
            append(" trackSwitchMs=").append(snapshot.trackSwitchMs?.toString() ?: "-")
            append(" initialBufferingMs=").append(snapshot.initialBufferingMs)
            append(" initialBytes=").append(snapshot.initialBytes)
            append(" firstAudioUnmeasured=").append(snapshot.unmeasuredFirstAudio)
            append('\n')
            append("firstAudio p50=").append(snapshot.firstAudioP50Ms?.toString() ?: "-")
            append(" p95=").append(snapshot.firstAudioP95Ms?.toString() ?: "-")
            append(" samples=").append(snapshot.samples.count { it.firstOutputMs != null })
            append('\n')
            append("rebuffer count=").append(snapshot.rebufferCount)
            append(" ms=").append(snapshot.rebufferMs)
            append(" playedMs=").append(snapshot.playedMs)
            append(" rate=").append(snapshot.rebufferRate?.let { "%.2f%%".format(it * 100) } ?: "-")
            append('\n')
            append("network bytes=").append(snapshot.networkBytes)
            append(" cache bytes=").append(snapshot.cacheBytes)
            append(" local bytes=").append(snapshot.localBytes)
            append(" loadMs=").append(snapshot.loadDurationMs)
            append(" throughputBps=").append(snapshot.throughputBytesPerSecond?.toString() ?: "-")
            append(" bandwidthEstimateBps=").append(snapshot.bandwidthEstimateBytesPerSecond?.toString() ?: "-")
            append(" loads=").append(snapshot.loadsStarted)
            append('/').append(snapshot.loadsCompleted)
            append('/').append(snapshot.loadsCanceled)
            append('\n')
        }
    }

    @Synchronized
    fun reset() {
        totals.items = 0
        totals.rebufferCount = 0
        totals.rebufferMs = 0L
        totals.playedMs = 0L
        totals.initialBufferingMs = 0L
        totals.initialBytes = 0L
        totals.unmeasuredFirstAudio = 0
        samples.clear()
        pendingResolutions.clear()
        current = null
        bufferingSinceMs = null
        openIntervalCountedAsRebuffer = false
        playingSinceMs = null
        observedAtMs = 0L
        loadDurationMs = 0L
        loadsStarted = 0
        loadsCompleted = 0
        loadsCanceled = 0
        bandwidthEstimate = null
        counters = ReadCounters()
    }

    private fun percentile(sorted: List<Long>, share: Double): Long? {
        if (sorted.isEmpty()) return null
        val rank = Math.ceil(share * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun closeBuffering(item: Item, atMs: Long) {
        val since = bufferingSinceMs ?: return
        bufferingSinceMs = null
        openIntervalCountedAsRebuffer = false
        val elapsed = (atMs - since).coerceAtLeast(0L)
        if (item.producedAudio) {
            item.rebufferMs += elapsed
            CodaLogger.event(LogModule.PERFORMANCE, "player.rebuffer", trace = item.trace, elapsedMs = elapsed)
        } else {
            item.initialBufferingMs += elapsed
            val stage = if (item.playRequestedAtMs == null && !item.trackChange) "player.prebuffer" else "player.initial_buffer"
            CodaLogger.event(LogModule.PERFORMANCE, stage, trace = item.trace, elapsedMs = elapsed)
        }
    }

    private fun closePlaying(item: Item, atMs: Long) {
        val since = playingSinceMs ?: return
        playingSinceMs = null
        item.playedMs += (atMs - since).coerceAtLeast(0L)
    }

    private fun accumulate(item: Item) {
        totals.items++
        totals.rebufferCount += item.rebufferCount
        totals.rebufferMs += item.rebufferMs
        totals.playedMs += item.playedMs
        totals.initialBufferingMs += item.initialBufferingMs
        totals.initialBytes += item.initialBytes
        if (item.unmeasuredFirstAudio) totals.unmeasuredFirstAudio++
        samples.addLast(item.sample())
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
    }
}
