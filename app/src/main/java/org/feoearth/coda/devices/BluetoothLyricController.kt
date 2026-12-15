// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Prefer the foreground selection, including manual imports, refreshes and interim results.
 * Playback can also start from a widget or Auto with no phone UI. In that case a passive
 * resolver follows the same permission and recording rules without writing either cache. */
internal fun bluetoothLyricDocuments(
    request: LyricRequest,
    resolver: () -> LyricResolver,
): Flow<LyricDocument?> = channelFlow {
    PlaybackLyricDocuments.current
        .map { it?.takeIf { selected -> selected.key == request.cacheKey } }
        .distinctUntilChanged()
        .collectLatest { selected ->
            if (selected != null) {
                trySend(selected.document)
                return@collectLatest
            }
            // Allow the MediaController to receive and bind this transition first.
            delay(150L)
            try {
                val result = resolver().resolve(request, false) { trySend(it.document) }
                trySend(result.selection?.document)
                if (result.failed) CodaLogger.event(LogModule.BLUETOOTH, "lyrics.unavailable", LogLevel.WARN)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                trySend(null)
                CodaLogger.event(LogModule.BLUETOOTH, "lyrics.failed", LogLevel.WARN)
            }
        }
}.conflate().distinctUntilChanged { old, next -> old === next }.flowOn(Dispatchers.IO)

/** All player access and publication stay on the service's player looper. No ticker runs
 * when disabled, disconnected, paused, or without another line boundary to display. */
@MainThread
internal class BluetoothLyricController(
    context: Context,
    private val preferences: SharedPreferences,
    parent: CoroutineScope,
    private val player: () -> Player,
    publish: (BluetoothLyricOverlay?) -> Unit,
) {
    private val vehicle = (context.applicationContext as? CodaApplication)?.vehicle
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val handler = Handler(player().applicationLooper)
    private val tick = Runnable { display() }
    private val publisher = BluetoothLyricPublisher(publish)
    private var qualityWatch: Job? = null
    private var routeKey: String? = null
    private var binding: Binding? = null

    private class Binding(val resource: String, val recording: LyricRecording) {
        var loading: Job? = null
        var labels: BluetoothSongLabels? = null
        var timeline: BluetoothLyricTimeline? = null
        var songOffsetMs = 0L
    }

    private val passiveResolver by lazy {
        val app = context.applicationContext
        LyricRepository(ProviderLyricGateway(AmllLyrics(AmllStorage.forCache(app.cacheDir))), LyricCache(File(app.filesDir, "lyrics"), readOnly = true),
            LocalLyrics(app)::available, connected = LyricConnectivity(app)::connected,
            offlineLyrics = OfflineMetadataStore.obtain(app)::peekLyrics,
            // A download joining a passive read must still run its own cache write.
            flights = LyricFlights())
    }

    private val preferenceChange = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val active = binding ?: return@OnSharedPreferenceChangeListener
        if (key != null && !key.startsWith("lyric-")) return@OnSharedPreferenceChangeListener
        val id = active.recording.storageId
        when (key) {
            "lyric-offset:$id" -> {
                active.songOffsetMs = offset(id)
                display()
            }
            null, "lyric-sidecar-folder", "lyric-local-online", "lyric-source:$id", "lyric-match:$id" -> {
                release()
                refresh()
            }
        }
    }

    init {
        BluetoothLyrics.attach(context)
        scope.launch { BluetoothLyrics.state.collect { refresh() } }
        scope.launch { BluetoothLyrics.route.collect { refresh() } }
        // AVRCP and Android Auto share the platform session. A verified Auto host
        // must see the original media fields until its last connection is gone.
        scope.launch { AndroidAutoSettings.connected.collect { refresh() } }
        vehicle?.let { scope.launch { it.native.collect { refresh() } } }
    }

    fun onEvents(events: Player.Events) {
        if (routeKey == null) return
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_PLAYER_ERROR, Player.EVENT_TIMELINE_CHANGED)) {
            refresh()
        } else if (events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) {
            display()
        }
    }

    private fun profile() = if (AndroidAutoSettings.connected.value || vehicle?.native?.value == true) null
        else BluetoothLyrics.state.value.active(BluetoothLyrics.route.value)

    private fun refresh() {
        val route = BluetoothLyrics.route.value
        vehicle?.lyricRoute(BluetoothLyrics.state.value.active(route) != null)
        val profile = profile()
        val key = if (profile == null) null else route?.key
        if (key != routeKey) {
            val previous = routeKey
            routeKey = key
            when {
                key == null -> {
                    release()
                    qualityWatch?.cancel()
                    qualityWatch = null
                    preferences.unregisterOnSharedPreferenceChangeListener(preferenceChange)
                }
                previous == null -> {
                    preferences.registerOnSharedPreferenceChangeListener(preferenceChange)
                    qualityWatch = scope.launch { PlayerQuality.state.drop(1).collect { refresh() } }
                }
                // Keep the recording and timeline across device changes. Reapply the new
                // device's display profile immediately, even if the text is identical.
                else -> publisher.reset()
            }
            CodaLogger.event(LogModule.BLUETOOTH, if (key == null) "avrcp.end" else "avrcp.begin")
        }
        if (key == null) return
        val deck = player()
        val item = deck.currentMediaItem
        val resource = item?.playbackResourceId()
        val track = item?.track()
        if (resource == null || track == null || deck.playerError != null) {
            release()
            return
        }
        val recording = LyricRecording.from(track, resource, PlayerQuality.state.value)
        if (binding?.resource != resource || binding?.recording != recording) release()
        if (recording != null && binding == null && deck.isPlaying) {
            val next = Binding(resource, recording)
            binding = next
            next.loading = scope.launch { observe(next, item.mediaMetadata) }
        }
        display()
    }

    private fun offset(id: String) = preferences.getLong("lyric-offset:$id", 0L).coerceIn(-15_000L, 15_000L)

    private suspend fun observe(active: Binding, media: MediaMetadata) {
        val (labels, request) = withContext(Dispatchers.IO) {
            val prefs = AndroidLyricPreferences(preferences)
            val recording = active.recording
            val local = recording.queue.localUri != null
            val request = LyricRequest(recording.queue, prefs.choice(recording.storageId), local && prefs.localNetwork,
                prefs.folder.takeIf { local }, recording)
            BluetoothSongLabels(media.title, media.artist) to request
        }
        active.labels = labels
        active.songOffsetMs = offset(active.recording.storageId)
        display()
        bluetoothLyricDocuments(request) { passiveResolver }.collectLatest { document ->
            val timeline = withContext(Dispatchers.Default) {
                document?.takeIf { !it.instrumental && it.lines.isNotEmpty() }?.let(::BluetoothLyricTimeline)
            }
            if (binding === active) {
                active.timeline = timeline
                display()
            }
        }
    }

    private fun display() {
        handler.removeCallbacks(tick)
        val active = binding
        val timeline = active?.timeline
        val profile = profile()
        val deck = player()
        if (active == null || profile == null || !deck.isPlaying ||
            deck.currentMediaItem?.playbackResourceId() != active.resource) {
            publisher.reset()
            return
        }
        val frame = timeline?.frame(active.resource, deck.contentPosition, deck.playbackParameters.speed,
            active.songOffsetMs, profile) ?: BluetoothLyricFrame(null, null)
        val output = active.labels?.apply(active.resource, frame, profile) ?: frame
        publisher.update(output, SystemClock.elapsedRealtime())?.let { handler.postDelayed(tick, it) }
    }

    private fun release() {
        handler.removeCallbacks(tick)
        binding?.loading?.cancel()
        binding = null
        publisher.reset()
    }

    fun close() {
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceChange)
        job.cancel()
        vehicle?.lyricRoute(false)
        release()
    }
}
