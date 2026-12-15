// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 1e8deb62, Features/Shared/ShakeToRotate.swift.
package org.feoearth.coda

import androidx.core.content.edit
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

private const val SHAKE = "settings.shakeToRotate"
private const val SYSTEM = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

/** Two distinct peaks in 600 ms. Estimate gravity using the same non-wakeup accelerometer. */
internal class ShakeDetector(private var lastSwitch: Long = -2000) {
    private var first = true
    private val gravity = FloatArray(3)
    private var lastPeak = -1000L
    private var high = false
    private var steadySince = 0L
    private var side = SYSTEM
    val tilt get() = gravity[0]
    val restingOrientation get() = side

    fun update(ms: Long, samples: FloatArray): Boolean {
        var magnitude = 0f
        for (i in gravity.indices) {
            val g = samples[i] / SensorManager.GRAVITY_EARTH
            gravity[i] = if (first) g else gravity[i] * .92f + g * .08f
            val acceleration = g - gravity[i]
            magnitude += acceleration * acceleration
        }
        first = false
        val direction = when {
            gravity[1] > .78f -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            gravity[0] > .78f -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            gravity[0] < -.78f -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> SYSTEM
        }
        if (side != direction || magnitude > .16f) steadySince = ms
        side = direction
        val rising = !high && magnitude > 1.1f * 1.1f
        high = magnitude > .60f
        if (!rising || ms - lastSwitch <= 1200 || ms - lastPeak < 80) return false
        if (ms - lastPeak > 600) {
            lastPeak = ms
            return false
        }
        lastPeak = -1000
        lastSwitch = ms
        return true
    }

    fun turned(ms: Long, atSwitch: Int) = ms - lastSwitch > 1200 && ms - steadySince > 400 &&
        side != SYSTEM && side != atSwitch
}

@Composable
internal fun ShakeToRotateOption() {
    val context = LocalContext.current
    val prefs = remember(context) { Library(context).preferences }
    val available = remember(context) {
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    }
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(SHAKE, false)) }
    SettingsToggle("摇一摇切换横竖屏", enabled, {
        enabled = it
        prefs.edit { putBoolean(SHAKE, it) }
    }, subtitle = if (available) "仅在前台生效。锁定系统方向时也可单独旋转 Coda。" else "此设备没有加速度传感器",
        enabled = available)
}

@Composable
internal fun ShakeToRotate(active: Boolean) {
    val activity = LocalActivity.current ?: return
    val prefs = remember(activity) { Library(activity).preferences }
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(SHAKE, false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == SHAKE || key == null) enabled = prefs.getBoolean(SHAKE, false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var pinned by rememberSaveable { mutableIntStateOf(SYSTEM) }
    var held by rememberSaveable { mutableIntStateOf(SYSTEM) }
    var last by rememberSaveable { mutableLongStateOf(-2000L) }
    val configuration = LocalConfiguration.current
    val supported = !activity.isInMultiWindowMode && configuration.smallestScreenWidthDp < 600
    fun orient(target: Int) {
        try {
            activity.requestedOrientation = target
            pinned = target
        } catch (_: IllegalStateException) {
            CodaLogger.event(LogModule.UI, "orientation.unavailable", LogLevel.WARN)
        }
    }
    if (!enabled || !supported) {
        if (pinned != SYSTEM) LaunchedEffect(Unit) { orient(SYSTEM) }
        return
    }
    if (!active) return
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    LifecycleResumeEffect(activity, landscape, pinned) {
        val manager = activity.getSystemService(SensorManager::class.java)
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val worker = sensor?.let { HandlerThread("CodaShake").apply { start() } }
        val detector = ShakeDetector(last)
        val turnFrom = held
        val forced = pinned != SYSTEM
        var observed = turnFrom
        var listening = true
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                val time = event.timestamp / 1_000_000L
                if (detector.update(time, event.values)) {
                    val posture = detector.restingOrientation
                    val reverse = detector.tilt < -.2f
                    activity.runOnUiThread {
                        if (listening && activity.hasWindowFocus() && !activity.isInMultiWindowMode) {
                            last = time
                            held = posture
                            activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            orient(when {
                                landscape -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                reverse -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                                else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            })
                        }
                    }
                } else if (forced && detector.turned(time, observed)) {
                    val previous = observed
                    observed = detector.restingOrientation
                    if (previous == SYSTEM) return
                    // Read rotation lock only on an actual stable turn, not on every sample.
                    if (Settings.System.getInt(activity.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1) {
                        activity.runOnUiThread { if (listening) orient(SYSTEM) }
                    }
                }
            }
        }
        if (worker != null) manager?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, Handler(worker.looper))
        onPauseOrDispose {
            listening = false
            manager?.unregisterListener(listener)
            worker?.quitSafely()
        }
    }
}
