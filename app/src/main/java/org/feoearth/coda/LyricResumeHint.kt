// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** One pointer to the last confirmed recording. No media URL, track payload, user
 * identifier or second copy of the lyrics. The queue slot survives a process restart
 * whereas the audio resource UUID does not. */
internal data class LyricResumeHint(
    private val occurrence: String,
    val suffix: String,
    val binding: String,
    private val choiceKey: String,
    val digest: String,
) {
    fun encode() = listOf(occurrence, suffix, binding, choiceKey, digest).joinToString(":")
    fun matches(slot: String, track: Track) = occurrence == occurrenceKey(slot, track)
    fun accepts(request: LyricRequest) = choiceKey == choiceDigest(request)

    companion object {
        private val hash = Regex("[a-f0-9]{64}")
        private fun occurrenceKey(slot: String, track: Track) =
            Hashing.sha256Hex(slot + "\u0000" + LyricRecording(track).binding)
        private fun choiceDigest(request: LyricRequest) =
            Hashing.sha256Hex(LyricRequest(request.track, request.choice).cacheKey)

        fun forRequest(slot: String, request: LyricRequest): LyricResumeHint? {
            val target = request.recording
            if (target.resume != null || target.queue.localUri != null ||
                target.actual == target.queue && target.storageId == target.queue.id) return null
            return LyricResumeHint(occurrenceKey(slot, target.queue), target.storageId.removePrefix(target.queue.id),
                target.binding, choiceDigest(request), Hashing.sha256Hex(request.cacheKey))
        }

        fun decode(raw: String?): LyricResumeHint? {
            val fields = raw?.split(':', limit = 6) ?: return null
            if (fields.size != 5 || !hash.matches(fields[0]) || fields.drop(2).any { !hash.matches(it) }) return null
            val suffix = fields[1]
            if (suffix.isNotEmpty() && (!suffix.startsWith('/') || !hash.matches(suffix.drop(1)))) return null
            return LyricResumeHint(fields[0], suffix, fields[2], fields[3], fields[4])
        }
    }
}
