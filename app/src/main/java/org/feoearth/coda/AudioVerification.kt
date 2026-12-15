// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/**
 * Whether a resolution may hand an uninspected resource straight to the player
 * or must keep running the up-front probe.
 *
 * This is derived from the request itself, never from a user-facing switch:
 * an existing preference or an explicit resource binding is what makes a
 * request strict.
 */
internal enum class AudioVerificationPolicy {
    /** Trust a trusted source's declared tier and let playback confirm it. */
    Fast,

    /** Keep probing before the resource reaches the player. */
    Strict,
}

/**
 * Derives the verification policy for one resolution.
 *
 * Ordinary playback, shuffle, automatic track changes and queue prefetch take
 * the fast path. Everything that depends on the resolved resource being exactly
 * what the user asked for stays strict:
 *
 * - downloads and offline integrity certification,
 * - an explicitly pinned source, token or resource identity,
 * - "always highest" and Spatial-first selection, which must judge the real
 *   format against the output device rather than a declaration,
 * - source optimisation and switching to the best source,
 * - an explicit retry target.
 */
internal fun audioVerificationPolicy(
    intent: PlaybackIntent,
    preference: PlaybackPreference,
    origin: PlaybackOrigin,
    recovery: StreamRecovery? = null,
): AudioVerificationPolicy {
    // An explicit resource binding is what makes a request strict. `requestedQuality` is only the
    // preference echoed onto the origin, so it never pins a request on its own.
    val pinned = origin.requestedToken != null || origin.resourceIdentity != null || origin.resourceDiscovery
    val retrying = recovery?.target != null || recovery?.customTarget != null
    val strict = intent == PlaybackIntent.Download ||
        preference.highest || preference.exact ||
        preference.preferSpatialAudio || preference.quality == AudioQuality.Spatial ||
        pinned || retrying
    return if (strict) AudioVerificationPolicy.Strict else AudioVerificationPolicy.Fast
}

/**
 * Remembers what a source's declared tier really proved, per source identity, per source revision,
 * per platform and per declared tier.
 *
 * The ledger answers one question: has this source proved, with independent media that was really
 * read, that what it declares for this tier is the complete audio it serves? Nothing else earns
 * the fast path: a script identity, a matched recording, a request token and a network grant say
 * nothing about the bytes behind an address.
 *
 * One recording is one sample however often it is read, so a song that is replayed, confirmed
 * twice or served from the buffer never looks like independent proof. A source that misdeclares a
 * tier loses the fast path for that tier once that is a pattern, and media that was not the whole
 * recording that was asked for — a preview, another recording, a duration nobody measured — costs
 * the source its proof at once. Records decay so a source that fixes its metadata is not penalised
 * forever, and a new source revision starts clean.
 */
internal object AudioClaimTrust {
    private const val WINDOW = 8
    private const val MIN_SAMPLES = 3
    private const val MISMATCH_LIMIT = 2
    private const val DECAY_MS = 30 * 60_000L
    private const val MAX_RECORDS = 128
    private const val MAX_EVIDENCE = 32

    /** What one inspected resource really proved about the source that served it. */
    internal enum class Outcome {
        /** Real media was read, it was the whole recording that was asked for, and its tier is what the source declared. */
        Match,

        /** Real media was read but its tier is not the one the source declared. */
        Mismatch,

        /** What was read was not the whole recording that was asked for: a preview, another recording or a duration nobody measured. */
        Incomplete,

        /** Real media was read but its tier stayed unknown: neither proof nor a contradiction. */
        Unknown,
    }

    private class Record {
        /** Oldest first; only conclusive outcomes are kept. */
        val outcomes = ArrayDeque<Outcome>(WINDOW)

        /** Recordings that already counted, so one piece of media stays one sample. */
        val evidence = LinkedHashSet<String>()
        var lastTouched = 0L
    }

    private val records = HashMap<String, Record>()

    private fun key(source: String?, revision: String?, platform: String?, declared: AudioQuality?): String? {
        val id = source?.takeIf(String::isNotBlank) ?: return null
        val tier = declared ?: return null
        return "$id\u0000${revision.orEmpty()}\u0000${platform.orEmpty()}\u0000${tier.wire}"
    }

    private fun Record.trim() {
        while (outcomes.size > WINDOW) outcomes.removeFirst()
        while (evidence.size > MAX_EVIDENCE) evidence.remove(evidence.first())
    }

    /** Drops expired records, then the least recently touched ones, so the ledger stays bounded. */
    private fun evictLocked(now: Long) {
        val expired = records.entries.filter { now - it.value.lastTouched > DECAY_MS }.map { it.key }
        expired.forEach(records::remove)
        while (records.size >= MAX_RECORDS) {
            val oldest = records.entries.minByOrNull { it.value.lastTouched }?.key ?: return
            records.remove(oldest)
        }
    }

    private fun record(
        source: String?, declared: AudioQuality?, revision: String?, platform: String?, now: Long,
    ): Record? {
        val key = key(source, revision, platform, declared) ?: return null
        val record = records[key] ?: return null
        if (now - record.lastTouched > DECAY_MS) {
            records.remove(key)
            return null
        }
        return record
    }

    /**
     * Records one inspected outcome and returns what it proved, or null when nothing was observed.
     *
     * Uninspected resources are never counted, and neither is media whose real tier stayed unknown:
     * that is [Outcome.Unknown], which never opens the fast path, never costs a source its record
     * and never keeps an ageing record alive.
     *
     * [complete] says whether the media that was read really was the whole recording that was asked
     * for. An inspected resource whose own duration could not be measured, that was a preview or
     * that did not match the recording counts as [Outcome.Incomplete] — an integrity failure that is
     * kept apart from a tier the source simply mislabelled.
     *
     * [evidence] names the media the observation is about, so the same recording read again is never
     * counted twice. A [Outcome.Match] nobody can name is not independent proof and is not counted.
     */
    @Synchronized
    fun observe(
        source: String?, declared: AudioQuality?, actual: AudioQuality?,
        revision: String? = null, platform: String? = null, evidence: String? = null,
        complete: Boolean = true, now: Long = System.currentTimeMillis(),
    ): Outcome? {
        val key = key(source, revision, platform, declared) ?: return null
        val outcome = when {
            !complete -> Outcome.Incomplete
            actual == null -> Outcome.Unknown
            declared == actual -> Outcome.Match
            else -> Outcome.Mismatch
        }
        if (outcome == Outcome.Unknown) return outcome
        if (outcome == Outcome.Match && evidence == null) return outcome
        evictLocked(now)
        val record = records.getOrPut(key) { Record() }
        // One recording is one sample however often it is read: replayed, confirmed twice or served
        // from the buffer, the same media must never look like independent proof. An integrity
        // failure is the exception, because media that is not the whole recording must never be
        // hidden behind an earlier read of the same recording.
        val firstRead = evidence == null || record.evidence.add(evidence)
        if (!firstRead && outcome != Outcome.Incomplete) return outcome
        record.lastTouched = now
        record.outcomes.addLast(outcome)
        record.trim()
        return outcome
    }

    /**
     * Whether this source must be probed again before its claim is trusted.
     *
     * A tier that keeps being mislabelled loses the fast path once that is a pattern; media that was
     * not the whole recording that was asked for costs the source its claim at once.
     */
    @Synchronized
    fun requiresVerification(
        source: String?, declared: AudioQuality?,
        revision: String? = null, platform: String? = null, now: Long = System.currentTimeMillis(),
    ): Boolean = record(source, declared, revision, platform, now)?.let(::disproved) ?: false

    /** Share of recent observations where the declared tier matched the complete media. */
    @Synchronized
    fun accuracy(
        source: String?, declared: AudioQuality?, revision: String? = null, platform: String? = null,
    ): Double? {
        val record = key(source, revision, platform, declared)?.let(records::get) ?: return null
        if (record.outcomes.isEmpty()) return null
        return record.outcomes.count { it == Outcome.Match }.toDouble() / record.outcomes.size
    }

    /**
     * Whether this source has proved, for [declared], that what it declares really is the complete
     * audio it serves.
     *
     * Proof is at least [MIN_SAMPLES] independent, real, complete and accurate observations, and a
     * record that has decayed, that has been disproved or that never reached that many samples has
     * no proof: those resources keep the up-front probe until real media has proved them.
     */
    @Synchronized
    fun proven(
        source: String?, declared: AudioQuality?,
        revision: String? = null, platform: String? = null, now: Long = System.currentTimeMillis(),
    ): Boolean {
        val record = record(source, declared, revision, platform, now) ?: return false
        if (record.outcomes.count { it == Outcome.Match } < MIN_SAMPLES) return false
        return !disproved(record)
    }

    @Synchronized
    fun reset() = records.clear()

    private fun disproved(record: Record): Boolean {
        // Media that was not the whole recording that was asked for is never a near miss: one such
        // outcome is enough to stop trusting this source's declaration for this tier.
        if (record.outcomes.any { it == Outcome.Incomplete }) return true
        val mismatches = record.outcomes.count { it == Outcome.Mismatch }
        return mismatches >= MISMATCH_LIMIT && mismatches * 2 > record.outcomes.size
    }
}

/**
 * Identity of the media one observation is about.
 *
 * The recording itself is the identity, never the address that served it: a re-signed address for
 * the same song is still the same sample, and a different recording is a different one.
 */
internal fun claimEvidenceId(audio: OfficialAudio, track: Track): String? =
    audio.matchedTrackId?.takeIf(String::isNotBlank) ?: track.id.takeIf(String::isNotBlank)

/**
 * Whether one source may hand an uninspected resource to the player for [declared].
 *
 * Only ordinary audio qualifies: special tiers (Master, Spatial, Effect) must still be judged
 * against the real media and the output device. An identity, a matched recording, a request token
 * and a network grant prove nothing about the bytes behind an address, so the shortcut is earned
 * by independent media that was really read: an unknown source, a decayed record, a record that
 * never reached enough independent proof and a disproved claim all keep the up-front probe.
 *
 * This only ever decides whether the up-front probe may be deferred to playback. It never stands in
 * for the identity and completeness checks the resource in front of the caller still has to pass.
 */
internal fun fastResolutionAllowed(
    policy: AudioVerificationPolicy, source: String?, declared: AudioQuality?, revision: String? = null,
    platform: String? = null,
): Boolean = policy == AudioVerificationPolicy.Fast && declared != null && !declared.isSpecial &&
    AudioClaimTrust.proven(source, declared, revision, platform)

/**
 * Whether an inspected resource is real evidence that its source serves complete audio.
 *
 * An address that answers is not evidence of a whole song: the media must have been read, must not
 * be a preview, and must report its own measured duration for the recording that was asked for.
 */
internal fun OfficialAudio.provesCompleteAudio(track: Track): Boolean =
    verified && !preview && durationMs != null &&
        durationEvidence == AudioHeader.DurationEvidence.Actual &&
        (track.duration <= 0 || PlaybackDuration.matches(track.duration, durationMs))

/** What the player actually read from the media behind a resource it was handed. */
internal data class PlaybackMediaEvidence(
    val quality: AudioQuality,
    val mime: String? = null,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val channels: Int = 0,
    val bitrate: Int? = null,
    /**
     * Duration the player itself measured from the media, never a catalogue fallback: a declared
     * duration proves nothing about the bytes that were read.
     */
    val measuredDurationMs: Long? = null,
)

/**
 * Applies what the player read to a resource that skipped the up-front probe.
 *
 * Returns null unless the resource was still uninspected and the evidence names a real media
 * format, so "the player became ready" alone can never certify anything and an already inspected
 * resource is never rewritten. Parameters the media did not report stay unknown instead of
 * inheriting the source's claim: only a duration the player measured from the media itself may
 * become [AudioHeader.DurationEvidence.Actual].
 */
internal fun OfficialAudio.confirmedBy(evidence: PlaybackMediaEvidence): OfficialAudio? {
    if (verification.inspected || preview) return null
    val mime = evidence.mime?.takeIf(String::isNotBlank) ?: return null
    val bitrate = evidence.bitrate?.takeIf { it > 0 }
    val durationMs = evidence.measuredDurationMs?.takeIf { it > 0L }
    return copy(
        quality = evidence.quality,
        verification = audioVerification(inspected = true, declared = declaredQuality, actual = evidence.quality),
        specification = AudioSpecification(
            mime = mime,
            sampleRate = evidence.sampleRate.coerceAtLeast(0),
            bitsPerSample = evidence.bitsPerSample.coerceAtLeast(0),
            channels = evidence.channels.coerceAtLeast(0),
            bitrate = bitrate,
        ),
        bitrate = bitrate,
        estimatedBitrate = false,
        bitrateSource = if (bitrate != null) AudioBitrateSource.PlaybackFormat else AudioBitrateSource.Unknown,
        durationMs = durationMs,
        durationEvidence = if (durationMs != null) AudioHeader.DurationEvidence.Actual
            else AudioHeader.DurationEvidence.Unknown,
    )
}

/**
 * Whether a stored resource may still be handed out under [policy], given what is now known about
 * its source. An inspected resource is always servable; an uninspected one is servable only while
 * its source has proved this tier with independent real media, and stops being servable as soon as
 * that proof decays, the claim is disproved or the caller demands strict verification.
 */
internal fun ResolvedPlayback.stillServable(policy: AudioVerificationPolicy): Boolean {
    val audio = this.audio
    if (audio.verified) return audio.trustedForPlayback
    if (!audio.trustedForPlayback) return false
    return fastResolutionAllowed(
        policy,
        audio.sourceId ?: audio.sourcePlatform ?: origin.track.playbackProvider?.name,
        audio.declaredQuality, audio.pluginMedia?.revision ?: audio.sourceRevision,
        audio.sourcePlatform ?: origin.track.playbackProvider?.name,
    )
}
