// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.RemoteViews
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val buttons: MediaButtons, val output: String,
) {
    val progress get() = if (duration <= 0) 0 else (position.toDouble() / duration * 1000).toInt().coerceIn(0, 1000)
}

internal suspend fun savedWidgetPlayback(library: Library): WidgetPlayback = withContext(Dispatchers.IO) {
    val checkpoint = PlaybackQueueStore(library.preferences).load()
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

    fun attach(context: Context, source: () -> WidgetPlayback) {
        live = source
        scope.launch { discover(context.applicationContext) }
    }

    fun detach(context: Context) {
        val state = live?.invoke()
        live = null
        revision++
        render?.cancel()
        last = null
        if (state != null) schedule(context.applicationContext, state.copy(pauseButton = false, output = ""))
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
        val job = schedule(context, state, ready) ?: return
        if (ready == null) job.join() else {
            job.invokeOnCompletion { ready.complete(Unit) }
            ready.await()
        }
    }

    fun changed(context: Context) {
        if (hosts.isNotEmpty()) live?.invoke()?.let { schedule(context.applicationContext, it) }
    }

    private fun schedule(context: Context, state: WidgetPlayback, ready: CompletableDeferred<Unit>? = null): Job? {
        if (hosts.isEmpty() || state == last) return null
        last = state
        render?.cancel()
        render = scope.launch {
            if (ready == null) delay(200) // Collapse timeline, metadata, rating and buffering events from the same transition.
            val options = hosts
            val art = state.track?.artwork
            val cached = context.systemCover(art, 192)
            publish(context, state, options, cached)
            ready?.complete(Unit)
            if (art != null && cached == null && state.pauseButton) {
                context.systemCover(art, 192, network = true)?.let { publish(context, state, options, it) }
            }
        }
        return render
    }

    suspend fun snapshot(context: Context) = live?.invoke() ?: savedWidgetPlayback(Library(context))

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
        val large = hosts.filterValues { host ->
            WidgetContent.Progress in host.appearance.content && widgetSize(host.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
                host.options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)) == WidgetSize.Large
        }
        if (large.isEmpty()) return
        val progress = live?.invoke()?.progress ?: return
        val update = RemoteViews(context.packageName, R.layout.widget_large)
        update.setProgressBar(R.id.widget_progress, 1000, progress, false)
        val manager = AppWidgetManager.getInstance(context)
        scope.launch(Dispatchers.IO) {
            runCatching { manager.partiallyUpdateAppWidget(large.keys.toIntArray(), update) }.onFailure {
                CodaLogger.event(LogModule.MEDIA, "widget.progress", LogLevel.WARN, error = it)
            }
        }
    }
}
