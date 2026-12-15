// SPDX-License-Identifier: AGPL-3.0-or-later
// Port of Coda's KRC decoder, adapted upstream from Lyricify Lyrics Helper (Apache-2.0).
package org.feoearth.coda

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.zip.InflaterInputStream

internal object KugouLyrics {
    private val key = intArrayOf(0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2d, 0xce, 0xd2, 0x6e, 0x69)
    private val header = Regex("""^\[(\d+),(\d*)]""")
    private val marker = Regex("""<([+-]?\d*),([+-]?\d*),[+-]?\d*>""")
    private val language = Regex("""\[language:([^]]+)]""")

    fun decode(content: String): TrackLyrics = parse(decrypt(content))

    fun decrypt(content: String): String {
        if (content.length > 6 * 1024 * 1024) throw IOException("歌词压缩数据过大")
        val data = Base64.getMimeDecoder().decode(content)
        if (!data.take(4).toByteArray().contentEquals("krc1".toByteArray())) throw IOException("酷狗歌词格式无效")
        for (i in 4 until data.size) data[i] = (data[i].toInt() xor key[(i - 4) % key.size]).toByte()
        return InflaterInputStream(ByteArrayInputStream(data, 4, data.size - 4)).use { input ->
            readLyricBytes(input, 4 * 1024 * 1024).toString(Charsets.UTF_8)
        }
    }

    fun parse(source: String): TrackLyrics {
        val annotations = language.find(source)?.groupValues?.get(1)?.let { encoded ->
            runCatching { JSONObject(Base64.getMimeDecoder().decode(encoded).toString(Charsets.UTF_8)) }
                .onFailure { lyricEvent(LyricSource.Kugou, "annotations.parse.failed") }
                .getOrNull()?.optJSONArray("content").objects()
        }.orEmpty()
        val translation = annotations.firstOrNull { it.optInt("type") == 1 }?.optJSONArray("lyricContent")
        val pronunciation = annotations.firstOrNull { it.optInt("type", -1) == 0 }?.optJSONArray("lyricContent")
        val plain = mutableListOf<String>()
        val timed = mutableListOf<String>()
        val stamps = mutableListOf<String>()
        val starts = mutableListOf<Long>()
        val translated = mutableListOf<String?>()
        val romanized = mutableListOf<String?>()
        val readings = mutableListOf<String?>()
        for (raw in source.lineSequence()) {
            val line = raw.trim().trimStart('\uFEFF')
            val head = header.find(line) ?: continue
            val start = head.groupValues[1].toLongOrNull()?.takeIf { it < 86400000L } ?: continue
            val words = marker.findAll(line, head.range.last + 1).take(1_025).toList()
            val timestamp = String.format(Locale.ROOT, "[%02d:%02d.%03d]", start / 60000, start / 1000 % 60, start % 1000)
            val lineIndex = stamps.size
            stamps.add(timestamp)
            starts.add(start)
            val text = words.mapIndexed { index, word ->
                line.substring(word.range.last + 1, words.getOrNull(index + 1)?.range?.first ?: line.length)
            }
            val prefix = line.substring(head.range.last + 1, words.firstOrNull()?.range?.first ?: line.length)
            val body = if (words.size > 1_024) marker.replace(line.substring(head.range.last + 1), "")
                else prefix + text.joinToString("")
            plain += timestamp + body
            // Downstream adapters also consume this normalized absolute-time form.
            // Missing fields stay missing, so one bad note cannot displace its neighbours.
            timed += if (words.size !in 1..1_024) head.value + body else buildString {
                append(head.value).append(prefix)
                words.forEachIndexed { i, marker ->
                    val offset = marker.groupValues[1].toLongOrNull()?.takeIf { it in 0..86_400_000 }
                    append('(')
                    if (offset != null) append(start + offset)
                    append(',').append(marker.groupValues[2]).append(",0)").append(text[i])
                }
            }
            translated.add((translation?.optJSONArray(lineIndex)?.opt(0) as? String).safeDisplayText()?.takeUnless { it == "//" })
            val row = pronunciation?.optJSONArray(lineIndex)
            val parts = if (row == null) emptyList() else (0 until row.length()).map {
                (row.opt(it) as? String).safeDisplayText()?.takeUnless { value -> value == "//" }
            }
            romanized.add(parts.filterNotNull().joinToString(" ").takeIf { it.isNotBlank() })
            readings.add(if (words.size in 1..1_024 && words.size == parts.size && parts.none { it == null }) {
                head.value + words.mapIndexed { i, word -> word.value + parts[i] }.joinToString(" ")
            } else null)
        }
        // Retain empty slots only when simultaneous singers share an annotation boundary.
        val counts = stamps.groupingBy { it }.eachCount()
        fun serialize(values: List<String?>, timed: Boolean = false): String {
            val populated = stamps.indices.filter { values[it] != null }.mapTo(mutableSetOf()) { stamps[it] }
            return stamps.indices.mapNotNull { i ->
                val stamp = stamps[i]
                val value = values[i]
                when {
                    value != null -> if (timed) value else stamp + value
                    counts.getValue(stamp) == 1 || stamp !in populated -> null
                    timed -> "[${starts[i]},0]//"
                    else -> stamp + "//"
                }
            }.joinToString("\n")
        }
        return TrackLyrics(plain.joinToString("\n"), serialize(translated),
            timed.joinToString("\n"), serialize(romanized), timedRomanization = serialize(readings, timed = true))
    }
}
