// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class VehicleRefusal {
    User, Busy, Focus, Call, OtherAudio, SharedAudio, Background, Route, Empty, Unavailable,
}

internal fun vehicleRefusal(
    paused: Boolean, requested: Boolean, suppressed: Boolean, call: Boolean, music: Boolean,
    mixed: Boolean, foreground: Boolean, bluetoothWake: Boolean, sdk: Int,
): VehicleRefusal? = when {
    paused -> VehicleRefusal.User
    requested -> VehicleRefusal.Busy
    suppressed -> VehicleRefusal.Focus
    call -> VehicleRefusal.Call
    music -> VehicleRefusal.OtherAudio
    mixed -> VehicleRefusal.SharedAudio
    // Android 15 target 35 needs an existing foreground service or top app for audio focus.
    // On 12–14 the protected BLUETOOTH_CONNECT broadcast has a short FGS exemption.
    !foreground && (sdk >= 35 || sdk >= 31 && !bluetoothWake) -> VehicleRefusal.Background
    else -> null
}

/** A short-lived controller bind only keeps the existing session alive while restoring.
 * Approval and play run together on its application looper, after the queue read. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VehiclePlayback(private val app: Context, private val scope: CoroutineScope) {
    private val audio by lazy { app.getSystemService(AudioManager::class.java) }
    private var queue: PlaybackQueueController? = null
    private var resume: (suspend (() -> Boolean) -> Boolean)? = null
    private var ongoing: () -> Boolean = { false }
    private var internalAction = false
    private var ownsPlayback = false
    private var pending: Job? = null
    var revision = 0L
        private set
    private var interruption = false
    private var manualPause: Boolean? = null
    var store: VehiclePreferences? = null
    var enabled = false
    var visible = false
    var bluetoothWakeUntil = 0L

    fun attach(
        target: PlaybackQueueController, foreground: () -> Boolean,
        restore: suspend (() -> Boolean) -> Boolean,
    ) {
        queue = target
        ongoing = foreground
        resume = restore
        target.transportAction = { playing ->
            if (!internalAction) {
                revision++
                ownsPlayback = false
                interruption = false
                manualPause = !playing
                if (enabled) store?.paused = !playing
            }
        }
    }

    fun detach(target: PlaybackQueueController) {
        if (target !== queue) return
        target.transportAction = null
        queue = null
        ongoing = { false }
        resume = null
    }

    fun focusLost() {
        revision++
        interruption = true
    }

    private fun refusal(): VehicleRefusal? {
        val player = queue?.sessionPlayer
        val audio = audio ?: return VehicleRefusal.Unavailable
        return vehicleRefusal(manualPause ?: (store?.paused == true), player?.playWhenReady == true,
            interruption || player != null && player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            audio.mode != AudioManager.MODE_NORMAL, audio.isMusicActive,
            Library(app).preferences.getBoolean(MIX_AUDIO, false), visible || ongoing(),
            SystemClock.elapsedRealtime() < bluetoothWakeUntil, Build.VERSION.SDK_INT)
    }

    fun request(routeValid: () -> Boolean, deferred: () -> Unit) {
        val expected = revision
        pending?.cancel()
        pending = scope.launch {
            try {
                val reason = refusal()
                if (reason != null) {
                    reject(reason)
                    if (reason == VehicleRefusal.Background) deferred()
                    return@launch
                }
                val future = app.playbackController()
                var rejected: VehicleRefusal? = null
                try {
                    val played = withTimeoutOrNull(6_000) {
                        future.awaitResult() ?: return@withTimeoutOrNull false
                        resume?.invoke {
                            val refused = when {
                                expected != revision -> VehicleRefusal.User
                                !routeValid() -> VehicleRefusal.Route
                                else -> refusal()
                            }
                            rejected = refused
                            // No suspension between this callback and the session player command.
                            internalAction = refused == null
                            internalAction
                        } == true
                    }
                    if (played == true) {
                        ownsPlayback = true
                        CodaLogger.event(LogModule.DEVICE, "drive.resume.requested")
                    } else {
                        reject(rejected ?: if (played == null) VehicleRefusal.Unavailable else VehicleRefusal.Empty)
                        if (rejected == VehicleRefusal.Background) deferred()
                    }
                } finally {
                    internalAction = false
                    MediaController.releaseFuture(future)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CodaLogger.event(LogModule.DEVICE, "drive.resume.failed", LogLevel.WARN)
            }
        }
    }

    private fun reject(reason: VehicleRefusal) {
        CodaLogger.event(LogModule.DEVICE, "drive.reject.${reason.name}")
    }

    fun cancelPending() {
        revision++
        pending?.cancel()
        pending = null
    }

    fun invalidate(pause: Boolean, native: Boolean) {
        cancelPending()
        val stop = pause || ownsPlayback
        ownsPlayback = false
        if (!stop || native) return
        val target = queue ?: return
        internalAction = true
        try {
            target.selection.cancel()
            target.refreshTransport()
            target.sessionPlayer.pause()
            target.refreshTransport()
            CodaLogger.event(LogModule.DEVICE, "drive.pause")
        } finally {
            internalAction = false
        }
    }
}
