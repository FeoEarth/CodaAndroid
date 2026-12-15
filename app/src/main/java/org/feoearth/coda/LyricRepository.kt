// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException

internal data class LyricResolution(
    val selection: LyricSelection? = null, val failed: Boolean = false, val failure: LyricFailure? = null,
    val revalidateOnReconnect: Boolean = false,
    val revalidateWhenReady: Boolean = false,
)

internal interface LyricResolver {
    suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution
    suspend fun observe(
        request: LyricRequest, refresh: Boolean, checked: (LyricSourceCheck) -> Unit, update: (LyricSelection) -> Unit,
    ): LyricResolution = resolve(request, refresh, update)
    suspend fun manualSearch(track: Track, source: LyricSource, query: String): List<LyricHit>
}

internal class LyricRepository(
    private val gateway: LyricGateway,
    private val cache: LyricCache,
    private val local: (Track, String?) -> LocalLyricInputs,
    private val now: () -> Long = System::currentTimeMillis,
    private val connected: () -> Boolean = { true },
    private val offlineLyrics: ((String) -> LyricSelection?)? = null,
    private val flights: LyricFlights = if (gateway is ProviderLyricGateway) LyricFlights.providers else LyricFlights(),
    private val onResolved: ((Track, LyricSelection) -> Unit)? = null,
) : LyricResolver {
    private val search = LyricProviderSearch(gateway)
    private val discovery = LyricDiscovery(gateway, search)

    override suspend fun resolve(
        request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit,
    ): LyricResolution = observe(request, refresh, {}, update)

    override suspend fun observe(
        request: LyricRequest, refresh: Boolean, checked: (LyricSourceCheck) -> Unit, update: (LyricSelection) -> Unit,
    ): LyricResolution = flights.observe(
        request.cacheKey + "\u0000" + refresh + "/" + request.pausedRestore, update, checked,
    ) { publish, report ->
        val started = if (CodaLogger.enabled()) System.nanoTime() else 0L
        var first = true
        load(request, refresh, LyricSourceChecks(report)) { selection ->
            publish(selection)
            if (first && started != 0L) {
                first = false
                CodaLogger.event(LogModule.LYRICS, "lyrics.first",
                    elapsedMs = (System.nanoTime() - started) / 1_000_000)
            }
        }.also { result ->
            result.selection?.logDecision("selected")
            if (result.failed) {
                CodaLogger.event(LogModule.LYRICS, "lyrics.resolve", LogLevel.ERROR)
                request.track.playbackProvider?.pluginManifest()?.let {
                    pluginResult(it, PluginStage.Lyrics, outcome = PluginOutcome.Failed, started = started)
                }
            }
            else if (started != 0L && CodaLogger.enabled()) {
                CodaLogger.event(LogModule.LYRICS, if (result.selection != null) "lyrics.loaded" else "lyrics.missing",
                    elapsedMs = (System.nanoTime() - started) / 1_000_000)
            }
        }
    }

    private suspend fun load(
        request: LyricRequest, refresh: Boolean, checks: LyricSourceChecks, update: (LyricSelection) -> Unit,
    ): LyricResolution {
        val source = request.choice.source
        val track = request.track
        val automatic = source == LyricSource.Automatic
        val hint = request.recording.resume
        // A lookup based only on queue metadata is not evidence for a different recording.
        val resultBinding = if (hint == null) request.recording.binding else null
        if (!refresh && hint != null && source != LyricSource.Imported && hint.accepts(request)) {
            val restored = withContext(Dispatchers.IO) { cache.readDigest(hint.digest) }
            if (restored != null && restored.selection.binding == hint.binding) {
                // This is only a paused preview. The confirmed recording revalidates cache age.
                val reusable = restored.reusable(now(), automatic)
                if (reusable) checks.restore(restored, now())
                return LyricResolution(restored.selection, revalidateWhenReady = !reusable)
            }
        }
        val cached = withContext(Dispatchers.IO) { cache.read(request.cacheKey) }
        val reusable = !refresh && cached?.reusable(now(), automatic) == true
        CodaLogger.event(LogModule.CACHE, if (cached == null) "lyrics.miss" else "lyrics.hit", LogLevel.DEBUG)
        val offlineSaved = if (source == LyricSource.Automatic) {
            withContext(Dispatchers.IO) { offlineLyrics?.invoke(track.id)?.takeIf(request.recording::accepts) }
        } else null
        // A legacy parse may have lost the original prefixes. Keep a repaired copy
        // for offline display but never let it win against freshly parsed rows.
        val available = listOfNotNull(cached?.selection, offlineSaved)
        val fallback = available.firstOrNull { it.outdated }
        val previewClocks = LyricClockChecks()
        val initial = available.filterNot { it.outdated }.reduceOrNull { old, next ->
            val preferred = if (automatic) LyricSourcePreference.replacesPreview(old, next, previewClocks) else null
            val order = compareBy<LyricSelection> { it.fullyTimed }.thenBy { !it.bodyFused }.thenBy { it.score }
            if (preferred ?: (order.compare(next, old) > 0)) next else old
        }
        var best = initial
        if (fallback != null) lyricEvent(source, "cache.legacy")
        if (best != null) best.quality.log(best.source, "cache")
        var failure: LyricFailure? = null
        var hadFailure = false
        (best ?: fallback)?.let(update)
        if (reusable && track.localUri == null) checks.restore(cached, now())
        if (cached != null && !reusable) lyricEvent(source, "cache.revalidate")
        if (request.pausedRestore && !refresh && source != LyricSource.Imported && available.isNotEmpty()) {
            // A paused cold start may show an older document immediately. Defer network
            // revalidation until the audio actually confirms this recording.
            return LyricResolution(best ?: fallback,
                revalidateWhenReady = !reusable || best != cached?.selection)
        }
        if (source == LyricSource.Imported) {
            val document = withContext(Dispatchers.IO) { cache.imported(request.recording.storageId) }
            return LyricResolution(document?.let { localSelection(source, it, track.duration) })
        }
        fun persistOffline(selection: LyricSelection) {
            try {
                onResolved?.invoke(track, selection)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                lyricEvent(source, "offline.write.failed", level = LogLevel.WARN)
            }
        }
        if (track.localUri == null && reusable && best == cached.selection) {
            lyricEvent(source, "stop.cache")
            if (!request.pausedRestore && source == LyricSource.Automatic && best != offlineSaved && onResolved != null) {
                withContext(Dispatchers.IO) { persistOffline(cached.selection) }
            }
            return LyricResolution(best)
        }
        if (track.localUri == null && !refresh && available.isNotEmpty() && !connected()) {
            lyricEvent(source, "cache.offline")
            return LyricResolution(best ?: fallback, revalidateOnReconnect = true)
        }
        val localInputs = if (track.localUri != null) runInterruptible(Dispatchers.IO) { local(track, request.folder) }
            else LocalLyricInputs(request.recording.actual, emptyMap())
        localInputs.checked.forEach { checks.record(it, it in localInputs.documents) }
        val identity = localInputs.track
        val native = LyricSource.native(identity)
        val candidates = ArrayList<LyricSelection>()
        val clocks = LyricClockChecks()
        // Cached / offline documents can already contain notes from other
        // sources. Keep them for display and fallback, never as fresh evidence.
        var preference: LyricCandidates.Preference? = null
        var fetchedCurrent = false
        var priorityPending = false

        fun publishFresh(item: LyricSelection, decision: LyricCandidates.Preference) {
            val selected = item.copy(binding = resultBinding)
            val replaced = initial == null || replacesPreview(initial, selected, decision, previewClocks)
            val next = if (replaced) selected else initial
            fetchedCurrent = replaced
            if (next != best) {
                update(next)
                best = next
            }
        }

        suspend fun consider(incoming: List<LyricSelection>) {
            if (incoming.isEmpty()) return
            val decision = withContext(Dispatchers.Default) {
                candidates += incoming
                LyricCandidates.prefer(candidates, clocks)
            }
            preference = decision
            // Re-rank all independent answers. Never gate a new winner on the
            // previous provisional winner's text or partial timing coverage.
            publishFresh(decision.primary, decision)
        }

        suspend fun finish(): LyricResolution {
            preference?.let { decision ->
                val selected = withContext(Dispatchers.Default) { decision.finish(identity.duration) }
                if (selected !== decision.primary) publishFresh(selected, decision)
            }
            val result = best?.copy(binding = resultBinding)
            currentCoroutineContext().ensureActive()
            if (result != null && fetchedCurrent && (result != cached?.selection || !hadFailure)) withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                // A stale cache served after a network failure keeps its age.
                // A transient partial success is usable immediately, but must not pin a weaker result for days.
                val savedAt = if (hadFailure && !result.canFinishEarly) 0L else now()
                try {
                    cache.write(request.cacheKey, result, savedAt, checks.missing, reviewed = automatic && !hadFailure,
                        priorityPending = priorityPending)
                } catch (_: IOException) {
                    lyricEvent(source, "cache.write.failed", level = LogLevel.WARN)
                }
            }
            if (!request.pausedRestore && result != null && fetchedCurrent && track.localUri == null && source == LyricSource.Automatic && onResolved != null &&
                (result != offlineSaved || !hadFailure)) {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    persistOffline(result)
                }
            }
            val missing = hadFailure && result == null && fallback == null
            return LyricResolution(result ?: fallback, missing, failure.takeIf { missing },
                revalidateOnReconnect = failure == LyricFailure.Network && result?.canFinishEarly != true)
        }

        suspend fun <T> attempt(action: suspend () -> T): T? = try {
            action()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            if (error !is IOException && error !is JSONException && error !is IllegalArgumentException &&
                error !is TimeoutCancellationException) throw error
            hadFailure = true
            val kind = LyricFailure.from(error)
            failure = kind
            lyricEvent(source, "resolve.${kind.name.lowercase()}", level = LogLevel.WARN)
            null
        }

        if (source != LyricSource.Automatic) {
            val selected = localInputs.documents[source]?.let { localSelection(source, it, identity.duration) }
                ?: if (source !in LyricSource.online || !connected()) {
                    if (source in LyricSource.online) { hadFailure = true; failure = LyricFailure.Network }
                    null
                } else attempt {
                    val manual = request.choice.recording
                    if (manual != null) withTimeout(15_000) { search.manual(identity, source, manual) }
                    else {
                        // A timeout probing alternatives cannot erase the provider's
                        // usable first reply. Never leave this provider in this mode.
                        val found = mutableListOf<LyricSelection>()
                        val done = withTimeoutOrNull(15_000) {
                            search.find(identity, source, native == source, singleProvider = true) {
                                if (found.isEmpty() && best == null) update(it)
                                found += it
                            }
                        }
                        if (done == null) {
                            hadFailure = true
                            failure = LyricFailure.Network
                            lyricEvent(source, "stop.timeout")
                        }
                        found.takeIf { it.isNotEmpty() }?.let { LyricCandidates.select(it, identity.duration, automatic = false) }
                    }
                }
            // A single manually chosen recording cannot rule out the whole catalogue.
            if (source in LyricSource.online && (selected != null || !hadFailure && request.choice.recording == null)) {
                checks.online(source, selected != null, native, gateway)
            }
            if (selected != null) {
                fetchedCurrent = true
                val old = best
                if (old == null || selected.quality.preserves(old.quality) || source !in LyricSource.online) {
                    best = selected
                    update(selected)
                } else hadFailure = true
            }
            return finish()
        }

        // Local data is progressive just like the provider's own response.
        consider(localInputs.documents.map { (origin, document) -> localSelection(origin, document, identity.duration) })
        if (!request.onlineAllowed) return finish()
        if (!connected()) {
            hadFailure = true
            failure = LyricFailure.Network
            return finish()
        }
        if (reusable && best?.canFinishEarly == true) return LyricResolution(best)
        if (!refresh && fetchedCurrent && best?.let { it.canFinishEarly && it.source in localInputs.documents } == true)
            return finish()

        priorityPending = !discovery.collect(identity, checks, { LyricCandidates.reference(candidates) }, { kind ->
            hadFailure = true
            if (failure != LyricFailure.Network) failure = kind
        }) { item ->
            consider(listOf(item))
            // A preferred cached preview may stay visible while the first
            // wave settles. Only fresh evidence controls expansion.
            preference?.takeUnless { it.needsRepair }?.primary
        }
        if (best?.canFinishEarly != true) lyricEvent(source, "stop.exhausted")
        return finish()
    }

    /** A weak refresh must not evict a good offline result or renew its age. */
    private fun replacesPreview(
        old: LyricSelection, next: LyricSelection, decision: LyricCandidates.Preference, clocks: LyricClockChecks,
    ): Boolean {
        if (next.document.instrumental) return next.match.confidence == LyricConfidence.Direct
        if (old.document.instrumental || old.match.confidence == LyricConfidence.Metadata) return true
        if (next.match.confidence == LyricConfidence.Metadata) return false
        if (old.match.confidence != LyricConfidence.Direct && next.match.confidence == LyricConfidence.Direct &&
            next.quality.lineCount >= 3 && !LyricFusion.agrees(next.document, old.document)) return true
        if (!decision.needsRepair && next.fullyTimed && (!old.fullyTimed || old.bodyFused) &&
            next.quality.completeness + .07 >= old.quality.completeness) return true
        return LyricSourcePreference.replacesPreview(old, next, clocks) ?: next.quality.preserves(old.quality)
    }

    override suspend fun manualSearch(track: Track, source: LyricSource, query: String): List<LyricHit> =
        withContext(Dispatchers.Default + CodaLogger.context()) {
            lyricEvent(source, "manual.search")
            gateway.search(source, query.trim().take(220)).distinctBy { it.recording.id }
                .sortedByDescending { LyricMatching.match(track, it.recording, instrumental = false)?.score ?: 0.0 }
        }

    private fun localSelection(source: LyricSource, document: LyricDocument, duration: Long) =
        LyricSelection(source, null, document, LyricMatch(104.0, LyricConfidence.Direct, 0), LyricQuality.evaluate(document, duration))
}
