// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.absoluteValue
import kotlin.math.roundToLong

internal object TimedLyricFormats {
    private val beat = Regex("""<([+-]?\d*),([+-]?\d*)>""")
    private val timestamp = Regex("""^\[(\d{1,4}):([0-5]?\d(?:\.\d{1,3})?)]""")
    private val factorTag = Regex("""\[kuwo:([0-7]+)]""")
    internal fun factors(content: String) = factorTag.find(content)?.groupValues?.get(1)?.toIntOrNull(8) ?: 11

    internal fun timing(a: Long, b: Long, factors: Int): Pair<Long, Long>? {
        val startFactor = factors / 10
        val durationFactor = factors % 10
        if (startFactor <= 0 || durationFactor <= 0) return null
        // Reject values that could wrap around to plausible onsets.
        if (a !in -Long.MAX_VALUE / 2..Long.MAX_VALUE / 2 || b !in -Long.MAX_VALUE / 2..Long.MAX_VALUE / 2) return null
        return ((a + b) / (2L * startFactor)).absoluteValue to ((a - b) / (2L * durationFactor)).absoluteValue
    }

    internal fun decodeLyrics(content: String): TrackLyrics {
        val factors = factors(content)
        val originals = mutableListOf<String>()
        val primaryStamps = mutableSetOf<Long>()
        val translations = mutableListOf<String>()
        val timed = mutableListOf<String>()
        for (raw in content.lineSequence()) {
            val line = raw.trim().trimStart('\uFEFF')
            val head = timestamp.find(line) ?: continue
            val start = head.groupValues[1].toLong() * 60_000 + (head.groupValues[2].toDouble() * 1000).roundToLong()
            val body = line.substring(head.range.last + 1)
            val words = beat.findAll(body).take(1_025).toList()
            val text = if (words.isEmpty()) body else beat.replace(body, "")
            if (text.isBlank()) continue
            val lrc = head.value + text
            var end = start
            val detail = if (words.size !in 1..1_024) "" else buildString {
                var cursor = 0
                // Replace only markers. A literal '<' or an untimed prefix is still lyric text.
                for (mark in words) {
                    append(body, cursor, mark.range.first)
                    cursor = mark.range.last + 1
                    val a = mark.groupValues[1].toLongOrNull()
                    val b = mark.groupValues[2].toLongOrNull()
                    val interval = if (a == null || b == null) null else timing(a, b, factors)
                    if (interval == null || interval.first > 86_400_000 || interval.second > 120_000) {
                        append("(,,0)")
                        continue
                    }
                    val onset = start + interval.first
                    if (interval.second > 0) end = maxOf(end, onset + interval.second)
                    append('(').append(onset).append(',').append(interval.second).append(",0)")
                }
                append(body, cursor, body.length)
            }
            // Repeated untimed rows are translations. Independent notes at the
            // same instant can belong to another singer.
            if (!primaryStamps.add(start) && end == start) {
                translations.add(lrc)
                continue
            }
            originals.add(lrc)
            timed.add("[$start,${end - start}]" + detail.ifEmpty { text })
        }
        return TrackLyrics(originals.joinToString("\n"), translations.joinToString("\n"),
            timed.joinToString("\n"), "")
    }

    internal fun adaptLyrics(content: String, translation: String): TrackLyrics {
        val krc = KugouLyrics.parse(content)
        return krc.copy(
            original = listOf(content, krc.original).filter(String::isNotBlank).joinToString("\n"),
            translation = translation.ifBlank { krc.translation },
        )
    }
}
