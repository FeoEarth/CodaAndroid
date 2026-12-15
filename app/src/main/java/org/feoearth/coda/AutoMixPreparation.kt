// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.abs

internal val mixAnalysisWorker by lazy { Dispatchers.IO.limitedParallelism(1) }

internal fun mixDurationMatches(measured: Double, expected: Double): Boolean =
    measured <= 0 || expected <= 0 || abs(measured - expected) <= (expected * .02).coerceIn(1.5, 5.0)

/** Called only after Media3 has selected and bound the actual incoming stream.
 * Complete inputs are analyzed once. Cache growth can wake an incomplete pair;
 * analysis never owns an HTTP upstream. A deadline always leaves room for fallback. */
@UnstableApi
internal class MixPreparation(
    private val decoder: MixDecoder,
    private val options: MixOptions,
    private val diagnostics: MixDiagnostics,
    private val bufferedIncomingMs: () -> Long,
    private val remaining: () -> Double,
) {
    suspend fun plan(a: MediaItem, b: MediaItem, outgoing: Double, incoming: Double): MixPlan? {
        if (!options.smart) return options.plan(outgoing, incoming)
        val fallback = options.plan(outgoing, incoming)
        val deadline = fallback?.let { outgoing - it.out } ?: 1.0
        fun fallback(reason: MixReason): MixPlan? {
            diagnostics.fallback(reason, fallback?.kind?.label ?: "普通切歌")
            return fallback
        }
        if (withContext(Dispatchers.IO) { decoder.constrained() }) return fallback(MixReason.Power)
        val aKey = decoder.identity(a)
        val bKey = decoder.identity(b)
        var fault = MixReason.Partial
        val result = withTimeoutOrNull(((remaining() - deadline - .25) * 1000).toLong()) {
            while (true) {
                val (left, right) = withContext(Dispatchers.IO) { decoder.buffered(a) to decoder.buffered(b) }
                if (left == Long.MAX_VALUE && right == Long.MAX_VALUE) break
                if (!options.online) {
                    fault = MixReason.Offline
                    return@withTimeoutOrNull null
                }
                // Only an incoming prefix is meaningful: no extrapolation of an unseen outro.
                // Byte counts alone say nothing about the duration of a lossless prefix.
                // Wait for Media3 to report at least one complete model window, too.
                if (left == Long.MAX_VALUE && right > 0 && bufferedIncomingMs() >= 32000 && remaining() < 45) break
                if (!decoder.canGrow(a) || !decoder.canGrow(b)) return@withTimeoutOrNull null
                diagnostics.show(MixState.Partial, "等待播放缓存")
                withTimeoutOrNull(3000) { decoder.updates.first { it == aKey || it == bKey } }
            }
            diagnostics.show(MixState.Analyzing)
            suspend fun read(item: MediaItem, expected: Double, incoming: Boolean): MixAnalysis? {
                val result = runInterruptible(mixAnalysisWorker) { decoder.read(item, incoming) }
                diagnostics.result(result)
                val analysis = result.analysis
                fault = when {
                    analysis == null -> result.reason ?: MixReason.Decoder
                    result.identity != decoder.identity(item) -> MixReason.Identity
                    !analysis.excerpt && !mixDurationMatches(analysis.duration, expected) -> MixReason.Duration
                    else -> return analysis
                }
                return null
            }
            val first = read(a, outgoing, false) ?: return@withTimeoutOrNull null
            // A cache span can lag the decoded playback buffer. Retry a short
            // prefix only after new contiguous bytes arrive, never via HTTP.
            var prefix = withContext(Dispatchers.IO) { decoder.buffered(b) }
            var second = read(b, incoming, true)
            while (second == null && fault == MixReason.Partial && prefix != Long.MAX_VALUE && options.online) {
                diagnostics.show(MixState.Partial, "等待待播歌曲的完整分析窗口")
                withTimeoutOrNull(1500) { decoder.updates.first { it == bKey } }
                val available = withContext(Dispatchers.IO) { decoder.buffered(b) }
                if (available <= prefix) continue
                prefix = available
                diagnostics.show(MixState.Analyzing)
                second = read(b, incoming, true)
            }
            val ready = second ?: return@withTimeoutOrNull null
            fault = if (minOf(first.confidence, ready.confidence) < options.threshold)
                MixReason.Confidence else MixReason.Grid
            val covered = if (ready.excerpt) minOf(incoming, ready.duration) else incoming
            withContext(Dispatchers.Default) { options.plan(outgoing, covered, first, ready) }
        }
        return if (result?.kind == MixKind.Smart) result else fallback(fault)
    }

    // A seek or a slow network can miss even the fallback seam. Keep the prepared
    // deck, never replay a billed request, and only use time actually available.
    fun late(outgoing: Double, incoming: Double): MixPlan? {
        val fixed = options.plan(outgoing, incoming)
        val length = minOf(fixed?.length ?: 0.0, remaining() - .05)
        if (length < 1 || fixed == null) {
            diagnostics.fallback(MixReason.Late, "普通切歌")
            return null
        }
        diagnostics.fallback(MixReason.Late, fixed.kind.label)
        return fixed.copy(out = outgoing - length, length = length)
    }
}
