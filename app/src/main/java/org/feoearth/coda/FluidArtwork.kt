// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keep the compiled program in the player host, never in a process singleton.
 * A reversal or second opening reuses it. Backgrounding releases its bitmap inputs. */
@Composable
internal fun rememberPlayerRenderer(hasArtwork: Boolean, visible: () -> Boolean): FluidRenderer? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current.applicationContext
    val tv = LocalTvEnvironment.current
    if (RuntimeSafety.mode.simpleGraphics || !hasArtwork || Build.VERSION.SDK_INT < 33) return null
    val mode = LocalFluidBackgroundSettings.current?.mode
    if (mode == FluidBackgroundMode.Off || mode == FluidBackgroundMode.Low) return null
    if (tv.lowEndTv && mode != FluidBackgroundMode.High) return null
    val isVisible by rememberUpdatedState(visible)
    val renderer by produceState<FluidRenderer?>(null, context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                // Restoring a queue must not create native shader state for a hidden player.
                // Keep the compiled instance across reversals until this window stops.
                snapshotFlow { isVisible() }.first { it }
                value = withContext(Dispatchers.Default) { AgslFluidRenderer(context) }
                CodaLogger.event(LogModule.GPU, "shader.ready")
                kotlinx.coroutines.awaitCancellation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                CodaLogger.event(LogModule.GPU, "shader.initialize", LogLevel.ERROR, error = error)
            } finally {
                value = null
            }
        }
    }
    return renderer
}

@Composable
internal fun FluidArtwork(trackId: String?, url: String?, animate: Boolean, playing: Boolean, shader: FluidRenderer?) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mode = LocalFluidBackgroundSettings.current?.mode ?: FluidBackgroundMode.Auto
    val tv = LocalTvEnvironment.current
    val power = rememberFluidPower()
    val reduced = LocalReducedMotion.current || mode == FluidBackgroundMode.Off
    val targetDark = if (MaterialTheme.colorScheme.isDarkAppearance()) 1f else 0f
    val contrast = rememberFluidContrast(context)
    val refresh = rememberFluidRefreshRate()
    val scene = remember { FluidScene(targetDark) }

    val ceiling = when {
        power.lowPower || power.overheated || mode == FluidBackgroundMode.Low -> FluidQuality.Lite
        tv.lowMemory && mode != FluidBackgroundMode.High -> FluidQuality.Lite
        tv.lowEndTv && mode != FluidBackgroundMode.High -> FluidQuality.Mesh
        shader != null -> FluidQuality.Shader
        else -> FluidQuality.Mesh
    }
    // An API 33+ device may be using the Canvas tier for power/thermal
    // reasons, or while the shader is still starting. Build those layers on
    // the worker before the first draw, without restarting a decode on a tier change.
    val needsCanvas by rememberUpdatedState(ceiling != FluidQuality.Shader || !scene.canRecordShader)
    val initial = remember(url) { url?.let(FluidTexture::cached)?.takeIf { !needsCanvas || it.canvasReady } }
    val loaded by produceState(initial, context, url) {
        value = if (url == null) null else try {
            FluidTexture.load(context, url)?.also { if (needsCanvas) it.prepareCanvas() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            CodaLogger.event(LogModule.GPU, "cover.prepare", LogLevel.ERROR, error = error)
            null
        }
    }

    val latestRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(loaded, needsCanvas) {
        if (needsCanvas) loaded?.prepareCanvas()
    }
    SideEffect {
        scene.setTrack(trackId)
        scene.setCover(loaded, fade = !reduced && !power.critical)
        if (reduced || power.critical) scene.setStatic(targetDark)
    }
    LaunchedEffect(scene, lifecycle, animate, playing, ceiling, mode, reduced, power.critical, targetDark, loaded, trackId) {
        if (loaded == null || !animate || reduced || power.critical) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val source = PlaybackSpectrumSource
            if (playing && source.readers.incrementAndGet() == 1) source.invalidate()
            try {
                var last = 0L
                var continueFrames = true
                while (continueFrames) {
                    withFrameNanos { now ->
                        val budget = (1_000_000_000L / latestRefresh.coerceAtLeast(1f)).toLong()
                        if (last == 0L) scene.assessment.resume(now)
                        val interval = if (last == 0L) 0L else now - last
                        last = now
                        val dt = (interval / 1_000_000_000f).coerceIn(0f, .1f)
                        if (playing && scene.previous == null) {
                            scene.assessment.frame(now, interval, budget, ceiling,
                                preferQuality = mode == FluidBackgroundMode.High)
                        }
                        val peaks = if (playing) source.takePeaks(now, trackId) else null
                        val levels = if (playing) source.levels(now, trackId) else null
                        scene.motion.advance(dt, levels, peaks?.bass ?: 0f, peaks?.melody ?: 0f, flowing = playing)
                        scene.step(dt, targetDark)
                        continueFrames = playing || scene.previous != null || !scene.motion.atRest ||
                            abs(scene.dark - targetDark) > .001f
                    }
                }
            } finally {
                if (playing && source.readers.decrementAndGet() == 0) source.invalidate()
            }
        }
    }

    // During a shell gesture the fluid simulation is stationary. Keep one full-size
    // display list for both the player and glass; a new cover/grade invalidates it.
    val frames = if (!animate && shader != null && ceiling == FluidQuality.Shader && Build.VERSION.SDK_INT >= 33) {
        val scope = rememberCoroutineScope()
        remember(scope) { FluidFrameCache(scope) }
    } else null
    val artwork = remember(scene, animate, shader, ceiling, contrast, frames) {
        Modifier.drawWithCache {
            val fallback = Brush.radialGradient(listOf(Color(0xFF4A475D), Color(0xFF22202B)),
                center = Offset(size.width * .44f, size.height * .39f), radius = size.maxDimension.coerceAtLeast(1f) * .86f)
            fun DrawScope.drawScene() {
                scene.drawVersion
                val cover = scene.current
                if (cover == null) drawRect(fallback)
                else if (size.minDimension > 0f) {
                    scene.draw(drawContext.canvas.nativeCanvas, size.width, size.height, cover, shader, ceiling, contrast)
                }
            }
            if (animate || Build.VERSION.SDK_INT < 29) onDrawBehind { drawScene() }
            else {
                val layer = obtainGraphicsLayer()
                scene.drawVersion
                layer.record { drawScene() }
                val cover = scene.current
                val frozen = if (Build.VERSION.SDK_INT >= 33 && frames != null && shader != null && cover != null &&
                    scene.canRecordShader && size.minDimension >= 1f) {
                    frames.record(size.width.toInt(), size.height.toInt()) { canvas ->
                        scene.recordShader(canvas, size.width, size.height, cover, shader, contrast)
                    }
                } else null
                onDrawBehind {
                    if (frozen?.draw(drawContext.canvas.nativeCanvas) != true) drawLayer(layer)
                }
            }
        }
    }
    Spacer(Modifier.fillMaxSize().then(artwork))
}

private class FluidScene(initialDark: Float) {
    val motion = FluidMotion()
    val assessment = FluidFrameQuality()
    private val mesh by lazy { CanvasFluidRenderer(16) }
    private val lite by lazy { CanvasFluidRenderer(7, lite = true) }
    private var shaderFailed = false
    private var trackId: String? = null
    var current: FluidTexture? = null
        private set
    var previous: FluidTexture? = null
        private set
    private var requested: FluidTexture? = null
    private var seconds = .6f
    var dark = initialDark
        private set
    var drawVersion by mutableIntStateOf(0)
        private set

    fun setTrack(id: String?) {
        if (trackId == id) return
        trackId = id
        motion.silence()
        drawVersion++
    }

    fun setCover(texture: FluidTexture?, fade: Boolean) {
        if (requested === texture) return
        requested = texture
        // Finish the current dissolve before switching to the latest queued cover.
        if (previous != null && fade) return
        replaceCover(texture, fade)
    }

    private fun replaceCover(texture: FluidTexture?, fade: Boolean) {
        val old = current
        current = texture
        previous = if (fade && texture != null && texture !== old) old else null
        seconds = if (previous == null) .6f else 0f
        drawVersion++
    }

    fun setStatic(targetDark: Float) {
        if (dark == targetDark && previous == null && requested === current && motion.atRest) return
        motion.silence()
        dark = targetDark
        replaceCover(requested, fade = false)
    }

    fun step(dt: Float, targetDark: Float) {
        dark += (targetDark - dark) * fluidResponse(dt, .25f)
        if (previous != null) {
            seconds += dt
            if (seconds >= .6f) {
                previous = null
                if (requested !== current) replaceCover(requested, fade = true)
            }
        }
        drawVersion++
    }

    val canRecordShader get() = !shaderFailed && assessment.preferred == FluidQuality.Shader

    fun recordShader(canvas: android.graphics.Canvas, width: Float, height: Float, cover: FluidTexture,
        shader: FluidRenderer, contrast: Boolean) {
        shader.draw(canvas, width, height, cover, previous, fluidSmooth(0f, .6f, seconds), motion, dark, contrast)
    }

    fun draw(canvas: android.graphics.Canvas, width: Float, height: Float, cover: FluidTexture, shader: FluidRenderer?,
        ceiling: FluidQuality, contrast: Boolean) {
        val tier = minOf(assessment.preferred, ceiling)
        if (tier == FluidQuality.Shader && shader != null && !shaderFailed && canvas.isHardwareAccelerated) {
            try {
                recordShader(canvas, width, height, cover, shader, contrast)
                return
            } catch (error: RuntimeException) {
                shaderFailed = true
                CodaLogger.event(LogModule.GPU, "shader.draw", LogLevel.ERROR, error = error)
            }
        }
        val renderer = if (tier == FluidQuality.Lite) lite else mesh
        renderer.draw(canvas, width, height, cover, previous, fluidSmooth(0f, .6f, seconds), motion, dark, contrast)
    }
}

@Composable
private fun rememberFluidRefreshRate(): Float {
    val view = LocalView.current
    val manager = remember(view) { view.context.getSystemService(DisplayManager::class.java) }
    var refresh by remember(view) { mutableFloatStateOf(view.display?.refreshRate ?: 60f) }
    DisposableEffect(view, manager) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                view.display?.takeIf { it.displayId == displayId }?.let { refresh = it.refreshRate }
            }
        }
        manager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose { manager.unregisterDisplayListener(listener) }
    }
    return refresh
}

@Composable
private fun rememberFluidContrast(context: Context): Boolean {
    val resolver = context.contentResolver
    val setting = "high_text_contrast_enabled"
    fun current() = Settings.Secure.getInt(resolver, setting, 0) != 0
    var enabled by remember(resolver) { mutableStateOf(current()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = current() }
        }
        resolver.registerContentObserver(Settings.Secure.getUriFor(setting), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return enabled
}
