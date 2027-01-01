// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal enum class TvPadMode(val label: String) { Pad("触控板"), Touch("触控指针"), Air("空中指针") }

internal data class TvPointerOptions(val speed: Int = 100, val dead: Int = 8, val smooth: Int = 35)

/** Coalesce sensor and touch samples to at most one movement packet per 16 ms.
 * Commands flush pending movement first, so a tap selects the intended target. */
internal class TvPointerBuffer(private val send: (TvPointerEvent) -> Unit) {
    private val samples = Channel<Unit>(Channel.CONFLATED)
    private var delta = Offset.Zero
    private var scroll = false
    private var smooth = 0
    fun move(amount: Offset, wheel: Boolean, options: TvPointerOptions) {
        if (wheel != scroll) flush()
        scroll = wheel
        smooth = options.smooth
        delta += amount * (if (scroll) 1f else options.speed / 100f)
        samples.trySend(Unit)
    }

    suspend fun pump() {
        var last = 0L
        for (sample in samples) {
            var now = withFrameNanos { it }
            while (now - last < 15_000_000L) now = withFrameNanos { it }
            flush()
            last = now
        }
    }

    fun flush() {
        val limit = if (scroll) 800 else 5000
        val x = delta.x.roundToInt().coerceIn(-limit, limit)
        val y = delta.y.roundToInt().coerceIn(-limit, limit)
        if (x != 0 || y != 0) send(TvPointerEvent(if (scroll) "scroll" else "move", x, y, smooth))
        delta = Offset.Zero
    }
    fun command(action: String) {
        flush()
        send(TvPointerEvent(action))
    }
}

@Composable
internal fun TvPhonePad(
    tv: SavedTvEndpoint?, onKey: (String, Int) -> Unit,
    padHeight: androidx.compose.ui.unit.Dp = 192.dp,
    shortcuts: @Composable ((String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("tv-pointer", Context.MODE_PRIVATE) }
    var mode by remember(tv?.deviceId) { mutableStateOf(prefs.defaultRemoteMode()) }
    fun select(next: TvPadMode) { mode = next }
    if (tv == null) {
        TvRemotePad(padHeight, showHint = false, haptic = prefs.getBoolean("haptic", true),
            sensitivity = prefs.getInt("swipe", 100), onKey = onKey)
        shortcuts { onKey(it, 1) }
        return
    }
    var options by remember { mutableStateOf(TvPointerOptions(prefs.getInt("speed", 100), prefs.getInt("dead", 8), prefs.getInt("smooth", 35))) }
    var settings by remember { mutableStateOf(false) }
    val notify = rememberCodaToast()
    LifecycleResumeEffect(tv.deviceId) { onPauseOrDispose { select(TvPadMode.Pad) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        CodaSegmentedControl(TvPadMode.entries.map { it.label }, mode.ordinal, "遥控模式", Modifier.weight(1f)) {
            select(TvPadMode.entries[it])
        }
        IconButton(onClick = { settings = true }) { Icon(PlayerIcons.SourceSliders, "指针设置", Modifier.size(21.dp)) }
    }
    if (settings) {
        LiquidGlassAlertDialog({ settings = false }, "指针设置", actions = listOf(
            LiquidDialogAction("恢复默认", LiquidDialogActionRole.Cancel) { options = TvPointerOptions() },
            LiquidDialogAction("完成") { settings = false },
        ), scrollContent = true) {
            PointerOption("灵敏度", options.speed, 40..240, 5, "${options.speed}%") { options = options.copy(speed = it) }
            PointerOption("空中指针死区", options.dead, 0..50, 1, "${options.dead / 10f}°/s") { options = options.copy(dead = it) }
            PointerOption("平滑度", options.smooth, 0..100, 5, "${options.smooth}%") { options = options.copy(smooth = it) }
            Text("双指滑动或沿右侧滑动可滚动列表。指针漂移时，请握稳手机重新校准。", fontSize = 13.sp)
        }
    }
    LaunchedEffect(options) {
        prefs.edit { putInt("speed", options.speed); putInt("dead", options.dead); putInt("smooth", options.smooth) }
    }
    if (mode == TvPadMode.Pad) {
        TvRemotePad(padHeight, showHint = false, haptic = prefs.getBoolean("haptic", true),
            sensitivity = prefs.getInt("swipe", 100), onKey = onKey)
        shortcuts { onKey(it, 1) }
        return
    }
    val link = remember(tv.deviceId, tv.endpointKey) { TvPointerLink(tv) }
    var ready by remember(link) { mutableStateOf(false) }
    LaunchedEffect(link) {
        try {
            link.run { withContext(Dispatchers.Main.immediate) { ready = true } }
            notify("已切换到方向键")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            notify("指针连接不可用，已切回触控板")
        }
        select(TvPadMode.Pad)
    }
    val buffer = remember(link, mode) {
        TvPointerBuffer {
            if (!link.send(it)) select(TvPadMode.Pad)
        }
    }
    val air = mode == TvPadMode.Air
    var touching by remember { mutableStateOf(false) }
    var calibration by remember { mutableIntStateOf(0) }
    val motion = remember(mode, calibration, LocalConfiguration.current.orientation) { TvPhoneMotion() }
    if (ready && air && !settings) {
        TvPhoneGyro(motion, options.dead / 10f, { touching }, { buffer.move(it, false, options) }) {
            notify("未能校准陀螺仪，已切换至触控指针")
            select(TvPadMode.Touch)
        }
    }
    val enabled = ready && (!air || motion.calibrated)
    LaunchedEffect(buffer, motion, enabled) {
        if (!enabled) return@LaunchedEffect
        buffer.command("center")
        buffer.pump()
    }
    val hint = when {
        !ready -> "正在连接电视…"
        !enabled -> "请握稳手机，正在校准…"
        air -> "转动手机 · 轻点选取"
        else -> "滑动移动 · 轻点选取"
    }
    val colors = MaterialTheme.colorScheme
    val shape = ContinuousGlassShape(30.dp)
    Box(Modifier.fillMaxWidth().height(padHeight).clip(shape).background(colors.onSurface.copy(.06f))
        .border(1.dp, colors.onSurface.copy(.07f), shape), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().semantics {
            contentDescription = "指针点击，按住打开菜单"
            if (enabled) {
                onClick { buffer.command("click"); true }
                onLongClick { buffer.command("hold"); true }
            }
        }.pointerInput(enabled, buffer, options) {
            if (!enabled) return@pointerInput
            try {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    touching = true
                    var scrolling = down.position.x >= size.width - 36.dp.toPx()
                    val rail = scrolling
                    var moved = scrolling
                    var held = false
                    while (true) {
                        val event = if (moved || held) awaitPointerEvent() else {
                            val elapsed = android.os.SystemClock.uptimeMillis() - down.uptimeMillis
                            withTimeoutOrNull((520L - elapsed).coerceAtLeast(1L)) { awaitPointerEvent() }
                        }
                        if (event == null) {
                            buffer.command("hold")
                            held = true
                            continue
                        }
                        val changes = event.changes
                        if (changes.any { it.isConsumed }) break
                        if (changes.size > 1) scrolling = true
                        val first = changes.first()
                        val travel = first.position - down.position
                        val starting = !moved
                        if (scrolling || travel.getDistance() >= 4.dp.toPx()) moved = true
                        if (moved) {
                            val delta = if (starting && !scrolling) travel else
                                changes.fold(Offset.Zero) { sum, point -> sum + point.positionChange() } / changes.size.toFloat()
                            if (scrolling || air) buffer.move(delta * ((if (rail) 3f else -3f) / density), true, options)
                            else buffer.move(Offset(delta.x, delta.y * 1.4f) * (10000f / size.width.toFloat()
                                .coerceIn(240.dp.toPx(), 440.dp.toPx())), false, options)
                        }
                        changes.forEach { it.consume() }
                        if (changes.none { it.pressed }) {
                            if (!moved && !held) buffer.command("click") else buffer.flush()
                            break
                        }
                    }
                    touching = false
                }
            } finally { touching = false }
        }, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(TvIcons.Tv, null, Modifier.size(32.dp), tint = colors.primary)
                Text(hint, fontSize = 14.sp, color = colors.onSurfaceVariant)
            }
            Spacer(Modifier.align(Alignment.CenterEnd).padding(end = 15.dp).size(5.dp, 92.dp)
                .background(colors.onSurface.copy(.18f), CircleShape))
        }
        TextButton({ if (air) calibration++ else buffer.command("center") },
            Modifier.align(Alignment.TopStart).padding(start = 8.dp), enabled = ready) {
            Text(if (air) "校准" else "居中")
        }
    }
    shortcuts { key ->
        if (key == "long_center") {
            if (enabled) buffer.command("hold")
        } else {
            select(TvPadMode.Pad)
            onKey(key, 1)
        }
    }
}

@Composable
private fun PointerOption(label: String, value: Int, range: IntRange, step: Int, display: String, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 14.sp)
        Text(display, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
    }
    CodaSlider(value, range, label, display, change, change, Modifier.fillMaxWidth(), increment = step)
}

private fun android.content.SharedPreferences.defaultRemoteMode() =
    TvPadMode.entries.firstOrNull { it.name == getString("mode", null) } ?: TvPadMode.Pad

@Composable
internal fun RemotePreferences() {
    val prefs = LocalContext.current.getSharedPreferences("tv-pointer", Context.MODE_PRIVATE)
    var mode by remember { mutableStateOf(prefs.defaultRemoteMode()) }
    var haptic by remember { mutableStateOf(prefs.getBoolean("haptic", true)) }
    var swipe by remember { mutableIntStateOf(prefs.getInt("swipe", 100)) }
    var speed by remember { mutableIntStateOf(prefs.getInt("speed", 100)) }
    var dead by remember { mutableIntStateOf(prefs.getInt("dead", 8)) }
    var smooth by remember { mutableIntStateOf(prefs.getInt("smooth", 35)) }
    Column(verticalArrangement = Arrangement.spacedBy(22.dp)) {
        SettingsSection {
            SettingsChoice("默认遥控模式", mode, TvPadMode.entries, { it.label }) {
                mode = it
                prefs.edit { putString("mode", it.name) }
            }
            SettingsDivider()
            SettingsToggle("触感反馈", haptic, { haptic = it; prefs.edit { putBoolean("haptic", it) } })
        }
        SettingsSection("触控板") {
            Column(Modifier.padding(16.dp)) {
                PointerOption("滑动灵敏度", swipe, 50..200, 5, "$swipe%") {
                    swipe = it
                    prefs.edit { putInt("swipe", it) }
                }
            }
        }
        SettingsSection("指针") {
            Column(Modifier.padding(16.dp)) {
                PointerOption("灵敏度", speed, 40..240, 5, "$speed%") { speed = it; prefs.edit { putInt("speed", it) } }
                PointerOption("空中指针死区", dead, 0..50, 1, "${dead / 10f}°/s") { dead = it; prefs.edit { putInt("dead", it) } }
                PointerOption("平滑度", smooth, 0..100, 5, "$smooth%") { smooth = it; prefs.edit { putInt("smooth", it) } }
            }
        }
    }
}
