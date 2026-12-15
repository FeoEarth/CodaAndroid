// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONException
import java.io.IOException

internal enum class LyricFailure(val label: String) {
    Network("歌词网络请求失败"), Rejected("平台拒绝歌词请求"), Decrypt("歌词解密失败"), Parse("歌词解析失败");

    companion object {
        fun from(error: Exception): LyricFailure = when (error) {
            is LyricException -> error.failure
            is PluginFailure -> if (error.code in setOf("timeout", "network")) Network else Rejected
            is MusicRateLimit -> Rejected
            is TimeoutCancellationException, is IOException -> Network
            else -> Parse
        }
    }
}

internal class LyricException(val failure: LyricFailure) : IOException(failure.label)

// Only application-defined phases, enums and numeric counters enter the current
// LyricFlights trace. Never attach request URLs, payloads or exception messages.
internal fun lyricEvent(source: LyricSource, phase: String, value: Long? = null, level: LogLevel = LogLevel.DEBUG) {
    if (!CodaLogger.enabled(level)) return
    // The persisted source name "plugin/…" contains a slash rejected by safeKey.
    val id = source.name.removePrefix("plugin/").lowercase()
    val key = if (id.length <= 32 && LogEntry.safeKey("lyrics.$id") != "redacted") id
        else "src-" + Hashing.sha256Hex(id).take(12)
    CodaLogger.event(LogModule.LYRICS, "lyrics.$key.$phase", level, value = value)
}

internal fun LyricSelection.logDecision(phase: String) {
    if (phase == "selected") {
        lyricEvent(source, "selected", (score * 100).toLong(), LogLevel.INFO)
        lyricEvent(source, when {
            bodyFused -> "selection.repaired"
            supplementalSources.isNotEmpty() -> "selection.annotated"
            else -> "selection.independent"
        })
        supplementalSources.forEach { lyricEvent(it, "supplemental", level = LogLevel.INFO) }
    }
    if (!CodaLogger.enabled(LogLevel.DEBUG)) return
    lyricEvent(source, "$phase.match.${match.confidence.name.lowercase()}", (match.score * 100).toLong())
    quality.log(source, phase)
    lyricEvent(source, "$phase.total", (score * 100).toLong())
}

internal fun LyricQuality.log(source: LyricSource, phase: String) {
    if (!CodaLogger.enabled(LogLevel.DEBUG)) return
    lyricEvent(source, "$phase.lines", lineCount.toLong())
    lyricEvent(source, "$phase.words", (wordCoverage * 10_000).toLong())
    lyricEvent(source, "$phase.completeness", (completeness * 10_000).toLong())
    lyricEvent(source, "$phase.timeline", (timeline * 10_000).toLong())
    lyricEvent(source, "$phase.annotations", (annotations * 10_000).toLong())
    lyricEvent(source, "$phase.score", (score * 100).toLong())
}

internal val emptyLyrics = TrackLyrics("", "", "", "")

/** Per fetch, independent of global sessions. Empty results allow the next route.
 * A later empty reply must not convert a transport or decoding failure to a miss. */
internal class LyricResponses(private val source: LyricSource, private val duration: Long = 0) {
    private var failure: LyricFailure? = null
    private var best: TrackLyrics? = null
    private var quality: LyricQuality? = null

    fun <T> attempt(route: String, decode: Boolean = false, block: () -> T): T? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        lyricEvent(source, route)
        return try {
            block()
        } catch (error: Exception) {
            if (error is CancellationException || error is InterruptedException || error is MusicRateLimit) throw error
            if (error !is IOException && error !is JSONException && error !is IllegalArgumentException) throw error
            val kind = if (decode && error !is LyricException) LyricFailure.Decrypt else LyricFailure.from(error)
            failed(route, kind)
            null
        }
    }

    private fun failed(route: String, kind: LyricFailure) {
        failure = kind
        lyricEvent(source, "$route.${kind.name.lowercase()}", level = LogLevel.WARN)
    }

    /** Returns the usable payload, even when an earlier format has better notes. */
    fun accept(route: String, payload: TrackLyrics?): TrackLyrics? {
        if (payload == null) return null
        val doc = attempt("$route.parse") { payload.providerDocument(duration) } ?: return null
        if (!doc.hasContent) {
            lyricEvent(source, "$route.empty")
            return null
        }
        val result = LyricQuality.evaluate(doc, duration)
        result.log(source, route)
        val previous = quality
        if (previous == null || result.preserves(previous)) {
            best = payload
            quality = result
        }
        return payload
    }

    val complete get() = best?.instrumental == true || quality?.high == true

    fun <T> orEmpty(empty: T): T {
        failure?.let { throw LyricException(it) }
        return empty
    }

    fun result() = best ?: orEmpty(emptyLyrics)
}
