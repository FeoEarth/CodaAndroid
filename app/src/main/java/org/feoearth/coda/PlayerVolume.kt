// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt

internal data class MediaVolume(val level: Int, val minimum: Int, val maximum: Int, val fixed: Boolean) {
    val adjustable get() = !fixed && maximum > minimum
    val fraction get() = ((level - minimum).toFloat() / (maximum - minimum).coerceAtLeast(1)).coerceIn(0f, 1f)
    fun at(fraction: Float) = minimum + ((maximum - minimum) * fraction.coerceIn(0f, 1f)).roundToInt()
}

private fun AudioManager.mediaVolume(): MediaVolume {
    val stream = AudioManager.STREAM_MUSIC
    val min = if (Build.VERSION.SDK_INT >= 28) getStreamMinVolume(stream) else 0
    return MediaVolume(getStreamVolume(stream), min, getStreamMaxVolume(stream), isVolumeFixed)
}

@Composable
internal fun PlayerVolume(
    thickness: Dp = 6.dp,
    sliderHeight: Dp = 30.dp,
    enabled: Boolean = true,
    model: CodaModel? = null,
) {
    val context = LocalContext.current
    val route by CodaConnectRouter.state.collectAsState()
    val remote = route.isRemote && model != null
    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val stream = AudioManager.STREAM_MUSIC
    val state = remember(audio, remote) { PlayerSliderState() }
    var volume by remember(audio) { mutableStateOf(audio.mediaVolume()) }
    fun refresh() { volume = audio.mediaVolume() }
    fun writeLocal(fraction: Float) {
        val requested = volume.at(fraction)
        if (requested == volume.level) return
        try {
            audio.setStreamVolume(stream, requested, 0)
            volume = volume.copy(level = requested)
        } catch (_: SecurityException) {
            // Some routes are locked by the system. Keep the hardware's actual level.
            refresh()
        }
    }
    LifecycleResumeEffect(context, audio) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh()
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        refresh()
        onPauseOrDispose {
            context.contentResolver.unregisterContentObserver(observer)
            state.clear()
        }
    }
    val sliderFraction = if (remote) route.volume.coerceIn(0f, 1f) else volume.fraction
    val sliderEnabled = if (remote) enabled && !route.volumeFixed && !route.isReconnecting else enabled && volume.adjustable
    val sliderSteps = if (remote) 0 else (volume.maximum - volume.minimum - 1).coerceAtLeast(0)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(PlayerIcons.Volume, null, Modifier.size(13.dp), tint = Color.White.copy(alpha = .60f))
        Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            PlayerSlider(
                state,
                sliderFraction,
                if (remote) "电视音量" else "媒体音量",
                thickness,
                enabled = sliderEnabled,
                steps = sliderSteps,
                height = sliderHeight,
                preview = { fraction -> if (remote) model?.setConnectVolume(fraction) else writeLocal(fraction) },
                cancel = { if (!remote) refresh() },
            ) { fraction ->
                if (remote) {
                    model?.setConnectVolume(fraction)
                } else {
                    writeLocal(fraction)
                    refresh()
                }
            }
        }
        Icon(PlayerIcons.Volume, null, Modifier.size(19.dp), tint = Color.White.copy(alpha = .65f))
    }
}
