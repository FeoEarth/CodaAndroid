// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** Only the wire format changes. Matching, repair and fusion operate on the same native documents. */
internal fun JSONObject.pluginLyrics(): TrackLyrics {
    if (optBoolean("instrumental")) return TrackLyrics("", "", "", "", instrumental = true)
    fun JSONObject.text(field: String): String {
        val value = opt(field)
        val raw = (value as? String ?: (value as? JSONObject)?.opt("lyric") as? String).orEmpty()
        if (raw.length > 2 * 1024 * 1024) throw LyricException(LyricFailure.Parse)
        return raw
    }

    val lrc = text("lrc")
    val translation = text("translation").ifBlank { text("tlyric") }
    val romanization = text("romanization").ifBlank { text("romalrc") }
    val main = optJSONObject("main")
    val source = main?.text("text").orEmpty()
    val encrypted = main?.optBoolean("encrypted") == true
    val yrc = text("yrc")
    val ttml = text("ttml").takeIf(TtmlLyrics::matches)
    val fallback = ttml ?: yrc
    val legacy = listOf(yrc, text("klyric")).filter { it.isNotBlank() && it != fallback }.distinct()
    val plain = TrackLyrics(lrc, translation, fallback, romanization, additionalTiming = legacy,
        timedTranslation = text("ytlrc").ifBlank { text("ytlyric") },
        timedRomanization = text("yromalrc").ifBlank { text("yromalyric") })
    if (source.isBlank()) return plain
    val decoded = try {
        when (main?.text("format")?.trim()?.lowercase()) {
            "lrc", "", null -> plain.copy(original = source)
            "ttml", "yrc" -> plain.copy(timed = source)
            "qrc" -> QQMusicQrc.parse(
                JSONObject().put("lyric", source)
                    .put("trans", translation).put("roma", romanization),
                encoded = encrypted, originalLrc = lrc,
            )
            "krc" -> {
                val text = if (encrypted) KugouLyrics.decrypt(source) else source
                if (text.contains(Regex("""(?m)^\[\d+:\d+"""))) TimedLyricFormats.adaptLyrics(text, translation)
                else KugouLyrics.parse(text)
            }
            "lrcx" -> TimedLyricFormats.decodeLyrics(source)
            else -> plain
        }
    } catch (error: Exception) {
        if (error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
        if (lrc.isBlank() && plain.timed.isBlank() && legacy.isEmpty()) throw LyricException(
            if (encrypted) LyricFailure.Decrypt else LyricFailure.Parse)
        return plain
    }
    // An SDK main track may be sparser than the parallel legacy fields.
    // Keep distinct timings for occurrence-level repair on the same media clock.
    val timed = decoded.timed.ifBlank { fallback }
    return decoded.copy(
        original = decoded.original.ifBlank { lrc },
        timed = timed,
        additionalTiming = (legacy + yrc).filter { it.isNotBlank() && it != timed }.distinct(),
        translation = decoded.translation.ifBlank { translation },
        romanization = decoded.romanization.ifBlank { romanization },
        timedTranslation = decoded.timedTranslation.ifBlank { plain.timedTranslation },
        timedRomanization = decoded.timedRomanization.ifBlank { plain.timedRomanization },
    )
}
