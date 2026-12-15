// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** A fast catalogue hit may be shown before the recording has answered.
 * Keep its search cursor alive without issuing another request in the meantime. */
internal class LyricSearchReference(initial: LyricSelection?, awaitNative: Boolean) {
    @Volatile var current = initial
    private val ready = CompletableDeferred<Unit>()
    init { if (!awaitNative) settle() }
    val pending get() = !ready.isCompleted
    fun settle() { ready.complete(Unit) }
    suspend fun confirmed(): LyricSelection? {
        ready.await()
        return current
    }
}

/** Per-resolution scheduler. Only the collector mutates checks or decides the
 * winner. A published result survives a later timeout in that catalogue. */
internal class LyricDiscovery(private val gateway: LyricGateway, private val search: LyricProviderSearch) {
    private companion object {
        const val MAX_PARALLEL = 3
        const val PRIORITY_GRACE_MS = 3_000L
        const val SUPPLEMENT_GRACE_MS = 850L
    }

    private sealed interface Reply {
        data class Candidate(val value: LyricSelection) : Reply
        data class Done(val source: LyricSource, val available: Boolean, val failure: LyricFailure?) : Reply
    }

    private suspend fun probe(
        source: LyricSource, native: Boolean, track: Track, clock: LyricSearchReference,
        replies: Channel<Reply>,
    ) {
        var mismatch = false
        var partial: LyricFailure? = null
        val found = try {
            withTimeoutOrNull(15_000) {
                search.find(track, source, native, clock, onClockMismatch = { mismatch = true },
                    incomplete = { partial = it }) { item ->
                    replies.trySend(Reply.Candidate(item))
                }
            } ?: run {
                lyricEvent(source, "provider.timeout")
                partial = LyricFailure.Network
                emptyList()
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            partial = LyricFailure.Network
            emptyList()
        } catch (error: Exception) {
            val failure = LyricFailure.from(error)
            partial = failure
            lyricEvent(source, "provider.${failure.name.lowercase()}", level = LogLevel.WARN)
            emptyList()
        }
        replies.send(Reply.Done(source, found.isNotEmpty() || mismatch, partial))
    }

    /** False means a priority lookup was still pending at cutoff. Such a
     * preview is usable, but cannot settle automatic choice for a week. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun collect(
        track: Track, checks: LyricSourceChecks, reference: () -> LyricSelection?,
        failed: (LyricFailure) -> Unit, accept: suspend (LyricSelection) -> LyricSelection?,
    ): Boolean {
        val native = LyricSource.native(track)
        val eligible = LyricSource.online.distinct().filter { source ->
            val provider = source.provider
            when {
                source == LyricSource.Amll -> (gateway as? ProviderLyricGateway)?.amll != null
                source == native || provider == null -> true
                else -> PluginHub.allowed(provider, "automatic")
            }
        }
        val priority = (listOfNotNull(native) + LyricSourcePreference.priority).distinct().filter { it in eligible }
        val ordered = priority + eligible.filterNot { it in priority }
        val completed = withTimeoutOrNull(18_000) {
            coroutineScope {
                val replies = Channel<Reply>(Channel.UNLIMITED)
                val clock = LyricSearchReference(reference(), native in ordered)
                val pending = mutableMapOf<LyricSource, Job>()
                var next = 0
                fun start() {
                    val source = ordered[next++]
                    pending[source] = launch { probe(source, source == native, track, clock, replies) }
                }
                // Launch the whole eligible first wave before consuming even
                // an immediate native hit. A native QQ request occupies one slot.
                val firstWave = minOf(MAX_PARALLEL, ordered.size, priority.size.coerceAtLeast(1))
                repeat(firstWave) { start() }
                var winner: LyricSelection? = null
                var settlingSince: Long? = null
                while (pending.isNotEmpty()) {
                    val complete = winner?.takeIf { it.canFinishEarly }
                    val needClock = complete != null && clock.pending &&
                        complete.match.confidence != LyricConfidence.Direct
                    // Publish immediately. Stop expanding, but leave time for
                    // a priority provider's search AND lyric fetch. No reply
                    // extends the deadline while a complete winner is available.
                    if (complete?.document?.instrumental == true) break
                    val grace = if (complete != null && !needClock) {
                        val now = System.nanoTime()
                        val since = settlingSince ?: now.also { settlingSince = it }
                        val limit = if (pending.keys.any { it in priority }) PRIORITY_GRACE_MS else SUPPLEMENT_GRACE_MS
                        (limit - (now - since) / 1_000_000L).coerceAtLeast(0L)
                    } else {
                        settlingSince = null
                        null
                    }
                    val expand = complete == null && next < ordered.size && pending.size < MAX_PARALLEL
                    val reply = select<Reply?> {
                        replies.onReceive { it }
                        if (expand) onTimeout(180L) { null }
                        if (grace != null) onTimeout(grace) { null }
                    }
                    when (reply) {
                        null -> if (expand) start() else break
                        is Reply.Candidate -> {
                            checks.record(reply.value.source, true)
                            winner = accept(reply.value)
                            if (reply.value.match.confidence == LyricConfidence.Direct) {
                                clock.current = reference()
                                if (reply.value.source == native) clock.settle()
                            }
                        }
                        is Reply.Done -> {
                            pending.remove(reply.source)
                            if (reply.source == native) clock.settle()
                            if (reply.failure != null) failed(reply.failure)
                            if (reply.failure == null || reply.available)
                                checks.online(reply.source, reply.available, native, gateway)
                            // An immediate miss must not fan out through the
                            // catalogue before the other priority replies.
                            if (expand && (pending.isEmpty() || reply.source !in priority)) start()
                        }
                    }
                }
                pending.values.forEach { it.cancel() }
                winner?.takeIf { it.canFinishEarly }?.let { lyricEvent(it.source, "stop.complete") }
                winner?.document?.instrumental == true || pending.keys.none { it in priority }
            }
        }
        if (completed == null) {
            failed(LyricFailure.Network)
            lyricEvent(LyricSource.Automatic, "stop.timeout")
        } else if (!completed) lyricEvent(LyricSource.Automatic, "stop.priorityPending")
        return completed == true
    }
}
