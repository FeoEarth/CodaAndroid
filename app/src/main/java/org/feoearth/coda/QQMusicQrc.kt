// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Coda v0.1.4's QQMusicLyricDecoder, QQMusicModifiedDES and QRCLyricNormalizer.
// See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64

internal object QQMusicQrc {
    private const val MAX_LYRIC_BYTES = 2 * 1024 * 1024
    private val xml = Regex("""<Lyric_1\s+([^>]+)>""")
    private val attribute = Regex("""(LyricType|LyricContent)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val entity = Regex("""&(apos|quot|lt|gt|amp|#(?:[xX][a-fA-F0-9]{1,8}|[0-9]{1,10}));""")
    private val linePattern = Regex("""^\[(\d+),(\d*)](.*)$""", RegexOption.DOT_MATCHES_ALL)
    private val wordPattern = Regex("""\(([+-]?\d*),([+-]?\d*)\)""")

    fun parse(payload: JSONObject, encoded: Boolean, originalLrc: String? = null): TrackLyrics {
        val source = field(payload.displayText("lyric").orEmpty(), encoded)
            ?.takeIf { it.isNotBlank() } ?: throw IOException("QQ 音乐歌词响应不完整")
        if (source.trim() in setOf("没有填词的纯音乐", "纯音乐，请欣赏", "没有填词的纯音乐，请欣赏")) {
            return TrackLyrics("", "", "", "", instrumental = true)
        }
        val translation = field(payload.displayText("trans").orEmpty(), encoded).orEmpty()
        val romanization = listOf("roma", "romalrc", "romanization").firstNotNullOfOrNull {
            payload.displayText(it)?.let { text -> field(text, encoded) }
        }.orEmpty()
        val words = normalize(source)
        val translated = normalize(translation)
        val readings = normalize(romanization)
        return TrackLyrics(originalLrc?.takeIf(String::isNotBlank) ?: words.first,
            translated.first, words.second, readings.first,
            timedTranslation = translated.second, timedRomanization = readings.second)
    }

    internal fun normalize(source: String): Pair<String, String> {
        if (source.isEmpty()) return "" to ""
        val plain = mutableListOf<String>()
        val timed = mutableListOf<String>()
        for (raw in source.lineSequence().take(4_000)) {
            val line = raw.trimStart('\uFEFF').trim()
            val row = linePattern.matchEntire(line)
            if (row == null) {
                if (line.isNotBlank()) plain += line
                continue
            }
            val (time, length, content) = row.destructured
            val start = time.toLongOrNull()?.takeIf { it <= 86_400_000 } ?: continue
            val parts = wordPattern.findAll(content).take(1_025).toList()
            if (parts.size > 1_024) {
                plain += formatLrcTimestamp(start, wordPattern.replace(content, ""))
                continue
            }
            val text = if (parts.isEmpty()) content else buildString(content.length) {
                var offset = 0
                for (part in parts) {
                    append(content, offset, part.range.first)
                    offset = part.range.last + 1
                }
                append(content, offset, content.length)
            }
            plain += formatLrcTimestamp(start, text)
            if (parts.isEmpty()) {
                timed += line
                continue
            }
            val tailStart = parts.last().range.last + 1
            val detail = buildString(content.length + parts.size * 6 + 16) {
                append('[').append(time).append(',').append(length).append(']')
                var offset = 0
                for (part in parts) {
                    val wordStart = offset
                    val wordEnd = part.range.first
                    val begin = part.groupValues[1]
                    val duration = part.groupValues[2]
                    if (wordEnd > wordStart) {
                        append('(').append(begin).append(',').append(duration).append(",0)")
                        append(content, wordStart, wordEnd)
                    }
                    offset = part.range.last + 1
                }
                if (tailStart < content.length) {
                    var nonBlank = false
                    for (idx in tailStart until content.length) {
                        if (!content[idx].isWhitespace()) {
                            nonBlank = true
                            break
                        }
                    }
                    if (nonBlank) append("(,,0)")
                    append(content, tailStart, content.length)
                }
            }
            timed += detail
        }
        return plain.joinToString("\n") to timed.joinToString("\n")
    }

    private fun formatLrcTimestamp(startMs: Long, text: String): String {
        val mins = startMs / 60_000L
        val secs = (startMs / 1_000L) % 60L
        val ms = startMs % 1_000L
        return buildString(text.length + 12) {
            append('[')
            if (mins < 10L) append('0')
            append(mins)
            append(':')
            if (secs < 10L) append('0')
            append(secs)
            append('.')
            if (ms < 100L) append('0')
            if (ms < 10L) append('0')
            append(ms)
            append(']')
            append(text)
        }
    }

    internal fun unwrap(text: String): String {
        // Type 1 is word timed. Type 0 is the line-only fallback, even when listed first.
        var fallback: String? = null
        for (tag in xml.findAll(text)) {
            val attributes = attribute.findAll(tag.groupValues[1]).associate {
                it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] }
            }
            val content = attributes["LyricContent"]?.takeIf { it.isNotBlank() } ?: continue
            if (attributes["LyricType"] == "1") return entities(content)
            if (attributes["LyricType"] == "0" && fallback == null) fallback = content
        }
        return fallback?.let(::entities) ?: text
    }

    private fun field(text: String, encoded: Boolean): String? {
        if (text.isEmpty() || text.length > MAX_LYRIC_BYTES * 2) return null
        if (text.startsWith("<")) return unwrap(text)
        if (!encoded || text.startsWith("[")) return entities(text)
        if (text.startsWith("\uFEFF")) return field(text.trimStart('\uFEFF'), encoded)
        // A broken hex ciphertext can also be syntactically valid Base64.
        // Do not reinterpret that failure as successfully decoded lyric text.
        if (text.all { hexNibble(it) >= 0 }) return decrypt(text)
        return try {
            val raw = utf8(Base64.getDecoder().decode(text)).trimStart('\uFEFF')
            if (raw.startsWith("<")) unwrap(raw) else entities(raw)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private val threadInflater = ThreadLocal.withInitial { java.util.zip.Inflater() }
    private val threadDecoder = ThreadLocal.withInitial { Charsets.UTF_8.newDecoder() }
    private val threadScratch = ThreadLocal.withInitial { ByteArray(4096) }

    fun decryptPlugin(payload: String): String =
        payload.takeIf { it.length <= MAX_LYRIC_BYTES * 2 }?.let(::decrypt)
            ?: throw IOException("QQ 音乐歌词格式无效")

    private fun decrypt(hex: String): String? {
        if (hex.length % 16 != 0 || hex.isEmpty()) return null
        val encrypted = ByteArray(hex.length shr 1)
        var i = 0
        var outIdx = 0
        while (i < hex.length) {
            val high = hexNibble(hex[i])
            val low = hexNibble(hex[i + 1])
            if (high < 0 || low < 0) return null
            encrypted[outIdx++] = ((high shl 4) or low).toByte()
            i += 2
        }
        return runCatching {
            val deflated = QQModifiedDes.decrypt(encrypted)
            val inflater = threadInflater.get()!!
            inflater.reset()
            inflater.setInput(deflated)
            val buffer = threadScratch.get()!!
            val output = ByteArrayOutputStream(deflated.size * 2)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (!inflater.finished()) return null
                } else {
                    if (output.size() + count > MAX_LYRIC_BYTES) throw IOException("QQ 音乐歌词超出大小限制")
                    output.write(buffer, 0, count)
                }
            }
            val decoded = utf8(output.toByteArray()).trimStart { it == '\uFEFF' || it.isWhitespace() }
            unwrap(decoded).takeIf { it != decoded || it.startsWith("[") }
        }.getOrNull()
    }

    private fun hexNibble(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> ch.code - 'a'.code + 10
        in 'A'..'F' -> ch.code - 'A'.code + 10
        else -> -1
    }

    private fun utf8(bytes: ByteArray): String {
        val decoder = threadDecoder.get()!!
        decoder.reset()
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun entities(value: String): String {
        if ('&' !in value) return value
        return entity.replace(value) { token ->
            when (val name = token.groupValues[1]) {
                "apos" -> "'"
                "quot" -> "\""
                "lt" -> "<"
                "gt" -> ">"
                "amp" -> "&"
                else -> {
                    val point = if (name.startsWith("#x", true)) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
                    if (point != null && point in 1..0x10ffff && point !in 0xd800..0xdfff) String(Character.toChars(point))
                    else token.value
                }
            }
        }
    }
}

internal object QQModifiedDes {
    fun decrypt(encrypted: ByteArray): ByteArray {
        val blocks = ByteBuffer.wrap(encrypted)
        val result = ByteBuffer.allocate(encrypted.size)
        val k0 = flatSubkeys[0]
        val k1 = flatSubkeys[1]
        val k2 = flatSubkeys[2]
        while (blocks.hasRemaining()) {
            var block = reverseWords(blocks.long)
            block = cryptFast(block, k0)
            block = cryptFast(block, k1)
            block = cryptFast(block, k2)
            result.putLong(reverseWords(block))
        }
        return result.array()
    }

    private fun reverseWords(value: Long): Long =
        (Integer.reverseBytes((value ushr 32).toInt()).toLong() shl 32) or
            (Integer.reverseBytes(value.toInt()).toLong() and 0xffffffffL)

    private fun cryptFast(block: Long, subkeys: IntArray): Long {
        val ip = ipTable
        val initial = ip[0][(block ushr 56).toInt() and 0xFF] or
            ip[1][(block ushr 48).toInt() and 0xFF] or
            ip[2][(block ushr 40).toInt() and 0xFF] or
            ip[3][(block ushr 32).toInt() and 0xFF] or
            ip[4][(block ushr 24).toInt() and 0xFF] or
            ip[5][(block ushr 16).toInt() and 0xFF] or
            ip[6][(block ushr 8).toInt() and 0xFF] or
            ip[7][block.toInt() and 0xFF]

        var left = (initial ushr 32).toInt()
        var right = initial.toInt()
        val sp0 = spBoxes[0]
        val sp1 = spBoxes[1]
        val sp2 = spBoxes[2]
        val sp3 = spBoxes[3]
        val sp4 = spBoxes[4]
        val sp5 = spBoxes[5]
        val sp6 = spBoxes[6]
        val sp7 = spBoxes[7]
        var k = 0
        repeat(16) {
            val f = sp0[(Integer.rotateLeft(right, 5) and 63) xor subkeys[k]] or
                sp1[((right ushr 23) and 63) xor subkeys[k + 1]] or
                sp2[((right ushr 19) and 63) xor subkeys[k + 2]] or
                sp3[((right ushr 15) and 63) xor subkeys[k + 3]] or
                sp4[((right ushr 11) and 63) xor subkeys[k + 4]] or
                sp5[((right ushr 7) and 63) xor subkeys[k + 5]] or
                sp6[((right ushr 3) and 63) xor subkeys[k + 6]] or
                sp7[(Integer.rotateLeft(right, 1) and 63) xor subkeys[k + 7]]
            k += 8
            val next = left xor f
            left = right
            right = next
        }
        val combined = (right.toLong() shl 32) or (left.toLong() and 0xffffffffL)
        val fp = fpTable
        return fp[0][(combined ushr 56).toInt() and 0xFF] or
            fp[1][(combined ushr 48).toInt() and 0xFF] or
            fp[2][(combined ushr 40).toInt() and 0xFF] or
            fp[3][(combined ushr 32).toInt() and 0xFF] or
            fp[4][(combined ushr 24).toInt() and 0xFF] or
            fp[5][(combined ushr 16).toInt() and 0xFF] or
            fp[6][(combined ushr 8).toInt() and 0xFF] or
            fp[7][combined.toInt() and 0xFF]
    }

    private fun roundKeys(text: String): LongArray {
        val key = reverseWords(ByteBuffer.wrap(text.toByteArray(Charsets.US_ASCII)).long)
        val selected = permute(key, 64, keyPermutation)
        var left = (selected ushr 28).toInt()
        var right = (selected and 0xfffffffL).toInt()
        return LongArray(rotations.size) { round ->
            val rotation = rotations[round]
            left = ((left shl rotation) or (left ushr (28 - rotation))) and 0xfffffff
            right = ((right shl rotation) or (right ushr (28 - rotation))) and 0xfffffff
            var result = 0L
            for ((index, bit) in keyCompression.withIndex()) {
                // The QQ client indexes the right half at bit - 27, including one zero bit.
                val selectedBit = when {
                    index < 24 -> (left ushr (28 - bit)) and 1
                    bit <= 55 -> (right ushr (55 - bit)) and 1
                    else -> 0
                }
                result = (result shl 1) or selectedBit.toLong()
            }
            result
        }
    }

    private fun permute(value: Long, width: Int, table: IntArray): Long {
        var result = 0L
        for (bit in table) result = (result shl 1) or ((value ushr (width - bit)) and 1L)
        return result
    }

    private val rotations = intArrayOf(
        1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1,
    )

    private val initialPermutation = intArrayOf(
        58, 50, 42, 34, 26, 18, 10, 2, 60, 52, 44, 36, 28, 20, 12, 4,
        62, 54, 46, 38, 30, 22, 14, 6, 64, 56, 48, 40, 32, 24, 16, 8,
        57, 49, 41, 33, 25, 17, 9, 1, 59, 51, 43, 35, 27, 19, 11, 3,
        61, 53, 45, 37, 29, 21, 13, 5, 63, 55, 47, 39, 31, 23, 15, 7,
    )

    private val finalPermutation = intArrayOf(
        40, 8, 48, 16, 56, 24, 64, 32, 39, 7, 47, 15, 55, 23, 63, 31,
        38, 6, 46, 14, 54, 22, 62, 30, 37, 5, 45, 13, 53, 21, 61, 29,
        36, 4, 44, 12, 52, 20, 60, 28, 35, 3, 43, 11, 51, 19, 59, 27,
        34, 2, 42, 10, 50, 18, 58, 26, 33, 1, 41, 9, 49, 17, 57, 25,
    )

    private val keyPermutation = intArrayOf(
        57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18,
        10, 2, 59, 51, 43, 35, 27, 19, 11, 3, 60, 52, 44, 36,
        63, 55, 47, 39, 31, 23, 15, 7, 62, 54, 46, 38, 30, 22,
        14, 6, 61, 53, 45, 37, 29, 21, 13, 5, 28, 20, 12, 4,
    )

    private val keyCompression = intArrayOf(
        14, 17, 11, 24, 1, 5, 3, 28, 15, 6, 21, 10,
        23, 19, 12, 4, 26, 8, 16, 7, 27, 20, 13, 2,
        41, 52, 31, 37, 47, 55, 30, 40, 51, 45, 33, 48,
        44, 49, 39, 56, 34, 53, 46, 42, 50, 36, 29, 32,
    )

    private val functionPermutation = intArrayOf(
        16, 7, 20, 21, 29, 12, 28, 17, 1, 15, 23, 26, 5, 18, 31, 10,
        2, 8, 24, 14, 32, 27, 3, 9, 19, 13, 30, 6, 22, 11, 4, 25,
    )

    private val sBoxes = arrayOf(
        intArrayOf(
            14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7,
            0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8,
            4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0,
            15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13,
        ),
        intArrayOf(
            15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10,
            3, 13, 4, 7, 15, 2, 8, 15, 12, 0, 1, 10, 6, 9, 11, 5,
            0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15,
            13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9,
        ),
        intArrayOf(
            10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8,
            13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1,
            13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7,
            1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12,
        ),
        intArrayOf(
            7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15,
            13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9,
            10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4,
            3, 15, 0, 6, 10, 10, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14,
        ),
        intArrayOf(
            2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9,
            14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6,
            4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14,
            11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3,
        ),
        intArrayOf(
            12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11,
            10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8,
            9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6,
            4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13,
        ),
        intArrayOf(
            4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1,
            13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6,
            1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2,
            6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12,
        ),
        intArrayOf(
            13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7,
            1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2,
            7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8,
            2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11,
        ),
    )

    private val spBoxes = Array(8) { boxIdx ->
        val sBox = sBoxes[boxIdx]
        val shift = 28 - boxIdx * 4
        IntArray(64) { input ->
            val row = ((input and 32) ushr 4) or (input and 1)
            val col = (input ushr 1) and 15
            val nibble = sBox[row * 16 + col].toLong() shl shift
            permute(nibble, 32, functionPermutation).toInt()
        }
    }

    private val ipTable = Array(8) { byteIdx ->
        val shift = 56 - byteIdx * 8
        LongArray(256) { b -> permute((b.toLong() and 0xFFL) shl shift, 64, initialPermutation) }
    }

    private val fpTable = Array(8) { byteIdx ->
        val shift = 56 - byteIdx * 8
        LongArray(256) { b -> permute((b.toLong() and 0xFFL) shl shift, 64, finalPermutation) }
    }

    private val flatSubkeys = arrayOf(
        roundKeys("!@#)(NHL").reversedArray(),
        roundKeys("123ZXC!@"),
        roundKeys("!@#)(*$%").reversedArray(),
    ).map { rounds ->
        IntArray(16 * 8).also { out ->
            for (r in 0 until 16) {
                val rk = rounds[r]
                for (s in 0 until 8) {
                    out[r * 8 + s] = ((rk ushr (42 - s * 6)) and 63L).toInt()
                }
            }
        }
    }.toTypedArray()
}
