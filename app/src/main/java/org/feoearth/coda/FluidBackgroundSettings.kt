package org.feoearth.coda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.edit

internal enum class FluidBackgroundMode(val title: String) {
    Auto("自动"), High("高质量"), Low("低功耗"), Off("关闭动态效果")
}

@Stable
internal class FluidBackgroundSettings(context: Context) {
    private val preferences = context.getSharedPreferences("fluid_background", Context.MODE_PRIVATE)
    var mode by mutableStateOf(
        FluidBackgroundMode.entries.firstOrNull { it.name == preferences.getString("mode", null) } ?: FluidBackgroundMode.Auto,
    )
        private set

    var motionCover by mutableStateOf(preferences.getBoolean("motion-cover", false))
        private set

    fun selectMotionCover(enabled: Boolean) {
        motionCover = enabled
        preferences.edit { putBoolean("motion-cover", enabled) }
        if (!enabled && !RuntimeSafety.mode.simpleGraphics) MotionCovers.stop()
    }

    fun select(value: FluidBackgroundMode) {
        mode = value
        preferences.edit { putString("mode", value.name) }
    }
}

internal val LocalFluidBackgroundSettings = staticCompositionLocalOf<FluidBackgroundSettings?> { null }

@Composable
internal fun ProvideFluidBackgroundSettings(content: @Composable () -> Unit) {
    if (RuntimeSafety.mode.simpleGraphics) return content()
    val context = LocalContext.current.applicationContext
    val settings = remember(context) { FluidBackgroundSettings(context) }
    CompositionLocalProvider(LocalFluidBackgroundSettings provides settings, content = content)
}

internal enum class FluidQuality { Lite, Mesh, Shader }
internal data class FluidPower(val lowPower: Boolean = false, val overheated: Boolean = false, val critical: Boolean = false)

@Composable
internal fun rememberFluidPower(): FluidPower {
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var settings by remember(power) { mutableStateOf(power.fluidPower()) }
    DisposableEffect(context, power) {
        fun update() { settings = power.fluidPower() }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = update()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        val stopThermal = if (Build.VERSION.SDK_INT >= 29) watchThermal(context, power, ::update) else null
        update()
        onDispose {
            stopThermal?.invoke()
            context.unregisterReceiver(receiver)
        }
    }
    return settings
}

private fun PowerManager.fluidPower(): FluidPower {
    val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching { currentThermalStatus }.getOrDefault(0) else 0
    return FluidPower(isPowerSaveMode, thermal >= PowerManager.THERMAL_STATUS_SEVERE,
        thermal >= PowerManager.THERMAL_STATUS_CRITICAL)
}

@RequiresApi(29)
private fun watchThermal(context: Context, power: PowerManager, change: () -> Unit): (() -> Unit)? {
    val listener = PowerManager.OnThermalStatusChangedListener { change() }
    // A vendor power service can expose the status but reject listeners. Keep the
    // initial and power-save readings even when live registration is unavailable.
    try {
        power.addThermalStatusListener(ContextCompat.getMainExecutor(context), listener)
    } catch (_: RuntimeException) {
        return null
    }
    return { runCatching { power.removeThermalStatusListener(listener) } }
}

/** Measures VSync misses in steady playback, independently of animation interpolation. */
internal class FluidFrameQuality {
    var preferred = FluidQuality.Shader
        private set
    private var frames = 0
    private var late = 0
    private var bad = 0
    private var good = 0
    private var bucketStart = 0L
    private var warmUntil = 0L
    private var cooldownUntil = 0L

    fun resume(now: Long) {
        bucketStart = 0L
        warmUntil = now + 750_000_000L
        frames = 0
        late = 0
        bad = 0
        good = 0
    }

    fun frame(now: Long, interval: Long, budget: Long, ceiling: FluidQuality, preferQuality: Boolean = false) {
        if (now < warmUntil || budget <= 0) return
        if (bucketStart == 0L) bucketStart = now
        // Drop long suspensions and obvious UI-thread stalls from background assessment.
        if (interval in 1..(budget * 6)) {
            frames++
            if (interval > budget * 3 / 2) late++
        }
        if (now - bucketStart < 2_000_000_000L || frames < 48) return
        val effective = minOf(preferred, ceiling)
        val ratio = late.toFloat() / frames
        val lateLimit = if (preferQuality) .42f else .24f
        val requiredWindows = if (preferQuality) 3 else 2
        bad = if (ratio >= lateLimit) bad + 1 else 0
        good = if (ratio <= .06f) good + 1 else 0
        if (now >= cooldownUntil) {
            if (bad >= requiredWindows && effective > FluidQuality.Lite) {
                preferred = FluidQuality.entries[effective.ordinal - 1]
                cooldownUntil = now + 12_000_000_000L
                bad = 0
            } else if (good >= 5 && preferred < ceiling) {
                preferred = FluidQuality.entries[preferred.ordinal + 1]
                cooldownUntil = now + 24_000_000_000L
                good = 0
            }
        }
        frames = 0
        late = 0
        bucketStart = now
    }
}
