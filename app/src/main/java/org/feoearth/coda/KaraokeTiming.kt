// SPDX-License-Identifier: GPL-3.0-only
// Timing adapted from Coda's TimedLyricTextBuilder, LyricHighlightRevealProgress and LyricLongToneEmphasis.
// See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import java.util.regex.Pattern

internal data class KaraokeGlyphPhase(val reveal: Float, val lift: Float, val emphasis: Float, val glow: Float) {
    companion object {
        val Unstarted = KaraokeGlyphPhase(0f, 0f, 0f, 0f)
        val Settled = KaraokeGlyphPhase(1f, 1f, 0f, 0f)
        val Sharp = KaraokeGlyphPhase(1f, 0f, 0f, 0f)
    }
}

internal class MutableKaraokeGlyphPhase {
    var reveal = 0f
    var lift = 0f
    var emphasis = 0f
    var glow = 0f

    inline val isGlowing: Boolean get() = reveal > 0f && glow > .004f

    fun set(reveal: Float, lift: Float, emphasis: Float, glow: Float) {
        this.reveal = reveal
        this.lift = lift
        this.emphasis = emphasis
        this.glow = glow
    }
}

/** Absolute seconds and the UTF-16 range of a single extended grapheme in the displayed line. */
internal class KaraokeGlyphTiming(
    val start: Int, val end: Int, val startsAt: Double, val endsAt: Double,
    val whitespace: Boolean, toneStart: Double, toneEnd: Double, toneIndex: Int, toneCount: Int,
    private val wordTimed: Boolean = true,
) {
    private val duration = endsAt - startsAt
    private val toneDuration = toneEnd - toneStart
    // Subtracting absolute seconds can turn an exact 950 ms hold into 949.999999 ms.
    private val isLong = !whitespace && wordTimed && toneDuration + 1e-9 >= .95
    private val expansion = emphasisAmount(.7, 1.0)
    private val glow = emphasisAmount(.32, .70)
    private val emphasisStart = toneStart + if (toneCount > 1) toneDuration * .55 * toneIndex / (toneCount - 1) else 0.0
    private val emphasisDuration = maxOf(toneDuration, 1.0)
    val beginsAt = startsAt
    val settledAt = when {
        !wordTimed -> startsAt + .12
        isLong -> maxOf(endsAt + .55, emphasisStart + emphasisDuration)
        else -> endsAt + .55
    }

    fun phase(time: Double, reduced: Boolean): KaraokeGlyphPhase {
        if (time < startsAt) return KaraokeGlyphPhase.Unstarted
        if (whitespace) return KaraokeGlyphPhase.Sharp
        if (time >= settledAt) return if (reduced || !wordTimed) KaraokeGlyphPhase.Sharp else KaraokeGlyphPhase.Settled
        val out = MutableKaraokeGlyphPhase()
        evaluatePhase(time, reduced, out)
        return KaraokeGlyphPhase(out.reveal, out.lift, out.emphasis, out.glow)
    }

    /** Zero-allocation phase evaluation for 60-120 Hz frame rendering. */
    fun evaluatePhase(time: Double, reduced: Boolean, out: MutableKaraokeGlyphPhase) {
        if (time < beginsAt) {
            out.set(0f, 0f, 0f, 0f)
            return
        }
        if (whitespace || time >= settledAt) {
            out.set(1f, if (reduced || whitespace || !wordTimed) 0f else 1f, 0f, 0f)
            return
        }
        val elapsed = time - startsAt
        if (!wordTimed) {
            // A gap has no sung duration. Fade at its boundary without a lift or a pulse.
            out.set(smootherStep(elapsed / .12).toFloat(), 0f, 0f, 0f)
            return
        }
        val raw = if (time >= endsAt) 1.0 else (elapsed / duration).unit()
        val reveal = if (isLong && duration > .3 + .16) {
            (.82 * smootherStep(elapsed / .3) + .08 * raw + .10 * smootherStep((time - (endsAt - .16)) / .16)).unit()
        } else smootherStep(raw)
        if (reduced) {
            out.set(reveal.toFloat(), 0f, 0f, 0f)
            return
        }
        val progress = (elapsed / maxOf(.001, duration + .32)).unit()
        val lift = progress * progress * (3 - 2 * progress)
        val envelopeProgress = ((time - emphasisStart) / emphasisDuration).unit()
        val envelope = if (!isLong) 0.0 else if (envelopeProgress <= .5) {
            smootherStep(envelopeProgress / .5)
        } else 1 - smootherStep((envelopeProgress - .5) / .5)
        val attack = (elapsed / .12).unit()
        val tail = (1 - (time - endsAt) / .55).unit()
        out.set(
            reveal.toFloat(), lift.toFloat(), (envelope * expansion).toFloat(),
            maxOf(envelope * glow, attack * tail * .48).toFloat(),
        )
    }

    private fun emphasisAmount(minimum: Double, maximum: Double): Double =
        minimum + (maximum - minimum) * smootherStep((toneDuration - .95) / (2.8 - .95))
}

internal object KaraokeTiming {
    private val grapheme = Pattern.compile("\\X")

    private class Cluster(val start: Int, val end: Int, val code: Int) {
        val space = Character.isWhitespace(code) || Character.isSpaceChar(code) ||
            Character.getType(code) == Character.FORMAT.toInt()
        val latin = Character.isLetter(code) && scriptName(code) == "LATIN"
        val punctuation = when (Character.getType(code).toByte()) {
            Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
            Character.CONNECTOR_PUNCTUATION, Character.OTHER_PUNCTUATION,
            Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION -> true
            else -> false
        }
        var timed = false
        var onset = Double.NaN
        var finish = Double.NaN
        var toneStart = 0.0
        var toneEnd = 0.0
        var index = 0
        var count = 1

        fun weight(vowels: Boolean, interlude: Boolean): Int = when {
            space -> 0
            punctuation && !interlude -> 1
            vowels && code <= 127 && code.toChar() in "aeiouAEIOU" -> 8
            else -> 4
        }

        fun include(from: Double, to: Double, startTime: Double, endTime: Double, position: Int, size: Int) {
            if (timed) {
                // A marker inside a cluster contributes its share of the note, never a second glyph.
                onset = minOf(onset, from)
                finish = maxOf(finish, to)
                toneStart = onset
                toneEnd = finish
                index = 0
                count = 1
            } else {
                timed = true
                onset = from
                finish = to
                toneStart = startTime
                toneEnd = endTime
                index = position
                count = size
            }
        }
    }

    fun glyphs(line: LyricLine, reading: Boolean = false, visibleEnd: Int = line.text.length): List<KaraokeGlyphTiming> {
        if (!line.hasRenderableTiming) {
            // A single measured two-character note can project to spaced tokens ("ni hao").
            // The spaces in that reading do not turn the source note into a phrase envelope.
            val note = line.syllables.singleOrNull() ?: return emptyList()
            if (!reading || note.timing != LyricTimingOrigin.AlignedSource || !note.measured) return emptyList()
        }
        val source = line.syllables.joinToString("") { it.text }
        val leading = when {
            source == line.text -> 0
            source.trim() == line.text -> source.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            else -> return emptyList()
        }
        // Segment once in display order. Regional indicators, split surrogate pairs and
        // decomposed Hangul all require context outside an individual provider marker.
        val clusters = ArrayList<Cluster>(source.length)
        val matcher = grapheme.matcher(source)
        while (matcher.find()) {
            clusters.add(Cluster(matcher.start(), matcher.end(), source.codePointAt(matcher.start())))
        }
        val interlude = line.isInterlude
        var offset = 0
        var first = 0
        for (note in line.syllables) {
            if (note.text.isEmpty()) continue
            while (first < clusters.size && clusters[first].end <= offset) first++
            offset += note.text.length
            var limit = first
            while (limit < clusters.size && clusters[limit].start < offset) limit++
            distribute(note, clusters, first, limit, interlude, leading, leading + line.text.length)
        }

        // Keep the provider's full note distribution, but never extend a visible Latin
        // word's emphasis through the hidden part of an ellipsized paragraph.
        if (visibleEnd < line.text.length) {
            while (clusters.isNotEmpty() && clusters.last().end > leading + visibleEnd) clusters.removeAt(clusters.lastIndex)
        }
        val result = ArrayList<KaraokeGlyphTiming>(clusters.size)
        var boundary = line.time / 1000.0
        var wordEnd = 0
        var wordStart = 0
        var wordFinish = 0.0
        for (i in clusters.indices) {
            val glyph = clusters[i]
            if (glyph.space || glyph.start < leading || glyph.end > leading + line.text.length) continue
            if (!glyph.timed) {
                if (glyph.onset.isFinite()) boundary = maxOf(boundary, glyph.onset)
                glyph.onset = boundary
                glyph.finish = boundary
            } else {
                boundary = glyph.finish
            }
            // Unspaced romaji may cover the entire line. Its source notes are the
            // grouping boundaries, even when all adjacent glyphs are Latin letters.
            if (!reading && i >= wordEnd && glyph.latin && glyph.timed) {
                wordStart = i
                wordEnd = latinWordEnd(clusters, i)
                wordFinish = glyph.finish
                for (j in i + 1 until wordEnd) wordFinish = maxOf(wordFinish, clusters[j].finish)
            }
            // A truncated Latin word has no visible ending. Keep its individual notes
            // instead of extending a group pulse far beyond the ellipsis.
            val word = i < wordEnd && wordEnd - wordStart > 1 &&
                !(visibleEnd < line.text.length && wordEnd == clusters.size)
            val toneStart = if (word) clusters[wordStart].onset else glyph.toneStart
            result.add(KaraokeGlyphTiming(
                glyph.start - leading, glyph.end - leading, glyph.onset, glyph.finish, false,
                toneStart, when {
                    interlude || glyph.punctuation -> toneStart
                    word -> wordFinish
                    else -> glyph.toneEnd
                },
                if (word) i - wordStart else glyph.index,
                if (word) wordEnd - wordStart else glyph.count, glyph.timed,
            ))
        }
        return result
    }

    private fun distribute(
        note: LyricSyllable, clusters: List<Cluster>, first: Int, limit: Int,
        interlude: Boolean, displayStart: Int, displayEnd: Int,
    ) {
        if (!note.wordTimed || note.duration <= 0 || note.time < 0) {
            if (note.authoredOnset && note.time >= 0) {
                for (i in first until limit) if (!clusters[i].timed) clusters[i].onset = note.time / 1000.0
            }
            return
        }
        var letters = 0
        var count = 0
        var onlyLatin = true
        for (i in first until limit) {
            val c = clusters[i]
            if (c.space || c.punctuation) continue
            count++
            if (c.latin) letters++ else onlyLatin = false
        }
        val vowels = onlyLatin && letters > 2 && note.duration >= 460
        // Trimmed outer padding is part of the source clock. Visible word separators
        // occupy layout space but must not steal the end of a note from its last vowel.
        fun weight(c: Cluster): Int =
            if (c.start < displayStart || c.end > displayEnd) 4 else c.weight(vowels, interlude)

        var total = 0
        for (i in first until limit) total += weight(clusters[i])
        if (total == 0) return
        val start = note.time / 1000.0
        val end = (note.time.toDouble() + note.duration) / 1000.0
        var cursor = 0
        var index = 0
        var from = start
        for (i in first until limit) {
            val c = clusters[i]
            cursor += weight(c)
            val to = if (cursor == total) end else start + (end - start) * cursor / total
            if (!c.space) {
                c.include(from, to, start, end, index, maxOf(count, 1))
                if (!c.punctuation) index++
            }
            from = to
        }
    }

    // Group the Latin letters of a contraction, even next to CJK text. A pause,
    // a missing timestamp or a separate word must never become a sustained vowel.
    private fun latinWordEnd(clusters: List<Cluster>, first: Int): Int {
        var end = first + 1
        while (end < clusters.size) {
            val c = clusters[end]
            val previous = clusters[end - 1]
            if (!c.timed || c.onset < previous.onset || c.onset - previous.finish > .25) break
            val apostrophe = (c.code == 39 || c.code == 0x2019) && previous.latin &&
                clusters.getOrNull(end + 1)?.latin == true
            if (!c.latin && !apostrophe) break
            end++
        }
        return if (!clusters[end - 1].latin) end - 1 else end
    }
}

private fun Double.unit() = coerceIn(0.0, 1.0)

private fun smootherStep(value: Double): Double {
    val p = value.unit()
    return p * p * p * (p * (p * 6 - 15) + 10)
}
