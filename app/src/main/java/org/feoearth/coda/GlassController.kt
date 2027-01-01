// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import androidx.activity.compose.LocalActivity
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

internal data class GlassRuntime(
    val mode: GlassMode = GlassMode.Auto,
    val tier: GlassTier = GlassTier.Translucent,
    val reason: String? = null,
    val reduceTransparency: Boolean = false,
    val resumed: Boolean = false,
)

internal val LocalGlassController = staticCompositionLocalOf<GlassController?> { null }

@Composable
internal fun GlassDialogMetrics() {
    val controller = LocalGlassController.current ?: return
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    DisposableEffect(controller, window) {
        controller.dialogOpened(window)
        onDispose { controller.dialogClosed(window) }
    }
}

@Composable
internal fun ProvideGlassController(content: @Composable () -> Unit) {
    val activity = LocalActivity.current
    if (RuntimeSafety.mode.simpleGraphics || activity == null) {
        content()
        return
    }
    val view = LocalView.current
    val owner = LocalLifecycleOwner.current
    val controller = remember(activity) { GlassController(activity) }
    DisposableEffect(controller, owner, view) {
        val lifecycle = owner.lifecycle
        val observer = LifecycleEventObserver { _, _ ->
            controller.visibility(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), view.isHardwareAccelerated)
        }
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                controller.visibility(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), view.isHardwareAccelerated)
            }

            override fun onViewDetachedFromWindow(view: View) = controller.visibility(false, false)
        }
        controller.start()
        view.addOnAttachStateChangeListener(attachment)
        lifecycle.addObserver(observer)
        controller.visibility(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), view.isHardwareAccelerated)
        onDispose {
            lifecycle.removeObserver(observer)
            view.removeOnAttachStateChangeListener(attachment)
            controller.stop()
        }
    }
    CompositionLocalProvider(LocalGlassController provides controller, content = content)
}

@Stable
internal class GlassController(private val activity: Activity) {

    private val app = activity.applicationContext
    private val preferences = app.getSharedPreferences("liquid-glass", Context.MODE_PRIVATE)
    private val power = app.getSystemService(PowerManager::class.java)
    private val activityWindow = activity.window
    private val dialogs = linkedSetOf<Window>()
    private var sampledWindow: Window? = null
    private val main = Handler(Looper.getMainLooper())
    private val api = Build.VERSION.SDK_INT
    val configuration = GlassPreferences(app)
    private val mode get() = configuration.mode
    private val reducedTransparency get() = configuration.reduceTransparency
    private val wantsEffects get() = mode != GlassMode.Off && !reducedTransparency && !RuntimeSafety.mode.simpleGraphics
    private var probed = wantsEffects
    private var blurAvailable = probed && cachedBlurAvailable()
    private var shaderAvailable = probed && cachedShaderAvailable()
    private var hardware = false
    private var resumed = false
    private var heat = 0
    private var saver = false
    private var externalCap: GlassTier? = resolveCurrentTvGlassCap(app)
    private var renderFault = false
    private var faultPosted = false
    private var surfaces = 0
    private var overlays = 0
    private var collectingSignals = false
    private var signalGeneration = 0
    private var removeThermalListener: (() -> Unit)? = null
    private var ignoreThrough = 0L
    private var previousBudget = 0L
    private var refreshUntil = 0L
    private var displayBudget = 16_666_667L
    private val stableKey = "stable-backdrop-1-$api"
    private val performance = GlassPerformance(if (mode == GlassMode.Auto) restoredTier() else platformCeiling())
    private var lastStored = performance.stable

    var runtime by mutableStateOf(GlassRuntime())
        private set

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            saver = power?.isPowerSaveMode == true
            updateEnvironment()
        }
    }
    private val frames = if (Build.VERSION.SDK_INT >= 24) Window.OnFrameMetricsAvailableListener { window, metrics, _ ->
        if (sampledWindow === window) sampleFrame(metrics)
    } else null

    fun start() = publish()

    fun stop() {
        visibility(false, false)
        main.removeCallbacksAndMessages(null)
    }

    fun visibility(visible: Boolean, accelerated: Boolean) {
        if (visible == resumed && accelerated == hardware) return
        resumed = visible
        hardware = accelerated
        if (visible) beginSignals() else endSignals()
        updateEnvironment()
    }

    fun setExternalCap(cap: GlassTier?) {
        if (externalCap == cap) return
        externalCap = cap
        if (cap != null && performance.preferred > cap) {
            performance.restart(cap)
        }
        updateEnvironment()
    }

    fun setMode(value: GlassMode) {
        if (mode == value) return
        configuration.select(value)
        probeIfNeeded()
        performance.restart(if (value == GlassMode.Auto) restoredTier() else platformCeiling())
        lastStored = performance.stable
        updateEnvironment()
    }

    fun setReduceTransparency(value: Boolean) {
        if (reducedTransparency == value) return
        configuration.reduce(value)
        if (probeIfNeeded()) {
            performance.restart(if (mode == GlassMode.Auto) restoredTier() else platformCeiling())
            lastStored = performance.stable
        }
        updateEnvironment()
    }

    private fun probeIfNeeded(): Boolean {
        if (probed || !wantsEffects) return false
        probed = true
        blurAvailable = cachedBlurAvailable()
        shaderAvailable = cachedShaderAvailable()
        return true
    }

    fun pauseAssessment(duration: Long = 1_500L) {
        ignoreThrough = maxOf(ignoreThrough, SystemClock.uptimeMillis() + duration)
        performance.interrupt()
    }

    // Only a change of sampled Window starts a new assessment. An inline menu shares
    // the activity's frame history and must also respect any existing assessment pause.
    fun surfaceOpened() {
        surfaces++
        if (surfaces == 1) updateFrameListener()
    }

    fun surfaceClosed() {
        surfaces = (surfaces - 1).coerceAtLeast(0)
        if (surfaces == 0) updateFrameListener()
    }

    fun dialogOpened(window: Window) {
        if (dialogs.add(window)) updateFrameListener()
    }

    fun dialogClosed(window: Window) {
        if (dialogs.remove(window)) updateFrameListener()
    }

    fun overlayOpened() {
        overlays++
        if (overlays == 1) updateFrameListener()
    }

    fun overlayClosed() {
        overlays = (overlays - 1).coerceAtLeast(0)
        if (overlays == 0) updateFrameListener()
    }

    /** Effect lambdas run during draw. Apply compatibility changes between frames. */
    fun effectFailed(lens: Boolean) {
        if (faultPosted) return
        faultPosted = true
        main.post {
            faultPosted = false
            renderFault = true
            if (lens) shaderAvailable = false else blurAvailable = false
            performance.restart(performance.preferred.atMost(platformCeiling()))
            updateEnvironment()
        }
    }

    private fun updateEnvironment() {
        pauseAssessment(2_000L)
        publish()
    }

    private fun publish() {
        val ceiling = platformCeiling()
        val cap = environmentCap()
        val tier = if (mode == GlassMode.Off || reducedTransparency) GlassTier.Translucent else performance.preferred.atMost(cap)
        val reason = when {
            reducedTransparency -> "已减少透明度"
            mode == GlassMode.Off -> "已停止背景采样"
            !hardware -> "当前窗口未启用硬件加速"
            renderFault -> "设备渲染异常，已切换兼容材质"
            heat >= 3 && cap < ceiling -> "设备温度较高，已降低效果"
            saver && cap < ceiling -> "省电模式下已降低效果"
            externalCap != null && cap <= externalCap!! && cap < ceiling -> "已针对电视渲染性能降低效果"
            performance.preferred < ceiling && tier < ceiling -> if (mode == GlassMode.Auto) "根据当前帧耗时自动降低效果"
                else "持续渲染卡顿，已启用保护性回退"
            api < 31 -> "当前系统使用兼容玻璃"
            api < 33 -> "当前系统支持背景模糊和高光"
            !shaderAvailable || !blurAvailable -> "设备支持有限，已使用兼容材质"
            else -> null
        }
        if (resumed && (!runtime.resumed || tier != runtime.tier)) {
            CodaLogger.event(LogModule.GPU, "glass.active.${tier.name.lowercase()}")
        }
        runtime = GlassRuntime(mode, tier, reason, reducedTransparency, resumed)
        updateFrameListener()
    }

    private fun platformCeiling() = if (api >= 31 && !blurAvailable) GlassTier.Translucent
        else glassPlatformTier(api, true, blurAvailable, shaderAvailable)

    private fun restoredTier() = preferences.getString(stableKey, null).let { key -> GlassTier.entries.firstOrNull { it.name == key } }
        ?.atMost(platformCeiling()) ?: platformCeiling()

    private fun environmentCap(): GlassTier {
        if (!hardware || heat >= 4) return GlassTier.Translucent
        val cap = when {
            heat >= 3 -> GlassTier.Haze
            saver -> GlassTier.Blur
            else -> GlassTier.Full
        }
        val base = platformCeiling().atMost(cap)
        return externalCap?.let { base.atMost(it) } ?: base
    }

    private fun updateFrameListener() {
        if (Build.VERSION.SDK_INT < 24 || frames == null) return
        val glassContentActive = surfaces > 0 || dialogs.isNotEmpty() || overlays > 0
        val needed = resumed && hardware && glassContentActive && mode != GlassMode.Off &&
            !reducedTransparency && environmentCap() > GlassTier.Translucent
        // A Dialog has its own Window; measure it even before its first glass Surface is composed.
        val target = if (needed) dialogs.lastOrNull() ?: activityWindow else null
        if (sampledWindow === target) return
        val previous = sampledWindow
        // Clear ownership before touching Window APIs so a detached window's late
        // callbacks are ignored even if Android rejects listener removal.
        sampledWindow = null
        if (previous != null) {
            try {
                previous.removeOnFrameMetricsAvailableListener(frames)
            } catch (error: RuntimeException) {
                CodaLogger.event(LogModule.UI, "frames.remove", LogLevel.ERROR, error = error)
            }
        }
        if (target != null) {
            try {
                target.addOnFrameMetricsAvailableListener(frames, main)
                sampledWindow = target
            } catch (error: RuntimeException) {
                CodaLogger.event(LogModule.UI, "frames.add", LogLevel.ERROR, error = error)
            }
        }
        previousBudget = 0L
        refreshUntil = 0L
        performance.interrupt()
    }

    @androidx.annotation.RequiresApi(24)
    private fun sampleFrame(metrics: FrameMetrics) {
        val now = SystemClock.uptimeMillis()
        if (now < ignoreThrough) return
        val firstDraw = metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 0L
        val deadline = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
        val budget = if (deadline in 4_000_000L..50_000_000L) deadline else refreshBudget(now)
        if (previousBudget != 0L && (budget > previousBudget * 1.45 || budget < previousBudget * .69)) {
            performance.interrupt()
        }
        previousBudget = budget
        val gpu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1L
        // On older releases use render-pipeline timing as a conservative GPU-work proxy.
        val renderWork = if (gpu > 0) gpu else metrics.getMetric(FrameMetrics.SYNC_DURATION).coerceAtLeast(0) +
            metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION).coerceAtLeast(0) +
            metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION).coerceAtLeast(0)
        val cpuBlocking = metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION).coerceAtLeast(0)
        val preferred = performance.preferred
        performance.frame(now, metrics.getMetric(FrameMetrics.TOTAL_DURATION), budget, renderWork, cpuBlocking,
            environmentCap(), mode, firstDraw)
        if (mode == GlassMode.Auto && lastStored != performance.stable) {
            lastStored = performance.stable
            preferences.edit { putString(stableKey, lastStored.name) }
        }
        if (preferred != performance.preferred) {
            if (CodaLogger.enabled()) {
                CodaLogger.event(LogModule.GPU, if (gpu > 0) "glass.tier.gpu" else "glass.tier.render",
                    value = performance.preferred.ordinal.toLong(), elapsedMs = renderWork / 1_000_000)
            }
            pauseAssessment(1_000L)
            publish()
        }
    }

    @Suppress("DEPRECATION")
    private fun refreshBudget(now: Long): Long {
        if (now >= refreshUntil) {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display else activity.windowManager.defaultDisplay
            val rate = display?.refreshRate?.takeIf { it.isFinite() } ?: 60f
            displayBudget = (1_000_000_000.0 / rate.coerceIn(24f, 240f)).toLong()
            refreshUntil = now + 750L
        }
        return displayBudget
    }

    private fun beginSignals() {
        if (collectingSignals) return
        collectingSignals = true
        saver = power?.isPowerSaveMode == true
        ContextCompat.registerReceiver(app, powerReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && power != null) beginThermalSignals(power)
    }

    @RequiresApi(29)
    private fun beginThermalSignals(manager: PowerManager) {
        val generation = ++signalGeneration
        heat = runCatching { manager.currentThermalStatus }.getOrDefault(0)
        val watcher = PowerManager.OnThermalStatusChangedListener { status ->
            if (generation == signalGeneration && heat != status) {
                heat = status
                updateEnvironment()
            }
        }
        if (runCatching { manager.addThermalStatusListener(ContextCompat.getMainExecutor(app), watcher) }.isSuccess) {
            removeThermalListener = { manager.removeThermalStatusListener(watcher) }
        }
    }

    private fun endSignals() {
        if (!collectingSignals) return
        collectingSignals = false
        signalGeneration++
        app.unregisterReceiver(powerReceiver)
        removeThermalListener?.invoke()
        removeThermalListener = null
    }
}

@Volatile private var cachedBlurProbe: Boolean? = null
@Volatile private var cachedShaderProbe: Boolean? = null

@Synchronized private fun cachedBlurAvailable(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
    return cachedBlurProbe ?: canBuildBlur().also { cachedBlurProbe = it }
}

internal fun prewarmGlassCapabilities(context: Context) {
    if (RuntimeSafety.mode.simpleGraphics) return
    val saved = GlassPreferences(context)
    if (saved.mode == GlassMode.Off || saved.reduceTransparency) return
    cachedBlurAvailable()
    cachedShaderAvailable()
}

@Synchronized private fun cachedShaderAvailable(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    return cachedShaderProbe ?: canBuildShader().also { cachedShaderProbe = it }
}

@RequiresApi(31)
private fun canBuildBlur() = runCatching { RenderEffect.createBlurEffect(1f, 1f, Shader.TileMode.CLAMP) }.isSuccess

@RequiresApi(33)
private fun canBuildShader() = runCatching {
    val shader = RuntimeShader("uniform shader content; half4 main(float2 p) { return content.eval(p); }")
    RenderEffect.createRuntimeShaderEffect(shader, "content")
}.isSuccess
