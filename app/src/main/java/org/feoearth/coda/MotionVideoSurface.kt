// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer

/** Keep the texture inside the same clipped, transformed glass source as the static cover. */
@Composable
internal fun MotionVideoSurface(state: MotionVideoState, playing: Boolean) {
    if (RuntimeSafety.mode.simpleGraphics) return
    key(state) {
        var aspect by remember { mutableFloatStateOf(1f) }
        AndroidView(
            modifier = Modifier.fillMaxSize().clipToBounds().graphicsLayer {
                val target = size.width / size.height.coerceAtLeast(1f)
                scaleX = maxOf(1f, aspect / target.coerceAtLeast(.01f))
                scaleY = maxOf(1f, target / aspect)
            },
            factory = { context -> MotionTexture(context, state) { aspect = it } },
            update = { it.setPlaying(playing) },
            onRelease = { it.retire() },
        )
    }
}

/** Detachment can precede Compose disposal. Media3 owns the SurfaceTexture listener.
 * Unlink its output before releasing the decoder, including temporary detach / reattach. */
@OptIn(UnstableApi::class)
private class MotionTexture(
    context: Context, private val state: MotionVideoState, private val resize: (Float) -> Unit,
) : TextureView(context) {
    private var player: ExoPlayer? = null
    private var listener: Player.Listener? = null
    private var playing = false
    private var retired = false
    private val start = Runnable { if (isAttachedToWindow && !retired && player == null && !state.failed) prepare() }
    private val timeout = Runnable {
        if (player != null && !state.ready) {
            CodaLogger.event(LogModule.GPU, "motion.first_frame.timeout", LogLevel.WARN)
            state.failed = true
            stop()
        }
    }

    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Finish disposing the previous AndroidView in this apply pass first.
        post(start)
    }

    override fun onDetachedFromWindow() {
        try { stop() } finally { super.onDetachedFromWindow() }
    }

    fun setPlaying(value: Boolean) {
        playing = value
        player?.playWhenReady = value
    }

    fun retire() {
        retired = true
        stop()
    }

    private fun prepare() {
        try {
            val current = ExoPlayer.Builder(context.applicationContext)
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .setHandleAudioBecomingNoisy(false)
                .setWakeMode(C.WAKE_MODE_NONE)
                .setLoadControl(DefaultLoadControl.Builder()
                    .setBufferDurationsMsForLocalPlayback(500, 2000, 100, 250)
                    .setTargetBufferBytes(4 * 1024 * 1024).build())
                .build()
            player = current
            CodaLogger.event(LogModule.GPU, "motion.decoder.attached")
            current.volume = 0f
            current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true).build()
            current.repeatMode = Player.REPEAT_MODE_ONE
            val observer = object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (player !== current || videoSize.width <= 0 || videoSize.height <= 0) return
                    val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    if (ratio.isFinite() && ratio > 0f) resize(ratio)
                }

                override fun onRenderedFirstFrame() {
                    if (player !== current || !isAttachedToWindow || !isAvailable) return
                    removeCallbacks(timeout)
                    state.ready = true
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player !== current) return
                    removeCallbacks(timeout)
                    CodaLogger.event(LogModule.GPU, "motion.decoder.error", LogLevel.WARN, value = error.errorCode.toLong())
                    state.invalidFile = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                    state.failed = true
                }
            }
            listener = observer
            current.addListener(observer)
            current.setVideoTextureView(this)
            current.setMediaItem(MediaItem.fromUri(Uri.fromFile(state.file)))
            current.playWhenReady = playing
            postDelayed(timeout, 10_000L)
            current.prepare()
        } catch (error: RuntimeException) {
            CodaLogger.event(LogModule.GPU, "motion.decoder.start", LogLevel.WARN, error = error)
            state.failed = true
            stop()
        }
    }

    private fun stop() {
        removeCallbacks(start)
        removeCallbacks(timeout)
        val current = player ?: return
        player = null
        state.ready = false
        try {
            listener?.let(current::removeListener)
            current.clearVideoTextureView(this)
        } catch (error: RuntimeException) {
            CodaLogger.event(LogModule.GPU, "motion.decoder.detach", LogLevel.WARN, error = error)
        } finally {
            listener = null
            try {
                current.release()
                CodaLogger.event(LogModule.GPU, "motion.decoder.detached")
            } catch (error: RuntimeException) {
                CodaLogger.event(LogModule.GPU, "motion.decoder.release", LogLevel.WARN, error = error)
            }
        }
    }
}
