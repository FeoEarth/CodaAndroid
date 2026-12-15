// SPDX-License-Identifier: AGPL-3.0-or-later
// Line-timing and credit rules adapted from Coda's TimedLyricParser.swift and LyricsParser.swift.
package org.feoearth.coda


enum class LyricTimingOrigin { Original, Inferred, AlignedSource, Interlude, Unresolved }

data class LyricSyllable(
    val time: Long, val duration: Long, val text: String, val timing: LyricTimingOrigin = LyricTimingOrigin.Original,
    val authoredOnset: Boolean = timing == LyricTimingOrigin.Original,
) {
    internal val wordTimed get() = timing != LyricTimingOrigin.Unresolved
    internal val spokenUnits: Int = countSpokenUnits(text)
}

internal fun countSpokenUnits(text: String): Int {
    var count = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (Character.isLetterOrDigit(cp)) count++
        i += Character.charCount(cp)
    }
    return count
}

data class LyricAgent(val id: String, val name: String, val group: Boolean, val flipped: Boolean)

data class LyricLine(
    val time: Long,
    val text: String,
    val translation: String? = null,
    val romanization: String? = null,
    val syllables: List<LyricSyllable> = emptyList(),
    val duration: Long? = null,
    val agent: LyricAgent? = null,
    val background: Boolean = false,
    val romanizationSyllables: List<LyricSyllable> = emptyList(),
)

internal val LyricSyllable.measured: Boolean
    get() = (timing == LyricTimingOrigin.Original || timing == LyricTimingOrigin.AlignedSource) &&
        duration in 1..120_000 && time in 0..86_400_000

internal val LyricLine.isPhraseEnvelope: Boolean
    get() = syllables.size == 1 && syllables[0].spokenUnits > 2 &&
        (text.any(Char::isWhitespace) || text.any { it in '\u3400'..'\u9fff' })

internal val LyricLine.hasMeasuredTiming: Boolean
    get() = !isPhraseEnvelope && syllables.any { it.spokenUnits > 0 } &&
        syllables.all { it.spokenUnits == 0 || it.measured }

// A row with a hole still has renderable notes. Keep complete coverage a separate
// predicate for merging, interludes and the user-visible type.
internal val LyricLine.hasRenderableTiming: Boolean
    get() = !isPhraseEnvelope && syllables.any { it.wordTimed && it.duration > 0 && (it.spokenUnits > 0 || isInterlude) }

internal val LyricLine.hasPlayableWordTiming: Boolean
    get() = hasRenderableTiming && syllables.none { it.spokenUnits > 0 && (!it.wordTimed || it.duration <= 0) }

internal data class LyricDocument(
    val lines: List<LyricLine> = emptyList(),
    val plain: String? = null,
    val instrumental: Boolean = false,
) {
    val hasContent get() = lines.any { !it.isInterlude } || !plain.isNullOrBlank() || instrumental
    val hasInferredTiming get() = lines.any { line -> line.hasRenderableTiming &&
        line.syllables.any { it.timing == LyricTimingOrigin.Inferred } }
    val type: String get() = when {
        instrumental -> "纯音乐"
        lines.isEmpty() -> "文本歌词"
        lines.filterNot(LyricLine::isInterlude).all { it.hasPlayableWordTiming } &&
            lines.any { !it.isInterlude } -> "逐字歌词"
        lines.any { !it.isInterlude && it.hasRenderableTiming } -> "混合逐字歌词"
        else -> "逐行歌词"
    }
}

internal object Lyrics {
    private val offset = Regex("""\[offset:([+-]?\d+)\]""", RegexOption.IGNORE_CASE)
    private val enhancedTimestamp = Regex("""<(\d{1,4}):([0-5]?\d)(?:[.:](\d{1,3}))?>""")
    private val unavailableNotices = setOf("暂无歌词", "暂时没有歌词", "暂无该歌曲歌词", "该歌曲暂无歌词", "本歌曲暂无歌词", "歌词暂缺", "暂无歌词信息", "//")
    internal fun unavailable(text: String): Boolean = text.trim().trimEnd('。', '!', '！') in unavailableNotices
    private val instrumentalMarker = Regex("""纯音乐[，, ]*(?:请欣赏)?[。!！.]?|没有填词的纯音乐[，, ]*(?:请欣赏)?[。!！.]?""")

    fun parse(original: String, translation: String = "", timed: String = "", romanization: String = ""): List<LyricLine> =
        document(TrackLyrics(original, translation, timed, romanization)).lines

    fun document(payload: TrackLyrics, duration: Long = 0, allowPlain: Boolean = false): LyricDocument =
        document(payload, duration, allowPlain, null)

    fun document(payload: TrackLyrics, duration: Long, allowPlain: Boolean = false, track: Track?): LyricDocument =
        document(payload, duration, allowPlain, track, null)

    fun document(payload: TrackLyrics, duration: Long, allowPlain: Boolean, track: Track?,
                 metadata: ((Map<String, List<String>>, Long?) -> Unit)?): LyricDocument {
        if (payload.instrumental) return LyricDocument(instrumental = true)
        val originalXml = TtmlLyrics.matches(payload.original)
        val xml = when {
            TtmlLyrics.matches(payload.timed) -> TtmlLyrics.parse(payload.timed, metadata)
            originalXml -> TtmlLyrics.parse(payload.original, metadata)
            else -> null
        }
        val original = if (originalXml) emptyList() else parseLrcRows(payload.original)
        val timed = if (xml == null) parseTimedRows(payload.timed) else emptyList()
        // A fallback route may keep the requested format label but deliver
        // ordinary LRC instead, or put its only word track in the LRC slot.
        val retryFormat = xml == null && original.isEmpty() && timed.isEmpty()
        val lineRows = if (retryFormat && '[' in payload.timed) parseLrcRows(payload.timed) else original
        val wordRows = if (retryFormat && '[' in payload.original) parseTimedRows(payload.original) else timed
        val vocals = LyricVocals(lineRows, wordRows, track)
        val basic = vocals.basic
        // TTML already binds each singer and annotation to a specific paragraph.
        val structured = xml?.lines?.takeIf { it.isNotEmpty() }
        var detailed = LyricTimelinePreparation.prepare(structured ?: vocals.detailed, duration)
        for (fallback in payload.additionalTiming) {
            val valid = LyricTimelinePreparation.prepare(vocals.apply(parseTimedRows(fallback, legacyTiming = true)), duration)
            // Match KLYRIC by sung occurrence before borrowing its timing.
            detailed = LyricAlignment.mergeProviderRows(valid, detailed, duration)
        }
        val primary = if (structured != null && basic.isEmpty()) detailed else
            LyricTimelinePreparation.prepare(LyricAlignment.mergeProviderRows(basic, detailed, duration), duration)
        if (primary.isEmpty() && xml == null) {
            // An instrumental notice is metadata, not a seek target. Its
            // sentinel timestamp (e.g. 99:00) may lie well beyond the audio.
            val notices = basic + vocals.detailed
            if (notices.isNotEmpty() && notices.all { instrumentalMarker.matches(it.text.trim()) } ||
                notices.isEmpty() && instrumentalMarker.matches(payload.original.trim())) {
                return LyricDocument(instrumental = true)
            }
        }
        if (primary.isNotEmpty() && primary.size <= 10) {
            if (primary.all { instrumentalMarker.matches(it.text.trim()) }) return LyricDocument(instrumental = true)
            if (primary.all { unavailable(it.text) }) return LyricDocument()
        }
        fun annotationRows(raw: String) = vocals.annotations(parseTimedRows(raw).ifEmpty { parseLrcRows(raw) })
        val translations = LyricAlignment.annotations(primary, basic, vocals.annotations(parseLrcRows(payload.translation)), 750) +
            LyricAlignment.annotations(primary, emptyList(), annotationRows(payload.timedTranslation), 180)
        val standard = vocals.annotations(parseLrcRows(payload.romanization))
        val readings = LyricAlignment.annotations(primary, basic, standard, 750, requireSameText = true)
        val timedReadings = LyricAlignment.annotationRows(primary, LyricTimelinePreparation.prepare(
            annotationRows(payload.timedRomanization).ifEmpty { standard.filter { it.syllables.isNotEmpty() } }, duration), 180)
        val japanese = LyricRomanization.isJapanese(primary.map(LyricLine::text))
        val lines = primary.mapIndexed { index, line ->
            val timedReading = timedReadings[index]
            val provided = line.romanization ?: timedReading?.text ?: readings[index]
            val reading = provided ?: if (japanese) LyricReadings.transcribe(line.text) else null
            val notes = when {
                reading == null -> emptyList()
                line.romanizationSyllables.isNotEmpty() -> line.romanizationSyllables
                timedReading?.hasPlayableWordTiming == true && timedReading.text == reading -> timedReading.syllables
                else -> LyricReadings.aligned(line, reading, provided == null)
            }
            line.copy(translation = line.translation ?: translations[index], romanization = reading, romanizationSyllables = notes)
        }
        val plain = when {
            structured != null || xml != null && allowPlain -> xml?.plain
            lines.isEmpty() && allowPlain && lineRows.isEmpty() && wordRows.isEmpty() ->
                LyricLabels.plain(payload.original, track)?.takeUnless(::unavailable)
            else -> null
        }
        val voices = if (structured == null && lines.any { '(' in it.text || '（' in it.text })
            lines.flatMap(LyricVocals::separate).sortedBy(LyricLine::time) else lines
        return LyricDocument(voices, plain)
    }

    internal fun parseTimedRows(source: String, legacyTiming: Boolean = false): List<LyricLine> {
        if (source.isBlank()) return emptyList()
        val result = ArrayList<LyricLine>(64)
        // Reusable per-line marker arrays (capped at 1024 markers per line)
        var mStart = IntArray(64)
        var mEnd = IntArray(64)
        var mTime = LongArray(64)
        var mDur = LongArray(64)

        var pos = 0
        val srcLen = source.length
        while (pos < srcLen && result.size < 4_000) {
            var lineEnd = pos
            while (lineEnd < srcLen && source[lineEnd] != '\n' && source[lineEnd] != '\r') lineEnd++
            var s = pos
            var e = lineEnd
            pos = if (lineEnd < srcLen) {
                if (source[lineEnd] == '\r' && lineEnd + 1 < srcLen && source[lineEnd + 1] == '\n') lineEnd + 2 else lineEnd + 1
            } else srcLen

            // Equivalent to raw.trimStart('\uFEFF').trim()
            while (s < e && source[s] == '\uFEFF') s++
            while (s < e && source[s].isWhitespace()) s++
            while (e > s && source[e - 1].isWhitespace()) e--
            if (e - s < 5 || source[s] != '[') continue

            val comma = indexOfWithin(source, ',', s + 1, e)
            if (comma < 0) continue
            val close = indexOfWithin(source, ']', comma + 1, e)
            if (close < 0) continue

            val start = parseSignedLong(source, s + 1, comma)
            if (start == INVALID_LONG) continue
            val duration = if (comma + 1 == close) 0L else parseSignedLong(source, comma + 1, close)
            if (duration == INVALID_LONG) continue

            val contentStart = close + 1
            val contentLen = e - contentStart
            if (contentLen == 0) continue

            // Scan KRC (<t,d,x>) first if '<' is present, else YRC ((t,d[,x])) if '(' is present
            var count = 0
            var isKrc = false
            var hasOpenAngle = false
            var hasOpenParen = false
            for (i in contentStart until e) {
                val c = source[i]
                if (c == '<') hasOpenAngle = true
                else if (c == '(') hasOpenParen = true
            }

            if (hasOpenAngle) {
                var i = contentStart
                while (i < e && count < 1_024) {
                    if (source[i] == '<') {
                        val endTag = scanKrcMarker(source, i, e)
                        if (endTag > 0) {
                            if (count == mStart.size) {
                                val nextCap = (mStart.size * 2).coerceAtMost(1_024)
                                mStart = mStart.copyOf(nextCap)
                                mEnd = mEnd.copyOf(nextCap)
                                mTime = mTime.copyOf(nextCap)
                                mDur = mDur.copyOf(nextCap)
                            }
                            val c1 = indexOfWithin(source, ',', i + 1, endTag - 1)
                            val c2 = indexOfWithin(source, ',', c1 + 1, endTag - 1)
                            mStart[count] = i - contentStart
                            mEnd[count] = endTag - contentStart
                            mTime[count] = parseSignedLong(source, i + 1, c1)
                            mDur[count] = parseSignedLong(source, c1 + 1, c2)
                            count++
                            i = endTag
                            continue
                        }
                    }
                    i++
                }
                if (count > 0) isKrc = true
            }

            if (count == 0 && hasOpenParen) {
                var i = contentStart
                while (i < e && count < 1_024) {
                    if (source[i] == '(') {
                        val endTag = scanYrcMarker(source, i, e)
                        if (endTag > 0) {
                            if (count == mStart.size) {
                                val nextCap = (mStart.size * 2).coerceAtMost(1_024)
                                mStart = mStart.copyOf(nextCap)
                                mEnd = mEnd.copyOf(nextCap)
                                mTime = mTime.copyOf(nextCap)
                                mDur = mDur.copyOf(nextCap)
                            }
                            val c1 = indexOfWithin(source, ',', i + 1, endTag - 1)
                            val c2 = indexOfWithin(source, ',', c1 + 1, endTag - 1)
                            val durEnd = if (c2 >= 0) c2 else endTag - 1
                            mStart[count] = i - contentStart
                            mEnd[count] = endTag - contentStart
                            mTime[count] = parseSignedLong(source, i + 1, c1)
                            mDur[count] = parseSignedLong(source, c1 + 1, durEnd)
                            count++
                            i = endTag
                            continue
                        }
                    }
                    i++
                }
            }

            if (count == 0) {
                val text = source.substring(contentStart, e).trim()
                if (text.isNotEmpty()) result.add(LyricLine(start, text, syllables = emptyList(), duration = duration))
                continue
            }

            // A pathological marker count must not expose the remaining wire
            // syntax to the renderer or bind the tail to the last accepted note.
            if (count == 1_024) {
                val last = contentStart + mEnd[count - 1]
                val marker = if (isKrc) '<' else '('
                if (indexOfWithin(source, marker, last, e) >= 0) {
                    val body = StringBuilder(contentLen)
                    var i = contentStart
                    var seen = 0
                    while (i < e) {
                        val endTag = when {
                            source[i] != marker -> -1
                            isKrc -> scanKrcMarker(source, i, e)
                            else -> scanYrcMarker(source, i, e)
                        }
                        if (endTag > 0) {
                            i = endTag
                            seen++
                        } else body.append(source[i++])
                    }
                    if (seen > count) {
                        val text = body.toString().trim()
                        if (text.isNotEmpty()) result.add(LyricLine(start, text, duration = duration))
                        continue
                    }
                }
            }

            var hasValidStarts = false
            var minStart = Long.MAX_VALUE
            var allInDuration = true
            if (!isKrc && legacyTiming && start > 500 && duration in 1..120_000) {
                for (idx in 0 until count) {
                    val t = mTime[idx]
                    if (t != INVALID_LONG) {
                        hasValidStarts = true
                        if (t < minStart) minStart = t
                        if (t !in 0..duration) allInDuration = false
                    }
                }
            }
            val relative = isKrc || (legacyTiming && start > 500 && hasValidStarts && minStart in 0..300 &&
                duration in 1..120_000 && allInDuration)

            val prefixEnd = mStart[0]
            val prefix = if (prefixEnd > 0) source.substring(contentStart, contentStart + prefixEnd) else ""
            val words = ArrayList<LyricSyllable>(count)
            val textBuilder = StringBuilder(contentLen)
            if (prefix.isNotEmpty()) textBuilder.append(prefix)
            for (idx in 0 until count) {
                val nextStart = if (idx + 1 < count) mStart[idx + 1] else contentLen
                val wordStart = mEnd[idx]
                if (nextStart > wordStart) {
                    val wordText = source.substring(contentStart + wordStart, contentStart + nextStart)
                    val rawTime = mTime[idx]
                    val validTime = rawTime != INVALID_LONG && rawTime in 0..86_400_000
                    val sylTime = if (!validTime) -1L else if (relative) start + rawTime else rawTime
                    val rawDur = mDur[idx]
                    val sylDur = if (rawDur == INVALID_LONG) -1L else rawDur
                    val origin = if (validTime && sylDur in 0..120_000) LyricTimingOrigin.Original
                        else LyricTimingOrigin.Unresolved
                    words.add(LyricSyllable(sylTime, sylDur, wordText, origin, authoredOnset = validTime))
                    textBuilder.append(wordText)
                }
            }
            val text = textBuilder.toString().trim()
            if (text.isEmpty()) continue
            val parts = if (prefix.isBlank()) words else ArrayList<LyricSyllable>(words.size + 1).apply {
                add(LyricSyllable(start, 0, prefix, LyricTimingOrigin.Unresolved))
                addAll(words)
            }
            result.add(LyricLine(start, text, syllables = parts, duration = duration))
        }
        result.sortBy(LyricLine::time)
        return result
    }

    // Inspect search summaries lazily. A tag with no sung text must not
    // shadow a valid plain transcript, or prevent the lookup by recording ID.
    internal fun lrcBody(row: String): String? {
        var next = 0
        while (next < row.length && row[next] == '[') {
            val end = scanLrcTimestamp(row, next, row.length)
            if (end <= next || parseLrcTimestampMs(row, next, end) < 0) break
            next = end
        }
        return if (next == 0) null else row.substring(next).trim()
    }

    internal fun hasTimedText(source: String): Boolean = source.lineSequence().take(4_000).any { raw ->
        val text = lrcBody(raw.trim().trimStart('\uFEFF')) ?: return@any false
        text.isNotBlank() && !isCredit(text) && !unavailable(text) && !isInterludeText(text)
    }

    internal fun parseLrcRows(source: String): List<LyricLine> {
        if (source.isBlank()) return emptyList()
        val correction = if (source.contains("[offset:", ignoreCase = true)) {
            offset.find(source)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        } else 0
        val result = ArrayList<LyricLine>(64)
        var lineTimes = LongArray(8)
        var pos = 0
        val srcLen = source.length
        while (pos < srcLen && result.size < 4_000) {
            var lineEnd = pos
            while (lineEnd < srcLen && source[lineEnd] != '\n' && source[lineEnd] != '\r') lineEnd++
            var s = pos
            var e = lineEnd
            pos = if (lineEnd < srcLen) {
                if (source[lineEnd] == '\r' && lineEnd + 1 < srcLen && source[lineEnd + 1] == '\n') lineEnd + 2 else lineEnd + 1
            } else srcLen

            while (s < e && source[s] == '\uFEFF') s++
            while (s < e && source[s].isWhitespace()) s++

            var timeCount = 0
            var next = s
            while (next < e && source[next] == '[') {
                val stampEnd = scanLrcTimestamp(source, next, e)
                if (stampEnd < 0) break
                val ms = parseLrcTimestampMs(source, next, stampEnd)
                if (ms < 0L) break
                if (timeCount == lineTimes.size) lineTimes = lineTimes.copyOf(lineTimes.size * 2)
                lineTimes[timeCount++] = ms
                next = stampEnd
            }
            if (timeCount == 0) continue

            while (next < e && source[next].isWhitespace()) next++
            var contentEnd = e
            while (contentEnd > next && source[contentEnd - 1].isWhitespace()) contentEnd--
            if (next >= contentEnd) continue

            val content = source.substring(next, contentEnd)
            val hasEnhanced = '<' in content
            val text = if (hasEnhanced) enhancedTimestamp.replace(content, "").trim() else content
            if (text.isEmpty()) continue

            val marks = if (hasEnhanced) enhancedTimestamp.findAll(content).take(1_025).toList() else emptyList()
            for (index in 0 until timeCount) {
                if (result.size >= 4_000) break
                val start = (lineTimes[index] + correction).coerceAtLeast(0L)
                val words = if (index == 0 && marks.size in 1..1_024) buildList<LyricSyllable> {
                    val prefix = content.substring(0, marks.first().range.first)
                    if (prefix.isNotEmpty()) add(LyricSyllable(start, 0, prefix, LyricTimingOrigin.Unresolved))
                    for ((i, marker) in marks.withIndex()) {
                        val wordStart = (milliseconds(marker) + correction).coerceAtLeast(0L)
                        val following = marks.getOrNull(i + 1)
                        val part = content.substring(marker.range.last + 1, following?.range?.first ?: content.length)
                        if (part.isEmpty()) continue
                        val end = following?.let { (milliseconds(it) + correction).coerceAtLeast(0L) }
                        add(LyricSyllable(wordStart, end?.minus(wordStart) ?: 0L, part))
                    }
                } else emptyList()
                result.add(LyricLine(start, text, syllables = words))
            }
        }
        result.sortBy(LyricLine::time)
        return result
    }

    private fun milliseconds(stamp: MatchResult): Long {
        val (_, minutes, seconds, fraction) = stamp.groupValues
        return minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fraction.padEnd(3, '0').toLong()
    }

    internal fun isCredit(text: String): Boolean = LyricLabels.classify(text)?.kind == LyricLabels.Kind.Credit

    private const val INVALID_LONG = Long.MIN_VALUE

    private fun indexOfWithin(s: String, ch: Char, start: Int, end: Int): Int {
        var i = start
        while (i < end) {
            if (s[i] == ch) return i
            i++
        }
        return -1
    }

    private fun parseSignedLong(s: String, start: Int, end: Int): Long {
        if (start >= end) return INVALID_LONG
        var i = start
        var neg = false
        val first = s[i]
        if (first == '-') {
            neg = true
            i++
        } else if (first == '+') {
            i++
        }
        if (i >= end) return INVALID_LONG
        var acc = 0L
        while (i < end) {
            val d = s[i].code - '0'.code
            if (d !in 0..9) return INVALID_LONG
            if (acc > (Long.MAX_VALUE - d) / 10L) return INVALID_LONG
            acc = acc * 10L + d
            i++
        }
        return if (neg) -acc else acc
    }

    /** Matches `<([+-]?\d*),([+-]?\d*),[+-]?\d*>` starting at [start] (where `s[start] == '<'`). Returns exclusive end index or -1. */
    private fun scanKrcMarker(s: String, start: Int, limit: Int): Int {
        var i = start + 1
        i = skipOptionalSignedDigits(s, i, limit)
        if (i >= limit || s[i] != ',') return -1
        i++
        i = skipOptionalSignedDigits(s, i, limit)
        if (i >= limit || s[i] != ',') return -1
        i++
        i = skipOptionalSignedDigits(s, i, limit)
        if (i >= limit || s[i] != '>') return -1
        return i + 1
    }

    /** Matches `\(([+-]?\d*),([+-]?\d*)(?:,[+-]?\d*)?\)` starting at [start] (where `s[start] == '('`). Returns exclusive end index or -1. */
    private fun scanYrcMarker(s: String, start: Int, limit: Int): Int {
        var i = start + 1
        i = skipOptionalSignedDigits(s, i, limit)
        if (i >= limit || s[i] != ',') return -1
        i++
        i = skipOptionalSignedDigits(s, i, limit)
        if (i < limit && s[i] == ',') {
            i++
            i = skipOptionalSignedDigits(s, i, limit)
        }
        if (i >= limit || s[i] != ')') return -1
        return i + 1
    }

    private fun skipOptionalSignedDigits(s: String, start: Int, limit: Int): Int {
        var i = start
        if (i < limit && (s[i] == '+' || s[i] == '-')) i++
        while (i < limit && s[i] in '0'..'9') i++
        return i
    }

    /** Matches `\[(\d{1,4}):([0-5]?\d)(?:[.:](\d{1,3}))?\]` starting at [start]. Returns exclusive end index or -1. */
    private fun scanLrcTimestamp(s: String, start: Int, limit: Int): Int {
        var i = start + 1
        val minStart = i
        while (i < limit && s[i] in '0'..'9') i++
        val minLen = i - minStart
        if (minLen !in 1..4 || i >= limit || s[i] != ':') return -1
        i++
        val secStart = i
        while (i < limit && s[i] in '0'..'9') i++
        val secLen = i - secStart
        if (secLen !in 1..2) return -1
        if (secLen == 2 && s[secStart] !in '0'..'5') return -1
        if (i < limit && (s[i] == '.' || s[i] == ':')) {
            i++
            val fracStart = i
            while (i < limit && s[i] in '0'..'9') i++
            if (i - fracStart !in 1..3) return -1
        }
        if (i >= limit || s[i] != ']') return -1
        return i + 1
    }

    private fun parseLrcTimestampMs(s: String, start: Int, end: Int): Long {
        var i = start + 1
        var minutes = 0L
        while (s[i] != ':') {
            minutes = minutes * 10L + (s[i].code - '0'.code)
            i++
        }
        i++ // skip ':'
        var seconds = 0L
        while (i < end - 1 && s[i] != '.' && s[i] != ':') {
            seconds = seconds * 10L + (s[i].code - '0'.code)
            i++
        }
        var millis = 0L
        if (i < end - 1) {
            i++ // skip '.' or ':'
            var digits = 0
            while (i < end - 1) {
                millis = millis * 10L + (s[i].code - '0'.code)
                digits++
                i++
            }
            if (digits == 1) millis *= 100L
            else if (digits == 2) millis *= 10L
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }
}
