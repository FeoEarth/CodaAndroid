// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.os.Bundle
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val PLAYER_LINK = "coda://player"
internal const val FAVORITES_LINK = "coda://favorites"
internal const val SEARCH_LINK = "coda://search"

internal fun Context.playerIntent() = Intent(Intent.ACTION_VIEW, PLAYER_LINK.toUri(), this, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

internal fun mediaDestination(intent: Intent): String? =
    intent.dataString?.takeIf { intent.action == Intent.ACTION_VIEW && it in setOf(PLAYER_LINK, FAVORITES_LINK, SEARCH_LINK) }

// The private app controller is the only sender allowed to bridge this binder hop.
// No trace is included in public metadata, browser hints or untrusted callbacks.
private const val COMMAND_TRACE = "coda.control.trace"
private const val COMMAND_GENERATION = "coda.control.generation"

internal fun Bundle.commandTrace(): LogTrace? {
    if (!CodaLogger.enabled() || getLong(COMMAND_GENERATION, -1L) != CodaLogger.generation) return null
    val ids = getString(COMMAND_TRACE)?.takeIf { it.length == 48 } ?: return null
    return LogTrace(ids.take(32), ids.takeLast(16)).takeIf(LogTrace::valid)
}

internal suspend fun MediaController.desktopCommand(
    command: String, query: MediaQuery? = null,
): Boolean {
    val args = query?.bundle() ?: Bundle()
    args.putString("command", command)
    val trace = if (CodaLogger.enabled()) CodaLogger.child() else null
    if (trace != null && trace.generation == CodaLogger.generation && CodaLogger.enabled()) {
        args.putString(COMMAND_TRACE, trace.traceId + trace.spanId)
        args.putLong(COMMAND_GENERATION, trace.generation)
        CodaLogger.event(LogModule.MEDIA, if (command == "voice") "assistant.send" else "desktop.send", trace = trace)
    }
    val code = sendCustomCommand(SessionCommand(DESKTOP_ACTION, Bundle.EMPTY), args).awaitResult()?.resultCode
    val success = code == SessionResult.RESULT_SUCCESS
    if (CodaLogger.enabled(if (success) LogLevel.INFO else LogLevel.WARN)) {
        CodaLogger.event(LogModule.MEDIA, if (command == "voice") "assistant.command" else "desktop.command",
            if (success) LogLevel.INFO else LogLevel.WARN, value = code?.toLong(), trace = trace)
    }
    return success
}

internal fun BroadcastReceiver.asyncMediaWork(block: suspend () -> Unit) {
    val pending = goAsync()
    CoroutineScope(Dispatchers.Main.immediate).launch(CodaLogger.context()) {
        try {
            withTimeoutOrNull(8_000L) { block() } ?: CodaLogger.event(LogModule.MEDIA, "receiver.timeout", LogLevel.WARN)
        } catch (error: Exception) {
            if (error !is kotlinx.coroutines.CancellationException) {
                CodaLogger.event(LogModule.MEDIA, "receiver.failed", LogLevel.ERROR, error = error)
            }
        } finally {
            pending?.finish()
        }
    }
}

private fun BroadcastReceiver.dispatch(context: Context, command: String) = asyncMediaWork {
    val future = context.applicationContext.playbackController()
    try {
        future.awaitResult()?.desktopCommand(command)
    } finally {
        MediaController.releaseFuture(future)
    }
}

// Media3 1.11 PlaybackPendingIntentBuilder and CustomCommandPendingIntentBuilder both use
// this URI. Never forward a bare ACTION_MEDIA_BUTTON or custom action to the exported service.
internal fun Intent.isSessionAction(sessionId: String): Boolean =
    dataString == "androidx://media3.session/$sessionId"

internal fun hardwareKey(intent: Intent): Int? {
    if (intent.action != Intent.ACTION_MEDIA_BUTTON) return null
    val key = runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) }
        .getOrNull() ?: return null
    if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount != 0 || key.isCanceled) return null
    return key.keyCode
}

internal fun hardwareCommand(intent: Intent) = when (hardwareKey(intent)) {
    KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> "play"
    KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> "next"
    KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> "previous"
    else -> null
}

/** Only used by the system when there's no active session. Bind first so an empty checkpoint
 * cannot leave a startForegroundService request outstanding. Live keys are handled by Media3. */
class PlaybackButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        hardwareCommand(intent)?.let { dispatch(context, it) }
    }
}

class WidgetControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.action ?: return
        if (command in setOf("play", "pause", "previous", "next", FAVORITE_ACTION, SHUFFLE_ACTION, REPEAT_ACTION)) {
            dispatch(context, command)
        }
    }
}
