// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.MediaMetadata
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Never part of a MediaItem. Only QueuePlayer's current display metadata is decorated. */
internal data class BluetoothLyricOverlay(
    val resource: String,
    val first: String?,
    val second: String?,
    val display: BluetoothLyricDisplay,
    val title: String? = null,
    val artist: String? = null,
) {
    fun applyTo(builder: MediaMetadata.Builder, original: MediaMetadata) {
        title?.let(builder::setTitle)
        artist?.let(builder::setArtist)
        if (first == null) return
        when (display) {
            BluetoothLyricDisplay.Title -> builder.setTitle(joined())
            BluetoothLyricDisplay.Artist -> builder.setArtist(joined())
            BluetoothLyricDisplay.TitleArtist -> builder.setTitle(first).setArtist(
                second ?: listOfNotNull(title ?: original.title, artist ?: original.artist)
                    .filter(CharSequence::isNotBlank).joinToString(" · "),
            )
        }
    }

    private fun joined() = if (second == null) first else "$first / $second"
}

/** Song and lyrics limits are independent, even when a single title field serves both.
 * Before the first lyric and after the final timed line only song labels may differ. */
internal class BluetoothSongLabels(title: CharSequence?, artist: CharSequence?) {
    private val title = title?.let { BluetoothText(it.toString()) }
    private val artist = artist?.let { BluetoothText(it.toString()) }

    fun apply(resource: String, frame: BluetoothLyricFrame, profile: BluetoothLyricProfile): BluetoothLyricFrame {
        fun BluetoothText?.clip(limit: Int) =
            if (this == null || limit <= 0 || measure(profile.lengthUnit) <= limit) null
            else truncate(limit, profile.lengthUnit)
        val name = title.clip(profile.titleLimit)
        val singer = artist.clip(profile.artistLimit)
        if (name == null && singer == null) return frame
        val overlay = frame.overlay ?: BluetoothLyricOverlay(resource, null, null, profile.display)
        return frame.copy(overlay = overlay.copy(title = name, artist = singer))
    }
}

internal data class BluetoothLyricFrame(
    val overlay: BluetoothLyricOverlay?,
    val nextMs: Long?,
    val refreshMs: Int = 250,
    val lineBoundaryMs: Long? = null,
)

/** The phone's timeline still selects the lead voice, line and interlude. A reliable
 * token clock only subdivides that line and does not modify its document. */
internal class BluetoothLyricTimeline(document: LyricDocument) {
    private val rows = if (document.instrumental) emptyList() else lyricDisplayRows(document.lines)
    private val timeline = LyricPlaybackTimeline(rows)
    private class Text(
        val original: BluetoothLyricText,
        val translation: BluetoothLyricText?,
        val reading: BluetoothLyricText?,
        val following: BluetoothLyricText?,
        val end: Long?,
    )
    private val text = arrayOfNulls<Text>(rows.size)
    private val previousLead = IntArray(rows.size)

    init {
        var following: BluetoothLyricText? = null
        var nextStart: Long? = null
        for (i in rows.indices.reversed()) {
            val row = rows[i]
            if (row.isInterlude) {
                following = null
                nextStart = row.time
                continue
            }
            val raw = row.text.bluetoothDisplayText() ?: continue
            val end = row.duration?.takeIf { it > 0L }?.let { row.time + it } ?: nextStart
            val original = BluetoothLyricText(raw, row.syllables, row.time, end)
            val translation = row.translation.bluetoothDisplayText()?.let { BluetoothLyricText(it) }
            val reading = row.romanization.bluetoothDisplayText()?.let {
                BluetoothLyricText(it, row.romanizationSyllables, row.time, end)
            }
            text[i] = Text(original, translation, reading, following, end)
            if (!row.background) {
                following = original
                nextStart = row.time
            }
        }
        // Resolve against this document, even when the first event is a seek into
        // an interlude. A backing voice must never replace the preceding lead.
        var lead = -1
        for (i in rows.indices) {
            previousLead[i] = lead
            if (text[i] != null && !rows[i].background) lead = i
        }
    }

    fun frame(
        resource: String, positionMs: Long, speed: Float,
        songOffsetMs: Long, profile: BluetoothLyricProfile,
    ): BluetoothLyricFrame {
        if (speed <= 0f || !speed.isFinite()) return BluetoothLyricFrame(null, null)
        val timeMs = positionMs + songOffsetMs + profile.offsetMs
        val cursor = timeline.position(timeMs / 1000.0)
        val now = timeMs + (timeline.advance * 1000).roundToLong()
        fun delay(at: Long) = ceil((at - now) / speed.toDouble()).toLong().coerceAtLeast(20L)
        val boundary = cursor.nextTransition?.let { delay((it * 1000).roundToLong()) }
        val row = rows.getOrNull(cursor.focus) ?: return BluetoothLyricFrame(null, boundary)
        // Silence inside a track is not a route loss. Resolve it from the current
        // clock (also after seeks) without retaining a prior track's overlay.
        fun interlude(): BluetoothLyricOverlay? {
            // An opening marker or a delayed first note still belongs to the intro.
            if (previousLead[cursor.focus] < 0) return null
            // A marker has only one field. Keep the song's (possibly limited) artist
            // intact when the receiver normally shows both lyrics and translation.
            val field = if (profile.display == BluetoothLyricDisplay.TitleArtist)
                BluetoothLyricDisplay.Title else profile.display
            return BluetoothLyricOverlay(resource, "…", null, field)
        }
        val ended = row.duration?.let { it > 0L && now >= row.time + it } == true
        if (ended && boundary == null) return BluetoothLyricFrame(null, null)
        val hold = text[cursor.focus] == null && profile.interlude == BluetoothLyricInterlude.PreviousLine
        val index = if (hold) previousLead[cursor.focus] else cursor.focus
        val value = text.getOrNull(index)
            ?: return BluetoothLyricFrame(interlude(), boundary, profile.refreshMs, boundary)
        val first = when (profile.content) {
            BluetoothLyricContent.Translation -> value.translation
            BluetoothLyricContent.Romanization -> value.reading
            else -> null
        } ?: value.original
        var second = when (profile.content) {
            BluetoothLyricContent.OriginalTranslation -> value.translation
            BluetoothLyricContent.OriginalRomanization -> value.reading
            BluetoothLyricContent.OriginalNext -> value.following
            else -> null
        }
        val unit = profile.lengthUnit
        var firstLimit = profile.lyricLimit
        var secondLimit = profile.lyricLimit
        // TitleArtist has two independent AVRCP fields. When one field combines the
        // two lines, reserve the separator and share the *single* receiver budget.
        if (second != null && firstLimit > 0 && profile.display != BluetoothLyricDisplay.TitleArtist) {
            val budget = firstLimit - 3
            if (budget < 4) {
                second = null
            } else if (first.length(unit) + second.length(unit) > budget) {
                secondLimit = minOf(second.length(unit), maxOf(budget / 2, budget - first.length(unit)))
                firstLimit = budget - secondLimit
            }
        }
        // Freeze the last page of the preceding line, not the last independent syllable.
        // The upcoming boundary still belongs to the interlude.
        val style = if (hold && profile.timing != BluetoothLyricTiming.Line)
            profile.copy(timing = BluetoothLyricTiming.Line) else profile
        val at = if (hold) minOf(row.time, value.end ?: row.time) - 1L else now
        val start = rows[index].time
        val primary = first.phrase(at, start, value.end, style, firstLimit)
        val secondary = when {
            second == null -> null
            profile.content == BluetoothLyricContent.OriginalNext -> BluetoothPhrase(second.preview(secondLimit, unit))
            else -> second.phrase(at, start, value.end, style, secondLimit)
        }
        var next = boundary
        if (!hold) for (change in listOfNotNull(primary.next, secondary?.next)) {
            next = minOf(next ?: Long.MAX_VALUE, delay(change))
        }
        val overlay = primary.value?.takeIf(String::isNotEmpty)?.let { line ->
            BluetoothLyricOverlay(resource, line, secondary?.value?.takeUnless { it.isEmpty() || it == line }, profile.display)
        }
        return BluetoothLyricFrame(overlay ?: if (next != null) interlude() else null, next, profile.refreshMs, boundary)
    }
}

/** Coalesce pending transitions without holding a stale payload. A wakeup always
 * samples the current player again. Route loss, pause and disable bypass the limiter. */
internal class BluetoothLyricPublisher(private val publish: (BluetoothLyricOverlay?) -> Unit) {
    private var previous: BluetoothLyricOverlay? = null
    private var lastSentMs: Long? = null

    fun update(frame: BluetoothLyricFrame, nowMs: Long): Long? {
        val interval = frame.refreshMs.coerceIn(250, 1000)
        var remaining = lastSentMs?.let { (it + interval - nowMs).coerceAtLeast(0L) } ?: 0L
        if (frame.overlay != previous) {
            if (frame.overlay?.first != null && remaining > 0) {
                return minOf(remaining, frame.lineBoundaryMs ?: Long.MAX_VALUE)
            }
            previous = frame.overlay
            if (frame.overlay?.first != null) {
                lastSentMs = nowMs
                remaining = interval.toLong()
            }
            publish(frame.overlay)
        }
        val next = frame.nextMs ?: return null
        return minOf(maxOf(next, remaining), frame.lineBoundaryMs ?: Long.MAX_VALUE)
    }

    fun reset() {
        if (previous != null) publish(null)
        previous = null
        lastSentMs = null
    }
}
