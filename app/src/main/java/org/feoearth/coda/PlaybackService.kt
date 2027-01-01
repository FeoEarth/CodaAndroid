// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private const val PLUGIN_SCHEME = "coda-platform"
private const val PLAYBACK_SOURCE_ID = "coda.playback-source"
private const val ATTEMPT_KEY = "coda-attempt"
internal const val RESOURCE_KEY = "coda-resource"
internal const val QUEUE_SLOT_KEY = "coda.queue-slot"
internal val platformSchemes = setOf(PLUGIN_SCHEME)
private const val TRACK_KEY = "coda.track"
internal const val PLAYBACK_INTENT = "coda.source.intent"
internal const val OFFLINE_SCOPE_KEY = "coda.source.download-account"
internal const val PREVIEW_KEY = "coda.preview"
internal const val SLEEP_TIMER = "coda.sleep.timer"
internal const val MIX_AUDIO = "coda.audio.mix"
internal const val SWITCH_AUDIO_QUALITY = "coda.audio.quality"
internal const val SWITCH_PLAYBACK_SOURCE = "coda.audio.source"
internal const val PROBE_PLAYBACK_SOURCES = "coda.audio.source.options"
private const val PLAYBACK_RUNTIME_BOOTSTRAP_TIMEOUT_MS = 30_000L

internal fun playbackRuntimeRequiredForCommand(action: String, queueAction: String? = null): Boolean =
    when (action) {
        SWITCH_AUDIO_QUALITY, SWITCH_PLAYBACK_SOURCE, PROBE_PLAYBACK_SOURCES, PLAYBACK_HANDOFF -> true
        EDIT_PLAYBACK_QUEUE -> queueAction == "retry"
        else -> false
    }

/** Bounds the per-resource record of playback-confirmed quality claims. */
private const val MAX_CONFIRMED_CLAIMS = 256

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal fun Track.mediaItem(): MediaItem = mediaItem(PlaybackAttempt.Official)

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal fun Track.mediaItemFrom(source: Long, intent: PlaybackIntent = PlaybackIntent.Normal, offlineScope: String? = null, radio: RadioState? = null): MediaItem =
    // Only this same-UID controller request carries the full record across the session boundary.
    MediaItem.Builder().setMediaId(systemId()).setMediaMetadata(systemMetadata().setExtras(Bundle().apply {
        putString(TRACK_KEY, toJson().toString())
        radio?.let { putString(RADIO_STATE_KEY, it.encode()) }
        putLong(PLAYBACK_SOURCE_ID, source)
        putString(PLAYBACK_INTENT, intent.name)
        putString(OFFLINE_SCOPE_KEY, offlineScope)
        putString(QUEUE_SLOT_KEY, QueueSlot.newId())
    }).build()).build()

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
private fun Track.mediaItem(
    attempt: PlaybackAttempt, playbackSource: Long = 0,
    intent: PlaybackIntent = PlaybackIntent.Normal, slotId: String = QueueSlot.newId(),
    offlineScope: String? = null, radio: RadioState? = null, measuredDuration: Long? = null,
): MediaItem {
    val resourceId = UUID.randomUUID().toString()
    val effectiveAttempt = if (attempt == PlaybackAttempt.Official && intent != PlaybackIntent.Download &&
        !privateCloud && localUri == null && playbackProvider?.previewOnly() == true) PlaybackAttempt.Preview else attempt
    val originalUri = when {
        localUri != null -> Uri.parse(localUri)
        else -> Uri.Builder().scheme(PLUGIN_SCHEME).authority("song").appendPath(resourceId).build()
    }
    val source = if (localUri != null) originalUri else originalUri.buildUpon()
        .appendQueryParameter(RESOURCE_KEY, resourceId)
        .apply { if (effectiveAttempt != PlaybackAttempt.Official) appendQueryParameter(ATTEMPT_KEY, effectiveAttempt.name) }
        .build()
    // LocalConfiguration (including its tag and cache key) isn't serialized to controllers.
    val metadata = systemMetadata().apply {
        if (duration <= 0 && measuredDuration != null && effectiveAttempt != PlaybackAttempt.Preview) {
            setDurationMs(measuredDuration)
        }
    }.setExtras(Bundle().apply {
        putBoolean(PREVIEW_KEY, effectiveAttempt == PlaybackAttempt.Preview)
        putString(QUEUE_SLOT_KEY, slotId)
        putString(RESOURCE_KEY, resourceId)
    }).build()
    return MediaItem.Builder().setMediaId(systemId()).setUri(source).setMediaMetadata(metadata)
        .setTag(QueueSlot(slotId, this, playbackSource, intent, offlineScope, radio, measuredDuration))
        .apply {
            localInfo?.takeIf { localUri != null && (it.startMs > 0 || it.endMs != null) }?.let { part ->
                setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(part.startMs)
                    .setEndPositionMs(part.endMs ?: C.TIME_END_OF_SOURCE).build())
            }
        }
        .setCustomCacheKey(toJson().put(RESOURCE_KEY, resourceId).put(QUEUE_SLOT_KEY, slotId)
            .put(PLAYBACK_INTENT, intent.name).put(OFFLINE_SCOPE_KEY, offlineScope).toString()).build()
}

internal fun Uri.playbackAttempt(): PlaybackAttempt {
    val name = getQueryParameter(ATTEMPT_KEY)
    return PlaybackAttempt.entries.firstOrNull { it.name == name } ?: PlaybackAttempt.Official
}

// The public timeline carries only the occurrence id. Resolve it against the same
// in-process snapshot as the phone, without serializing account or radio data.
internal fun MediaItem.localSlot(): QueueSlot? {
    (localConfiguration?.tag as? QueueSlot)?.let { return it }
    val slot = queueSlotId() ?: return null
    if (mediaId != "$CAR_QUEUE/$slot") return null
    return PlayerQueue.state.value.slot(slot)
}

internal fun MediaItem.track(): Track? = localSlot()?.track
    ?: mediaMetadata.extras?.getString(TRACK_KEY)?.let { runCatching { Track.fromJson(JSONObject(it)) }.getOrNull() }

internal fun MediaItem.playbackIntent(): PlaybackIntent =
    localSlot()?.intent ?: playbackIntent(mediaMetadata.extras?.getString(PLAYBACK_INTENT))

internal fun playbackIntent(value: String?): PlaybackIntent =
    PlaybackIntent.entries.firstOrNull { it.name == value } ?: PlaybackIntent.Normal

internal fun MediaItem.playbackResourceId(): String? = mediaMetadata.extras?.getString(RESOURCE_KEY)

internal fun MediaItem.queueSlotId(): String? = mediaMetadata.extras?.getString(QUEUE_SLOT_KEY)

internal fun MediaItem.toQueueSlot() = localSlot() ?: QueueSlot(
    requireNotNull(queueSlotId()), requireNotNull(track()), mediaMetadata.extras?.getLong(PLAYBACK_SOURCE_ID) ?: 0,
    playbackIntent(),
    mediaMetadata.extras?.getString(OFFLINE_SCOPE_KEY), radioState(),
)

internal fun QueueSlot.toMediaItem(): MediaItem = track.mediaItem(PlaybackAttempt.Official, source, intent, id, offlineScope, radio, measuredDuration)

internal fun applyPlaybackReplacement(
    replace: () -> Unit,
    seek: () -> Unit,
    setPlayWhenReady: () -> Unit,
    prepare: () -> Unit,
) {
    replace()
    seek()
    setPlayWhenReady()
    prepare()
}

internal class PendingSpatialAdaptation {
    private var generation: Long? = null

    @Synchronized
    fun defer(routeGeneration: Long) {
        generation = maxOf(generation ?: routeGeneration, routeGeneration)
    }

    @Synchronized
    fun takeIfReady(currentGeneration: Long, playerReady: Boolean, switching: Boolean): Boolean {
        if (!playerReady || switching) return false
        val requested = generation ?: return false
        if (currentGeneration < requested) return false
        generation = null
        return true
    }

    @Synchronized
    fun clearThrough(currentGeneration: Long) {
        if ((generation ?: return) <= currentGeneration) generation = null
    }
}

internal fun MediaItem.withPlaybackResource(attempt: PlaybackAttempt): MediaItem =
    toQueueSlot().let { it.track.mediaItem(attempt, it.source, it.intent, it.id, it.offlineScope, it.radio, it.measuredDuration) }

internal class Library(context: Context) {
    private val appContext = context.applicationContext
    val preferences = appContext.getSharedPreferences("coda", Context.MODE_PRIVATE)
    val listPreferences = appContext.getSharedPreferences(LIST_PREFS, Context.MODE_PRIVATE)

    private fun isSplitList(key: String) = key == FAVORITES || key == HISTORY

    fun tracks(key: String): List<Track> {
        val raw = if (isSplitList(key)) {
            listPreferences.getString(key, null) ?: preferences.getString(key, "[]") ?: "[]"
        } else {
            preferences.getString(key, "[]") ?: "[]"
        }
        cachedLists[key]?.takeIf { it.first == raw }?.let { return it.second }
        val json = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val parsed = ArrayList<Track>(json.length())
        for (index in 0 until json.length()) {
            runCatching { Track.fromJson(json.getJSONObject(index)) }.getOrNull()?.let(parsed::add)
        }
        val snapshot = if (key == HISTORY) {
            parsed.asSequence().distinctBy(Track::id).take(PLAYBACK_HISTORY_LIMIT).toList()
        } else parsed
        cachedLists[key] = raw to snapshot
        return snapshot
    }

    fun update(key: String, tracks: List<Track>) {
        if (key == HISTORY) synchronized(historyLock) {
            updateNow(key, tracks)
            historyRevision.incrementAndGet()
        } else updateNow(key, tracks)
    }

    /** Serialize read-modify-write across UI, media rating, notification and widget commands. */
    suspend fun setFavorite(track: Track, desired: Boolean? = null) = withContext(favoriteWriter) {
        val current = tracks(FAVORITES)
        val present = current.any { it.id == track.id }
        if (present != desired) {
            val next = if (present) current.filterNot { it.id == track.id } else listOf(track) + current
            val raw = next.encoded()
            // A failed commit can change the in-memory preferences too. Restore the old value
            // before reporting failure to MediaSession, the widget or the local favorite row.
            if (!listPreferences.edit().putString(FAVORITES, raw).commit()) {
                listPreferences.edit().putString(FAVORITES, current.encoded()).apply()
                CodaLogger.event(LogModule.LIBRARY, "favorites.local.failed", LogLevel.ERROR)
                throw IOException("本地收藏保存失败")
            }
            if (preferences.contains(FAVORITES)) preferences.edit().remove(FAVORITES).apply()
            cachedLists[FAVORITES] = raw to next
            CodaLogger.event(LogModule.LIBRARY, if (present) "favorites.local.remove" else "favorites.local.add")
        }
    }

    fun historyRevision(): Long = historyRevision.get()

    fun prependHistory(playedTracks: List<Track>, expectedRevision: Long) {
        synchronized(historyLock) {
            if (historyRevision.get() != expectedRevision) return
            val current = tracks(HISTORY)
            val updated = mergedPlaybackHistory(current, playedTracks)
            if (updated != current) updateNow(HISTORY, updated)
        }
    }

    private fun updateNow(key: String, tracks: List<Track>) {
        val snapshot = tracks.toList()
        val raw = snapshot.encoded()
        cachedLists[key] = raw to snapshot
        if (isSplitList(key)) {
            listPreferences.edit().putString(key, raw).apply()
            if (preferences.contains(key)) preferences.edit().remove(key).apply()
        } else {
            preferences.edit().putString(key, raw).apply()
        }
    }

    companion object {
        const val LIST_PREFS = "coda-library-lists"
        const val FAVORITES = "favorites"
        const val LOCAL = "local"
        const val HISTORY = "history"
        private val cachedLists = java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<Track>>>(4)
        private val favoriteWriter = Dispatchers.IO.limitedParallelism(1)
        private val historyLock = Any()
        private val historyRevision = AtomicLong()
    }
}

private const val PLAYBACK_HISTORY_LIMIT = 500

internal fun mergedPlaybackHistory(history: List<Track>, played: List<Track>): List<Track> {
    if (played.isEmpty() && history.size <= PLAYBACK_HISTORY_LIMIT) return history
    val newest = played.singleOrNull()
    if (newest != null) {
        if (history.size <= PLAYBACK_HISTORY_LIMIT && history.firstOrNull() == newest) return history
        // Persisted history is unique. Moving one song to the front needs no set of all 500 IDs.
        return buildList(minOf(history.size + 1, PLAYBACK_HISTORY_LIMIT)) {
            add(newest)
            for (track in history) {
                if (track.id != newest.id) add(track)
                if (size == PLAYBACK_HISTORY_LIMIT) break
            }
        }
    }
    return (played.asSequence() + history.asSequence()).distinctBy(Track::id).take(PLAYBACK_HISTORY_LIMIT).toList()
}

private fun List<Track>.encoded(): String {
    val array = JSONArray()
    for (track in this) array.put(track.toJson())
    return array.toString()
}

@UnstableApi
class PlaybackService : MediaLibraryService() {
    private val spectrum = if (RuntimeSafety.mode.simpleGraphics) null else PlaybackSpectrum()
    private lateinit var player: ExoPlayer
    private lateinit var queue: PlaybackQueueController
    private val listening by lazy { ListeningRecorder(CodaApplication.instance.listening) }

    private fun sampleListening() {
        val item = player.currentMediaItem
        val id = item?.playbackResourceId()
        val stream = if (runtimeReady && id != null) resources.lookup(id) else null
        val complete = item?.localSlot()?.track?.localUri != null || (stream != null &&
            !stream.audio.preview && !sourceSwitch.preparing && blockedShortMedia.get(id) != true &&
            (stream.origin.track.duration <= 0 || PlaybackDuration.matches(stream.origin.track.duration, player.duration)))
        listening.sample(player, complete && item?.mediaMetadata?.extras?.getBoolean(PREVIEW_KEY) != true)
    }

    private var scriptHistory: ScriptPlayReporter? = null
    private lateinit var library: Library
    private lateinit var audioCache: StreamingAudioCache
    private lateinit var qishuiAudio: QishuiAudioCache
    private val deferredRuntimeSource = DeferredRuntimeDataSourceFactory()
    private var runtimeBootstrapJob: Job? = null
    private val runtimeBootstrapDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var queueRestoreJob: Job? = null
    private val queueRestoreDispatcher = Dispatchers.IO.limitedParallelism(1)
    @Volatile private var runtimeFailure: Throwable? = null
    @Volatile private var runtimeReady = false
    private lateinit var lx: LxSource
    private lateinit var routes: PlaybackRouteMonitor
    private var desktopLyrics: DesktopLyricController? = null
    private var bluetoothLyrics: BluetoothLyricController? = null
    private lateinit var routing: PlaybackRouting
    private lateinit var resolutionScheduler: PlaybackResolutionScheduler
    private lateinit var sourceOptions: PlaybackSourceOptions
    private val picker by lazy { PlaybackPickerCatalog(library.preferences, routing, lx, resources, sourceOptions) }
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, error -> LxLog.failure("playback", null, error) })
    private val prefetchWorkDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val claimConfirmationDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val leaseReleaseDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val historyWorkDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val leaseReleaseScope = CoroutineScope(SupervisorJob() + leaseReleaseDispatcher)
    private val prefetchWorkLock = Any()
    private var pendingPrefetchWork: UpcomingPrefetchWork? = null
    private var prefetchWorkerRunning = false
    private val pendingClaimConfirmations = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val historyWorkLock = Any()
    private val pendingHistoryTracks = ArrayList<Pair<Track, Long>>()
    private var historyWorkerRunning = false
    private lateinit var resources: PlaybackResourceResolver
    private val streamRecovery = android.util.LruCache<String, StreamRecovery>(64)
    private val latestPlaybackRequests = android.util.LruCache<String, String>(64)
    // An approval for a new source can be pending while the original decoder is still
    // proving its own claim. They must not replace each other's request identity.
    private var switchApproval: PlaybackRequestContext? = null
    private val sourceSwitch = PlaybackSourceSwitch(playbackScope, {
        autoMix?.reset()
        queue.refreshTransport()
        syncPlaybackResourceLeases()
        if (::queuePrefetcher.isInitialized) scheduleUpcomingPrebuffer()
        publishQuality()
    })
    private val pendingSpatialAdaptation = PendingSpatialAdaptation()
    private var spatialAdaptationJob: Job? = null
    private val sourceProbes = PlaybackSourceProbeRegistry()
    private lateinit var queuePrefetcher: QueuePrefetcher
    private var authorizedOfficial: Pair<String, ResolvedPlayback>? = null
    private val blockedShortMedia = android.util.LruCache<String, Boolean>(32)
    @Volatile private var playbackServiceDestroyed = false
    private var session: MediaLibrarySession? = null
    private var publisher: SystemMediaPublisher? = null
    private lateinit var callback: SessionCallback
    private lateinit var connectController: CodaConnectController
    private var tvConnectBackend: TvConnectPlaybackBackend? = null
    private val handler = Handler(Looper.getMainLooper())

    private fun isConnectRemote(): Boolean = ::connectController.isInitialized && connectController.isRemoteActive
    private fun activeSessionPlayer(): Player = if (isConnectRemote()) connectController.remotePlayer else queue.sessionPlayer
    private fun activeDeckPlayer(): Player = if (isConnectRemote()) connectController.remotePlayer else player

    private val playbackProgressTicker = object : Runnable {
        override fun run() {
            if (playbackServiceDestroyed || !::player.isInitialized) return
            if (!isConnectRemote()) {
                if (::queuePrefetcher.isInitialized) refreshUpcomingLookups()
                sampleListening()
                if (runtimeReady) {
                    callback.updateRadio()
                    PlayerQueue.listening.update(playbackScope, player, queue)
                }
            }
            if (!playbackServiceDestroyed) handler.postDelayed(this, 3_000L)
        }
    }
    private var recoveryGeneration = 0L
    private var delayedRecovery: Runnable? = null
    private var recoveringResource: String? = null
    private var recoveryRequested = false

    private data class UpcomingPrefetchSnapshot(
        val currentTrackId: String,
        val upcoming: List<Track>,
        val aggregateIntents: List<Boolean>,
        val resources: List<String?>?,
        val currentRemainingMs: Long?,
        val sourceSwitchActive: Boolean,
    )

    private sealed interface UpcomingPrefetchWork {
        data class Update(val snapshot: UpcomingPrefetchSnapshot?) : UpcomingPrefetchWork
        data class Refresh(val snapshot: UpcomingPrefetchSnapshot) : UpcomingPrefetchWork
        data object Cancel : UpcomingPrefetchWork
    }

    private fun invalidateRecovery() {
        recoveryGeneration++
        delayedRecovery?.let(handler::removeCallbacks)
        delayedRecovery = null
        if (recoveringResource != null) {
            recoveringResource = null
            queue.refreshTransport()
        }
    }

    private val sleepTimer = PlaybackSleepTimer(handler, { player },
        pause = { activeSessionPlayer().pause() }, resetMix = { autoMix?.reset() })

    private lateinit var standbySource: DataSource.Factory
    private lateinit var activeBus: MixBus
    private var autoMix: AutoMixEngine? = null
    private val loudness by lazy { PlaybackLoudness(playbackScope) }
    private val mixPreferences = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith("automix.") == true && runtimeReady && !playbackServiceDestroyed) updateAutoMix()
    }

    private fun updateAutoMix() {
        val prefs = library.preferences
        val extensions = RuntimeSafety.mode.extensions
        loudness.attach(player, activeBus, extensions && prefs.getBoolean(MIX_NORMALIZE, false))
        if (extensions && autoMix?.matches(prefs) == true) return
        autoMix?.close()
        autoMix = null
        if (extensions && prefs.getBoolean(MIX_ENABLED, false)) {
            autoMix = AutoMixEngine(playbackScope, prefs, MixDeck(player, activeBus),
                MixDecoder(this, audioCache, resources, prefs.getBoolean(MIX_ONLINE, true)),
                ::buildDeck, ::promoteDeck, {
                    sleepTimer.stopsAtEnd || sourceSwitch.active || recoveringResource != null ||
                        isConnectRemote() || player.currentMediaItem?.radioState() != null
                })
        }
    }

    private fun buildDeck(bus: MixBus): ExoPlayer {
        val source = if (bus.primary) MixDeckSource(bus, deferredRuntimeSource)
            else MixDeckSource(bus, deferredRuntimeSource, standbySource)
        val mediaSource = DefaultMediaSourceFactory(source).setLoadErrorHandlingPolicy(
            object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                    if (loadErrorInfo.loadEventInfo.dataSpec.uri.scheme in platformSchemes) C.TIME_UNSET
                    else super.getRetryDelayMsFor(loadErrorInfo)
            },
        )
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                .setAudioOutputProvider(
                    object : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
                        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput =
                            super.getAudioOutput(config).also { output ->
                                (output as? AudioTrackAudioOutput)?.audioTrack?.let { routes.observe(it, bus) }
                            }
                    },
                )
                .build().let { sink ->
                    if (RuntimeSafety.mode.extensions) SpectrumAudioSink(sink, spectrum, bus) else sink
                }
        }.setEnableDecoderFallback(true)
        return ExoPlayer.Builder(this, renderers)
            .setLooper(Looper.getMainLooper())
            .setMediaSourceFactory(mediaSource)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
    }

    private fun promoteDeck(deck: MixDeck) {
        val outgoing = player
        PlayerQueue.listening.record(outgoing.currentMediaItem, outgoing.currentPosition)
        sampleListening()
        listening.finish()
        outgoing.removeListener(serviceEvents)
        outgoing.removeAnalyticsListener(serviceAnalytics)
        scriptHistory?.close()
        outgoing.setHandleAudioBecomingNoisy(false)
        activeBus.primary = false
        activeBus = deck.bus
        activeBus.primary = true
        player = deck.player
        loudness.attach(player, activeBus, RuntimeSafety.mode.extensions && library.preferences.getBoolean(MIX_NORMALIZE, false))
        player.setHandleAudioBecomingNoisy(true)
        setAudioMix(library.preferences.getBoolean(MIX_AUDIO, false))
        outgoing.setAudioAttributes(outgoing.audioAttributes, false)
        queue.promote(player)
        PlaybackDeck.attach(player, queue.pendingIntent)
        routes.promote(activeBus)
        CarDiagnostics.record("deck.promote")
        session?.setPlayer(queue.sessionPlayer)
        callback.attachDeck(player)
        publisher?.attachDeck()
        handler.removeCallbacks(playbackProgressTicker)
        if (player.isPlaying) handler.post(playbackProgressTicker)
        player.addListener(serviceEvents)
        player.addAnalyticsListener(serviceAnalytics)
        if (RuntimeSafety.mode.extensions) {
            scriptHistory = ScriptPlayReporter(player, ::reportableAudio)
        }
        serviceEvents.onMediaItemTransition(player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        val events = Player.Events(androidx.media3.common.FlagSet.Builder()
            .add(Player.EVENT_MEDIA_ITEM_TRANSITION).add(Player.EVENT_IS_PLAYING_CHANGED).build())
        serviceEvents.onEvents(player, events)
        scriptHistory?.onEvents(player, events)
    }

    private lateinit var serviceEvents: Player.Listener
    private lateinit var serviceAnalytics: PlaybackDiagnostics

    override fun onCreate() {
        super.onCreate()
        if (RuntimeSafety.pendingRecovery) {
            stopSelf()
            return
        }
        val started = CarDiagnostics.start()
        CarDiagnostics.record("service.create")
        try {
            initializePlayback()
            CarDiagnostics.record("service.ready", started = started)
        } catch (error: Throwable) {
            CarDiagnostics.record("service.create", SessionError.ERROR_UNKNOWN, error, started = started)
            throw error
        }
    }

    private fun initializePlayback() {
        library = Library(this)
        routes = PlaybackRouteMonitor(this, handler)
        val bus = MixBus()
        player = buildDeck(bus)
        activeBus = bus
        // Set focus policy before any controller can issue a play command, even on cold start.
        setAudioMix(library.preferences.getBoolean(MIX_AUDIO, false))
        player.setHandleAudioBecomingNoisy(true)
        val pending = PendingIntent.getActivity(
            this, 0, playerIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        queue = PlaybackQueueController(player, PlaybackQueueStore.obtain(applicationContext),
            resolveTracks = localMusic::resolve,
            onProgress = { MusicWidgets.progress(applicationContext) },
        )
        queue.pendingIntent = { id ->
            sourceSwitch.intent(id) ?: recoveryRequested.takeIf { id != null && id == recoveringResource }
        }
        queue.changeIntent = { id, requested ->
            when {
                sourceSwitch.request(id, requested) -> true
                id != null && id == recoveringResource -> {
                    recoveryRequested = requested
                    true
                }
                else -> false
            }
        }
        PlaybackDeck.attach(player, queue.pendingIntent)
        setMediaNotificationProvider(DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.ic_coda_music) })
        val sessionId = library.preferences.getString("media-session-id", null) ?: UUID.randomUUID().toString().also {
            library.preferences.edit().putString("media-session-id", it).apply()
        }
        callback = SessionCallback()
        session = MediaLibrarySession.Builder(this, queue.sessionPlayer, callback)
            .setLibraryErrorReplicationMode(MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_NON_FATAL)
            .setId(sessionId)
            .setSessionActivity(pending)
            .setBitmapLoader(CacheBitmapLoader(SystemArtwork(this, playbackScope) {
                queue.carConnected || activeSessionPlayer().playbackState != Player.STATE_IDLE
            }))
            .setShowPlayButtonIfPlaybackIsSuppressed(true)
            .build().also(callback::start)
        publisher = SystemMediaPublisher(this, requireNotNull(session), library, queue, playbackScope)
        connectController = CodaConnectController(playbackScope, createConnectLocalHost())
        connectController.remotePlayer.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (isConnectRemote()) {
                    bluetoothLyrics?.onEvents(events)
                    desktopLyrics?.onEvents(events)
                }
            }
        })
        if (RuntimeSafety.mode.extensions) {
            val source = ServiceLyricSource(applicationContext, library.preferences, playbackScope)
            bluetoothLyrics = BluetoothLyricController(applicationContext, library.preferences, playbackScope,
                ::activeDeckPlayer, queue::displayBluetoothLyric, source)
            desktopLyrics = DesktopLyricController(applicationContext, library.preferences, playbackScope, ::activeDeckPlayer, source)
        }
        playbackScope.launch {
            localMusic.revision.collect { revision ->
                if (revision == 0L) return@collect
                callback.localChanged()
                val slots = queue.capture().arrangement.slots.filter { it.track.localUri != null }
                if (slots.isEmpty()) return@collect
                val tracks = withContext(Dispatchers.IO) { localMusic.resolve(slots.map { it.track }) }
                queue.refreshLocal(slots, tracks)
            }
        }
        PlaybackSpectrumSource.selectTrack(player.currentMediaItem?.track()?.id)
        serviceEvents = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                invalidateRecovery()
                PlaybackSpectrumSource.selectTrack(mediaItem?.track()?.id)
                if (mediaItem != null && reason in setOf(Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                    restoreTrackPreference(mediaItem)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val id = player.currentMediaItem?.playbackResourceId()
                if (CodaLogger.enabled(LogLevel.ERROR)) serviceAnalytics.failure(id, error)
                if (id != null) generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<SourceHttpBlocked>().firstOrNull()?.let { PlaybackFailures.set(id, playbackFailureMessage(it)) }
                if (sourceSwitch.prepared(id, complete = false) || sourceSwitch.owns(id)) return
                if (runtimeReady && error is ExoPlaybackException &&
                    (error.type == ExoPlaybackException.TYPE_SOURCE || isAudioFormatError(error))) {
                    recoverPlayback(error)
                }
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                listening.discontinuity(oldPosition, newPosition, reason)
                PlayerQueue.listening.record(oldPosition.mediaItem, oldPosition.positionMs, newPosition.mediaItem)
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    sourceSwitch.seek(newPosition.mediaItem?.playbackResourceId(), newPosition.positionMs)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                playerEvent("player.state", playbackState)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                    (application as? CodaApplication)?.vehicle?.playback?.focusLost()
                }
                if (!playWhenReady || reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) invalidateRecovery()
                if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    sourceSwitch.requestPlayback(false)
                }
                playerEvent(if (playWhenReady) "player.play" else "player.pause", reason)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(playbackProgressTicker)
                if (isPlaying) handler.post(playbackProgressTicker)
                if (!isPlaying) playerEvent("player.stopped")
            }

            override fun onEvents(player: Player, events: Player.Events) {
                PlayerQueue.listening.update(playbackScope, player, queue, events)
                if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_AUDIO_SESSION_ID,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED)) routes.refresh()
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_TRACKS_CHANGED, Player.EVENT_PLAYER_ERROR)) PlaybackSpectrumSource.invalidate()
                val itemId = player.currentMediaItem?.playbackResourceId()
                sourceProbes.cancelOtherItems(itemId)
                if (switchApproval?.resourceId != itemId) switchApproval = null
                sourceSwitch.currentChanged(itemId)
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
                    syncPlaybackResourceLeases()
                    if (runtimeReady && player.playbackState == Player.STATE_READY) {
                        scheduleUpcomingPrebuffer()
                    }
                }
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_TRACKS_CHANGED, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYER_ERROR)) {
                    publishQuality()
                }
                bluetoothLyrics?.onEvents(events)
                desktopLyrics?.onEvents(events)
                if (runtimeReady && sourceSwitch.preparing && player.playbackState == Player.STATE_READY) {
                    val actual = PlayerQuality.state.value.served?.quality
                    val stream = resources.lookup(itemId)
                    val expected = stream?.origin?.track?.duration ?: 0
                    val complete = stream != null && !stream.audio.preview &&
                        (expected <= 0 || PlaybackDuration.matches(expected, player.duration))
                    sourceSwitch.prepared(itemId, complete && (actual == null || stream?.accepted?.contains(actual) != false))
                }
                if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_PLAYER_ERROR) ||
                    events.contains(Player.EVENT_VOLUME_CHANGED) && listening.muteChanged(player)) {
                    sampleListening()
                }
                if (runtimeReady && player.playbackState == Player.STATE_READY) handler.post(::retryPendingSpatialAdaptation)
                if (player.isPlaying && events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    val track = player.currentMediaItem?.track() ?: return
                    enqueueHistoryUpdate(track)
                }
            }
        }
        player.addListener(serviceEvents)
        serviceAnalytics = PlaybackDiagnostics { player }
        player.addAnalyticsListener(serviceAnalytics)
        if (RuntimeSafety.mode.extensions) {
            scriptHistory = ScriptPlayReporter(player, ::reportableAudio)
        }
        restoreQueueInBackground()
        bootstrapRuntime()
        val app = application as? CodaApplication
        tvConnectBackend = createTvConnectBackend().also { backend ->
            app?.tvConnect?.connectHost?.attachBackend(backend)
        }
        app?.vehicle?.playback?.attach(queue, { isPlaybackOngoing }) { approve ->
            if (isConnectRemote()) false else callback.resumeInVehicle(approve)
        }
    }

    // A checkpoint describes queue occurrences, not network authority. Validate the
    // selected resource at resolution time, after plugin startup. Offline files,
    // disabled sources and old cloud items must all survive a cold start.
    private fun authorizedRestore(checkpoint: QueueCheckpoint): QueueCheckpoint = checkpoint.retaining { slot ->
        val track = slot.track
        when {
            track.localUri != null -> !track.privateCloud && slot.offlineScope == null
            slot.intent == PlaybackIntent.Download -> !track.privateCloud &&
                slot.offlineScope?.let { it == OfflineScope.CUSTOM_SOURCE || OfflineScope.isPlatformFile(it) } == true
            else -> true
        }
    }

    private fun restoreQueueInBackground() {
        queueRestoreJob = playbackScope.launch {
            val started = CarDiagnostics.start()
            try {
                val checkpoint = runInterruptible(queueRestoreDispatcher) { queue.prepareRestore(::authorizedRestore) }
                if (playbackServiceDestroyed) return@launch
                val restored = queue.applyPreparedRestore(checkpoint)
                if (CodaLogger.enabled()) CodaLogger.withTrace(PlaybackTimeline.traceFor(player.currentMediaItem?.playbackResourceId())) {
                    CarDiagnostics.record("queue.restore", started = started)
                }
                PlaybackSpectrumSource.selectTrack(player.currentMediaItem?.track()?.id)
                if (restored && CodaLogger.enabled()) playerEvent("queue.restored", player.mediaItemCount)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (playbackServiceDestroyed) return@launch
                CarDiagnostics.record("queue.restore", SessionError.ERROR_IO, error, started = started)
                queue.abandonRestore()
            } finally {
                if (!playbackServiceDestroyed) publisher?.restored()
            }
        }
    }

    private fun bootstrapRuntime() {
        runtimeBootstrapJob = playbackScope.launch(Dispatchers.IO) {
            val started = CarDiagnostics.start()
            try {
                val source = withTimeout(PLAYBACK_RUNTIME_BOOTSTRAP_TIMEOUT_MS) {
                    runInterruptible(runtimeBootstrapDispatcher) {
                        if (RuntimeSafety.mode.extensions) PluginHub.configure(this@PlaybackService)
                        val runtimeLx = LxSource.obtain(this@PlaybackService)
                        val runtimeQishuiAudio = QishuiAudioCache.obtain(cacheDir)
                        val runtimeAudioCache = StreamingAudioCache.obtain(this@PlaybackService)
                        if (Thread.currentThread().isInterrupted || playbackServiceDestroyed) {
                            throw CancellationException("播放服务已关闭")
                        }

                        val runtimeRouting = PlaybackRouting(
                            platformOrder = { MusicProvider.entries },
                            usable = {
                                it.providesAudio() && !PlaybackAccounts.version(it).expired &&
                                    it !in readPlatformDirectory(library.preferences).disabled
                            },
                            customSources = { if (RuntimeSafety.mode.extensions) runtimeLx.sources.value else emptyList() },
                        ) { origin, preference, rejected ->
                            PlaybackStreams.resolve(origin, preference.quality, preference.highest, runtimeLx, runtimeQishuiAudio,
                                rejected = rejected, exactCustom = preference.exact,
                                preferSpatialAudio = preference.preferSpatialAudio)
                        }
                        val runtimeSourceOptions = PlaybackSourceOptions(runtimeRouting, runtimeLx)
                        val runtimeScheduler = PlaybackResolutionScheduler(runtimeRouting,
                            customSources = { if (RuntimeSafety.mode.extensions) runtimeLx.sources.value else emptyList() },
                            parent = requireNotNull(playbackScope.coroutineContext[Job]),
                            sourceRevision = runtimeLx::sourceRevision,
                            configuration = {
                                val directory = readPlatformDirectory(library.preferences)
                                listOf(directory.disabled, directory.guests,
                                    PluginHub.providers(matching = true).map(PlaybackStreams::accountRevision),
                                    runtimeLx.sources.value.filter(CustomAudioSource::enabled), runtimeLx.access.grants.value,
                                    library.preferences.getBoolean("alternate-streams", true))
                            })
                        val runtimeResources = PlaybackResourceResolver(this@PlaybackService, library.preferences,
                            runtimeAudioCache, runtimeQishuiAudio, runtimeLx, runtimeRouting,
                            ::playbackPreference, streamRecovery::get,
                            onRequestContext = ::rememberLatestPlaybackRequest,
                            scheduler = runtimeScheduler,
                            dispatchDeferredRelease = { work -> leaseReleaseScope.launch { work() } })
                        val http = OkHttpDataSource.Factory(playbackMediaHttpClient(
                            sources = runtimeLx,
                            authorize = { context, uri -> runtimeResources.authorizeMediaRequest(context, uri) },
                            reportHop = { context, _, status, _ ->
                                if (CodaLogger.enabled(LogLevel.DEBUG)) {
                                    CodaLogger.event(LogModule.NETWORK, "playback.hop", LogLevel.DEBUG,
                                        value = status.toLong(), trace = PlaybackTimeline.traceFor(context?.resourceId))
                                }
                            },
                        )).setUserAgent("Coda Android")
                        // Playback bytes are counted where they are read, so the player gets its own counted source
                        // and the read-ahead path stays out of the playback numbers.
                        val playerUpstream = QishuiStreamDataSourceFactory(
                            PlaybackReadAccounting.counted(DefaultDataSource.Factory(this@PlaybackService, http)),
                            runtimeQishuiAudio::streamingSession,
                        )
                        if (RuntimeSafety.mode.extensions) {
                            val prefetchHttp = OkHttpDataSource.Factory(playbackMediaHttpClient(
                                sources = runtimeLx,
                                authorize = { context, uri ->
                                    val scope = context.requestScope
                                    val id = scope?.sourceId
                                    if (id == null || scope.kind != SourceResumeKind.Probe ||
                                        runtimeLx.sourceRevision(id) != context.resourceId) {
                                        throw IOException("预缓冲音源已变更")
                                    }
                                    runtimeLx.checkMediaAddress(id, uri, scope)
                                },
                            )).setUserAgent("Coda Android")
                            val upstream = QishuiStreamDataSourceFactory(
                                DefaultDataSource.Factory(this@PlaybackService, prefetchHttp), runtimeQishuiAudio::streamingSession,
                            )
                            queuePrefetcher = QueuePrefetcher(
                                context = this@PlaybackService,
                                scope = playbackScope,
                                preferences = library.preferences,
                                audioCache = runtimeAudioCache,
                                qishuiAudio = runtimeQishuiAudio,
                                upstreamFactory = upstream,
                                routing = runtimeRouting,
                                scheduler = runtimeScheduler,
                            )
                        }
                        standbySource = ResolvingDataSource.Factory(
                            runtimeAudioCache.factory(playerUpstream, joinWriter = true),
                            ResolvingDataSource.Resolver(runtimeResources::resolveStandby),
                        )
                        val runtimeDataSourceFactory = ResolvingDataSource.Factory(
                            runtimeAudioCache.factory(playerUpstream), ResolvingDataSource.Resolver(runtimeResources::resolve),
                        )
                        lx = runtimeLx
                        qishuiAudio = runtimeQishuiAudio
                        audioCache = runtimeAudioCache
                        routing = runtimeRouting
                        sourceOptions = runtimeSourceOptions
                        resolutionScheduler = runtimeScheduler
                        resources = runtimeResources
                        PlayerQuality.state.value = PlaybackQualityState()
                        runtimeDataSourceFactory
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (playbackServiceDestroyed) throw CancellationException("播放服务已关闭")
                    observePlaybackAccounts()
                    deferredRuntimeSource.publish(source)
                    runtimeFailure = null
                    runtimeReady = true
                    callback.runtimeChanged()
                    CarDiagnostics.record("runtime.ready", started = started)
                    if (RuntimeSafety.mode.extensions) {
                        MixOptions.migrate(library.preferences)
                        library.preferences.registerOnSharedPreferenceChangeListener(mixPreferences)
                        updateAutoMix()
                    }
                    setAudioMix(library.preferences.getBoolean(MIX_AUDIO, false))
                    syncPlaybackResourceLeases()
                    publishQuality()
                    stopUnauthorizedCustomPlayback()
                    playbackScope.launch { lx.sources.drop(1).collect {
                        autoMix?.reset()
                        stopUnauthorizedCustomPlayback()
                        callback.invalidateAccounts()
                    } }
                    playbackScope.launch { lx.access.grants.drop(1).collect {
                        autoMix?.reset()
                        stopUnauthorizedCustomPlayback()
                        callback.invalidateAccounts()
                    } }
                    playbackScope.launch {
                        lx.access.resumes.collect { resume ->
                            if (resume.kind != SourceResumeKind.Playback) return@collect
                            handler.post {
                                val item = player.currentMediaItem ?: return@post
                                val track = item.track() ?: return@post
                                val id = item.playbackResourceId() ?: return@post
                                if (!resume.matchesPlaybackContext(
                                        track.id, id, item.queueSlotId(),
                                        switchApproval?.takeIf { it.resourceId == id }?.requestId ?: latestPlaybackRequestId(id),
                                    )
                                ) return@post
                                val pendingSelection = resume.playbackSelection() ?: return@post
                                val preference = playbackPreference()
                                val token = pendingSelection.token?.takeIf { it.isNotBlank() }
                                val tier = pendingSelection.quality ?: token?.let(CustomSourceScript::qualityOf) ?: preference.quality
                                switchQuality(Bundle().apply {
                                    putString("item", id); putString("quality", tier.wire)
                                    putBoolean("highest", token == null && resume.requestedQuality == null && preference.highest)
                                }, pendingSelection.copy(quality = tier, token = token), allowUnpinnedCustom = token == null,
                                    requestContext = resume.requestContext)
                            }
                        }
                    }
                    playbackScope.launch {
                        var previous = PlaybackOutput.current
                        PlaybackOutput.updates.collect { output ->
                            val gainedSurround = previous.channels < 6 && output.channels >= 6
                            if (previous != output) autoMix?.reset()
                            previous = output
                            updateSpatialPlayback(output, gainedSurround)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (!playbackServiceDestroyed) CarDiagnostics.record("runtime.cancelled", SessionError.ERROR_IO, cancelled, started = started)
                runtimeFailure = cancelled
                deferredRuntimeSource.fail(cancelled)
                throw cancelled
            } catch (error: Throwable) {
                CarDiagnostics.record("runtime.init", SessionError.ERROR_IO, error, started = started)
                runtimeFailure = error
                deferredRuntimeSource.fail(error)
            }
        }
    }

    private fun observePlaybackAccounts() {
        var previous = PlaybackAccounts.updates.value
        // Never run inline inside the vault transaction or a Media3 listener callback.
        playbackScope.launch(Dispatchers.Main) {
            PlaybackAccounts.updates.collect { versions ->
                val changed = versions.keys.filterTo(mutableSetOf()) { previous[it] != versions[it] }
                val boundaries = changed.filterTo(mutableSetOf()) { previous[it]?.epoch != versions[it]?.epoch }
                previous = versions
                if (changed.isNotEmpty() && runtimeReady && !playbackServiceDestroyed) {
                    reconcilePlaybackAccounts(changed, boundaries)
                }
            }
        }
    }

    private fun reconcilePlaybackAccounts(changed: Set<MusicProvider>, boundaries: Set<MusicProvider>) {
        val directory = readPlatformDirectory(library.preferences)
        autoMix?.reset()
        val coordinator = PlaybackAccountCoordinator(player, queue, sourceSwitch, resources::selected) {
            invalidateRecovery()
            sourceProbes.cancelAll()
        }
        coordinator.reconcile(changed, boundaries, directory.disabled, playbackPreference().sourceMode)
        authorizedOfficial?.second?.let { if (!it.hasCurrentAuthority()) authorizedOfficial = null }
        resolutionScheduler.invalidateAccounts(boundaries)
        syncPlaybackResourceLeases()
        if (player.playbackState == Player.STATE_READY) scheduleUpcomingPrebuffer()
        publishQuality()
    }

    private fun stopUnauthorizedCustomPlayback() {
        val resourceId = player.currentMediaItem?.playbackResourceId() ?: return
        val stream = resources.lookup(resourceId) ?: return
        val script = stream.origin.scriptId ?: return
        // A downloaded file retains its own source identity. Never authorize a file URI as a network hop.
        if (stream.origin.local) {
            if (runCatching { resources.validate(stream) }.isSuccess) return
        } else if (lx.permitsMedia(script, stream.audio.url)) return
        val item = player.currentMediaItem ?: return
        val position = player.contentPosition.coerceAtLeast(0L)
        val playing = player.playWhenReady
        player.stop()
        loadReplacement(player.currentMediaItemIndex, item.withPlaybackResource(PlaybackAttempt.Official), position, playing)
    }

    private fun playbackPreference() = AndroidAutoSettings.playbackPreference(library.preferences, this)

    private fun runtimeUnavailableResult(): SessionResult = SessionResult(
        SessionError.ERROR_INVALID_STATE,
        Bundle().apply {
            putString("notice", if (runtimeFailure == null) "播放服务正在初始化" else "播放服务初始化失败")
        },
    )

    private fun latestPlaybackRequestId(resourceId: String): String? =
        synchronized(latestPlaybackRequests) { latestPlaybackRequests.get(resourceId) }

    private fun rememberLatestPlaybackRequest(context: PlaybackRequestContext) {
        synchronized(latestPlaybackRequests) {
            latestPlaybackRequests.put(context.resourceId, context.requestId)
        }
    }

    private fun enqueueHistoryUpdate(track: Track) {
        val revision = library.historyRevision()
        val shouldStart = synchronized(historyWorkLock) {
            pendingHistoryTracks.removeAll { it.first.id == track.id }
            pendingHistoryTracks.add(0, track to revision)
            if (pendingHistoryTracks.size > PLAYBACK_HISTORY_LIMIT) pendingHistoryTracks.removeAt(pendingHistoryTracks.lastIndex)
            if (historyWorkerRunning) false else {
                historyWorkerRunning = true
                true
            }
        }
        if (shouldStart) playbackScope.launch(historyWorkDispatcher) { drainHistoryUpdates() }
    }

    private suspend fun drainHistoryUpdates() {
        while (true) {
            val tracks = synchronized(historyWorkLock) {
                if (playbackServiceDestroyed || pendingHistoryTracks.isEmpty()) {
                    pendingHistoryTracks.clear()
                    historyWorkerRunning = false
                    emptyList()
                } else pendingHistoryTracks.toList().also { pendingHistoryTracks.clear() }
            }
            if (tracks.isEmpty()) return
            try {
                val revision = library.historyRevision()
                val eligible = tracks.filter { it.second == revision }.map { it.first }
                if (eligible.isNotEmpty()) library.prependHistory(eligible, revision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LxLog.failure("playback", null, error)
            }
        }
    }

    private fun playerEvent(name: String, value: Int? = null) {
        if (!CodaLogger.enabled()) return
        CodaLogger.event(LogModule.PLAYBACK, name, value = value?.toLong(),
            trace = PlaybackTimeline.traceFor(player.currentMediaItem?.playbackResourceId()))
    }

    private fun hasNetwork() = getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

    private fun syncPlaybackResourceLeases() {
        check(Looper.myLooper() == player.applicationLooper) { "Player leases must be snapshotted on the application looper" }
        if (!runtimeReady) return
        if (player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0) {
            enqueueUpcomingPrefetchWork(UpcomingPrefetchWork.Cancel)
            resources.releaseAllLeases(
                sourceSwitch.retainedResources(),
                deferRelease = true,
            )
            return
        }
        // Keep both sides of an in-progress replacement alive, including during stop().
        val retained = sourceSwitch.retainedResources().toMutableSet()
        val timeline = player.currentTimeline
        val currentIdx = player.currentMediaItemIndex
        fun retainAt(index: Int) {
            if (index in 0 until player.mediaItemCount) {
                player.getMediaItemAt(index).playbackResourceId()?.let(retained::add)
            }
        }
        retainAt(currentIdx)
        if (!timeline.isEmpty && currentIdx in 0 until timeline.windowCount) {
            val prev = timeline.getPreviousWindowIndex(currentIdx, player.repeatMode, player.shuffleModeEnabled)
            if (prev != C.INDEX_UNSET) retainAt(prev)
            val next = timeline.getNextWindowIndex(currentIdx, player.repeatMode, player.shuffleModeEnabled)
            if (next != C.INDEX_UNSET) retainAt(next)
        }
        resources.syncActiveResources(retained, deferRelease = true)
    }

    private fun scheduleUpcomingPrebuffer() {
        enqueueUpcomingPrefetchWork(UpcomingPrefetchWork.Update(captureUpcomingPrefetchSnapshot(requirePlaying = false)))
    }

    /**
     * Progress-driven lookahead: a window whose lookup failed, was cancelled, or never ran is
     * retried while the current track plays, without the start-of-track grace delay once the
     * track is about to end. A window the scheduler already covers costs no source request.
     */
    private fun refreshUpcomingLookups() {
        val snapshot = captureUpcomingPrefetchSnapshot(requirePlaying = true) ?: return
        enqueueUpcomingPrefetchWork(UpcomingPrefetchWork.Refresh(snapshot))
    }

    /** Capture all Media3 state on its application looper; platform and preference reads happen later on IO. */
    private fun captureUpcomingPrefetchSnapshot(requirePlaying: Boolean): UpcomingPrefetchSnapshot? {
        if (!RuntimeSafety.mode.extensions || playbackServiceDestroyed || !::player.isInitialized) return null
        check(Looper.myLooper() == player.applicationLooper) { "Player state must be read on the application looper" }
        if (requirePlaying && (!player.isPlaying || player.playbackState != Player.STATE_READY)) return null
        val timeline = player.currentTimeline
        val currentIdx = player.currentMediaItemIndex
        val currentTrackId = player.currentMediaItem?.track()?.id
        if (timeline.isEmpty || currentIdx !in 0 until timeline.windowCount || currentTrackId == null) return null
        val upcoming = mutableListOf<Track>()
        val aggregateIntents = mutableListOf<Boolean>()
        val resources = if (CodaLogger.enabled(LogLevel.ERROR)) mutableListOf<String?>() else null
        var cursor = currentIdx
        val seenIndices = mutableSetOf(currentIdx)
        repeat(2) {
            val nextIdx = timeline.getNextWindowIndex(cursor, player.repeatMode, player.shuffleModeEnabled)
            if (nextIdx == C.INDEX_UNSET || !seenIndices.add(nextIdx) || nextIdx !in 0 until player.mediaItemCount) {
                return@repeat
            }
            val next = player.getMediaItemAt(nextIdx)
            // In fixed mode the standby player is the prefetch. In smart mode keep
            // ordinary cache warming, but never speculate on a billed source.
            if (nextIdx == player.nextMediaItemIndex && autoMix?.ownsPreload == true) {
                cursor = nextIdx
                return@repeat
            }
            if (next.playbackIntent() != PlaybackIntent.Download) next.track()?.let { track ->
                upcoming += track
                resources?.add(next.playbackResourceId())
                aggregateIntents += next.playbackIntent() == PlaybackIntent.Aggregate
            }
            cursor = nextIdx
        }
        if (upcoming.isEmpty()) return null
        val duration = player.duration
        val remaining = if (duration > 0L) (duration - player.currentPosition).coerceAtLeast(0L) else null
        return UpcomingPrefetchSnapshot(
            currentTrackId = currentTrackId,
            upcoming = upcoming.toList(),
            aggregateIntents = aggregateIntents.toList(),
            resources = resources,
            currentRemainingMs = remaining,
            sourceSwitchActive = sourceSwitch.active,
        )
    }

    private fun buildUpcomingPrefetchRequest(snapshot: UpcomingPrefetchSnapshot): QueuePrefetchRequest? {
        if (playbackServiceDestroyed || snapshot.sourceSwitchActive || !hasNetwork()) return null
        val pendingDownloads = DownloadManager.obtainOrNull()?.tasks?.value
            ?.filter { it.status.isActiveOrPending }
            ?.map { it.track.id }
            ?.toSet()
            .orEmpty()
        val preference = playbackPreference()
        // Third-party routes can charge per lookup. Never speculate on ThirdParty-only mode during AutoMix,
        // and keep official cache warming active in Automatic mode without touching billed custom routes.
        if (MixMonitor.enabled && preference.sourceMode == PlaybackSourceMode.ThirdParty) return null
        val effectivePreference = if (MixMonitor.enabled && preference.sourceMode == PlaybackSourceMode.Automatic) {
            preference.copy(sourceMode = PlaybackSourceMode.Official)
        } else preference
        return QueuePrefetchRequest(
            currentTrackId = snapshot.currentTrackId,
            upcoming = snapshot.upcoming,
            preference = effectivePreference,
            pendingDownloadTrackIds = pendingDownloads,
            aggregateIntents = snapshot.aggregateIntents,
            resources = snapshot.resources,
            currentRemainingMs = snapshot.currentRemainingMs,
        )
    }

    private fun enqueueUpcomingPrefetchWork(work: UpcomingPrefetchWork) {
        if (!RuntimeSafety.mode.extensions || playbackServiceDestroyed) return
        val shouldStart = synchronized(prefetchWorkLock) {
            pendingPrefetchWork = when (work) {
                is UpcomingPrefetchWork.Update, UpcomingPrefetchWork.Cancel -> work
                is UpcomingPrefetchWork.Refresh -> when (pendingPrefetchWork) {
                    is UpcomingPrefetchWork.Update -> UpcomingPrefetchWork.Update(work.snapshot)
                    else -> work
                }
            }
            if (prefetchWorkerRunning) false else {
                prefetchWorkerRunning = true
                true
            }
        }
        if (shouldStart) playbackScope.launch(prefetchWorkDispatcher) { drainUpcomingPrefetchWork() }
    }

    private suspend fun drainUpcomingPrefetchWork() {
        while (true) {
            val work = synchronized(prefetchWorkLock) {
                if (playbackServiceDestroyed || pendingPrefetchWork == null) {
                    pendingPrefetchWork = null
                    prefetchWorkerRunning = false
                    null
                } else pendingPrefetchWork.also { pendingPrefetchWork = null }
            } ?: return
            try {
                when (work) {
                    UpcomingPrefetchWork.Cancel -> queuePrefetcher.cancel()
                    is UpcomingPrefetchWork.Update -> queuePrefetcher.update(
                        work.snapshot?.let(::buildUpcomingPrefetchRequest),
                    )
                    is UpcomingPrefetchWork.Refresh -> {
                        val request = buildUpcomingPrefetchRequest(work.snapshot)
                        if (request != null) {
                            queuePrefetcher.refreshSourceLookups(
                                request,
                                work.snapshot.currentRemainingMs ?: Long.MAX_VALUE,
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LxLog.failure("playback", null, error)
            }
        }
    }

    private fun restoreTrackPreference(item: MediaItem) {
        if (!runtimeReady) return
        if (item.playbackIntent() == PlaybackIntent.Download) return
        val track = item.track()?.takeIf { it.localUri == null } ?: return
        val stream = resources.lookup(item.playbackResourceId()) ?: return
        val preferred = playbackPreference()
        val order = AudioQualityPolicy.order(track.playbackProvider, preferred.quality, preferred.highest,
            preferred.preferSpatialAudio)
        val changed = stream.preference != preferred ||
            stream.origin.scriptId == null &&
                stream.accountRevision != PlaybackStreams.accountRevision(stream.origin.track.playbackProvider)
        val fallenBack = stream.origin.attempt == PlaybackAttempt.Official && stream.audio.pluginMedia == null &&
            stream.audio.quality != order.first()
        if (!changed && (!fallenBack || !hasNetwork())) return
        handler.post {
            if (playbackServiceDestroyed || player.currentMediaItem?.playbackResourceId() != item.playbackResourceId() ||
                sourceSwitch.active || !player.playWhenReady || player.playbackState == Player.STATE_IDLE) return@post
            if (stream.origin.scriptId != null) {
                switchQuality(Bundle().apply {
                    putString("item", item.playbackResourceId())
                    putString("quality", preferred.quality.wire)
                    putBoolean("highest", preferred.highest)
                })
            } else loadReplacement(player.currentMediaItemIndex, item.withPlaybackResource(PlaybackAttempt.Official),
                player.contentPosition.coerceAtLeast(0L), player.playWhenReady)
        }
    }

    private fun updateSpatialPlayback(output: AudioOutputCapabilities, gainedSurround: Boolean) {
        val routeSnapshot = PlaybackOutput.snapshot()
        val currentOutput = routeSnapshot.capabilities
        val gainedOnCurrentRoute = gainedSurround && output == currentOutput
        if (player.playbackState != Player.STATE_READY || sourceSwitch.active) {
            pendingSpatialAdaptation.defer(routeSnapshot.generation)
            return
        }
        pendingSpatialAdaptation.clearThrough(routeSnapshot.generation)
        val item = player.currentMediaItem ?: return
        val id = item.playbackResourceId() ?: return
        val stream = resources.lookup(id) ?: return
        val preference = playbackPreference()
        if (!canAutomaticallyAdaptSpatialResource(stream, preference)) return

        val localOnly = stream.offline || stream.origin.local
        val spatialCompatible = isSpatialResourceCompatible(
            quality = stream.audio.quality,
            output = currentOutput,
            specification = stream.audio.specification,
            formatCanBeSpatialized = routeSnapshot.canBeSpatialized(stream.audio.specification),
            decoderSupported = stream.audio.specification?.hasDecoder() == true,
        )
        if (stream.audio.quality == AudioQuality.Spatial && !spatialCompatible) {
            if (localOnly) {
                adaptSpatialLocally(item, id, stream, routeSnapshot, preference)
                return
            }
            // Ask for the current network target without persisting an override. If no spatial
            // result is available, the resolver can choose its normal quality candidate; the
            // source switch leaves the currently playing resource intact if resolution fails.
            val fallbackQuality = AudioQualityPolicy.order(
                stream.origin.track.playbackProvider,
                preference.quality,
                preference.highest,
                preference.preferSpatialAudio,
            ).firstOrNull { it != AudioQuality.Spatial } ?: AudioQuality.HiRes
            switchQuality(Bundle().apply {
                putString("item", id)
                putString("quality", fallbackQuality.wire)
                putBoolean("highest", preference.highest)
                putBoolean("prefer-spatial", false)
            })
            return
        }

        val wantsSpatial = preference.quality == AudioQuality.Spatial || preference.highest || preference.preferSpatialAudio
        if (!wantsSpatial || stream.audio.quality == AudioQuality.Spatial || stream.audio.quality == AudioQuality.Master) return
        if (!gainedOnCurrentRoute && currentOutput.spatialTypes.isEmpty()) return

        if (localOnly) {
            adaptSpatialLocally(item, id, stream, routeSnapshot, preference)
            return
        }

        switchQuality(Bundle().apply {
            putString("item", id)
            putString("quality", preference.quality.wire)
            putBoolean("highest", preference.highest)
        })
    }

    private fun retryPendingSpatialAdaptation() {
        if (playbackServiceDestroyed) return
        val snapshot = PlaybackOutput.snapshot()
        if (!pendingSpatialAdaptation.takeIfReady(
                currentGeneration = snapshot.generation,
                playerReady = player.playbackState == Player.STATE_READY,
                switching = sourceSwitch.active,
            )) return
        val latest = PlaybackOutput.snapshot()
        if (latest.generation != snapshot.generation) {
            pendingSpatialAdaptation.defer(latest.generation)
            handler.post(::retryPendingSpatialAdaptation)
            return
        }
        updateSpatialPlayback(latest.capabilities, gainedSurround = false)
    }

    private fun adaptSpatialLocally(
        item: MediaItem,
        currentResourceId: String,
        current: ResolvedPlayback,
        routeSnapshot: PlaybackOutputSnapshot,
        preference: PlaybackPreference,
    ) {
        spatialAdaptationJob?.cancel()
        val cacheRequest = DataSpec(Uri.parse("https://cache.local/${current.origin.track.id}"))
        val intent = item.playbackIntent()
        val requestedOfflineScope = item.localSlot()?.offlineScope
        spatialAdaptationJob = playbackScope.launch {
            var replacement: LocalSpatialReplacement? = null
            var handedOff = false
            try {
                replacement = withContext(Dispatchers.IO) {
                    resources.findLocalSpatialReplacement(
                        current = current,
                        outputSnapshot = routeSnapshot,
                        preference = preference,
                        intent = intent,
                        requestedOfflineScope = requestedOfflineScope,
                        cacheRequest = cacheRequest,
                        formatCanBeSpatialized = routeSnapshot::canBeSpatialized,
                    )
                }
                if (playbackServiceDestroyed ||
                    PlaybackOutput.snapshot().generation != routeSnapshot.generation ||
                    player.currentMediaItem?.playbackResourceId() != currentResourceId ||
                    sourceSwitch.active ||
                    player.playbackState != Player.STATE_READY
                ) {
                    return@launch
                }
                replacement?.let {
                    handedOff = true
                    startLocalSpatialSwitch(item, currentResourceId, current, routeSnapshot, it)
                }
            } finally {
                if (!handedOff) replacement?.let { found ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        resources.releaseLocalSpatialReplacement(found)
                    }
                }
            }
        }
    }

    private fun startLocalSpatialSwitch(
        item: MediaItem,
        currentResourceId: String,
        current: ResolvedPlayback,
        routeSnapshot: PlaybackOutputSnapshot,
        replacement: LocalSpatialReplacement,
    ) {
        var preparedResourceId: String? = null
        val transport = object : SourceSwitchTransport {
            override fun current(): SourceSwitchCursor? {
                val resource = player.currentMediaItem?.playbackResourceId() ?: return null
                return SourceSwitchCursor(
                    resource,
                    player.contentPosition.coerceAtLeast(0L),
                    player.playWhenReady,
                    player.playbackState == Player.STATE_READY,
                )
            }

            override fun attachment(audio: ResolvedPlayback): SourceAttachment {
                val next = item.withPlaybackResource(audio.origin.attempt)
                val id = requireNotNull(next.playbackResourceId())
                return SourceAttachment(id) { offset ->
                    preparedResourceId = id
                    resources.prepareLocalSpatialReplacement(id, replacement)
                    val index = player.currentMediaItemIndex
                    player.stop()
                    loadReplacement(index, next, offset, playWhenReady = false)
                }
            }

            override fun restore(cursor: SourceSwitchCursor) {
                if (player.currentMediaItem?.playbackResourceId() == currentResourceId) return
                if (recoverableSpatialResult { resources.validate(current) } != null) {
                    resources.prepare(currentResourceId, current)
                }
                val index = player.currentMediaItemIndex
                player.stop()
                loadReplacement(index, item, cursor.position, cursor.playing)
            }

            override fun finish(playing: Boolean) { player.playWhenReady = playing }
        }
        sourceSwitch.start(
            id = currentResourceId,
            transport = transport,
            find = { rejected ->
                if (rejected.variants.isNotEmpty() || PlaybackOutput.snapshot().generation != routeSnapshot.generation) {
                    throw TrackUnavailable("本地兼容音频资源已失效")
                }
                replacement.stream
            },
            validate = { candidate ->
                resources.validate(candidate)
                if (PlaybackOutput.snapshot().generation != routeSnapshot.generation) {
                    throw TrackUnavailable("播放输出设备已变化")
                }
            },
            unchanged = { candidate -> candidate === current },
            attempted = { true },
            retry = false,
            success = { null },
            done = {
                val preparedId = preparedResourceId
                val replacementIsActive = !playbackServiceDestroyed && preparedId != null &&
                    player.currentMediaItem?.playbackResourceId() == preparedId && resources.lookup(preparedId) != null
                if (!replacementIsActive) {
                    preparedId?.let(resources::releaseUncommittedLocalReplacement)
                    resources.releaseLocalSpatialReplacement(replacement)
                }
                if (!playbackServiceDestroyed) {
                    syncPlaybackResourceLeases()
                    handler.post(::retryPendingSpatialAdaptation)
                }
            },
        )
    }

    private fun reportableAudio(): ScriptPlaybackReport? {
        if (!runtimeReady) return null
        val id = player.currentMediaItem?.playbackResourceId() ?: return null
        if (sourceSwitch.preparing || player.playbackState != Player.STATE_READY ||
            player.playerError != null || blockedShortMedia.get(id) == true) return null
        val stream = resources.lookup(id) ?: return null
        val report = stream.playbackReport(player.duration) ?: return null
        return runCatching {
            // LX playback is independent of the catalogue, so check its reporting access separately.
            if (stream.origin.scriptId != null &&
                report.platform.provider in readPlatformDirectory(library.preferences).disabled) return null
            resources.validate(stream)
            report
        }.getOrNull()
    }

    private val confirmedClaims = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    /**
     * The player has now read the real media behind a resource that skipped the up-front probe.
     *
     * The result is written back onto that exact resource, its buffered bytes and the short-term
     * lookup cache, so later lookups, source optimisation and downloads judge the real media instead
     * of the claim. Nothing is certified on readiness alone: the media format must be known, the
     * request that produced the resource must still be the current one, and a source that keeps
     * misdeclaring a tier loses both its fast path and its unconfirmed buffered bytes.
     *
     * [measuredDurationMs] may only carry what the player measured from the media itself; a
     * catalogue fallback is never evidence and must stay out of the confirmation.
     */
    private fun confirmDeclaredClaim(
        resourceId: String, stream: ResolvedPlayback, option: DetectedQuality, format: Format,
        bitsPerSample: Int, measuredDurationMs: Long?,
    ): Boolean {
        if (player.playerError != null || sourceSwitch.preparing) return false
        val declared = stream.audio.declaredQuality ?: return false
        // Only the request that produced this resource may confirm it, so a newer song, resource or
        // playback request never inherits an older inspection result.
        val requestId = stream.origin.requestContext?.requestId ?: return false
        if (latestPlaybackRequestId(resourceId) != requestId) return false
        val pendingKey = "$resourceId\u0000$requestId"
        if (!pendingClaimConfirmations.add(pendingKey)) return true
        val evidence = PlaybackMediaEvidence(
            quality = option.quality,
            mime = format.sampleMimeType,
            sampleRate = format.sampleRate,
            bitsPerSample = bitsPerSample,
            channels = format.channelCount,
            bitrate = option.bitrate,
            measuredDurationMs = measuredDurationMs?.takeIf { it > 0L },
        )
        playbackScope.launch(claimConfirmationDispatcher) {
            var confirmed: ResolvedPlayback? = null
            try {
                // confirmPlayback performs the resource/request identity check before calling the
                // existing synchronous certify API; this whole cache transaction now runs off the
                // player application looper without moving any Player access to IO.
                confirmed = resources.confirmPlayback(resourceId, stream, requestId, evidence)
                confirmed?.let {
                    lx.rememberTier(it.origin.track, it.audio)
                    recordConfirmedClaim(resourceId, declared, it)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LxLog.failure("playback", null, error)
            } finally {
                pendingClaimConfirmations.remove(pendingKey)
            }
            if (confirmed != null) withContext(Dispatchers.Main.immediate) {
                if (!playbackServiceDestroyed && player.currentMediaItem?.playbackResourceId() == resourceId &&
                    latestPlaybackRequestId(resourceId) == requestId) {
                    publishQuality()
                }
            }
        }
        return true
    }

    private fun recordConfirmedClaim(resourceId: String, declared: AudioQuality, confirmed: ResolvedPlayback) {
        val source = confirmed.audio.sourceId ?: confirmed.audio.sourcePlatform
            ?: confirmed.origin.track.playbackProvider?.name ?: return
        val sourcePlatform = confirmed.audio.sourcePlatform
            ?: (confirmed.facts().platform ?: confirmed.origin.track.playbackProvider)?.name
        if (confirmedClaims.size > MAX_CONFIRMED_CLAIMS) confirmedClaims.clear()
        if (confirmedClaims.add("$resourceId\u0000${declared.wire}")) {
            AudioClaimTrust.observe(
                source = source, declared = declared, actual = confirmed.audio.quality,
                revision = confirmed.audio.pluginMedia?.revision ?: confirmed.audio.sourceRevision, platform = sourcePlatform,
                evidence = claimEvidenceId(confirmed.audio, confirmed.origin.track),
                complete = confirmed.audio.provesCompleteAudio(confirmed.origin.track),
            )
            if (AudioClaimTrust.requiresVerification(
                    source, declared, confirmed.audio.pluginMedia?.revision ?: confirmed.audio.sourceRevision, sourcePlatform,
                )
            ) {
                val platform = (confirmed.facts().platform ?: confirmed.origin.track.playbackProvider)?.name
                val sourceId = confirmed.audio.sourceId ?: confirmed.origin.scriptId
                val revision = confirmed.audio.sourceRevision
                audioCache.discardProvisional(sourceId, platform, revision, declared)
            }
        }
    }

    private fun publishQuality() {
        if (!runtimeReady) return
        val item = player.currentMediaItem
        val id = item?.playbackResourceId()
        val track = item?.track()
        val current = PlayerQuality.state.value
        var snapshot = if (current.item != id || current.trackId != track?.id) current.loading(id, track?.id) else current
        if (id != null && player.playerError != null) snapshot = snapshot.copy(sourceFailure = PlaybackFailures.get(id))
        if (id != null && track != null && player.playbackState == Player.STATE_READY) {
            val stream = resources.lookup(id)
            val origin = stream?.origin ?: PlaybackOrigin(track, local = track.localUri != null)
            val complete = stream?.audio?.preview != true && player.duration.takeIf { it > 0 }?.let {
                origin.track.duration <= 0 || PlaybackDuration.matches(origin.track.duration, it)
            } != false
            if (!complete && stream != null && !stream.audio.preview && !sourceSwitch.preparing && !origin.local) {
                recoverShortMedia(item, stream)
                return
            }
            val group = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            val format = group?.let { row -> (0 until row.length).firstOrNull(row::isTrackSelected)?.let(row::getTrackFormat) }
            if (format != null) {
                val bitDepth = when (format.pcmEncoding) {
                    C.ENCODING_PCM_8BIT -> 8
                    C.ENCODING_PCM_16BIT -> 16
                    C.ENCODING_PCM_24BIT -> 24
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                    else -> 0
                }
                val losslessHeader = format.initializationData.firstNotNullOfOrNull { AudioHeader.specification(it)?.takeIf(AudioSpecification::lossless) }
                // Only what the player measured from the media itself may confirm a resource; the catalogue
                // duration is at most a hint for estimating a bitrate and never evidence.
                val measuredDuration = player.duration.takeIf { it > 0 }
                val option = decodedQuality(stream?.audio, format.sampleMimeType,
                    format.sampleRate, losslessHeader?.bitsPerSample ?: bitDepth, format.bitrate,
                    measuredDuration ?: track.duration, format.channelCount)
                // From here on the resource is the confirmed one, so facts and quality acceptance
                // judge the real media rather than the tier its source claimed.
                val confirmationPending = if (option != null && stream != null && !stream.audio.verification.inspected) {
                    confirmDeclaredClaim(id, stream, option, format, losslessHeader?.bitsPerSample ?: bitDepth, measuredDuration)
                } else false
                snapshot = snapshot.resolved(origin, option)
                    .copy(resource = stream?.facts(option)?.let { facts ->
                        if (measuredDuration != null && complete)
                            facts.copy(durationMs = measuredDuration, durationEvidence = AudioHeader.DurationEvidence.Actual)
                        else facts
                    }, sourceFailure = stream?.previousFailures?.takeIf { it.isNotEmpty() }
                        ?.let { failures -> PlaybackResolutionFailure(failures).message })
                if (option != null && stream?.accepted?.contains(option.quality) == false &&
                    !confirmationPending && !sourceSwitch.active
                ) {
                    retryQuality(requireNotNull(item), stream, refresh = false) { player.playbackState == Player.STATE_READY }
                }
            } else {
                // A ready item already has a recording identity even when Media3 lacks codec details.
                val audio = stream?.audio?.takeIf { it.verified }
                snapshot = snapshot.resolved(origin, audio?.quality?.let {
                    DetectedQuality(it, audio.bitrate, audio.estimatedBitrate)
                }).copy(resource = stream?.facts())
            }
        }
        PlayerQuality.state.value = snapshot.copy(switching = sourceSwitch.owns(id))
        if (player.playbackState == Player.STATE_READY && id != null && track != null && !sourceSwitch.preparing) {
            val stream = resources.lookup(id)
            if (stream != null && !stream.audio.preview && !stream.origin.local && !stream.offline) {
                if (stream.origin.scriptId == null) authorizedOfficial = track.id to stream
            }
        }
    }

    private fun switchQuality(args: Bundle, selection: PlaybackSelection? = null,
        allowUnpinnedCustom: Boolean = false, requestContext: PlaybackRequestContext? = null): ListenableFuture<SessionResult> {
        val currentPreference = playbackPreference().withCommandOverrides(
            if (selection == null) args.getString("source-mode") else null,
            args.getBoolean("prefer-spatial").takeIf { args.containsKey("prefer-spatial") },
        )
        val customPin = (selection as? PlaybackSelection.Script)?.let(CustomSourcePin::from)
        val localKey = (selection as? PlaybackSelection.Platform)?.localKey
        if (selection != null && localKey == null && !currentPreference.sourceMode.allowsSelection(selection)) {
            return Futures.immediateFuture(qualityResult("所选音源不符合当前音源模式，请先调整模式"))
        }
        if (selection is PlaybackSelection.Script && customPin == null &&
            !(allowUnpinnedCustom && selection.token == null)) {
            return Futures.immediateFuture(qualityResult("自定义音源参数无效"))
        }
        val oldItem = player.currentMediaItem ?: return Futures.immediateFuture(qualityResult())
        if (oldItem.playbackIntent() == PlaybackIntent.Download && selection == null)
            return Futures.immediateFuture(qualityResult())
        if (sourceSwitch.active) return Futures.immediateFuture(qualityResult("正在切换播放来源"))
        val itemId = oldItem.playbackResourceId() ?: return Futures.immediateFuture(qualityResult())
        if (args.getString("item") != itemId) return Futures.immediateFuture(qualityResult())
        val track = oldItem.track() ?: return Futures.immediateFuture(qualityResult())
        val context = requestContext ?: PlaybackRequestContext(itemId, oldItem.queueSlotId(), UUID.randomUUID().toString())
        if (context.resourceId != itemId || context.queueSlotId != oldItem.queueSlotId()) {
            return Futures.immediateFuture(qualityResult())
        }
        invalidateRecovery()
        val oldStream = resources.lookup(itemId)
        val origin = oldStream?.origin ?: PlaybackOrigin(track, local = track.localUri != null)
        if (track.localUri != null || selection == null && player.playbackState != Player.STATE_READY && origin.scriptId == null) {
            return Futures.immediateFuture(qualityResult("音质偏好已保存，下次载入时生效"))
        }
        val exact = customPin?.quality ?: selection?.let { choice ->
            when (choice) {
                is PlaybackSelection.Platform -> choice.quality
                is PlaybackSelection.Script -> null
            }
        }
        val quality = exact ?: AudioQuality.fromWire(args.getString("quality"))
        val highest = exact == null && args.getBoolean("highest")
        val pluginTier = exact != null && selection is PlaybackSelection.Platform && PluginHub.isScript(selection.provider)
        val preference = currentPreference.copy(quality = quality, highest = highest, exact = customPin != null,
            preferSpatialAudio = !pluginTier && currentPreference.preferSpatialAudio)
        val oldQuality = PlayerQuality.state.value.served?.quality
        val selectedProvider = when (selection) {
            is PlaybackSelection.Platform -> selection.provider
            is PlaybackSelection.Script -> customPin?.platform ?: selection.provider
            null -> origin.customProvider ?: origin.track.playbackProvider
        }
        val revision = if (selection is PlaybackSelection.Script || selection == null && origin.scriptId != null) null
            else selectedProvider?.let(PlaybackStreams::accountRevision)
        val target = origin.track.playbackProvider ?: return Futures.immediateFuture(qualityResult())
        val result = SettableFuture.create<SessionResult>()
        var appliedTier: AudioQuality? = null
        var local: LocalSpatialReplacement? = null
        var trial: String? = null
        val transport = object : SourceSwitchTransport {
            override fun current(): SourceSwitchCursor? {
                val resource = player.currentMediaItem?.playbackResourceId() ?: return null
                return SourceSwitchCursor(resource, player.contentPosition.coerceAtLeast(0), player.playWhenReady,
                    player.playbackState == Player.STATE_READY)
            }

            override fun attachment(audio: ResolvedPlayback): SourceAttachment {
                val next = oldItem.withPlaybackResource(audio.origin.attempt)
                val id = requireNotNull(next.playbackResourceId())
                return SourceAttachment(id) { offset ->
                    // A selected stream has a new occurrence id. The resolver will bind its
                    // own context only after the source switch has validated the original slot.
                    trial = id
                    val reserved = local
                    if (reserved != null) resources.prepareLocalSpatialReplacement(id, reserved)
                    else resources.prepare(id, audio.copy(origin = audio.origin.copy(requestContext = null),
                        manual = selection != null))
                    val index = player.currentMediaItemIndex
                    player.stop()
                    loadReplacement(index, next, offset, playWhenReady = false)
                }
            }

            override fun restore(cursor: SourceSwitchCursor) {
                oldStream?.takeIf { recoverableSpatialResult { resources.validate(it) } != null }
                    ?.let { resources.prepare(itemId, it.copy(origin = it.origin.copy(requestContext = null))) }
                val index = player.currentMediaItemIndex
                if (player.currentMediaItem?.queueSlotId() != oldItem.queueSlotId()) return
                player.stop()
                loadReplacement(index, oldItem, cursor.position, cursor.playing)
            }

            override fun finish(playing: Boolean) { player.playWhenReady = playing }
        }
        switchApproval = context.takeIf { selection is PlaybackSelection.Script || origin.scriptId != null }
        sourceSwitch.start(itemId, transport, authority = selectedProvider.takeIf { revision != null }, find = { rejected ->
            if (localKey != null) {
                withContext(Dispatchers.IO) { local = resources.reserveLocal(track, localKey) }
                return@start requireNotNull(local).stream
            }
            val cached = sourceOptions.prepared(track, selection, preference)
            val resource = cached?.takeIf {
                rejected.variants.isEmpty() && (selection == null || sourceOptions.matchesSelection(track, selection, it)) &&
                    runCatching { resources.validate(it) }.isSuccess
            }
                ?: when (selection) {
                    is PlaybackSelection.Platform -> routing.official(track, selection.provider, preference, rejected,
                        requiredResourceIdentity = selection.resourceIdentity, requestContext = context)
                    is PlaybackSelection.Script -> {
                        val pin = customPin
                        if (pin != null) routing.custom(track, pin.sourceId, preference, pin.platform, pin.token,
                            pin.resourceDiscovery, requiredResourceIdentity = pin.resourceIdentity, requestContext = context)
                        else if (allowUnpinnedCustom && selection.token == null) routing.custom(track, selection.id,
                            preference, selection.provider, resourceDiscovery = selection.resourceDiscovery,
                            requiredResourceIdentity = selection.resourceIdentity, requestContext = context)
                        else throw TrackUnavailable("自定义音源参数无效")
                    }
                    null -> when {
                        origin.scriptId != null && preference.sourceMode == PlaybackSourceMode.Official ->
                            routing.official(track, target, preference, rejected, pinned = origin.track,
                                requestContext = context)
                        origin.scriptId != null -> routing.custom(track, origin.scriptId, preference, origin.customProvider,
                            origin.requestedToken.takeIf { preference.exact }, resourceDiscovery = origin.resourceDiscovery,
                            requestContext = context)
                        preference.sourceMode == PlaybackSourceMode.ThirdParty -> routing.resolve(track, preference,
                            alternates = library.preferences.getBoolean("alternate-streams", true),
                            requestContext = context)
                        // A quality change asks for new bytes, not the old asset's signed URL.
                        preference.sourceMode == PlaybackSourceMode.Automatic -> routing.resolve(track, preference,
                            alternates = library.preferences.getBoolean("alternate-streams", true),
                            retry = origin.copy(resourceIdentity = null), rejected = mapOf(origin to rejected), requestContext = context)
                        else -> routing.official(track, target, preference, rejected, pinned = origin.track,
                            requestContext = context)
                    }
                }
            if (exact != null && !exact.fulfilledBy(resource.audio.quality)) throw TrackUnavailable("该音质已不可用")
            resource
        }, validate = { stream ->
            if (!playbackPreference().sourceMode.allowsStream(stream)) throw TrackUnavailable("所选音源不符合当前音源模式")
            resources.validate(stream)
            if (revision != null && selectedProvider != null &&
                !revision.acceptsResolution(selectedProvider, PlaybackStreams.accountRevision(selectedProvider))) {
                throw TrackUnavailable("播放账号已切换")
            }
        }, unchanged = { stream ->
            stream.audio.quality == oldQuality && oldStream?.audio?.fileId != null &&
                oldStream.audio.fileId == stream.audio.fileId && origin == stream.origin
        }, attempted = { exact == null || exact.fulfilledBy(PlayerQuality.state.value.served?.quality) },
            retry = selection == null && exact == null && origin.scriptId == null,
            success = { stream ->
                switchApproval = null
                appliedTier = PlayerQuality.state.value.served?.quality ?: stream.audio.quality
                if (selection == null) downgradedQuality(PlayerQuality.state.value.served?.quality ?: stream.audio.quality, quality, highest)
                else "已切换到" + when {
                    stream.origin.local -> "已下载的文件"
                    stream.offline -> "播放缓存"
                    else -> sourceName(stream)
                }
            }, done = {
                local?.let { reservation ->
                    resources.releaseLocalSpatialReplacement(reservation)
                    trial?.takeUnless { id -> player.currentMediaItem?.playbackResourceId() == id }
                        ?.let(resources::releaseUncommittedLocalReplacement)
                }
                result.set(qualityResult(it, appliedTier))
                if (!playbackServiceDestroyed) handler.post(::retryPendingSpatialAdaptation)
            })
        return result
    }

    private fun officialGrant(track: Track, current: ResolvedPlayback?): ResolvedPlayback? {
        val known = if (current != null && current.origin.scriptId == null && !current.origin.local && !current.offline) {
            current
        } else authorizedOfficial?.takeIf { it.first == track.id }?.second
        return known?.takeIf { !it.audio.preview && runCatching { resources.validate(it) }.isSuccess }
    }

    private fun sourceName(stream: ResolvedPlayback): String =
        stream.origin.scriptId?.let { lx.find(it)?.name } ?: stream.origin.track.playbackProvider?.label.orEmpty()

    private fun probeSources(args: Bundle): ListenableFuture<SessionResult> {
        val item = player.currentMediaItem ?: return Futures.immediateFuture(qualityResult())
        val id = item.playbackResourceId() ?: return Futures.immediateFuture(qualityResult())
        val track = item.track() ?: return Futures.immediateFuture(qualityResult())
        if (id != args.getString("item") || track.localUri != null) return Futures.immediateFuture(qualityResult())
        val result = SettableFuture.create<SessionResult>()
        val detail = args.playbackSelection()
        val requestQuality = AudioQuality.parse(args.getString("request-tier"))
        val queryKey = playbackSourceProbeKey(id, args.getBoolean("platforms"), detail,
            args.getBoolean("detailed"), requestQuality, args.getLong("query-generation"))
        val probe = playbackScope.launch(CodaLogger.context(PlaybackSourceTraces.trace(queryKey)), start = CoroutineStart.LAZY) {
            try {
                val activePreference = playbackPreference()
                val stream = resources.lookup(id)
                val queryResponse = if (args.getBoolean("platforms")) {
                    PlaybackSourceQueryResponse(picker.inventory(track))
                } else if (detail != null && !activePreference.sourceMode.allowsSelection(detail)) {
                    PlaybackSourceQueryResponse(emptyList())
                } else {
                    val grant = officialGrant(track, stream)
                    val preference = requestQuality?.let { activePreference.copy(quality = it, highest = false,
                        exact = detail is PlaybackSelection.Script) } ?: activePreference
                    when (detail) {
                        is PlaybackSelection.Platform -> PlaybackSourceQueryResponse(
                            picker.platform(track, detail.provider, grant, preference, args.getBoolean("detailed"), requestQuality))
                        is PlaybackSelection.Script -> sourceOptions.inspectScriptSelection(track, detail, routing.customPlatforms(track))
                        null -> PlaybackSourceQueryResponse(emptyList())
                    }
                }
                if (player.currentMediaItem?.playbackResourceId() == id) {
                    result.set(SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
                        putParcelableArrayList("sources", ArrayList(queryResponse.options.map(PlaybackSourceOption::encode)))
                    }))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                CodaLogger.event(LogModule.SOURCE, "picker.query.failed", LogLevel.WARN, error = error)
                result.set(SessionResult(SessionError.ERROR_UNKNOWN))
            } finally {
                sourceProbes.removeIfSame(queryKey, coroutineContext[Job])
                if (!result.isDone) result.set(SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
                    putParcelableArrayList("sources", ArrayList<Bundle>())
                }))
            }
        }
        sourceProbes.replace(queryKey, probe)
        probe.start()
        result.addListener({ if (result.isCancelled) probe.cancel() }, Runnable::run)
        return result
    }

    private fun loadReplacement(index: Int, item: MediaItem, position: Long, playWhenReady: Boolean) {
        if (playbackServiceDestroyed || index !in 0 until player.mediaItemCount ||
            player.getMediaItemAt(index).queueSlotId() != item.queueSlotId()) return
        applyPlaybackReplacement(
            replace = { queue.replaceResource(index, item) },
            seek = { player.seekTo(index, position) },
            setPlayWhenReady = { player.playWhenReady = playWhenReady },
            prepare = { player.prepare() },
        )
    }

    private fun qualityResult(notice: String? = null, applied: AudioQuality? = null): SessionResult =
        SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
            notice?.let { putString("notice", it) }
            applied?.let { putString("applied-tier", it.wire) }
        })

    private fun downgradedQuality(actual: AudioQuality?, requested: AudioQuality, highest: Boolean): String? =
        if (actual != null && actual.preferenceGroup != requested.preferenceGroup && !highest) "当前可播放音质为${actual.label}" else null

    private fun isAudioFormatError(error: ExoPlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> true
        else -> false
    }

    private fun retryQuality(
        item: MediaItem, stream: ResolvedPlayback, refresh: Boolean,
        resume: Boolean? = null, pluginStatus: Int? = null, stillCurrent: () -> Boolean,
    ): Boolean {
        if (!runtimeReady) return false
        val track = item.track() ?: return false
        val id = item.playbackResourceId() ?: return false
        if (track.localUri != null || stream.audio.preview) return false
        val prior = streamRecovery.get(id) ?: StreamRecovery()
        val recovery = if (pluginStatus == null) prior.afterFailure(stream, refresh)
            else prior.afterPluginHttpFailure(stream, pluginStatus)
        if (recovery == null && pluginStatus == null) return false
        if (::resolutionScheduler.isInitialized) resolutionScheduler.invalidateFailed(stream)
        if (recovery == null) return false
        if (!recovery.refreshAddress) stream.cacheKey?.let { key -> playbackScope.launch(Dispatchers.IO) { audioCache.discard(key) } }
        replaceForRecovery(item, recovery.state, PlaybackAttempt.Refresh, stillCurrent, resume)
        return true
    }

    private fun replaceForRecovery(item: MediaItem, state: StreamRecovery, attempt: PlaybackAttempt,
        stillCurrent: () -> Boolean, resume: Boolean? = null,
    ) {
        invalidateRecovery()
        val generation = recoveryGeneration
        handler.post {
            if (generation != recoveryGeneration || !stillCurrent() ||
                sourceSwitch.owns(player.currentMediaItem?.playbackResourceId())) {
                return@post
            }
            val failedIndex = queue.indexOf(item.queueSlotId())
            if (failedIndex < 0 || player.getMediaItemAt(failedIndex).playbackResourceId() != item.playbackResourceId()) {
                return@post
            }
            val currentIndex = player.currentMediaItemIndex
            val replacement = item.withPlaybackResource(attempt)
            streamRecovery.put(requireNotNull(replacement.playbackResourceId()), state)
            val position = if (attempt == PlaybackAttempt.Preview && failedIndex == currentIndex) 0L else player.contentPosition
            applyPlaybackReplacement(
                replace = { queue.replaceResource(failedIndex, replacement) },
                seek = { player.seekTo(currentIndex, position.coerceAtLeast(0)) },
                setPlayWhenReady = { resume?.let { player.playWhenReady = it } },
                prepare = { player.prepare() },
            )
        }
    }

    private fun recoverShortMedia(item: MediaItem, stream: ResolvedPlayback) {
        val id = item.playbackResourceId() ?: return
        if (blockedShortMedia.get(id) == true) return
        blockedShortMedia.put(id, true)
        PlaybackFailures.set(id, "该地址仅提供试听或时长不符，正在查找完整音频")
        val wanted = player.playWhenReady
        player.pause()
        retryQuality(item, stream, refresh = false, resume = wanted) { player.currentMediaItem?.playbackResourceId() == id }
    }

    private fun recoverPlayback(error: ExoPlaybackException) {
        if (!runtimeReady) return
        val currentIndex = player.currentMediaItemIndex
        val currentItem = player.currentMediaItem ?: return
        val timeline = player.currentTimeline
        val failedPeriod = error.mediaPeriodId?.periodUid?.let(timeline::getIndexOfPeriod) ?: C.INDEX_UNSET
        val failedIndex = if (failedPeriod == C.INDEX_UNSET) currentIndex
        else timeline.getPeriod(failedPeriod, Timeline.Period()).windowIndex
        if (failedIndex !in 0 until player.mediaItemCount) return
        val failedItem = player.getMediaItemAt(failedIndex)
        if (failedItem.playbackIntent() == PlaybackIntent.Download) return
        val track = failedItem.track() ?: return
        val uri = failedItem.localConfiguration?.uri?.takeIf { it.scheme in platformSchemes } ?: return
        fun stillCurrent() = player.playerError === error &&
            player.currentMediaItem?.playbackResourceId() == currentItem.playbackResourceId()
        val id = failedItem.playbackResourceId() ?: return
        val stream = resources.lookup(id)
        val status = stream?.audio?.pluginMedia?.onPlayerError(error, id)
        if (stream != null && retryQuality(failedItem, stream, refresh = !isAudioFormatError(error),
                pluginStatus = status, stillCurrent = ::stillCurrent)) return
        if (status != null) return // Do not re-enter the generic unresolved-source retry loop.
        val prior = streamRecovery.get(id) ?: StreamRecovery()
        val reason = error.takeIf { it.type == ExoPlaybackException.TYPE_SOURCE }?.sourceException
        val kind = classifyPlaybackFailure(reason)
        val next = nextRecoveryAttempt(uri.playbackAttempt(), prior, reason,
            playbackPreference().sourceMode, track.canPlayOfficialPreview(),
            track.playbackProvider?.label) ?: return
        val state = if (kind.transient && next != PlaybackAttempt.Preview)
            prior.copy(transientRetries = prior.transientRetries + 1)
        else prior.copy(retriedUnresolved = true)
        // Preserve the user's play intent across the automatic retry; the old error is cleared on success.
        val resume = player.playWhenReady
        if (next == PlaybackAttempt.Preview) {
            replaceForRecovery(failedItem, state, next, ::stillCurrent, resume)
        } else {
            invalidateRecovery()
            val generation = recoveryGeneration
            val retry = Runnable {
                if (generation != recoveryGeneration) return@Runnable
                delayedRecovery = null
                if (stillCurrent()) replaceForRecovery(failedItem, state, next, ::stillCurrent, recoveryRequested)
                else invalidateRecovery()
            }
            delayedRecovery = retry
            recoveringResource = currentItem.playbackResourceId()
            recoveryRequested = resume
            queue.refreshTransport()
            handler.postDelayed(retry, playbackRetryDelayMs(prior.transientRetries, kind, reason))
        }
    }

    // The legacy browser binder initially uses an anonymous placeholder. onConnect checks the
    // actual identity. Direct service starts must also match the app-created PendingIntent URI.
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        // onBind uses a synthetic client. No grant is made until onConnect sees the Binder caller.
        val target = session?.takeIf {
            controllerInfo.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
                controllerInfo.uid < 0 && controllerInfo.packageName == MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME ||
                accessFor(it, controllerInfo) != MediaAccess.Denied
        }
        CarDiagnostics.record("session", if (target == null) SessionError.ERROR_PERMISSION_DENIED else 0,
            client = controllerInfo)
        return target
    }

    override fun onBind(intent: Intent?): android.os.IBinder? {
        if (!::callback.isInitialized) return null
        val legacy = intent?.action == android.service.media.MediaBrowserService.SERVICE_INTERFACE
        val stage = if (legacy) "bind.legacy" else "bind.media3"
        return try {
            super.onBind(intent).also {
                CarDiagnostics.record(stage, if (it == null) SessionError.ERROR_NOT_SUPPORTED else 0)
            }
        } catch (error: RuntimeException) {
            CarDiagnostics.record(stage, SessionError.ERROR_UNKNOWN, error)
            throw error
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (::callback.isInitialized && intent?.action == android.service.media.MediaBrowserService.SERVICE_INTERFACE) {
            callback.legacyUnbound()
        }
        return super.onUnbind(intent)
    }

    private fun satisfyRecoveryForegroundStartIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val started = runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(RECOVERY_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(RECOVERY_CHANNEL_ID, "播放恢复", NotificationManager.IMPORTANCE_LOW),
                )
            }
            val notification = NotificationCompat.Builder(this, RECOVERY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_coda_music)
                .setContentTitle("正在恢复播放服务")
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    RECOVERY_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(RECOVERY_NOTIFICATION_ID, notification)
            }
        }.isSuccess
        if (started) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::callback.isInitialized) {
            satisfyRecoveryForegroundStartIfNeeded()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val action = intent?.action
        val control = action == Intent.ACTION_MEDIA_BUTTON || action == "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION"
        val accepted = !control || session?.let { intent?.isSessionAction(it.id) } == true
        if (control) CarDiagnostics.record("service.command", if (accepted) 0 else SessionError.ERROR_PERMISSION_DENIED)
        if (control && accepted) session?.let(::addSession)
        // Let Media3 retire an unsolicited foreground start through its built-in rejection
        // path. A bare, component-less action produces an untrusted fallback controller.
        return super.onStartCommand(if (accepted) intent else Intent(Intent.ACTION_MEDIA_BUTTON), flags, startId)
    }

    private fun setAudioMix(shareAudio: Boolean) {
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            !shareAudio,
        )
    }

    private inner class SessionCallback : CarSession(
        this@PlaybackService, player, queue, playbackScope, library,
        awaitQueue = { queueRestoreJob?.join() },
        ready = {
            queueRestoreJob?.join()
            runtimeBootstrapJob?.join()
            if (!runtimeReady || playbackServiceDestroyed) throw IOException("播放服务尚未就绪")
        },
        runtimeAvailable = { runtimeReady },
        hasCustomDownloads = { runtimeReady && lx.sources.value.any(CustomAudioSource::enabled) },
    ) {
        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (command.customAction in setOf(TRASH_ACTION, FAVORITE_ACTION, SHUFFLE_ACTION, REPEAT_ACTION, DESKTOP_ACTION)) {
                return super.onCustomCommand(session, controller, command, args)
            }
            if (accessFor(session, controller) != MediaAccess.App) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            if (!runtimeReady && playbackRuntimeRequiredForCommand(command.customAction, args.getString("action"))) {
                return Futures.immediateFuture(runtimeUnavailableResult())
            }
            when (command.customAction) {
                CODA_CONNECT_SWITCH_TV -> {
                    val deviceId = args.getString("deviceId")?.trim().orEmpty()
                    val tv = (application as? CodaApplication)?.tvRemote?.savedTvs?.value
                        ?.firstOrNull { it.deviceId == deviceId }
                        ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    connectController.switchToTv(tv, followExisting = args.getBoolean("followExisting"))
                }
                CODA_CONNECT_SWITCH_LOCAL -> {
                    val source = args.getString("deviceId")?.let { id ->
                        (application as? CodaApplication)?.tvRemote?.savedTvs?.value?.firstOrNull { it.deviceId == id }
                            ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    }
                    connectController.switchToLocal(source)
                }
                CODA_CONNECT_DISCONNECT -> connectController.disconnectRemote()
                CODA_CONNECT_VOLUME -> {
                    if (!isConnectRemote()) return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                    connectController.setRemoteVolume(args.getFloat("level", 0.5f))
                }
                SWITCH_AUDIO_QUALITY -> {
                    if (isConnectRemote()) return Futures.immediateFuture(qualityResult("当前正在电视播放，音源由电视端解析"))
                    return switchQuality(args)
                }
                SWITCH_PLAYBACK_SOURCE -> {
                    if (isConnectRemote()) return Futures.immediateFuture(qualityResult("当前正在电视播放，音源由电视端解析"))
                    val selection = args.playbackSelection() ?: return Futures.immediateFuture(qualityResult("音源参数无效"))
                    return switchQuality(args, selection)
                }
                PROBE_PLAYBACK_SOURCES -> {
                    if (isConnectRemote()) return Futures.immediateFuture(qualityResult("当前正在电视播放，音源由电视端解析"))
                    return probeSources(args)
                }
                EDIT_PLAYBACK_QUEUE -> if (!editQueue(args)) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
                PLAYBACK_HANDOFF -> return handoffQueue(args)
                SLEEP_TIMER -> if (!sleepTimer.schedule(args)) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
                MIX_AUDIO -> {
                    val enabled = args.getBoolean("enabled")
                    setAudioMix(enabled)
                    library.preferences.edit().putBoolean(MIX_AUDIO, enabled).apply()
                }
                else -> return super.onCustomCommand(session, controller, command, args)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            if (accessFor(mediaSession, controller) != MediaAccess.App) {
                return Futures.immediateFailedFuture(SecurityException("仅应用内可编辑队列"))
            }
            // Snapshot player-owned data on its looper. JSON, local lookup and building
            // per-occurrence metadata must not block audio events or the UI thread.
            val existing = if (isConnectRemote()) PlayerQueue.state.value.slots else queue.capture().arrangement.slots
            val incoming = mediaItems.toList()
            return playbackScope.mediaFuture {
                withContext(Dispatchers.Default) {
                    val knownSlots = existing.mapTo(HashSet(existing.size + incoming.size), QueueSlot::id)
                    val requests = ArrayList<MediaItem>(incoming.size)
                    val tracks = ArrayList<Track>(incoming.size)
                    for (item in incoming) {
                        ensureActive()
                        val track = item.track() ?: continue
                        requests.add(item)
                        tracks.add(track)
                    }
                    val resolved = if (tracks.any { it.localUri != null }) {
                        withContext(Dispatchers.IO) { localMusic.resolve(tracks) }
                    } else tracks
                    MutableList(requests.size) { index ->
                        ensureActive()
                        val item = requests[index]
                        val slot = item.queueSlotId()?.takeIf { HandoffCodec.uuid(it) && knownSlots.add(it) }
                        val extras = item.mediaMetadata.extras
                        resolved[index].mediaItem(PlaybackAttempt.Official, extras?.getLong(PLAYBACK_SOURCE_ID) ?: 0,
                            item.playbackIntent(), slot ?: QueueSlot.newId(), extras?.getString(OFFLINE_SCOPE_KEY),
                            item.radioState())
                    }
                }
            }
        }
    }

    private fun editQueue(args: Bundle): Boolean {
        if (isConnectRemote()) return connectController.editRemoteQueue(args)
        return when (val action = args.getString("action")) {
            "next", "append" -> args.getString("track")?.let { encoded ->
                runCatching { Track.fromJson(JSONObject(encoded)) }.getOrNull()
            }?.let { track ->
                queue.insert(track, playbackIntent(args.getString("intent")), next = action == "next", offlineScope = args.getString(OFFLINE_SCOPE_KEY))
                true
            } ?: false
            "move" -> queue.move(QueueMove(args.getLong("generation", -1), args.getString("from").orEmpty(),
                args.getString("to").orEmpty(), args.getString("current")))
            "select" -> args.getString("slot")?.let(queue::seek) ?: false
            "remove" -> args.getString("slot")?.let(queue::remove) ?: false
            "clear-upcoming" -> queue.clearUpcoming()
            "drop-provider" -> MusicProvider.decode(args.getString("provider"))
                ?.let(queue::dropProvider) ?: false
            "retry" -> {
                val item = player.currentMediaItem
                if (item != null && player.playerError != null && item.playbackResourceId() == args.getString("resource")) {
                    val online = item.track()?.localUri == null
                    val id = item.playbackResourceId()
                    val stream = id?.let(resources::lookup)
                    if (online && stream != null) streamRecovery.remove(id)
                    val recovered = online && stream != null && retryQuality(item, stream,
                        refresh = stream.origin.scriptId == null, resume = true) {
                        player.currentMediaItem?.playbackResourceId() == id
                    }
                    if (online && !recovered) {
                        val position = if (item.mediaMetadata.extras?.getBoolean(PREVIEW_KEY) == true) 0L else player.contentPosition
                        loadReplacement(player.currentMediaItemIndex, item.withPlaybackResource(PlaybackAttempt.Official), position, true)
                    } else if (!online) {
                        player.prepare()
                        player.play()
                    }
                    true
                } else false
            }
            else -> false
        }
    }

    private fun handoffQueue(args: Bundle): ListenableFuture<SessionResult> {
        val account = args.getLong("account")
        if (account <= 0 || handoffAccountId() != account) {
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED,
                Bundle().apply { putString("notice", "同步账号已切换") }))
        }
        val sync = PlaybackSync(this)
        val result = SettableFuture.create<SessionResult>()
        val job = playbackScope.launch {
            try {
                val payload = args.getString("offer")
                if (payload == null) {
                    queueRestoreJob?.join()
                    if (result.isCancelled || playbackServiceDestroyed) return@launch
                    if (handoffAccountId() != account) throw IOException("同步账号已切换")
                    val snapshot = queue.capture()
                    if (player.currentMediaItem?.mediaMetadata?.extras?.getBoolean(PREVIEW_KEY) == true) {
                        throw IOException("试听歌曲无法共享进度")
                    }
                    runInterruptible(Dispatchers.IO) { sync.publish(account, snapshot) }
                } else {
                    val request = args.getString("resumeRequest")
                    val revision = queue.handoffRevision
                    val snapshot = queue.capture()
                    val directory = library.preferences.getString("sync-directory", null)
                    val accounts = PlaybackAccounts.updates.value
                    fun sources() = HandoffSources.capture(library.preferences, playbackPreference().sourceMode, lx)
                    fun checkRequest() {
                        if (result.isCancelled || playbackServiceDestroyed || !PlaybackQueueControls.isCurrentResume(request)) {
                            throw CancellationException("接续请求已取消")
                        }
                        if (directory == null || directory != library.preferences.getString("sync-directory", null) ||
                            handoffAccountId() != account || PlaybackAccounts.updates.value != accounts ||
                            queue.handoffRevision != revision || sourceSwitch.active) {
                            throw IOException("同步目录、账号或播放状态已变化，请重新接续")
                        }
                    }
                    checkRequest()
                    val available = sources()
                    val offer = HandoffCodec.parseOffer(JSONObject(payload), args.getString("device").orEmpty(), account)
                        ?: throw IOException("播放接续数据无效")
                    val (incoming, items) = runInterruptible(Dispatchers.IO) {
                        val checkpoint = sync.load(offer)
                        available.validate(checkpoint)
                        checkpoint to checkpoint.arrangement.slots.map(QueueSlot::toMediaItem)
                    }
                    checkRequest()
                    val latest = queue.capture()
                    if (sources() != available || latest.currentId != snapshot.currentId ||
                        latest.arrangement != snapshot.arrangement || latest.repeat != snapshot.repeat) {
                        throw IOException("播放来源或待播队列已变化，请重新接续")
                    }
                    queue.apply(incoming, startPlayback = true, preparedItems = items)
                }
                result.set(SessionResult(SessionResult.RESULT_SUCCESS))
            } catch (cancelled: CancellationException) {
                result.cancel(false)
                throw cancelled
            } catch (error: Exception) {
                result.set(SessionResult(SessionError.ERROR_BAD_VALUE,
                    Bundle().apply { putString("notice", error.localizedMessage ?: "播放接续失败") }))
            }
        }
        result.addListener({ if (result.isCancelled) job.cancel() }, Runnable::run)
        return result
    }

    private fun <T> runOnMainSync(default: T, timeoutMs: Long = 3_000L, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrDefault(default)
        var out = default
        val latch = java.util.concurrent.CountDownLatch(1)
        handler.post {
            out = runCatching(block).getOrDefault(default)
            latch.countDown()
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return out
    }

    private fun createConnectLocalHost(): CodaConnectLocalHost = object : CodaConnectLocalHost {
        override fun captureLocalPlayback(): LocalPlaybackSnapshot {
            val item = player.currentMediaItem
            val pending = queue.pendingIntent(item?.playbackResourceId())
            val requested = PlaybackTransport.read(player, pending).requested
            val preview = item?.mediaMetadata?.extras?.getBoolean(PREVIEW_KEY) == true
            return LocalPlaybackSnapshot(
                checkpoint = queue.capture(),
                isPlayingOrRequested = requested,
                isPreview = preview,
            )
        }

        override fun pauseLocalForHandoff() {
            autoMix?.reset()
            invalidateRecovery()
            player.pause()
        }

        override fun resumeLocalAfterFailedCommit() {
            if (player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null) player.prepare()
            player.play()
        }

        override fun activateRemotePlayer(remotePlayer: CodaConnectRemotePlayer) {
            autoMix?.reset()
            queue.publishingEnabled = false
            PlaybackDeck.attach(remotePlayer) { null }
            session?.setPlayer(remotePlayer)
            callback.attachDeck(remotePlayer)
            publisher?.attachDeck()
        }

        override fun activateLocalPlayer() {
            queue.publishingEnabled = true
            PlaybackDeck.attach(player, queue.pendingIntent)
            session?.setPlayer(queue.sessionPlayer)
            callback.attachDeck(player)
            publisher?.attachDeck()
            queue.publish()
        }

        override fun publishRemoteQueue(slots: List<QueueSlot>, currentId: String?) {
            PlayerQueue.publish(slots, currentId)
        }

        override suspend fun prepareLocalForReturn(checkpoint: QueueCheckpoint): LocalPrepareResult {
            queueRestoreJob?.join()
            runtimeBootstrapJob?.join()
            if (!runtimeReady || playbackServiceDestroyed) {
                return LocalPrepareResult.Failed("手机播放服务尚未就绪，电视将继续播放")
            }
            val targetSlot = checkpoint.arrangement.slots.firstOrNull { it.id == checkpoint.currentId }
                ?: return LocalPrepareResult.Failed("待接续曲目无效，电视将继续播放")
            val wireSlot = ConnectSlotWire.fromQueueSlot(targetSlot)
            val verification = verifyConnectTrackCompatibility(
                slot = wireSlot,
                deviceLabel = "手机端",
                preferences = library.preferences,
                preference = playbackPreference(),
                lx = lx,
                scheduler = resolutionScheduler,
                resources = resources,
            )
            if (verification is TvTrackVerification.Failed) {
                return LocalPrepareResult.Failed(verification.failure.message)
            }
            val ready = verification as TvTrackVerification.Ready
            val backup = captureLocalPlayback()
            val preparedItems = withContext(Dispatchers.Default) {
                checkpoint.arrangement.slots.map(QueueSlot::toMediaItem)
            }
            val targetIdx = checkpoint.arrangement.slots.indexOfFirst { it.id == checkpoint.currentId }
            val targetResourceId = preparedItems.getOrNull(targetIdx)?.playbackResourceId()
            if (targetResourceId != null) {
                ready.prepareResource?.invoke(targetResourceId)
            }
            withContext(Dispatchers.Main.immediate) {
                autoMix?.reset()
                invalidateRecovery()
                queue.apply(checkpoint, startPlayback = false, preparedItems = preparedItems)
                player.playWhenReady = false
                player.prepare()
            }
            val bufferedReady = awaitExoPlayerReadyOnMain(player)
            if (!bufferedReady) {
                withContext(Dispatchers.Main.immediate) {
                    player.pause()
                    player.stop()
                    queue.apply(backup.checkpoint, startPlayback = backup.isPlayingOrRequested)
                }
                return LocalPrepareResult.Failed("手机端音频准备失败，电视将继续播放")
            }
            return LocalPrepareResult.Ready(
                applyOnMain = { pausedPositionMs, startPlaying ->
                    val clamped = pausedPositionMs.coerceAtLeast(0L)
                    if (player.currentMediaItemIndex >= 0) {
                        player.seekTo(player.currentMediaItemIndex, clamped)
                    } else {
                        player.seekTo(clamped)
                    }
                    if (startPlaying) {
                        if (player.playbackState == Player.STATE_IDLE) player.prepare()
                        player.play()
                    } else {
                        player.pause()
                    }
                },
                rollbackOnMain = {
                    player.pause()
                    player.stop()
                    queue.apply(backup.checkpoint, startPlayback = backup.isPlayingOrRequested)
                },
            )
        }
    }

    private fun createTvConnectBackend(): TvConnectPlaybackBackend = object : TvConnectPlaybackBackend {
        override fun captureSnapshot(): TvPlaybackRuntimeSnapshot = runOnMainSync(TvPlaybackRuntimeSnapshot()) {
            val checkpoint = queue.capture()
            val item = player.currentMediaItem
            val pending = queue.pendingIntent(item?.playbackResourceId())
            val transport = PlaybackTransport.read(player, pending)
            val duration = player.duration.takeIf { it > 0L }
                ?: item?.mediaMetadata?.durationMs?.takeIf { it > 0L }
                ?: item?.track()?.duration?.takeIf { it > 0L }
                ?: 0L
            val quality = PlayerQuality.state.value
                .takeIf { it.trackId == item?.track()?.id }
                ?.served?.quality?.label.orEmpty()
            TvPlaybackRuntimeSnapshot(
                checkpoint = checkpoint,
                queueGeneration = PlayerQueue.state.value.generation,
                playing = transport.requested,
                buffering = transport == PlaybackTransport.Buffering,
                playbackState = player.playbackState,
                durationMs = duration,
                qualityLabel = quality,
            )
        }

        override suspend fun verifyAndResolveTrack(slot: ConnectSlotWire): TvTrackVerification {
            queueRestoreJob?.join()
            runtimeBootstrapJob?.join()
            if (!runtimeReady || playbackServiceDestroyed) {
                return TvTrackVerification.Failed(
                    TvTrackVerificationFailure(ConnectErrorReason.TV_NOT_READY, "电视播放服务尚未就绪"),
                )
            }
            return verifyConnectTrackCompatibility(
                slot = slot,
                deviceLabel = "电视端",
                preferences = library.preferences,
                preference = playbackPreference(),
                lx = lx,
                scheduler = resolutionScheduler,
                resources = resources,
            )
        }

        override fun applyHandoffCheckpoint(
            checkpoint: QueueCheckpoint,
            startPlayback: Boolean,
            prepareTargetResource: ((String) -> Unit)?,
        ): TvPlaybackRuntimeSnapshot {
            val preparedItems = checkpoint.arrangement.slots.map(QueueSlot::toMediaItem)
            val targetIndex = checkpoint.arrangement.slots.indexOfFirst { it.id == checkpoint.currentId }
            val targetResourceId = preparedItems.getOrNull(targetIndex)?.playbackResourceId()
            if (targetResourceId != null) {
                prepareTargetResource?.invoke(targetResourceId)
            }
            return runOnMainSync(TvPlaybackRuntimeSnapshot()) {
                autoMix?.reset()
                invalidateRecovery()
                queue.apply(checkpoint, startPlayback = startPlayback, preparedItems = preparedItems)
                if (!startPlayback) {
                    player.pause()
                }
                queue.publish()
                captureSnapshot()
            }
        }

        override fun executePlaybackCommand(action: String, params: JSONObject): Boolean = runOnMainSync(false) {
            // Do not pause a different track (or undo a user's pause) after a slow prepare.
            if (params.has("expectedSlotId")) {
                val item = player.currentMediaItem
                val playing = PlaybackTransport.read(player, queue.pendingIntent(item?.playbackResourceId())).requested
                if (queue.capture().currentId != params.optString("expectedSlotId") ||
                    (params.has("expectedPlaying") && playing != params.optBoolean("expectedPlaying"))) return@runOnMainSync false
            }
            when (action) {
                "play" -> {
                    if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                    if (player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null) player.prepare()
                    player.play()
                    true
                }
                "pause" -> {
                    player.pause()
                    true
                }
                "toggle" -> {
                    val requested = PlaybackTransport.read(player, queue.pendingIntent(player.currentMediaItem?.playbackResourceId())).requested
                    if (requested) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                        if (player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null) player.prepare()
                        player.play()
                    }
                    true
                }
                "seek" -> {
                    val ms = params.optLong("positionMs", -1L)
                    if (ms < 0L) false else {
                        val idx = player.currentMediaItemIndex
                        if (idx >= 0) player.seekTo(idx, ms) else player.seekTo(ms)
                        true
                    }
                }
                "next" -> {
                    player.seekToNextMediaItem()
                    true
                }
                "previous" -> {
                    player.seekToPrevious()
                    true
                }
                "shuffle" -> {
                    val target = if (params.has("enabled")) params.optBoolean("enabled")
                    else !queue.sessionPlayer.shuffleModeEnabled
                    queue.sessionPlayer.shuffleModeEnabled = target
                    true
                }
                "repeat" -> {
                    val target = if (params.has("repeatMode")) params.optInt("repeatMode")
                    else nextRepeatMode(queue.sessionPlayer.repeatMode)
                    queue.sessionPlayer.repeatMode = target
                    true
                }
                "insert_next", "append" -> {
                    val trackJson = params.optJSONObject("track") ?: return@runOnMainSync false
                    val track = runCatching { Track.fromJson(trackJson) }.getOrNull() ?: return@runOnMainSync false
                    queue.insert(sanitizeTrackForConnectWire(track), PlaybackIntent.Normal, next = action == "insert_next")
                    true
                }
                "select_slot" -> {
                    val slotId = params.optString("slotId", "").trim()
                    slotId.isNotEmpty() && queue.seek(slotId)
                }
                "move_slot" -> {
                    val from = params.optInt("from", -1)
                    val to = params.optInt("to", -1)
                    val expected = params.optString("slotId", "")
                    val snap = queue.snapshot()
                    val move = snap.takeIf { expected.isEmpty() || it.slots.getOrNull(from)?.id == expected }?.move(from, to)
                    move != null && queue.move(move)
                }
                "remove_slot" -> {
                    val slotId = params.optString("slotId", "").trim()
                    slotId.isNotEmpty() && queue.remove(slotId)
                }
                "clear_upcoming" -> queue.clearUpcoming()
                else -> false
            }
        }
    }

    override fun onDestroy() {
        CarDiagnostics.record("service.destroy")
        playbackServiceDestroyed = true
        tvConnectBackend?.let { backend ->
            (application as? CodaApplication)?.tvConnect?.connectHost?.detachBackend(backend)
        }
        tvConnectBackend = null
        if (::connectController.isInitialized) {
            PlaybackDeck.detach(connectController.remotePlayer)
            connectController.close()
        }
        CodaConnectRouter.reset()
        PlayerQueue.listening.reset()
        if (::player.isInitialized) {
            sampleListening()
            listening.finish()
            if (::serviceEvents.isInitialized) player.removeListener(serviceEvents)
            PlaybackDeck.detach(player)
        }
        desktopLyrics?.close()
        desktopLyrics = null
        bluetoothLyrics?.close()
        bluetoothLyrics = null
        publisher?.close()
        publisher = null
        if (::callback.isInitialized) callback.close()
        if (::library.isInitialized) library.preferences.unregisterOnSharedPreferenceChangeListener(mixPreferences)
        autoMix?.close()
        loudness.close()
        queueRestoreJob?.cancel()
        invalidateRecovery()
        if (::queuePrefetcher.isInitialized) queuePrefetcher.cancel()
        if (::resolutionScheduler.isInitialized) resolutionScheduler.close()
        spatialAdaptationJob?.cancel()
        sourceSwitch.close()
        sourceProbes.cancelAll()
        runtimeBootstrapJob?.cancel()
        deferredRuntimeSource.cancel()
        playbackScope.cancel()
        if (::routes.isInitialized) routes.close()
        PlayerQuality.state.value = PlaybackQualityState()
        scriptHistory?.close()
        scriptHistory = null
        handler.removeCallbacksAndMessages(null)
        sleepTimer.close()
        if (::queue.isInitialized) {
            (application as? CodaApplication)?.vehicle?.playback?.detach(queue)
            queue.close()
        }
        session?.release()
        session = null
        if (::player.isInitialized) player.release()
        PlaybackPerformance.reset()
        PlaybackTimeline.clear()
        val hasResources = ::resources.isInitialized
        if (hasResources) resources.close()
        spectrum?.close()
        val releaseScope = leaseReleaseScope
        if (hasResources) {
            releaseScope.launch { releaseScope.cancel() }
        } else {
            releaseScope.cancel()
        }
        super.onDestroy()
    }

    private companion object {
        const val RECOVERY_CHANNEL_ID = "coda-playback-recovery"
        const val RECOVERY_NOTIFICATION_ID = 2901
    }
}
