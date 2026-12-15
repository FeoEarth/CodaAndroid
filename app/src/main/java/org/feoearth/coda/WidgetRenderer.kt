// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils

/** Single-size entry point shared by configuration previews and launcher rendering. */
internal fun widgetViews(
    context: Context, size: WidgetSize, state: WidgetPlayback, cover: Bitmap?,
    appearance: WidgetAppearance = WidgetAppearance(), preview: Boolean = false,
): RemoteViews = WidgetRenderer(context, state, cover, appearance, preview).views(size)

internal class WidgetRenderer(
    private val context: Context, private val state: WidgetPlayback, cover: Bitmap?,
    private val appearance: WidgetAppearance, private val preview: Boolean = false,
) {
    private val material = WidgetMaterial(context, appearance, cover)
    private val play = material.playButton(context, state.pauseButton)
    private val layouts = mutableMapOf<WidgetSize, RemoteViews>()

    // A multi-layout RemoteViews owns its children. Build one per size combination and reuse the root.
    private val combinations = mutableMapOf<Pair<WidgetSize, WidgetSize>, RemoteViews>()
    private var adaptive: RemoteViews? = null

    @Suppress("DEPRECATION")
    fun responsive(options: Bundle): RemoteViews {
        if (Build.VERSION.SDK_INT >= 31) return adaptive ?: RemoteViews(mapOf(
            SizeF(110f, 50f) to views(WidgetSize.Compact),
            SizeF(250f, 52f) to views(WidgetSize.Standard),
            SizeF(250f, 170f) to views(WidgetSize.Large),
        )).also { adaptive = it }
        val portrait = widgetSize(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH),
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT))
        val landscape = widgetSize(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT))
        if (portrait == landscape) return views(portrait)
        return combinations.getOrPut(landscape to portrait) {
            // The copy constructor is absent on API 26/27.
            RemoteViews(views(landscape).clone(), views(portrait).clone())
        }
    }

    fun views(size: WidgetSize): RemoteViews = layouts.getOrPut(size) { create(size) }

    private fun create(size: WidgetSize) = RemoteViews(context.packageName, size.layout).apply {
        val colors = material.colors
        val inkAlpha = if (appearance.style == WidgetStyle.Minimal) 100 + appearance.opacity * 155 / 100 else 255
        fun show(id: Int, visible: Boolean) = setViewVisibility(id, if (visible) View.VISIBLE else View.GONE)
        fun image(id: Int, visible: Boolean, color: Int? = null) {
            show(id, visible)
            setInt(id, "setImageAlpha", inkAlpha)
            if (color != null) setInt(id, "setColorFilter", color)
        }
        fun label(id: Int, feature: WidgetContent, secondary: Boolean = false) {
            show(id, feature in appearance.content)
            setTextColor(id, ColorUtils.setAlphaComponent(colors.ink, if (secondary) inkAlpha * 87 / 100 else inkAlpha))
        }
        val background = material.background(size)
        show(R.id.widget_material, background != null)
        if (background != null) setImageViewBitmap(R.id.widget_material, background)
        else setImageViewResource(R.id.widget_material, 0)
        image(R.id.widget_cover, WidgetContent.Cover in appearance.content)
        image(R.id.widget_play, true)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = if (preview) null else PendingIntent.getActivity(context, 1, context.playerIntent(), flags)
        if (!preview) setOnClickPendingIntent(R.id.widget_root, open)
        fun action(id: Int, name: String) {
            if (preview) return
            val intent = Intent(context, WidgetControlReceiver::class.java).setAction(name)
            setOnClickPendingIntent(id, if (state.track == null) open else PendingIntent.getBroadcast(context, id, intent, flags))
        }
        val track = state.track
        when {
            material.artwork != null -> setImageViewBitmap(R.id.widget_cover, material.artwork)
            track == null -> setImageViewResource(R.id.widget_cover, R.drawable.coda_icon)
            else -> setImageViewIcon(R.id.widget_cover, android.graphics.drawable.Icon
                .createWithResource(context, R.drawable.widget_music).setTint(colors.ink))
        }
        setContentDescription(R.id.widget_cover, track?.let { "${it.title} · ${it.artist}" } ?: "打开 Coda")
        action(R.id.widget_play, if (state.pauseButton) "pause" else "play")
        setImageViewBitmap(R.id.widget_play, play)
        setContentDescription(R.id.widget_play, context.getString(if (state.pauseButton) R.string.media_pause else R.string.media_play))
        if (size != WidgetSize.Compact) {
            val content = appearance.content
            label(R.id.widget_title, WidgetContent.Title)
            label(R.id.widget_artist, WidgetContent.Artist, secondary = true)
            show(R.id.widget_metadata, WidgetContent.Title in content || WidgetContent.Artist in content)
            image(R.id.widget_previous, WidgetContent.Skip in content, colors.ink)
            image(R.id.widget_next, WidgetContent.Skip in content, colors.ink)
            setTextViewText(R.id.widget_title, track?.title?.take(256) ?: "Coda")
            setTextViewText(R.id.widget_artist, track?.artist?.take(256) ?: "打开 Coda")
            action(R.id.widget_previous, "previous")
            action(R.id.widget_next, "next")
        }
        if (size == WidgetSize.Large) {
            val buttons = state.buttons
            action(R.id.widget_heart, FAVORITE_ACTION)
            action(R.id.widget_shuffle, SHUFFLE_ACTION)
            action(R.id.widget_repeat, REPEAT_ACTION)
            label(R.id.widget_route, WidgetContent.Output, secondary = true)
            show(R.id.widget_progress, WidgetContent.Progress in appearance.content)
            fun tint(id: Int, on: Boolean) = image(id, WidgetContent.Controls in appearance.content,
                if (on) colors.accent else ColorUtils.setAlphaComponent(colors.ink, 170))
            tint(R.id.widget_heart, buttons.favorite)
            tint(R.id.widget_shuffle, buttons.shuffled)
            tint(R.id.widget_repeat, buttons.repeat != androidx.media3.common.Player.REPEAT_MODE_OFF)
            setContentDescription(R.id.widget_heart, if (buttons.favorite) "取消本地收藏" else "本地收藏")
            setContentDescription(R.id.widget_shuffle, when {
                buttons.shuffled -> "随机播放"
                else -> "顺序播放"
            })
            setContentDescription(R.id.widget_repeat, when (buttons.repeat) {
                androidx.media3.common.Player.REPEAT_MODE_ONE -> "单曲循环"
                androidx.media3.common.Player.REPEAT_MODE_ALL -> "列表循环"
                else -> "关闭循环"
            })
            setImageViewResource(R.id.widget_repeat, if (buttons.repeat == androidx.media3.common.Player.REPEAT_MODE_ONE)
                R.drawable.ic_widget_one else R.drawable.ic_widget_repeat)
            setProgressBar(R.id.widget_progress, 1000, state.progress, false)
            setTextViewText(R.id.widget_route, listOf("Coda",
                state.output.takeIf(String::isNotBlank)).filterNotNull().joinToString("  ·  "))
        }
    }
}
