// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONException
import org.json.JSONObject

/** Only inspect the raw fallback after the normal timeline parser found no content.
 * A catalogue miss, an untimed transcript and an invalid response have different
 * meanings to the resolver. Never display a broken clock or a wire envelope. */
internal fun TrackLyrics.providerDocument(duration: Long, track: Track? = null, allowPlain: Boolean = false): LyricDocument {
    val document = Lyrics.document(this, duration, allowPlain, track)
    if (document.hasContent) return document
    val text = mutableListOf<String>()
    for ((index, source) in (listOf(original, timed) + additionalTiming).withIndex()) {
        if (source.isBlank()) continue
        for (raw in source.lineSequence().take(4_000)) {
            val line = raw.trim().trimStart('\uFEFF').trimStart()
            if (line.isEmpty() || line.isCreditEnvelope()) continue
            val timestamped = Lyrics.lrcBody(line)
            val body = timestamped ?: line
            if (body.isEmpty() || Lyrics.unavailable(body) || Lyrics.isCredit(body) || isInterludeText(body)) continue
            if (index != 0 || timestamped != null || body.first() in "[{<" ||
                body.any { it.isISOControl() && it != '\t' }) throw LyricException(LyricFailure.Parse)
            text += body
        }
    }
    if (text.isEmpty()) return LyricDocument()
    val plain = LyricLabels.plain(text.joinToString("\n"), track) ?: return LyricDocument()
    return LyricDocument(plain = plain)
}

// Enhanced lyric feeds can consist solely of author/production metadata.
private fun String.isCreditEnvelope(): Boolean {
    if (length > 8192 || !startsWith('{') || !endsWith('}')) return false
    return try {
        val row = JSONObject(this)
        val chunks = row.optJSONArray("c") ?: return false
        if (row.opt("t") !is Number || chunks.length() !in 1..64) return false
        val label = buildString {
            for (i in 0 until chunks.length()) append(chunks.optJSONObject(i)?.opt("tx") as? String ?: return false)
        }
        Lyrics.isCredit(label)
    } catch (_: JSONException) {
        false
    }
}
