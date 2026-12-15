// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.media3.session.MediaSession

/** Media3 client identities and browse ids are untrusted. Never use their text as an event
 * name or include request extras, title, search terms or a playback resource in an event. */
internal object CarDiagnostics {
    fun start() = if (CodaLogger.enabled()) SystemClock.elapsedRealtime() else null

    fun record(
        stage: String, code: Int = 0, error: Throwable? = null,
        client: MediaSession.ControllerInfo? = null, started: Long? = null, parent: String? = null,
    ) {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return
        val kind = error?.let(::classifyPlaybackFailure)
        val level = when (kind) {
            PlaybackFailureKind.Cancelled -> LogLevel.INFO
            PlaybackFailureKind.Timeout, PlaybackFailureKind.Unavailable -> LogLevel.WARN
            else -> if (error != null || code < 0) LogLevel.ERROR else LogLevel.INFO
        }
        if (!CodaLogger.enabled(level)) return
        val auto = client?.packageName == AUTO_PACKAGE || stage.startsWith("auth.") ||
            stage == "bind.legacy" || stage == "unbind.legacy"
        val name = if (parent == null) stage else "$stage.${carBranch(parent)}"
        CodaLogger.event(
            if (auto) LogModule.AUTO else LogModule.MEDIA, name, level,
            value = code.toLong(), error = if (kind == PlaybackFailureKind.Cancelled) null else error,
            elapsedMs = started?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0) },
        )
    }
}

internal fun carBranch(id: String): String = when (id) {
    CAR_ROOT -> "library"
    CAR_HOME -> "home"
    CAR_MINE -> "mine"
    CAR_EXPLORE -> "explore"
    CAR_RADIO -> "radio"
    CAR_QUEUE -> "queue"
    CAR_DOWNLOADS -> "downloads"
    CAR_FAVORITES -> "favorites"
    CAR_LOCAL -> "local"
    CAR_RECENT -> "history"
    AUTO_OFFLINE -> "offline"
    AUTO_RECENT -> "recent"
    else -> when {
        id.startsWith("auto/search-") -> "search"
        '~' in id || '!' in id -> "page"
        else -> "item"
    }
}
