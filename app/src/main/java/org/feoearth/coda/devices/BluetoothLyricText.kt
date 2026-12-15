// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.regex.Pattern

private const val SPACE = 1
private const val WORD = 2
private const val EAST_ASIAN = 3
private const val PUNCTUATION = 4
private const val CONNECTOR = 5
private val clusters = Pattern.compile("\\X")

// AVRCP has no typography API. Model full-width and emoji clusters as two cells,
// retaining a single cell for half-width kana and a single *character* for a ZWJ family.
private fun wide(code: Int) = when (code) {
    in 0x1100..0x115f, in 0x231a..0x231b, in 0x2329..0x232a, in 0x23e9..0x23ec, 0x23f0, 0x23f3,
    in 0x25fd..0x25fe, in 0x2614..0x2615, in 0x2648..0x2653, 0x267f, 0x2693, 0x26a1,
    in 0x26aa..0x26ab, in 0x26bd..0x26be, in 0x26c4..0x26c5, 0x26ce, 0x26d4, 0x26ea,
    in 0x26f2..0x26f3, 0x26f5, 0x26fa, 0x26fd, 0x2705, in 0x270a..0x270b, 0x2728, 0x274c,
    0x274e, in 0x2753..0x2755, 0x2757, in 0x2795..0x2797, 0x27b0, 0x27bf, in 0x2b1b..0x2b1c,
    0x2b50, 0x2b55, in 0x2e80..0xa4cf, in 0xa960..0xa97c,
    in 0xac00..0xd7a3, in 0xf900..0xfaff, in 0xfe10..0xfe19, in 0xfe30..0xfe6f,
    in 0xff01..0xff60, in 0xffe0..0xffe6, in 0x16fe0..0x18dff, in 0x1aff0..0x1b2ff,
    in 0x1f000..0x1faff, in 0x20000..0x3fffd -> true
    else -> false
}

private fun kind(code: Int) = when {
    Character.isWhitespace(code) || Character.isSpaceChar(code) -> SPACE
    code < 0x10000 && code.toChar() in "'’‐‑-" -> CONNECTOR
    Character.isLetterOrDigit(code) -> when (Character.UnicodeScript.of(code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL, Character.UnicodeScript.BOPOMOFO -> EAST_ASIAN
        else -> WORD
    }
    Character.getType(code) == Character.OTHER_PUNCTUATION.toInt() ||
        Character.getType(code) == Character.END_PUNCTUATION.toInt() -> PUNCTUATION
    else -> 0
}

/** Index the original, unshaped text by extended grapheme boundaries. Prepare the
 * indices off the playback looper, once for a lyric revision or song identity. */
internal class BluetoothText(val value: String) {
    private val offsets = IntArray(value.length + 1)
    private val widths = IntArray(value.length + 1)
    private val kinds = ByteArray(value.length)
    val size: Int

    init {
        val matches = clusters.matcher(value)
        var count = 0
        while (matches.find()) {
            val code = value.codePointAt(matches.start())
            var double = wide(code)
            for (i in matches.start() + 1 until matches.end()) {
                if (value[i] == '\ufe0f' || value[i] == '\u20e3') double = true
            }
            kinds[count] = kind(code).toByte()
            widths[count + 1] = widths[count] + if (double) 2 else 1
            offsets[++count] = matches.end()
        }
        size = count
        // Contractions, possessives and hyphenated words stay intact even when
        // their apostrophe or hyphen has its own provider timestamp.
        for (at in 1 until size - 1) {
            if (kindAt(at) == CONNECTOR && kindAt(at - 1) == WORD && kindAt(at + 1) == WORD) {
                kinds[at] = WORD.toByte()
            }
        }
    }

    private fun kindAt(index: Int) = kinds[index].toInt()
    private fun insideWord(index: Int) =
        index in 1 until size && kindAt(index - 1) == WORD && kindAt(index) == WORD

    /** A marker inside a grapheme or a lexical word continues the preceding token. */
    fun spokenStart(offset: Int): Int? {
        var at = offsets.binarySearch(offset.coerceIn(0, value.length), 0, size + 1)
        if (at < 0) return null
        while (at < size && kindAt(at) == SPACE) at++
        return at.takeUnless { insideWord(it) }
    }

    fun prefersCumulative(from: Int, to: Int): Boolean {
        for (i in from until to) {
            if (kindAt(i) == EAST_ASIAN) return true
            if (kindAt(i) == WORD) return false
        }
        return true
    }

    fun measure(unit: BluetoothLyricLengthUnit) = if (unit == BluetoothLyricLengthUnit.Width) widths[size] else size

    private fun end(from: Int, limit: Int, unit: BluetoothLyricLengthUnit): Int {
        if (unit == BluetoothLyricLengthUnit.Characters) return minOf(size, from + limit)
        val index = widths.binarySearch(widths[from] + limit, from, size + 1)
        return if (index >= 0) index else -index - 2
    }

    fun slice(from: Int = 0, until: Int = size) = value.substring(offsets[from], offsets[until]).trim()

    fun truncate(limit: Int, unit: BluetoothLyricLengthUnit, from: Int = 0, until: Int = size): String {
        if (limit <= 0) return slice(from, until)
        return slice(from, minOf(until, end(from, limit, unit)))
    }

    /** Prefer a punctuation break in the latter half of a page, then the last
     * whole word. An individual word wider than the entire device can still progress. */
    fun pages(limit: Int, unit: BluetoothLyricLengthUnit): IntArray {
        val starts = mutableListOf(0)
        var from = 0
        while (from < size) {
            val stop = end(from, limit, unit)
            if (stop >= size) break
            var next = stop
            while (next > from && (insideWord(next) || kindAt(next) == PUNCTUATION)) next--
            if (next <= from) next = maxOf(from + 1, stop)
            for (i in next downTo from + (stop - from) / 2 + 1) {
                if (kindAt(i - 1) == PUNCTUATION) {
                    next = i
                    break
                }
            }
            while (next < size && kindAt(next) == SPACE) next++
            if (next < size) starts += next
            from = next
        }
        return starts.toIntArray()
    }

    fun window(anchor: Int, to: Int, limit: Int, unit: BluetoothLyricLengthUnit): String {
        var right = to
        while (right > anchor && kindAt(right - 1) == SPACE) right--
        val left = if (unit == BluetoothLyricLengthUnit.Characters) {
            (right - limit).coerceAtLeast(0)
        } else {
            val index = widths.binarySearch(widths[right] - limit, 0, right + 1)
            if (index >= 0) index else -index - 1
        }
        if (left > anchor) return truncate(limit, unit, anchor, right)
        var start = left
        while (start < anchor && (insideWord(start) || kindAt(start) == PUNCTUATION)) start++
        return slice(start, right)
    }
}

internal fun String?.bluetoothDisplayText(): String? {
    val raw = this ?: return null
    val text = if (raw.none(Char::isISOControl)) raw else buildString(raw.length) {
        raw.forEach { append(if (it.isISOControl()) ' ' else it) }
    }
    return text.trim().takeUnless { it.isEmpty() || it == "//" }
}
