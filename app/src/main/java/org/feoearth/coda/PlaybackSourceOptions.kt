// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.SystemClock
import androidx.core.os.BundleCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal enum class PlaybackSourceState { Unqueried, Loading, Available, NoMatch, AuthorizationRequired, RateLimited, Timeout, Failed }

internal fun playbackSourceState(error: String?): PlaybackSourceState {
    val text = error.orEmpty().lowercase()
    return when {
        error == null -> PlaybackSourceState.Loading
        "429" in text || "限流" in text || "频率过高" in text -> PlaybackSourceState.RateLimited
        "授权" in text || "权限" in text || "approval" in text || "access denied" in text -> PlaybackSourceState.AuthorizationRequired
        "超时" in text || "timeout" in text || "查找超时" in text -> PlaybackSourceState.Timeout
        "没有找到" in text || "无匹配" in text || "暂无可核验" in text || "没有同一录音" in text -> PlaybackSourceState.NoMatch
        else -> PlaybackSourceState.Failed
    }
}

internal data class PlaybackSourceOption(
    val title: String, val selection: PlaybackSelection, val facts: PlaybackResourceFacts? = null,
    val error: String? = null,
    val state: PlaybackSourceState = if (facts != null && error == null) PlaybackSourceState.Available else playbackSourceState(error),
    val requestedQuality: AudioQuality? = facts?.requestedQuality,
    // A platform may advertise a lower tier to a guest. This does not prove the file's quality.
    val offeredQuality: AudioQuality? = null,
) {
    fun encode(): Bundle = Bundle().apply {
        putString("title", title)
        when (selection) {
            is PlaybackSelection.Platform -> {
                putString("platform", selection.provider.name)
                putString("local-key", selection.localKey)
                putString("source-tier", selection.quality?.wire)
                putString("selected-resource-identity", selection.resourceIdentity)
            }
            is PlaybackSelection.Script -> {
                putString("script", selection.id)
                putString("platform", selection.provider?.name)
                putString("source-tier", selection.quality?.wire)
                putString("source-token", selection.token)
                putBoolean("source-resource-discovery", selection.resourceDiscovery)
                putString("selected-resource-identity", selection.resourceIdentity)
            }
        }
        putString("error", error)
        putString("state", state.name)
        putString("query-requested-quality", requestedQuality?.wire)
        putString("offered-quality", offeredQuality?.wire)
        facts?.let {
            putString("tier", it.quality?.quality?.wire)
            putInt("bitrate", it.quality?.bitrate ?: 0)
            putBoolean("estimated", it.quality?.estimated == true)
            putString("bitrate-source", it.quality?.bitrateSource?.wire)
            putString("mime", it.mime)
            putLong("bytes", it.bytes ?: 0)
            putLong("response", it.responseMs ?: -1)
            putBoolean("preview", it.preview)
            putBoolean("local", it.local)
            putBoolean("cached", it.cached)
            putInt("sample-rate", it.sampleRate ?: 0)
            putInt("bit-depth", it.bitDepth ?: 0)
            putInt("channels", it.channels ?: 0)
            putLong("duration-ms", it.durationMs ?: 0)
            putString("source-id", it.sourceId)
            putString("source-platform", it.sourcePlatform)
            putString("matched-track-id", it.matchedTrackId)
            putString("source-revision", it.sourceRevision)
            putString("requested-quality", it.requestedQuality?.wire)
            putString("requested-token", it.requestedToken)
            putString("verified-quality", it.verifiedQuality?.wire)
            putString("declared-quality", it.declaredQuality?.wire)
            putString("duration-evidence", it.durationEvidence.name)
            putString("resource-identity", it.resourceIdentity)
            putStringArrayList("requested-tokens", ArrayList(it.requestedTokens))
            putString("file-id", it.fileId)
            putBoolean("resource-identity-stable", it.resourceIdentityStable)
        }
    }

    companion object {
        fun decode(bundle: Bundle): PlaybackSourceOption? {
            val title = bundle.getString("title") ?: return null
            val selection = bundle.playbackSelection() ?: return null
            val tier = AudioQuality.parse(bundle.getString("tier"))
            val mime = bundle.getString("mime")
            val sampleRate = bundle.getInt("sample-rate").takeIf { it > 0 }
            val bitDepth = bundle.getInt("bit-depth").takeIf { it > 0 }
            val sourceId = bundle.getString("source-id")
            val sourcePlatform = bundle.getString("source-platform")
            val matchedTrackId = bundle.getString("matched-track-id")
            val sourceRevision = bundle.getString("source-revision")
            val requestedQuality = AudioQuality.parse(bundle.getString("requested-quality"))
            val verifiedQuality = AudioQuality.parse(bundle.getString("verified-quality"))
            val durationEvidence = AudioHeader.DurationEvidence.entries.firstOrNull {
                it.name == bundle.getString("duration-evidence")
            } ?: AudioHeader.DurationEvidence.Unknown
            val facts = if (bundle.containsKey("mime") || tier != null || sourceId != null || sourcePlatform != null) PlaybackResourceFacts(
                when (selection) {
                    is PlaybackSelection.Platform -> selection.provider
                    is PlaybackSelection.Script -> selection.provider
                },
                (selection as? PlaybackSelection.Script)?.id,
                tier?.let {
                    DetectedQuality(
                        quality = it,
                        bitrate = bundle.getInt("bitrate").takeIf { rate -> rate > 0 },
                        estimated = bundle.getBoolean("estimated"),
                        mime = mime,
                        sampleRate = sampleRate,
                        bitDepth = bitDepth,
                        bitrateSource = AudioBitrateSource.parse(bundle.getString("bitrate-source")),
                    )
                },
                mime, bundle.getLong("bytes").takeIf { it > 0 },
                bundle.getLong("response").takeIf { it >= 0 },
                preview = bundle.getBoolean("preview"), local = bundle.getBoolean("local"), cached = bundle.getBoolean("cached"),
                sampleRate = sampleRate, bitDepth = bitDepth,
                channels = bundle.getInt("channels").takeIf { it > 0 },
                durationMs = bundle.getLong("duration-ms").takeIf { it > 0 },
                sourceId = sourceId,
                sourcePlatform = sourcePlatform,
                matchedTrackId = matchedTrackId,
                sourceRevision = sourceRevision,
                requestedQuality = requestedQuality,
                requestedToken = bundle.getString("requested-token"),
                verifiedQuality = verifiedQuality,
                declaredQuality = AudioQuality.parse(bundle.getString("declared-quality")),
                durationEvidence = durationEvidence,
                resourceIdentity = bundle.getString("resource-identity"),
                requestedTokens = bundle.getStringArrayList("requested-tokens")?.toList().orEmpty(),
                fileId = bundle.getString("file-id"),
                resourceIdentityStable = bundle.getBoolean("resource-identity-stable"),
            ) else null
            val error = bundle.getString("error")
            val state = bundle.getString("state")?.let { value -> PlaybackSourceState.entries.firstOrNull { it.name == value } }
                ?: if (facts != null && error == null) PlaybackSourceState.Available else playbackSourceState(error)
            val queryQuality = if (bundle.containsKey("query-requested-quality"))
                AudioQuality.parse(bundle.getString("query-requested-quality")) else facts?.requestedQuality
            return PlaybackSourceOption(title, selection, facts, error, state, queryQuality,
                AudioQuality.parse(bundle.getString("offered-quality")))
        }

        fun decodeAll(bundle: Bundle): List<PlaybackSourceOption> =
            BundleCompat.getParcelableArrayList(bundle, "sources", Bundle::class.java).orEmpty().mapNotNull(::decode)
    }
}

internal fun Bundle.playbackSelection(): PlaybackSelection? {
    val platform = getString("platform")?.let { value -> MusicProvider.decode(value) }
    val tier = AudioQuality.parse(getString("source-tier"))
    val identity = getString("selected-resource-identity") ?: getString("resource-identity")
    getString("script")?.let { return PlaybackSelection.Script(it, platform, tier,
        getString("source-token"), getBoolean("source-resource-discovery"), identity) }
    return platform?.let { PlaybackSelection.Platform(it, tier, identity, getString("local-key")) }
}

internal fun PlaybackSourceOption.exactCustomSelection(): PlaybackSelection.Script? {
    val custom = selection as? PlaybackSelection.Script ?: return null
    val provider = custom.provider ?: facts?.platform ?: return null
    val quality = requestedQuality ?: facts?.verifiedQuality ?: facts?.requestedQuality ?: custom.quality
    val token = facts?.requestedToken ?: custom.token ?: return null
    return custom.copy(provider = provider, quality = quality, token = token,
        resourceIdentity = facts?.resourceIdentity ?: custom.resourceIdentity)
}

internal fun audioRank(quality: AudioQuality?): Int =
    AudioQualityPolicy.highest.indexOf(quality).takeIf { it >= 0 }?.let { AudioQualityPolicy.highest.size - it } ?: 0

/** The global target is deliberately absent. A source claim is never evidence of a complete song. */
internal fun bestPlaybackSource(
    options: List<PlaybackSourceOption>, track: Track? = null, preferSpatial: Boolean = false,
    playing: PlaybackResourceFacts? = null,
): PlaybackSourceOption? {
    fun facts(row: PlaybackSourceOption) = if (row.matchesCurrentPlayback(playing)) playing else row.facts
    fun rank(row: PlaybackSourceOption): Int {
        val tier = facts(row)?.verifiedQuality ?: return 0
        return when (tier) {
            AudioQuality.Spatial -> if (preferSpatial) 103 else 100
            AudioQuality.Master -> 102
            AudioQuality.Effect -> 101
            else -> audioRank(tier)
        }
    }
    return options.filter { row ->
        val media = facts(row) ?: return@filter false
        row.state == PlaybackSourceState.Available && row.error == null && row.facts != null &&
            media.verifiedQuality != null && !media.preview && (track == null ||
            media.durationEvidence == AudioHeader.DurationEvidence.Actual && media.durationMs != null &&
                (track.duration <= 0 || PlaybackDuration.matches(track.duration, media.durationMs)))
    }.minWithOrNull(
        compareByDescending<PlaybackSourceOption>(::rank)
            .thenByDescending { it.facts?.local == true || it.facts?.cached == true }
            .thenByDescending { track != null && it.selection is PlaybackSelection.Platform &&
                it.selection.provider == track.playbackProvider }
            .thenByDescending { it.selection is PlaybackSelection.Platform }
            .thenByDescending { it.facts?.sampleRate ?: it.facts?.quality?.sampleRate ?: 0 }
            .thenByDescending { it.facts?.bitDepth ?: it.facts?.quality?.bitDepth ?: 0 }
            .thenByDescending { it.facts?.channels ?: it.facts?.quality?.channels ?: 0 }
            .thenByDescending { it.facts?.quality?.bitrate ?: 0 }
            .thenBy { it.facts?.mime.orEmpty() }
            .thenBy { it.facts?.resourceIdentity.orEmpty() },
    )
}

internal fun PlaybackSourceMode.allowsSelection(selection: PlaybackSelection): Boolean = when (selection) {
    is PlaybackSelection.Platform -> allowsProvider(selection.provider)
    is PlaybackSelection.Script -> allowsSource(custom = true)
}

// Local copies use a Platform selection even when the bytes were obtained through LX.
internal fun PlaybackSourceMode.allowsOption(option: PlaybackSourceOption): Boolean =
    if (option.localKey != null && (option.facts?.sourceId != null || option.facts?.scriptId != null))
        allowsSource(custom = true)
    else allowsSelection(option.selection)

internal fun preferredPlaybackSource(
    options: List<PlaybackSourceOption>, preference: PlaybackPreference,
): PlaybackSourceOption? {
    fun quality(option: PlaybackSourceOption) = option.facts?.verifiedQuality ?: option.facts?.quality?.quality
    val candidates = options.filter { option ->
        preference.sourceMode.allowsOption(option) && option.state == PlaybackSourceState.Available && option.error == null &&
            option.facts != null && audioRank(quality(option)) > 0
    }
    return candidates.minWithOrNull(
        Comparator<PlaybackSourceOption> { first, second ->
            comparePlaybackQuality(preference, quality(first), quality(second))
        }.thenByDescending { it.facts?.sampleRate ?: it.facts?.quality?.sampleRate ?: 0 }
            .thenByDescending { it.facts?.bitDepth ?: it.facts?.quality?.bitDepth ?: 0 }
            .thenByDescending { it.facts?.channels ?: it.facts?.quality?.channels ?: 0 }
            .thenByDescending { it.facts?.quality?.bitrate ?: 0 }
            .thenBy { it.facts?.mime.orEmpty() }
            .thenBy { it.facts?.resourceIdentity.orEmpty() }
            .thenByDescending { it.selection is PlaybackSelection.Platform },
    )
}

internal fun playbackSourceOption(stream: ResolvedPlayback, title: String): PlaybackSourceOption {
    val provider = stream.facts().platform
    val tier = stream.audio.quality
    val script = stream.origin.scriptId
    val requested = stream.audio.requestedQuality ?: tier
    val identity = stream.facts().resourceIdentity
    val selection = if (script == null) PlaybackSelection.Platform(requireNotNull(provider), tier, identity)
        else PlaybackSelection.Script(script, provider, requested, stream.audio.requestedToken,
            stream.origin.resourceDiscovery, identity)
    return PlaybackSourceOption(title, selection, stream.facts(), requestedQuality = requested)
}

internal fun playbackSourceDiscoveryOption(
    title: String, scriptId: String, provider: MusicProvider, requestedToken: String,
    requestedQuality: AudioQuality?, actualQuality: AudioQuality?, facts: PlaybackResourceFacts,
): PlaybackSourceOption {
    val exactFacts = facts.copy(
        requestedQuality = requestedQuality,
        requestedToken = requestedToken,
        verifiedQuality = actualQuality,
    )
    val selection = PlaybackSelection.Script(scriptId, provider, actualQuality, requestedToken,
        resourceDiscovery = true, resourceIdentity = exactFacts.resourceIdentity)
    return PlaybackSourceOption(title, selection, exactFacts, requestedQuality = requestedQuality)
}

internal interface PlaybackSourceCatalog {
    val sources: List<CustomAudioSource>
    fun sourceRevision(id: String): String?
    fun isIsolated(id: String): Boolean
}

private class LxPlaybackSourceCatalog(private val source: LxSource) : PlaybackSourceCatalog {
    override val sources: List<CustomAudioSource> get() = source.sources.value
    override fun sourceRevision(id: String): String? = source.sourceRevision(id)
    override fun isIsolated(id: String): Boolean = source.isIsolated(id)
}

internal class PlaybackSourceOptions(private val routing: PlaybackRouting, private val scripts: PlaybackSourceCatalog) {
    constructor(routing: PlaybackRouting, scripts: LxSource) : this(routing, LxPlaybackSourceCatalog(scripts))

    private data class Cached(val resource: ResolvedPlayback, val expiresAt: Long)
    private data class Key(val track: String, val selection: PlaybackSelection, val preference: PlaybackPreference)
    private val recent = LinkedHashMap<Key, Cached>(32, .75f, true)
    private val probeLimit = Semaphore(8)
    private val customProbeLimit = Semaphore(4)
    private val customStartGate = Mutex()
    private var lastCustomStartNs = 0L

    @Synchronized
    fun known(track: Track, provider: MusicProvider, tier: AudioQuality?): PlaybackSourceOption? {
        val now = SystemClock.elapsedRealtime()
        val grant = recent.entries.lastOrNull { (key, cached) ->
            val selection = key.selection as? PlaybackSelection.Platform
            key.track == track.id && selection?.provider == provider && selection.resourceIdentity != null &&
                cached.expiresAt > now && cached.resource.reusable() && cached.resource.audio.verified &&
                (tier == null || tier == (cached.resource.audio.requestedQuality ?: selection.quality)) &&
                matchesSelection(track, selection, cached.resource)
        }?.value?.resource ?: return null
        return playbackSourceOption(grant, provider.label).copy(requestedQuality = tier ?: grant.audio.quality)
    }

    @Synchronized
    fun prepared(track: Track, selection: PlaybackSelection?, preference: PlaybackPreference): ResolvedPlayback? {
        val key = Key(track.id, selection ?: return null, preference)
        val pinned = when (selection) {
            is PlaybackSelection.Platform -> selection.resourceIdentity
            is PlaybackSelection.Script -> selection.resourceIdentity
        }
        val match = if (key in recent) key else recent.keys.lastOrNull { candidate ->
            pinned != null && candidate.track == track.id && selection == candidate.selection
        } ?: return null
        val cached = recent[match] ?: return null
        if (match != key && !cached.resource.audio.verified || cached.expiresAt <= SystemClock.elapsedRealtime() || !cached.resource.reusable() ||
            !matchesSelection(track, selection, cached.resource)) {
            recent.remove(match)
            return null
        }
        return cached.resource
    }

    internal fun matchesSelection(track: Track, selection: PlaybackSelection, stream: ResolvedPlayback): Boolean {
        val facts = stream.facts()
        if (track.id != stream.origin.track.id && !PlaybackIdentity.sameRecording(track, stream.origin.track)) return false
        val provider = facts.platform ?: return false
        return when (selection) {
            is PlaybackSelection.Platform -> stream.origin.scriptId == null && facts.sourceId == null &&
                stream.accountRevision == PlaybackStreams.accountRevision(provider) &&
                provider == selection.provider && (selection.quality == null || facts.verifiedQuality == selection.quality) &&
                (selection.resourceIdentity == null || facts.resourceIdentity == selection.resourceIdentity)
            is PlaybackSelection.Script -> stream.origin.scriptId == selection.id && facts.sourceId == selection.id &&
                facts.sourceRevision != null && facts.sourceRevision == scripts.sourceRevision(selection.id) &&
                facts.matchedTrackId != null && (selection.provider == null || provider == selection.provider) &&
                (selection.token == null || facts.requestedToken == selection.token) &&
                (selection.resourceIdentity == null || facts.resourceIdentity == selection.resourceIdentity) &&
                (selection.quality == null ||
                    selection.resourceDiscovery && facts.verifiedQuality == selection.quality ||
                    ((facts.requestedQuality == null || facts.requestedQuality == selection.quality) &&
                        selection.quality.fulfilledBy(facts.verifiedQuality)))
        }
    }

    @Synchronized
    private fun remember(track: Track, selection: PlaybackSelection, preference: PlaybackPreference,
        stream: ResolvedPlayback): ResolvedPlayback {
        if (!stream.reusable()) return stream
        recent[Key(track.id, selection, preference)] = Cached(stream, SystemClock.elapsedRealtime() + 25_000)
        while (recent.size > 48) recent.remove(recent.keys.first())
        return stream
    }

    suspend fun inspectScriptSelection(
        track: Track, selection: PlaybackSelection.Script, customPlatforms: List<MusicProvider>,
    ): PlaybackSourceQueryResponse {
        val provider = selection.provider ?: return PlaybackSourceQueryResponse(emptyList())
        val token = selection.token ?: return PlaybackSourceQueryResponse(emptyList())
        val source = scripts.sources.firstOrNull { it.id == selection.id && it.enabled && !scripts.isIsolated(it.id) }
            ?: return PlaybackSourceQueryResponse(emptyList())
        if (provider !in customPlatforms || token !in CustomSourceScript.declaredTokens(
                source.capabilities.lxTokens(CustomSourceScript.platform(provider)))) {
            return PlaybackSourceQueryResponse(emptyList())
        }
        val tier = CustomSourceScript.qualityOf(token)
        val pending = PlaybackSourceOption(source.name, selection, requestedQuality = tier)
        val row = querySingleTier(pending) {
            val target = PlaybackPreference(tier ?: AudioQuality.Standard, false, exact = true)
            val stream = customProbeLimit.withPermit {
                paceCustomProbe()
                routing.custom(track, selection.id, target, provider, token, resourceDiscovery = true,
                    requestPriority = LxRequestPriority.Probe)
            }
            val option = playbackSourceDiscoveryOption(source.name, selection.id, provider, token, tier,
                stream.audio.quality, stream.facts())
            remember(track, option.selection, target, stream)
            option
        }
        return PlaybackSourceQueryResponse(listOf(row))
    }

    suspend fun inspectPlatform(
        track: Track, provider: MusicProvider, official: ResolvedPlayback?, preference: PlaybackPreference,
        requestQuality: AudioQuality? = null,
    ): List<PlaybackSourceOption> {
        var failure: Exception? = null
        val requested = requestQuality?.let { preference.copy(quality = it, highest = false) } ?: preference
        val stream = officialResource(track, provider, requested, official) { failure = it }
        if (stream == null) {
            val error = failure?.let(::playbackFailureMessage) ?: "暂无可核验整曲"
            return listOf(PlaybackSourceOption(provider.label, PlaybackSelection.Platform(provider, requestQuality), error = error,
                state = playbackSourceState(error), requestedQuality = requestQuality))
        }
        // A verified downgrade is playable. Keep both the request and the measured tier.
        return listOf(option(track, stream, provider.label,
            requestQuality ?: stream.audio.requestedQuality ?: stream.audio.quality))
    }

    private suspend fun officialResource(track: Track, provider: MusicProvider, preference: PlaybackPreference,
        fallback: ResolvedPlayback?, onFailure: ((Exception) -> Unit)? = null,
    ): ResolvedPlayback? {
        if (!provider.canProbeAudio()) {
            onFailure?.invoke(TrackUnavailable("插件未授权音质探测"))
            return null
        }
        val selection = PlaybackSelection.Platform(provider)
        val account = PlaybackStreams.accountRevision(provider)
        prepared(track, selection, preference)?.takeIf { it.accountRevision == account }?.let { return it }
        val rank = racePlayback(listOf(provider), 0, 9_000, ::playbackFailureMessage) {
            probeLimit.withPermit { routing.official(track, provider, preference, requestPriority = LxRequestPriorityState(LxRequestPriority.Probe)) }
        }
        val resolved = rank.choice?.second?.let { remember(track, selection, preference, it) }
            ?: fallback?.takeIf { it.origin.track.playbackProvider == provider && it.accountRevision == account }
        if (resolved == null) onFailure?.invoke(rank.causes[provider] ?: IOException(rank.failures[provider] ?: "暂无可核验整曲"))
        return resolved
    }

    private fun option(
        track: Track, stream: ResolvedPlayback, title: String,
        requestedQuality: AudioQuality? = stream.audio.requestedQuality ?: stream.audio.quality,
    ): PlaybackSourceOption {
        val tier = stream.audio.quality
        val option = playbackSourceOption(stream, title).copy(requestedQuality = requestedQuality)
        val selection = option.exactCustomSelection()
        val exact = selection != null
        val pinned = if (selection != null) option.copy(selection = selection) else option
        if (tier != null) remember(track, pinned.selection,
            PlaybackPreference(requestedQuality ?: tier, false, exact = exact), stream)
        return pinned
    }

    private suspend fun paceCustomProbe() = customStartGate.withLock {
        val next = lastCustomStartNs + 250_000_000L
        val wait = next - System.nanoTime()
        if (wait > 0) delay((wait / 1_000_000L + 1).coerceAtLeast(1))
        lastCustomStartNs = System.nanoTime()
    }
}

internal object PlaybackFailures {
    private data class Failure(val message: String, val issue: PlaybackRouteIssue?)
    private val entries = object : LinkedHashMap<String, Failure>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Failure>?) = size > 64
    }

    @Synchronized fun set(id: String, failure: String, issue: PlaybackRouteIssue? = null) {
        entries[id] = Failure(failure, issue)
    }
    @Synchronized fun get(id: String): String? = entries[id]?.message
    @Synchronized fun issue(id: String?, message: String?): PlaybackRouteIssue? =
        entries[id]?.takeIf { it.message == message }?.issue
    @Synchronized fun clear(id: String) { entries.remove(id) }
}
