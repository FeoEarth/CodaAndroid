package org.feoearth.coda

import kotlin.math.exp

internal fun fluidResponse(delta: Float, seconds: Float) = 1f - exp(-delta / seconds)

internal class FluidMotion {
    val bands = FloatArray(PLAYBACK_BANDS)
    private val envelopes = FloatArray(PLAYBACK_BANDS)
    var time = 0.0
        private set
    var energy = 0f
        private set
    var pulse = 0f
        private set
    var melodyPulse = 0f
        private set
    var melody = 0f
        private set
    var detail = 0f
        private set
    private var pulseTarget = 0f
    private var melodyPulseTarget = 0f

    val lowSwell get() = bands[0] * .6f + bands[1] * .4f
    val atRest get() = maxOf(energy, pulse, melodyPulse, melody, detail) < .001f && bands.all { it < .001f }

    fun advance(elapsed: Float, levels: FloatArray?, bass: Float = 0f, onset: Float = 0f, flowing: Boolean) {
        if (!elapsed.isFinite() || elapsed <= 0f) return
        val dt = elapsed.coerceAtMost(.1f)
        fun input(index: Int) = unit(levels?.getOrNull(index) ?: 0f)
        pulseTarget = maxOf(unit(bass), pulseTarget * exp(-dt / .23f))
        melodyPulseTarget = maxOf(unit(onset), melodyPulseTarget * exp(-dt / .28f))
        pulse += (pulseTarget - pulse) * fluidResponse(dt, if (pulseTarget > pulse) .05f else .08f)
        melodyPulse += (melodyPulseTarget - melodyPulse) * fluidResponse(dt, if (melodyPulseTarget > melodyPulse) .05f else .08f)
        val voice = input(2) * .35f + input(3) * .65f
        melody += (voice - melody) * fluidResponse(dt, if (voice > melody) .22f else .65f)
        val treble = (input(4) + input(5)) * .5f
        detail += (treble - detail) * fluidResponse(dt, if (treble > detail) .18f else .40f)
        if (flowing) time += dt * 1.47 * (1f + energy * .55f + pulse * .16f)

        var total = 0f
        for (i in bands.indices) {
            val target = (input(i) - .12f).coerceAtLeast(0f) / .88f
            val envelope = envelopes[i]
            envelopes[i] += (target - envelope) * fluidResponse(dt, if (target > envelope) Rise[i] else Fall[i])
            bands[i] += (envelopes[i] - bands[i]) * fluidResponse(dt, Settle[i])
            total += bands[i]
        }
        energy += (total / bands.size - energy) * fluidResponse(dt, .8f)
    }

    fun silence() {
        bands.fill(0f)
        envelopes.fill(0f)
        energy = 0f
        pulse = 0f
        melodyPulse = 0f
        pulseTarget = 0f
        melodyPulseTarget = 0f
        melody = 0f
        detail = 0f
    }

    private fun unit(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    private companion object {
        val Rise = floatArrayOf(.06f, .06f, .07f, .07f, .05f, .05f)
        val Fall = floatArrayOf(.32f, .30f, .34f, .34f, .26f, .22f)
        val Settle = floatArrayOf(.07f, .07f, .08f, .08f, .06f, .06f)
    }
}
