// SPDX-License-Identifier: GPL-3.0-only
// Coda v0.1.6 / MeloX 8dc11423. See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import kotlin.math.*

internal enum class MixKind(val label: String) {
    Smart("智能对拍"), Fixed("固定交叉淡化"), Fallback("回退交叉淡化")
}

internal data class MixPlan(
    val kind: MixKind,
    val out: Double,
    val length: Double,
    val entry: Double,
    val rateA: Double,
    val rateB: Double,
    val curve: MixCurve,
    val confidence: Double? = null,
)

internal fun MixOptions.plan(
    outgoing: Double, incoming: Double, a: MixAnalysis? = null, b: MixAnalysis? = null,
): MixPlan? {
    if (outgoing <= 1 || incoming <= 1) return null
    if (smart && a != null && b != null) smartPlan(outgoing, incoming, a, b)?.let { return it }
    if (smart && fallback == MixFallback.Gapless) return null
    val end = if (smart) (outgoing - max(earlyBars, 0) * 2).coerceIn(1.0, outgoing) else outgoing
    val requested = if (smart && fallback == MixFallback.Short) 3 else fixedDuration
    val length = minOf(max(requested.toDouble(), 1.0), end, max(incoming - 1, 1.0))
    return MixPlan(if (smart) MixKind.Fallback else MixKind.Fixed, max(end - length, 0.0), length,
        0.0, 1.0, 1.0, curve)
}

private fun MixOptions.smartPlan(outgoing: Double, incoming: Double, a: MixAnalysis, b: MixAnalysis): MixPlan? {
    val confidence = min(a.confidence, b.confidence)
    if (!(confidence >= threshold) || !a.bpm.isFinite() || !b.bpm.isFinite() ||
        a.bpm <= 0 || b.bpm <= 0 || a.beats.isEmpty() || b.beats.isEmpty()) return null
    val aligned = listOf(b.bpm / 2, b.bpm, b.bpm * 2).minBy { abs(it - a.bpm) }
    val match = speed && abs(a.bpm / aligned - 1) * 100 <= maxPercent
    val rateA = if (match) (aligned / a.bpm).coerceIn(.92, 1.08) else 1.0
    val rateB = if (match) (a.bpm / aligned).coerceIn(.92, 1.08) else 1.0
    val beat = 60 / a.bpm
    val end = (outgoing - earlyBars * (beat * 4)).coerceIn(1.0, outgoing)
    val requested = bars * 4 * (beat + 60 / aligned) / 2
    val limit = minOf(max((end - .5) / max((1 + rateA) / 2, .01), 0.0),
        max((incoming - .5) / max((rateB + 1) / 2, .01), 0.0), 32.0)
    val length = min(max(requested, 3.0), limit)
    if (length < 1) return null
    val candidate = MixScorer(length, rateA, rateB).best(a, b, outgoing, incoming, end, skipQuiet) ?: return null
    return MixPlan(MixKind.Smart, candidate.out, length, candidate.entry, rateA, rateB, curve, confidence)
}
