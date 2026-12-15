// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Stable, non-secret identity of one completely verified streaming resource. */
internal data class PlaybackCacheIdentity(
    val sourceId: String?,
    val platform: MusicProvider?,
    val matchedTrackId: String,
    val sourceRevision: String?,
    val accountRevision: String?,
    val requestedQuality: AudioQuality,
    val requestedHighest: Boolean,
    val verifiedQuality: AudioQuality?,
    val durationMs: Long?,
    val targetDurationMs: Long,
    val durationEvidence: AudioHeader.DurationEvidence,
    val integrityVerified: Boolean,
    val preview: Boolean,
    val requestedToken: String? = null,
    val resourceIdentity: String? = null,
    /**
     * Identity of the bytes themselves, stable while a source re-signs its address.
     *
     * [resourceIdentity] names the resource as one request saw it and may change with every
     * signature, so it still decides whether an entry answers an exact request, but it can never
     * key buffered bytes. Only this identity may.
     */
    val bufferIdentity: String? = null,
) {
    fun cacheKeyMaterial(): String = listOf(
        sourceId.orEmpty(), platform?.name.orEmpty(), matchedTrackId, sourceRevision.orEmpty(), accountRevision.orEmpty(),
        requestedQuality.wire, requestedHighest.toString(), requestedToken.orEmpty(), bufferIdentity.orEmpty(),
        verifiedQuality?.wire.orEmpty(), durationMs?.toString().orEmpty(),
        targetDurationMs.toString(), durationEvidence.name, integrityVerified.toString(), preview.toString(),
    ).joinToString("\u0000")

    fun matches(expected: PlaybackCacheIdentity): Boolean {
        if (!integrityVerified || preview) return false
        if (sourceId != expected.sourceId || platform != expected.platform || matchedTrackId != expected.matchedTrackId ||
            sourceRevision != expected.sourceRevision || accountRevision != expected.accountRevision ||
            requestedQuality != expected.requestedQuality || requestedHighest != expected.requestedHighest ||
            requestedToken != expected.requestedToken ||
            expected.resourceIdentity != null && resourceIdentity != expected.resourceIdentity ||
            expected.bufferIdentity != null && bufferIdentity != expected.bufferIdentity) return false
        if (expected.verifiedQuality != null && verifiedQuality != expected.verifiedQuality) return false
        if (expected.targetDurationMs > 0L && targetDurationMs != expected.targetDurationMs) return false
        if (expected.durationMs != null && durationMs != expected.durationMs) return false
        if (expected.durationEvidence != AudioHeader.DurationEvidence.Unknown && durationEvidence != expected.durationEvidence) return false
        if (targetDurationMs > 0L && (durationEvidence != AudioHeader.DurationEvidence.Actual ||
                durationMs == null || !PlaybackDuration.matches(targetDurationMs, durationMs))) return false
        return true
    }
}

/** Identity for one in-memory LX address resolution, before the media URL is known. */
internal data class CustomPlaybackCacheIdentity(
    val sourceId: String,
    val sourceRevision: String,
    val scriptFingerprint: String,
    val authorizationFingerprint: String,
    val requestedTrackId: String,
    val requestedProvider: MusicProvider?,
    val matchedTrackId: String,
    val sourcePlatform: String,
    val requestedToken: String,
    val requestedQuality: AudioQuality,
    val requestedHighest: Boolean,
    val exact: Boolean,
    val targetDurationMs: Long,
    val allowActualQualityMismatch: Boolean,
    val minimumActualQuality: AudioQuality?,
    val requestedResourceIdentity: String? = null,
    val requestContext: PlaybackRequestContext? = null,
) {
    fun cacheKeyMaterial(): String {
        val identity = listOf(
            sourceId, sourceRevision, scriptFingerprint, authorizationFingerprint, requestedTrackId,
            requestedProvider?.name.orEmpty(), matchedTrackId, sourcePlatform, requestedToken,
            requestedQuality.wire, requestedHighest.toString(), exact.toString(), targetDurationMs.toString(),
            allowActualQualityMismatch.toString(), minimumActualQuality?.wire.orEmpty(), requestedResourceIdentity.orEmpty(),
        )
        val requestIdentity = requestContext?.let {
            listOf(it.resourceId, it.queueSlotId.orEmpty(), it.requestId)
        }.orEmpty()
        return Hashing.sha256Hex((identity + requestIdentity).joinToString("\u0000").toByteArray())
    }
}

/** Identity for sharing only the catalog match, before token-specific URL resolution. */
internal data class CustomPlatformMatchIdentity(
    val sourceId: String,
    val sourceRevision: String,
    val authorizationFingerprint: String,
    val requestedTrackId: String,
    val requestedProvider: MusicProvider?,
    val targetProvider: MusicProvider,
    val targetAccountFingerprint: String,
    val query: String,
    val targetDurationMs: Long,
) {
    fun cacheKeyMaterial(): String = "lx-match:" + Hashing.sha256Hex(
        listOf(
            sourceId, sourceRevision, authorizationFingerprint, requestedTrackId,
            requestedProvider?.name.orEmpty(), targetProvider.name, targetAccountFingerprint,
            query, targetDurationMs.toString(),
        ).joinToString("\u0000").toByteArray(),
    )
}

/** Identity for pure media facts; requested token and quality are intentionally absent. */
internal data class CustomMediaValidationIdentity(
    val sourceId: String,
    val sourceRevision: String,
    val authorizationFingerprint: String,
    val requestedTrackId: String,
    val requestedProvider: MusicProvider?,
    val matchedTrackId: String,
    val sourcePlatform: String,
    val targetDurationMs: Long,
    val resourceAddress: String,
    val requestContext: PlaybackRequestContext? = null,
) {
    fun cacheKeyMaterial(): String {
        val identity = listOf(
            sourceId, sourceRevision, authorizationFingerprint, requestedTrackId,
            requestedProvider?.name.orEmpty(), matchedTrackId, sourcePlatform,
            targetDurationMs.toString(), resourceAddress,
        )
        val requestIdentity = requestContext?.let {
            listOf(it.resourceId, it.queueSlotId.orEmpty(), it.requestId)
        }.orEmpty()
        return "lx-media:" + Hashing.sha256Hex((identity + requestIdentity).joinToString("\u0000").toByteArray())
    }
}

internal fun customPlaybackResourceId(uri: java.net.URI): String =
    "lx:" + Hashing.sha256Hex(uri.toASCIIString()).take(32)

/**
 * Identity of the bytes behind [audio] for the request [identity] names.
 *
 * A resource has three distinct identities and none of them may stand in for another: the logical
 * resource identity ([PlaybackCacheIdentity.resourceIdentity]) names what one request saw and may
 * change with every signature, the playback request identity
 * ([PlaybackCacheIdentity.cacheKeyMaterial]) names who asked for it, and this one names the bytes
 * themselves.
 *
 * Only content a source or a server vouches for may key bytes that were fetched through different
 * addresses: a file id the source assigns to the file, a content digest it published, or a strong
 * entity tag the server attached to the very bytes it served. A file id that is merely a digest of
 * the address, or an address path, names the request and not the content, so it is never accepted.
 *
 * Without such evidence nothing can confirm that two requests return the same bytes — the song,
 * revision, token, variant and declared tier say nothing about them — so the identity becomes
 * [isolated]: bound to the exact request that produced the bytes, and never shared with another
 * one.
 */
internal data class StreamingBufferIdentity(val value: String, val isolated: Boolean)

/** Content identity a source or a server vouches for, or null when nothing verifiable is known. */
internal fun verifiableContentIdentity(audio: OfficialAudio, url: java.net.URI = audio.url.normalize()): String? {
    val addressOnly = setOf(customPlaybackResourceId(url), url.toASCIIString(), url.rawPath)
    val fileId = audio.fileId?.trim()?.takeIf(String::isNotBlank)
    if (fileId != null && fileId !in addressOnly) return "file:$fileId"
    return audio.contentIdentity?.trim()?.takeIf(String::isNotBlank)
}

internal fun streamingBufferIdentity(audio: OfficialAudio, identity: PlaybackCacheIdentity): StreamingBufferIdentity {
    val url = audio.url.normalize()
    verifiableContentIdentity(audio, url)?.let {
        return StreamingBufferIdentity("coda-content:" + Hashing.sha256Hex(it.toByteArray()), isolated = false)
    }
    return StreamingBufferIdentity(
        "coda-isolated:" + Hashing.sha256Hex(
            listOf(url.toASCIIString(), identity.resourceIdentity.orEmpty(), audio.tierCode.orEmpty())
                .joinToString("\u0000").toByteArray(),
        ),
        isolated = true,
    )
}

internal fun PlaybackAccount.cacheFingerprint(): String = Hashing.sha256Hex(
    listOf(id.orEmpty(), credentialFingerprint).joinToString("\u0000").toByteArray(),
)

internal fun officialAudioCacheScope(provider: MusicProvider?, account: PlaybackAccount): String? = provider?.let {
    "${it.name.lowercase()}/${account.cacheFingerprint()}"
}

internal fun customAudioCacheScope(
    sourceId: String?, sourceRevision: String?, provider: MusicProvider?,
): String? {
    if (sourceId.isNullOrBlank() || sourceRevision.isNullOrBlank() || provider == null) return null
    return "lx/$sourceId/$sourceRevision/${provider.name.lowercase()}"
}
