// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** A token may span several notes (e.g. "be" + "lieve"). Its onset is the
 * first note's actual timestamp. Never split a single note into a guessed clock. */
private class Token(val start: Int, val onset: Long, var end: Long)

private fun BluetoothText.tokens(notes: List<LyricSyllable>, lineStart: Long, lineEnd: Long?): List<Token> {
    if (notes.isEmpty()) return emptyList()
    val raw = notes.joinToString("") { it.text }
    if (raw.bluetoothDisplayText() != value) return emptyList()
    var offset = -raw.indexOfFirst { !it.isWhitespace() && !it.isISOControl() }.coerceAtLeast(0)
    val result = ArrayList<Token>()
    var lastOnset = -1L
    for (note in notes) {
        val begin = offset
        offset += note.text.length
        if (note.spokenUnits == 0) continue
        // AlignedSource preserves an actual, matched donor onset. Its authoredOnset
        // refers to the destination document and is intentionally often false.
        val reliable = note.timing == LyricTimingOrigin.Original && note.authoredOnset ||
            note.timing == LyricTimingOrigin.AlignedSource
        if (!reliable || note.time !in lineStart..86_400_000L || note.duration !in 1..120_000L ||
            note.time < lastOnset || lineEnd != null && note.time + note.duration > lineEnd) {
            return emptyList()
        }
        lastOnset = note.time
        val start = spokenStart(begin)
        val previous = result.lastOrNull()
        if (previous != null && (start == null || start <= previous.start || note.time == previous.onset)) {
            previous.end = maxOf(previous.end, note.time + note.duration)
        } else {
            result += Token(if (previous == null) 0 else start ?: return emptyList(), note.time, note.time + note.duration)
        }
    }
    return result.takeIf { it.size > 1 } ?: emptyList()
}

internal class BluetoothPhrase(val value: String?, val next: Long? = null)

/** All word decisions use the same coordinate system as the original provider text.
 * Translation without timestamps remains a line. A timed reading can use its own notes. */
internal class BluetoothLyricText(
    raw: String, notes: List<LyricSyllable> = emptyList(), lineStart: Long = 0, lineEnd: Long? = null,
) {
    private val text = BluetoothText(raw)
    private val tokens = text.tokens(notes, lineStart, lineEnd)
    private var cachedPages: Pages? = null
    private class Pages(val limit: Int, val unit: BluetoothLyricLengthUnit, val starts: IntArray)

    fun length(unit: BluetoothLyricLengthUnit) = text.measure(unit)
    fun preview(limit: Int, unit: BluetoothLyricLengthUnit): String = text.truncate(limit, unit)

    fun phrase(
        now: Long, lineStart: Long, lineEnd: Long?, profile: BluetoothLyricProfile, limit: Int,
    ): BluetoothPhrase {
        val unit = profile.lengthUnit
        val overflow = if (limit > 0 && length(unit) > limit) profile.overflow else null
        val line = profile.timing == BluetoothLyricTiming.Line || tokens.isEmpty()
        if (line && (overflow == null || overflow == BluetoothLyricOverflow.Truncate)) {
            return BluetoothPhrase(text.truncate(limit, unit))
        }
        val position = tokens.binarySearchBy(now) { it.onset }
        val at = if (position >= 0) position else -position - 2
        if (!line && at < 0) return BluetoothPhrase(null, tokens.first().onset)
        val token = tokens.getOrNull(at)
        val start = token?.start ?: 0
        val following = tokens.getOrNull(at + 1)
        val end = following?.start ?: text.size
        val independent = !line && (profile.timing == BluetoothLyricTiming.Independent ||
            profile.timing == BluetoothLyricTiming.Smart && !text.prefersCumulative(start, end))
        if (independent && token != null) {
            // A note ending is not a metadata reset. Keep the last sung word until
            // its successor starts. The timeline owns line ends and interludes.
            if (following == null && lineEnd == null && now >= token.end) return BluetoothPhrase(null)
            val next = following?.onset ?: token.end.takeIf { lineEnd == null }
            return BluetoothPhrase(text.truncate(limit, unit, start, end), next)
        }
        return when (overflow) {
            BluetoothLyricOverflow.Segments, BluetoothLyricOverflow.Window -> {
                if (overflow == BluetoothLyricOverflow.Window && tokens.isNotEmpty()) {
                    BluetoothPhrase(text.window(start, end, limit, unit), following?.onset)
                } else {
                    val pages = cachedPages?.takeIf { it.limit == limit && it.unit == unit }
                        ?: Pages(limit, unit, text.pages(limit, unit)).also { cachedPages = it }
                    if (tokens.isEmpty()) {
                        // Without note timing, page the *whole* line only within known
                        // line boundaries. Never infer a word onset from character counts.
                        untimedPage(now, lineStart, lineEnd, pages)
                    } else {
                        val index = pages.starts.binarySearch(start)
                        val page = if (index >= 0) index else -index - 2
                        val nextPage = pages.starts.getOrNull(page + 1) ?: text.size
                        val until = if (line) nextPage else minOf(nextPage, end)
                        val next = if (line) {
                            val nextToken = tokens.binarySearchBy(nextPage) { it.start }
                            tokens.getOrNull(if (nextToken >= 0) nextToken else -nextToken - 1)?.onset
                        } else following?.onset
                        BluetoothPhrase(text.truncate(limit, unit, pages.starts[page], until), next)
                    }
                }
            }
            else -> BluetoothPhrase(text.truncate(limit, unit, until = end), following?.onset)
        }
    }

    private fun untimedPage(now: Long, start: Long, end: Long?, pages: Pages): BluetoothPhrase {
        val count = pages.starts.size
        val span = end?.minus(start)?.takeIf { it > 0L }
        val page = if (span == null) 0 else (((now - start) * count) / span).toInt().coerceIn(0, count - 1)
        val until = pages.starts.getOrNull(page + 1) ?: text.size
        val next = if (span != null && page + 1 < count) start + (span * (page + 1) + count - 1) / count else null
        return BluetoothPhrase(text.truncate(pages.limit, pages.unit, pages.starts[page], until), next)
    }
}
