// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import kotlin.math.*
import kotlinx.coroutines.*

internal const val MIX_RATE = 22050

internal data class Loudness(val duration: Double, val lufs: Double?, val peak: Double?) {
    fun trim(enabled: Boolean): Double {
        if (!enabled || lufs == null) return 0.0
        return min((-11 - lufs).coerceIn(-12.0, 3.0), max(0.0, -4 - (peak ?: 0.0)))
    }
}

private class KFilter(shelf: Boolean, rate: Int) {
    private val k = tan(PI * (if (shelf) 1681.974450955533 else 38.13547087602444) / rate)
    private val d = k / (if (shelf) .7071752369554196 else .5003270373238773)
    private val v = 10.0.pow(3.999843853973347 / 20)
    private val z = 1 + d + k * k
    private val b0 = if (shelf) (v + v.pow(.4996667741545416) * d + k * k) / z else 1.0
    private val b1 = if (shelf) 2 * (k * k - v) / z else -2.0
    private val b2 = if (shelf) (v - v.pow(.4996667741545416) * d + k * k) / z else 1.0
    private val a1 = 2 * (k * k - 1) / z
    private val a2 = (1 - d + k * k) / z
    private var u = 0.0
    private var w = 0.0

    fun feed(x: Double): Double {
        val y = b0 * x + u
        u = b1 * x - a1 * y + w
        w = b2 * x - a2 * y
        return y
    }
}

// K-weight and meter the original samples. Decimation can cancel the highest bands
// and hide peaks, even when the two channels are identical.
internal class MixLevels(private val rate: Int, private val stereo: Boolean) {
    private val shelf = KFilter(true, rate)
    private val hp = KFilter(false, rate)
    private val sideShelf = KFilter(true, rate)
    private val sideHp = KFilter(false, rate)
    val power = ArrayList<Double>()
    private var samples = 0
    private var block = 0
    private var phase = 0
    private var weighted = 0.0
    var peak = 0.0
        private set

    fun feed(x: Double, difference: Double = 0.0) {
        val y = hp.feed(shelf.feed(x))
        val z = if (stereo) sideHp.feed(sideShelf.feed(difference)) else 0.0
        weighted += y * y + z * z
        peak = max(peak, abs(x) + abs(difference))
        block++
        phase += 10
        if (phase >= rate) {
            power.add(weighted / block)
            weighted = 0.0
            block = 0
            phase -= rate
        }
        samples++
    }

    fun finish() = Loudness(samples.toDouble() / rate, loudness(), peak.takeIf { it > 0 }?.let { 20 * log10(it) })

    fun loudness(): Double? {
        fun db(p: Double) = -.691 + 10 * log10(2 * p)
        val blocks =
            (3 until power.size)
                .map { (power[it] + power[it - 1] + power[it - 2] + power[it - 3]) / 4 }
                .filter { db(it) > -70 }
        if (blocks.isEmpty()) return null
        val gate = blocks.average() / 10
        return db(blocks.filter { it > gate }.average())
    }
}


/** Meter only accepted PCM. This path has no beat-model or second-deck dependency. */
internal class PlaybackLoudness(private val scope: CoroutineScope) : Player.Listener {
    private var player: Player? = null
    private var resource: String? = null
    private var task: Job? = null
    private var source: MixBus? = null

    fun attach(active: Player, bus: MixBus, enabled: Boolean) {
        if (enabled && player === active) return
        close()
        if (!enabled) return
        player = active
        source = bus
        active.addListener(this)
        observe(active)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (this.player === player && events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED)) observe(player)
    }

    private fun observe(active: Player) {
        val bus = source ?: return
        val id = active.currentMediaItem?.playbackResourceId()
        if (resource == id && (task?.isActive == true || bus.level != null)) return
        reset()
        resource = id
        if (id == null || !active.isPlaying) return
        task = scope.launch {
            val tap = MixPcmTap()
            bus.tap = tap
            try {
                val result = withContext(Dispatchers.Default) { tap.analyze(14) }
                if (result != null && bus === source && id == resource) {
                    bus.level = result
                    bus.update()
                }
            } finally {
                if (bus.tap === tap) bus.tap = null
                tap.stop()
            }
        }
    }

    private fun reset() {
        task?.cancel()
        task = null
        source?.let {
            it.tap?.stop()
            it.tap = null
            it.level = null
            it.update()
        }
    }

    fun close() {
        player?.removeListener(this)
        player = null
        reset()
        source = null
        resource = null
    }
}
