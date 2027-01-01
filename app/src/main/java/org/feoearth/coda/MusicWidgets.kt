// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class CompactMusicWidget : MusicWidget()
class StandardMusicWidget : MusicWidget()
class LargeMusicWidget : MusicWidget()

/** All three picker entries resize through the same layouts. Updates never start a media service. */
open class MusicWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) = refresh(context)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) =
        refresh(context)
    override fun onDeleted(context: Context, appWidgetIds: IntArray) = asyncMediaWork {
        withContext(Dispatchers.IO) { WidgetPreferences(context).remove(appWidgetIds) }
        MusicWidgets.discover(context.applicationContext)
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        WidgetPreferences(context).restore(oldWidgetIds, newWidgetIds)
    }

    private fun refresh(context: Context) = asyncMediaWork {
        MusicWidgets.discover(context.applicationContext)
    }
}

internal enum class WidgetSize(val layout: Int, val label: Int, val provider: Class<out MusicWidget>) {
    Compact(R.layout.widget_compact, R.string.widget_compact, CompactMusicWidget::class.java),
    Standard(R.layout.widget_standard, R.string.widget_standard, StandardMusicWidget::class.java),
    Large(R.layout.widget_large, R.string.widget_large, LargeMusicWidget::class.java),
}

internal fun widgetSize(width: Int, height: Int) = when {
    width < 250 -> WidgetSize.Compact
    height < 170 -> WidgetSize.Standard
    else -> WidgetSize.Large
}

internal data class WidgetPlayback(
    val track: Track?, val pauseButton: Boolean, val position: Long, val duration: Long,
    val buttons: MediaButtons, val output: String, val realtime: Boolean = true,
) {
    // Keep the original sample across slow artwork requests. Exclude it from snapshot equality.
    val sampledAt = SystemClock.elapsedRealtime()
    val elapsed get() = position.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    val ticking get() = track != null && pauseButton && realtime && (duration <= 0 || elapsed < duration)
    val progress get() = if (duration <= 0) 0 else (position.toDouble() / duration * 1000).toInt().coerceIn(0, 1000)

    /** Ignore routine realtime clock progression on the same track while catching seeks and state changes. */
    fun equivalentTo(previous: WidgetPlayback?): Boolean {
        if (previous == null) return false
        if (track != previous.track || pauseButton != previous.pauseButton || duration != previous.duration ||
            buttons != previous.buttons || output != previous.output || realtime != previous.realtime) return false
        if (!ticking || !previous.ticking) return position == previous.position
        val expected = previous.position + (sampledAt - previous.sampledAt).coerceAtLeast(0L)
        return abs(position - expected) < 1_500L
    }
}

internal suspend fun savedWidgetPlayback(context: Context, library: Library = Library(context)): WidgetPlayback = withContext(Dispatchers.IO) {
    val checkpoint = PlaybackQueueStore.obtain(context).load()
    val track = checkpoint.arrangement.slots.firstOrNull { it.id == checkpoint.currentId }?.track?.takeUnless { it.privateCloud }
    val favorite = track != null && library.tracks(Library.FAVORITES).any { it.id == track.id }
    WidgetPlayback(track, false, checkpoint.position, track?.duration ?: 0L,
        MediaButtons(favorite, checkpoint.arrangement.shuffled,
            checkpoint.repeat.playerMode()), "")
}

internal object MusicWidgets {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
            CodaLogger.event(LogModule.MEDIA, "widget.failed", LogLevel.ERROR, error = error)
        })
    private var hosts = emptyMap<Int, WidgetHost>()
    private var render: Job? = null
    private var last: WidgetPlayback? = null
    private var live: (() -> WidgetPlayback)? = null
    private var revision = 0L
    private var deferredChange = false
    private var deferredProgress = false
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_ON) return
            val app = context.applicationContext
            val hadChange = deferredChange
            val hadProgress = deferredProgress
            deferredChange = false
            deferredProgress = false
            if (hadChange) changed(app)
            if (hadProgress) progress(app)
        }
    }

    private fun isInteractive(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isInteractive != false

    private fun updateScreenObserver(context: Context) {
        val want = live != null && hosts.isNotEmpty()
        if (want && !screenReceiverRegistered) {
            val app = context.applicationContext
            runCatching {
                ContextCompat.registerReceiver(app, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                screenReceiverRegistered = true
            }
        } else if (!want && screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { context.applicationContext.unregisterReceiver(screenReceiver) }
        }
    }

    fun attach(context: Context, source: () -> WidgetPlayback) {
        live = source
        deferredChange = false
        deferredProgress = false
        scope.launch { discover(context.applicationContext) }
    }

    fun detach(context: Context) {
        val state = live?.invoke()
        live = null
        deferredChange = false
        deferredProgress = false
        updateScreenObserver(context)
        revision++
        render?.cancel()
        last = null
        if (state != null) schedule(context.applicationContext, state.copy(pauseButton = false, output = ""), force = true)
    }

    suspend fun discover(context: Context, configuring: Boolean = false) {
        val version = ++revision
        val options = withContext(Dispatchers.IO) {
            val manager = AppWidgetManager.getInstance(context)
            val preferences = WidgetPreferences(context)
            context.widgetIds().keys.associateWith { WidgetHost(manager.getAppWidgetOptions(it), preferences.read(it)) }
        }
        if (version != revision) return
        hosts = options
        updateScreenObserver(context)
        if (CodaLogger.enabled(LogLevel.DEBUG)) {
            CodaLogger.event(LogModule.MEDIA, "widget.discovery", LogLevel.DEBUG, value = options.size.toLong())
        }
        render?.cancel()
        last = null
        if (hosts.isEmpty()) return
        val state = snapshot(context)
        if (version != revision) return
        // The launcher expects the first update before RESULT_OK. Never wait on a
        // network cover in the editor. Broadcast receivers still join the complete job.
        val ready = if (configuring) CompletableDeferred<Unit>() else null
        val job = schedule(context, state, ready, force = true) ?: return
        if (ready == null) job.join() else {
            job.invokeOnCompletion { ready.complete(Unit) }
            ready.await()
        }
    }

    fun changed(context: Context) {
        if (hosts.isEmpty()) return
        val app = context.applicationContext
        if (!isInteractive(app)) {
            deferredChange = true
            if (render?.isActive == true) {
                render?.cancel()
                last = null
            }
            return
        }
        live?.invoke()?.let { schedule(app, it) }
    }

    private fun schedule(
        context: Context,
        state: WidgetPlayback,
        ready: CompletableDeferred<Unit>? = null,
        force: Boolean = false,
    ): Job? {
        if (hosts.isEmpty() || (!force && state.equivalentTo(last))) return null
        last = state
        render?.cancel()
        render = scope.launch {
            if (ready == null) delay(200) // Collapse timeline, metadata, rating and buffering events from the same transition.
            val options = hosts
            val art = state.track?.artwork
            val pixels = WidgetPixels(context.resources.displayMetrics).artwork
            val cached = context.systemCover(art, pixels)
            publish(context, state, options, cached)
            ready?.complete(Unit)
            if (art != null && cached == null && state.pauseButton) {
                context.systemCover(art, pixels, network = true)?.let { publish(context, state, options, it) }
            }
        }
        return render
    }

    suspend fun snapshot(context: Context) = live?.invoke() ?: savedWidgetPlayback(context)

    private suspend fun publish(context: Context, state: WidgetPlayback, options: Map<Int, WidgetHost>, cover: Bitmap?) =
        withContext(Dispatchers.IO) {
            val manager = AppWidgetManager.getInstance(context)
            // Share rendered assets between matching instances, not settings between different ones.
            for ((appearance, group) in options.entries.groupBy { it.value.appearance }) {
                val renderer = WidgetRenderer(context, state, cover, appearance)
                for ((id, host) in group) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    runCatching { manager.updateAppWidget(id, renderer.responsive(host.options)) }.onFailure {
                        CodaLogger.event(LogModule.MEDIA, "widget.update", LogLevel.ERROR, error = it)
                    }
                }
            }
        }

    /** Piggyback on the existing 15s playing-only checkpoint, without resending any bitmaps. */
    fun progress(context: Context) {
        if (hosts.isEmpty()) return
        val app = context.applicationContext
        if (!isInteractive(app)) {
            deferredProgress = true
            return
        }
        val current = live?.invoke() ?: return
        val targets = hosts.filterValues { host ->
            val size = widgetSize(host.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
                host.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT))
            val content = host.appearance.content
            (WidgetContent.Progress in content && size == WidgetSize.Large) ||
                (!current.ticking && WidgetContent.Time in content && size != WidgetSize.Compact)
        }
        if (targets.isEmpty()) return
        val update = RemoteViews(app.packageName, R.layout.widget_large)
        update.setProgressBar(R.id.widget_progress, 1000, current.progress, false)
        // Non-unit playback rates cannot be represented by the launcher's realtime clock.
        if (!current.ticking) update.widgetTime(current, running = false)
        val manager = AppWidgetManager.getInstance(app)
        scope.launch(Dispatchers.IO) {
            runCatching { manager.partiallyUpdateAppWidget(targets.keys.toIntArray(), update) }.onFailure {
                CodaLogger.event(LogModule.MEDIA, "widget.progress", LogLevel.WARN, error = it)
            }
        }
    }
}
