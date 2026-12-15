// SPDX-License-Identifier: GPL-3.0-only
// Coda v0.1.6 / MeloX 8dc11423. See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import kotlin.math.*

internal fun Double.mixUnit() = coerceIn(0.0, 1.0)
private fun smooth(value: Double) = value.mixUnit().let { it * it * (3 - 2 * it) }

internal fun MixCurve.gain(p: Double, incoming: Boolean): Double {
    val t = if (this == MixCurve.Linear) p.mixUnit() else smooth(p)
    return when {
        this != MixCurve.Power -> if (incoming) t else 1 - t
        incoming -> sin(t * PI / 2)
        else -> cos(t * PI / 2)
    }.toFloat().toDouble()
}

internal fun MixPlan.frame(progress: Double, incoming: Boolean): MixFrame =
    curve.frame(progress, incoming, rateA, rateB)

internal fun MixCurve.frame(progress: Double, incoming: Boolean, rateA: Double = 1.0, rateB: Double = 1.0): MixFrame {
    val p = progress.mixUnit()
    val swap = smooth((p - .24) / .52)
    val exit = smooth((p - .5) / .5)
    val entry = smooth(p / .48)
    val speed = if (incoming) rateB + (1 - rateB) * smooth(p) else 1 + (rateA - 1) * smooth(p)
    return MixFrame(
        level = gain(p, incoming),
        speed = max(speed, .01).toFloat().toDouble(),
        low = (-12 * if (incoming) 1 - swap else swap).toFloat().toDouble(),
        mid = (if (incoming) -2.5 * (1 - entry) else -3.5 * exit).toFloat().toDouble(),
        high = (if (incoming) -(1 - entry) else -1.5 * exit).toFloat().toDouble(),
    )
}

internal fun contentDuration(duration: Double, start: Double, end: Double, progress: Double = 1.0): Double {
    val p = progress.mixUnit()
    val integral = p.pow(3) - p.pow(4) / 2
    return max(duration, 0.0) * (max(start, .01) * p + (max(end, .01) - max(start, .01)) * integral)
}

internal fun mixProgress(elapsed: Double, duration: Double, start: Double, end: Double): Double {
    val total = contentDuration(duration, start, end)
    if (total <= 0 || elapsed >= total) return 1.0
    var low = 0.0
    var high = 1.0
    repeat(18) {
        val mid = (high + low) / 2
        if (contentDuration(duration, start, end, mid) < max(0.0, elapsed)) low = mid else high = mid
    }
    return (low + high) / 2
}
