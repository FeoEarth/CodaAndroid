// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reads the current session player on each event, including after an AutoMix deck change. */
@UnstableApi
internal class SystemMediaPublisher(
    context: Context,
    private val session: MediaLibrarySession,
    private val library: Library,
    private val queue: PlaybackQueueController,
    private val scope: CoroutineScope,
) : SharedPreferences.OnSharedPreferenceChangeListener, Player.Listener {
    private val app = context.applicationContext
    private var player = session.player
    private var published: MediaButtons? = null
    private var favorite = false
    private var slot: String? = null
    private var read: Job? = null
    private var attached = false

    init {
        player.addListener(this)
        library.preferences.registerOnSharedPreferenceChangeListener(this)
        library.listPreferences.registerOnSharedPreferenceChangeListener(this)
        scope.launch { PlaybackOutput.devices.collect { MusicWidgets.changed(app) } }
        scope.launch { CodaConnectRouter.state.collect { if (attached) MusicWidgets.changed(app) } }
    }

    fun restored() {
        refresh()
        attached = true
        MusicWidgets.attach(app, ::snapshot)
    }

    fun attachDeck() {
        player.removeListener(this)
        player = session.player
        player.addListener(this)
        refresh(reload = true)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (player !== this.player) return
        if (queue.carConnected && CodaLogger.enabled(LogLevel.DEBUG) &&
            events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_POSITION_DISCONTINUITY)) {
            CodaLogger.event(LogModule.AUTO, "publish.state", LogLevel.DEBUG, value = player.playbackState.toLong())
        }
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_PLAYER_ERROR)) refresh()
    }

    override fun onSharedPreferenceChanged(preferences: SharedPreferences, key: String?) {
        if (key == Library.FAVORITES || key == Library.LOCAL || key?.startsWith("music-") == true) {
            if (key == Library.FAVORITES) refresh(reload = true)
            // Root contains folders, not tracks. A song count of zero hides even Auto's tabs.
            val parent = if (key == Library.LOCAL) "coda.local.Songs" else "coda.favorites"
            if (session.getSubscribedControllers(parent).isNotEmpty()) {
                session.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
            }
        }
    }

    private fun refresh(reload: Boolean = false) {
        val item = player.currentMediaItem
        val id = item?.queueSlotId()
        if (id != slot || reload) {
            read?.cancel()
            if (id != slot) favorite = false
            slot = id
            val track = item?.track()
            if (track != null && id != null) read = scope.launch {
                val selected = withContext(Dispatchers.IO) { library.tracks(Library.FAVORITES).any { it.id == track.id } }
                if (player.currentMediaItem?.queueSlotId() == id) {
                    favorite = selected
                    val remote = player as? CodaConnectRemotePlayer
                    if (remote != null) remote.publishRating(id, selected) else queue.publishRating(id, selected)
                    publish()
                }
            }
        }
        publish()
    }

    private fun buttons() = MediaButtons(favorite, player.shuffleModeEnabled,
        player.repeatMode, player.currentMediaItem?.mediaMetadata?.extras?.getString(RADIO_MODE_KEY)?.let { mode ->
            RadioMode.decode(mode)
        })

    private fun publish() {
        val current = if (player.currentMediaItem != null) buttons() else null
        if (current != published) {
            published = current
            session.setMediaButtonPreferences(current?.preferences().orEmpty())
        }
        if (attached) MusicWidgets.changed(app)
    }

    private fun snapshot(): WidgetPlayback {
        val track = player.currentMediaItem?.track()?.takeUnless { it.privateCloud && player.playbackState == Player.STATE_IDLE }
        val route = CodaConnectRouter.state.value
        val outputName = if (route.isRemote && route.activeTv != null) {
            if (route.isReconnecting) "${route.activeTv.tvName}（重连中）" else route.activeTv.tvName
        } else {
            PlaybackOutput.devices.value.joinToString("、") { it.name }
        }
        return WidgetPlayback(track, player.showPauseButton(), player.contentPosition,
            player.duration.takeIf { it > 0 } ?: track?.duration ?: 0L, buttons(),
            outputName,
            realtime = player.isPlaying && player.playbackParameters.speed == 1f)
    }

    fun close() {
        player.removeListener(this)
        read?.cancel()
        library.preferences.unregisterOnSharedPreferenceChangeListener(this)
        library.listPreferences.unregisterOnSharedPreferenceChangeListener(this)
        if (attached) MusicWidgets.detach(app)
    }
}
