// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot

/** Same units, stationary calibration and gravity projection as tv-companion/pointer.js.
 * Android rotation rates are radians/s, DeviceMotion uses degrees/s. */
internal class TvPhoneMotion {
    private var start = 0L
    private var previous = 0L
    private var count = 0
    private var bias = Offset.Zero
    var calibrated by mutableStateOf(false)
        private set

    fun sample(timeNs: Long, x: Float, y: Float, z: Float, gravity: FloatArray, rotation: Int, dead: Float): Offset {
        val pitch = when (rotation) {
            Surface.ROTATION_90 -> -y
            Surface.ROTATION_180 -> -x
            Surface.ROTATION_270 -> y
            else -> x
        }
        val side = when (rotation) {
            Surface.ROTATION_90 -> x
            Surface.ROTATION_180 -> -y
            Surface.ROTATION_270 -> -x
            else -> y
        }
        val rise = abs(gravity[if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) 0 else 1])
        val normal = abs(gravity[2])
        val length = hypot(rise, normal)
        val yaw = if (length > 3f) (z * normal + side * rise) / length else z
        val rate = Offset(yaw, pitch) * (180f / Math.PI.toFloat())
        if (!rate.x.isFinite() || !rate.y.isFinite()) return Offset.Zero
        val dt = ((timeNs - previous) / 1e9f).coerceIn(0f, .05f)
        previous = timeNs
        if (!calibrated) {
            if (rate.getDistance() > 4f) {
                count = 0
                bias = Offset.Zero
            } else {
                if (count == 0) start = timeNs
                count++
                bias += rate
                if (timeNs - start >= 520_000_000L && count >= 5) {
                    bias /= count.toFloat()
                    calibrated = true
                }
            }
            return Offset.Zero
        }
        val delta = bias - rate
        val speed = delta.getDistance()
        if (speed <= dead) return Offset.Zero
        return Offset(delta.x, delta.y * 1.65f) * ((1f - dead / speed) * dt * 210f)
    }
}

@Composable
internal fun TvPhoneGyro(
    motion: TvPhoneMotion, dead: Float, touching: () -> Boolean, send: (Offset) -> Unit, unavailable: () -> Unit,
) {
    val sensors = LocalContext.current.getSystemService(SensorManager::class.java)
    val view = LocalView.current
    val received = remember(motion) { longArrayOf(0) }
    val onMove by rememberUpdatedState(send)
    val deadZone by rememberUpdatedState(dead)
    val paused by rememberUpdatedState(touching)
    DisposableEffect(motion, sensors) {
        val gravity = FloatArray(3)
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type != Sensor.TYPE_GYROSCOPE) {
                    event.values.copyInto(gravity, endIndex = 3)
                    return
                }
                received[0]++
                if (paused()) return
                val v = event.values
                val delta = motion.sample(event.timestamp, v[0], v[1], v[2], gravity, view.display?.rotation ?: 0, deadZone)
                if (delta != Offset.Zero) onMove(delta)
            }
        }
        val gyro = sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (gyro == null || !sensors.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)) {
            unavailable()
        } else {
            val gravitySensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (gravitySensor != null) sensors.registerListener(listener, gravitySensor, SensorManager.SENSOR_DELAY_GAME)
        }
        onDispose { sensors?.unregisterListener(listener) }
    }
    LaunchedEffect(motion) {
        while (true) {
            val last = received[0]
            delay(3000)
            if (received[0] == last || !motion.calibrated) {
                unavailable()
                break
            }
        }
    }
}
