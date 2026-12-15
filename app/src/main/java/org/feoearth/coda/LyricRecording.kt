// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Queue metadata remains the UI identity. Only the resolved catalogue entry owns the media timeline. */
internal data class LyricRecording(
    val queue: Track,
    val actual: Track = queue,
    val source: String? = null,
    val preview: Boolean = false,
    val resume: LyricResumeHint? = null,
) {
    // Never persist a signed URL, an account credential or the transient MediaItem UUID.
    val storageId: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (resume != null) queue.id + resume.suffix
        else if (actual.id == queue.id && source == null && !preview && actual.isrc == queue.isrc)
            queue.id else queue.id + "/" + Hashing.sha256Hex(listOf(actual.id, actual.isrc, source, preview).joinToString("\u0000"))
    }

    val binding by lazy(LazyThreadSafetyMode.PUBLICATION) {
        resume?.binding ?: Hashing.sha256Hex(listOf(storageId, queue.title, queue.artist, queue.album, queue.duration, queue.isrc,
            queue.cloudAccount, actual.id).joinToString("\u0000"))
    }

    fun accepts(selection: LyricSelection): Boolean {
        selection.binding?.let { return it == binding }
        // Legacy offline documents were indexed by the queue ID alone.
        if (storageId != queue.id) return false
        val candidate = selection.recording ?: return false
        return (candidate.id == actual.id && candidate.title == actual.title && candidate.artist == actual.artist &&
            candidate.isrc == actual.isrc && candidate.duration == actual.duration) ||
            LyricMatching.automatic(actual, candidate, instrumental = selection.document.instrumental)?.confidence == LyricConfidence.Recording
    }

    companion object {
        fun from(queue: Track, resource: String?, quality: PlaybackQualityState): LyricRecording? {
            if (queue.localUri != null) return LyricRecording(queue)
            if (resource == null || quality.item != resource || quality.trackId != queue.id) return null
            val origin = quality.origin ?: return null
            val facts = quality.resource
            return resolve(queue, origin.track, facts?.matchedTrackId ?: origin.matchedTrackId,
                facts?.platform ?: origin.customProvider, facts?.sourceId ?: origin.scriptId,
                facts?.durationMs?.takeIf { facts.durationEvidence == AudioHeader.DurationEvidence.Actual },
                facts?.preview == true)
        }

        fun offline(record: OfflineAudioRecord) = with(record.meta) {
            resolve(record.track, record.track, matchedTrackId, sourcePlatform, sourceId, durationMs, false)
        }

        private fun resolve(
            queue: Track, origin: Track, matched: String?, provider: MusicProvider?, source: String?,
            measured: Long?, preview: Boolean,
        ): LyricRecording {
            val id = matched?.takeIf(String::isNotBlank) ?: origin.id
            val candidate = when (id) {
                origin.id -> origin
                queue.id -> queue
                // LX and downloads can retain just the foreign ID. Do not send a QQ numeric ID,
                // Kugou hash, or artist ID belonging to the queue provider along with that ID.
                else -> Track(id, origin.title, origin.artist, origin.album, duration = origin.duration,
                    aliases = origin.aliases, isrc = origin.isrc)
            }
            val actual = if (provider != null && candidate.playbackProvider != provider) {
                // Missing/inconsistent foreign IDs may participate in metadata search only.
                candidate.copy(id = "unresolved:${provider.name}:$id", providerSongID = null, mediaMid = null)
            } else candidate
            val duration = measured?.takeIf { it in 1..86_400_000 && !preview && kotlin.math.abs(it - actual.duration) > 500 } ?: actual.duration
            return LyricRecording(queue, if (duration == actual.duration) actual else actual.copy(duration = duration),
                source, preview)
        }
    }
}
