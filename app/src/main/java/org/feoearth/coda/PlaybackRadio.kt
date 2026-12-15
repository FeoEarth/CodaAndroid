// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val RADIO_STATE_KEY = "coda.radio.state"
internal const val RADIO_MODE_KEY = "coda.radio.mode"

/** Preserve old cursor names, including while the package that owns a source is absent. */
internal data class RadioMode(
    val name: String, val provider: MusicProvider, val title: String,
    val guess: Boolean = false, val scenes: Boolean = false,
) {
    fun id(access: CarAccess) = "auto/fm-$name-${carDigest(access.identity(provider))}"

    val canDislike: Boolean get() = provider.scriptPlatform()?.has("recommendations@1", "dislikeSong") == true

    companion object {
        val Personal = RadioMode("Personal", MusicProvider.Netease, "私人漫游")
        val Radar = RadioMode("Radar", MusicProvider.QQ, "私人漫游")
        val Guess = RadioMode("Guess", MusicProvider.QQ, "猜你喜欢", guess = true)
        val BodianFm = RadioMode("BodianFm", MusicProvider.Bodian, "私人漫游")
        val Soda = RadioMode("Soda", MusicProvider.Qishui, "汽水推荐", scenes = true)
        private val legacy = listOf(Personal, Radar, Guess, BodianFm, Soda)

        private fun script(kind: String, source: String): RadioMode {
            val provider = MusicProvider.of(source)
            val title = when (kind) {
                "fm" -> "私人漫游"
                "guess" -> "猜你喜欢"
                "scenes" -> "${provider.label}推荐"
                else -> unsupportedPlatform()
            }
            return RadioMode("$kind-$source", provider, title, guess = kind == "guess", scenes = kind == "scenes")
        }

        fun valueOf(name: String): RadioMode {
            legacy.firstOrNull { it.name == name }?.let { return it }
            require('-' in name)
            return script(name.substringBefore('-'), name.substringAfter('-'))
        }

        fun decode(name: String?) = name?.let { runCatching { valueOf(it) }.getOrNull() }

        val entries: List<RadioMode> get() = buildList {
            for (p in PluginHub.providers()) {
                val adapter = p.scriptPlatform() ?: continue
                if (adapter.has("recommendations@1", "getPersonalFm")) add(script("fm", p.sourceId))
                if (adapter.has("recommendations@1", "getRecommendedSongs")) add(script("guess", p.sourceId))
                if (adapter.has("coda.home@1", "getSceneFeed")) add(script("scenes", p.sourceId))
            }
        }
    }
}

internal fun MediaItem.radioState(): RadioState? = localSlot()?.radio ?: RadioState.decode(mediaMetadata.extras?.getString(RADIO_STATE_KEY))

/** The tail's cursor travels with its queue slot, including through checkpoint restore and resource replacement. */
internal data class RadioState(
    val mode: RadioMode, val owner: String, val page: Int = 1,
    val started: Long = System.currentTimeMillis() / 1000, val cursor: String = "",
) {
    fun encode(): String = JSONObject().put("mode", mode.name).put("owner", owner).put("page", page)
        .put("started", started).put("cursor", cursor).toString()

    fun allowed(access: CarAccess) = access.uid(mode.provider)?.let(::carDigest) == owner

    fun fetch(excluded: Set<String> = emptySet()): Pair<List<Track>, RadioState> {
        require(page > 0 && PlaybackStreams.accountScope(mode.provider)?.let(::carDigest) == owner)
        mode.provider.scriptPlatform()?.let { adapter ->
            val discovery = ScriptDiscovery(adapter)
            if (!mode.scenes) return discovery.radio(mode.guess) to this
            val feed = ListeningFeedState(ListeningFeed.Scene(ListeningScene.default), started, page - 1, cursor)
            val result = discovery.sceneFeed(feed, emptyList(), excluded)
            return result.tracks to copy(page = if (result.state.more) result.state.count + 1 else 0, cursor = result.state.cursor)
        }
        unsupportedPlatform()
    }

    companion object {
        fun decode(value: String?): RadioState? = value?.let {
            runCatching {
                val data = JSONObject(it)
                RadioState(RadioMode.valueOf(data.getString("mode")), data.getString("owner"),
                    data.getInt("page"), data.getLong("started"), data.optString("cursor"))
            }.getOrNull()
        }
    }
}

@UnstableApi
internal class PlaybackRadio(
    private val player: Player, private val queue: PlaybackQueueController, private val scope: CoroutineScope,
    private val access: () -> CarAccess, private val online: () -> Boolean,
    private val fetch: suspend (RadioState, Set<String>) -> Pair<List<Track>, RadioState> = { state, excluded ->
        runInterruptible(Dispatchers.IO) { state.fetch(excluded) }
    },
) {
    private var job: Job? = null
    private var tail: String? = null
    private var retryAt = 0L

    /** A skip at the tail joins the player's refill. Never start another FM or replace its history. */
    suspend fun next(current: String): QueueSlot? {
        if (player.currentMediaItem?.queueSlotId() != current) return null
        if (!player.hasNextMediaItem()) {
            update()
            job?.join()
        }
        val snapshot = queue.snapshot()
        if (snapshot.currentId != current) return null
        return snapshot.slots.getOrNull(snapshot.currentIndex + 1)?.takeIf(access()::permits)
    }

    fun invalidate() {
        job?.cancel()
        tail = null
        retryAt = 0L
    }

    fun update() {
        if (tail == null && player.currentMediaItem?.radioState() == null) return
        if (!player.playWhenReady || !player.needsQueueContinuation()) return invalidate()
        val current = player.currentMediaItem?.radioState()
        val last = if (current != null) player.getMediaItemAt(player.mediaItemCount - 1) else null
        val state = last?.radioState()
        val slot = last?.queueSlotId()
        if (tail != slot) invalidate()
        tail = slot
        if (state == null || current?.mode != state.mode || state.page <= 0 || slot == null ||
            job?.isActive == true || SystemClock.elapsedRealtime() < retryAt || !online()) return
        val snapshot = access()
        if (!state.allowed(snapshot)) return
        val excluded = queue.capture().arrangement.slots.mapTo(hashSetOf()) { it.track.id }
        job = scope.launch {
            val result = withTimeoutOrNull(10_000) {
                runRequest { fetch(state, excluded) }.getOrNull()
            }
            if (access() != snapshot || slot != tail || !player.needsQueueContinuation() || !player.playWhenReady) return@launch
            if (result != null && queue.extend(slot, result.first.filter(snapshot::permits), result.second)) return@launch
            // Back off on duplicate batches and transient failures. The normal playback ticker retries.
            retryAt = SystemClock.elapsedRealtime() + if (result == null) 10_000 else 5_000
        }
    }
}
