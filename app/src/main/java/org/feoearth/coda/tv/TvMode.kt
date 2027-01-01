// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

internal enum class InterfaceMode(@field:StringRes val titleRes: Int, val fallbackTitle: String) {
    Auto(R.string.tv_interface_auto, "自动"),
    Tv(R.string.tv_interface_tv, "TV 模式"),
    Standard(R.string.tv_interface_standard, "常规模式");
}

internal enum class TvOverscanPreset(val title: String) {
    Auto("自动"),
    Compact("紧凑"),
    Standard("标准"),
    Safe("宽松");
}

internal enum class TvPureLyricsScale(
    val multiplier: Float,
    @field:StringRes val titleRes: Int,
    val fallbackTitle: String,
) {
    Standard(0.84f, R.string.tv_lyrics_scale_standard, "标准"),
    Large(1.0f, R.string.tv_lyrics_scale_large, "放大"),
    Cinema(1.22f, R.string.tv_lyrics_scale_cinema, "超大");

    fun next(): TvPureLyricsScale = entries[(ordinal + 1) % entries.size]
}

/**
 * Pure TV hardware detection helper.
 * Recognizes Android TV / Google TV without misclassifying desktop or ChromeOS PC windows.
 */
internal fun isTelevisionHardware(uiModeType: Int, hasLeanback: Boolean): Boolean =
    uiModeType == Configuration.UI_MODE_TYPE_TELEVISION || hasLeanback

internal fun isTelevisionDevice(context: Context): Boolean {
    val uiModeManager = context.getSystemService(UiModeManager::class.java)
    val uiModeType = uiModeManager?.currentModeType
        ?: (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK)
    val pm = context.packageManager
    val hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
        pm.hasSystemFeature("android.software.leanback_only")
    return isTelevisionHardware(uiModeType, hasLeanback)
}

internal fun resolveTvActive(mode: InterfaceMode, hardwareTv: Boolean): Boolean = when (mode) {
    InterfaceMode.Auto -> hardwareTv
    InterfaceMode.Tv -> true
    InterfaceMode.Standard -> false
}

/**
 * Conservative initial glass ceiling for TV hardware to avoid startup stutters on entry-level boxes.
 * Runtime FrameMetrics assessment in [GlassController] can still degrade further if needed.
 */
internal fun resolveTvGlassCap(
    tvActive: Boolean,
    lowMemory: Boolean,
    totalRamBytes: Long,
    api: Int,
): GlassTier? {
    if (!tvActive) return null
    val constrainedRam = lowMemory || (totalRamBytes in 1L..2_600_000_000L)
    return when {
        constrainedRam -> GlassTier.Translucent
        api < 31 -> GlassTier.Translucent
        api < 33 -> GlassTier.Blur
        totalRamBytes in 1L..3_800_000_000L -> GlassTier.Blur
        else -> GlassTier.Reduced
    }
}

internal fun isLowEndTvProfile(
    tvActive: Boolean,
    lowMemory: Boolean,
    totalRamBytes: Long,
    api: Int,
): Boolean {
    if (!tvActive) return false
    return lowMemory || (totalRamBytes in 1L..2_800_000_000L) || api < 30
}

@Immutable
internal data class TvEnvironment(
    val active: Boolean = false,
    val hardwareTv: Boolean = false,
    val lowMemory: Boolean = false,
    val lowEndTv: Boolean = false,
    val glassCap: GlassTier? = null,
    val horizontalOverscan: Dp = 0.dp,
    val verticalOverscan: Dp = 0.dp,
) {
    val coverFlowDecodePixels: Int get() = if (lowEndTv) 384 else 512
}

internal val LocalTvEnvironment = compositionLocalOf { TvEnvironment() }
internal val LocalTvPreferences = staticCompositionLocalOf<TvPreferences?> { null }

/**
 * Device-local TV preferences stored in a dedicated SharedPreferences file.
 * Deliberately excluded from [SyncedSettings] so enabling TV mode on a TV box
 * never alters phones or tablets sharing cross-device sync.
 */
@Stable
internal class TvPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var interfaceMode by mutableStateOf(readInterfaceMode(prefs))
        private set

    private val coverFlowEnabledState = mutableStateOf(readCoverFlow(prefs))
    val coverFlowEnabled: Boolean get() = coverFlowEnabledState.value

    private val connectEnabledState = mutableStateOf(prefs.getBoolean(KEY_TV_CONNECT, true))
    val connectEnabled: Boolean get() = connectEnabledState.value

    var pureLyricsScale by mutableStateOf(readPureLyricsScale(prefs))
        private set

    var exitMode by mutableStateOf(readExitMode(prefs))
        private set

    var overscanPreset by mutableStateOf(readOverscanPreset(prefs))
        private set

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
        when (key) {
            null, KEY_INTERFACE_MODE -> interfaceMode = readInterfaceMode(shared)
            KEY_TV_COVER_FLOW -> coverFlowEnabledState.value = readCoverFlow(shared)
            KEY_TV_CONNECT -> connectEnabledState.value = shared.getBoolean(KEY_TV_CONNECT, true)
            KEY_TV_PURE_LYRICS_SCALE -> pureLyricsScale = readPureLyricsScale(shared)
            KEY_TV_EXIT_MODE -> exitMode = readExitMode(shared)
            KEY_TV_OVERSCAN_PRESET -> overscanPreset = readOverscanPreset(shared)
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun selectInterfaceMode(mode: InterfaceMode) {
        if (interfaceMode == mode) return
        interfaceMode = mode
        prefs.edit { putString(KEY_INTERFACE_MODE, mode.name) }
    }

    fun toggleCoverFlow() {
        setCoverFlowEnabled(!coverFlowEnabled)
    }

    fun setCoverFlowEnabled(enabled: Boolean) {
        if (coverFlowEnabledState.value == enabled) return
        coverFlowEnabledState.value = enabled
        prefs.edit { putBoolean(KEY_TV_COVER_FLOW, enabled) }
        CodaLogger.event(LogModule.TV, "tv.coverflow.toggle", value = if (enabled) 1L else 0L)
    }

    fun setConnectEnabled(enabled: Boolean) {
        if (connectEnabledState.value == enabled) return
        connectEnabledState.value = enabled
        prefs.edit { putBoolean(KEY_TV_CONNECT, enabled) }
        CodaLogger.event(LogModule.TV, "tv.connect.toggle", value = if (enabled) 1L else 0L)
    }

    fun selectPureLyricsScale(scale: TvPureLyricsScale) {
        if (pureLyricsScale == scale) return
        pureLyricsScale = scale
        prefs.edit { putString(KEY_TV_PURE_LYRICS_SCALE, scale.name) }
    }

    fun selectExitMode(mode: TvExitMode) {
        if (exitMode == mode) return
        exitMode = mode
        prefs.edit { putString(KEY_TV_EXIT_MODE, mode.name) }
    }

    fun selectOverscanPreset(preset: TvOverscanPreset) {
        if (overscanPreset == preset) return
        overscanPreset = preset
        prefs.edit { putString(KEY_TV_OVERSCAN_PRESET, preset.name) }
        CodaLogger.event(LogModule.TV, "tv.overscan.change", value = preset.ordinal.toLong())
    }

    fun cyclePureLyricsScale(): TvPureLyricsScale {
        val next = pureLyricsScale.next()
        selectPureLyricsScale(next)
        return next
    }

    fun close() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        internal const val PREFS_NAME = "coda-tv-local"
        private const val KEY_INTERFACE_MODE = "interface-mode"
        internal const val KEY_TV_COVER_FLOW = "tv-cover-flow"
        private const val KEY_TV_CONNECT = "tv-connect-enabled"
        internal const val KEY_TV_PURE_LYRICS_SCALE = "tv-pure-lyrics-scale"
        private const val KEY_TV_EXIT_MODE = "tv-exit-mode"
        internal const val KEY_TV_OVERSCAN_PRESET = "tv-overscan-preset"

        fun readCoverFlow(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_TV_COVER_FLOW, false)

        fun readInterfaceMode(prefs: SharedPreferences): InterfaceMode =
            InterfaceMode.entries.firstOrNull { it.name == prefs.getString(KEY_INTERFACE_MODE, null) }
                ?: InterfaceMode.Auto

        fun readPureLyricsScale(prefs: SharedPreferences): TvPureLyricsScale =
            TvPureLyricsScale.entries.firstOrNull { it.name == prefs.getString(KEY_TV_PURE_LYRICS_SCALE, null) }
                ?: TvPureLyricsScale.Large

        private fun readExitMode(prefs: SharedPreferences): TvExitMode {
            val saved = prefs.getString(KEY_TV_EXIT_MODE, null)
            return TvExitMode.entries.firstOrNull { it.name == saved } ?: TvExitMode.Ask
        }

        fun readOverscanPreset(prefs: SharedPreferences): TvOverscanPreset =
            TvOverscanPreset.entries.firstOrNull { it.name == prefs.getString(KEY_TV_OVERSCAN_PRESET, null) }
                ?: TvOverscanPreset.Auto

        fun readConnectEnabled(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_TV_CONNECT, true)

        fun readTvActive(context: Context): Boolean {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return resolveTvActive(readInterfaceMode(prefs), isTelevisionDevice(context))
        }
    }
}

internal fun resolveTvOverscan(active: Boolean, hardwareTv: Boolean, preset: TvOverscanPreset): Pair<Dp, Dp> {
    if (!active) return 0.dp to 0.dp
    return when (preset) {
        TvOverscanPreset.Auto -> if (hardwareTv) 44.dp to 24.dp else 16.dp to 8.dp
        TvOverscanPreset.Compact -> 16.dp to 10.dp
        TvOverscanPreset.Standard -> 36.dp to 20.dp
        TvOverscanPreset.Safe -> 52.dp to 30.dp
    }
}

internal fun readDeviceMemoryProfile(context: Context): Pair<Boolean, Long> {
    val am = context.getSystemService(ActivityManager::class.java) ?: return false to 0L
    val info = ActivityManager.MemoryInfo()
    am.getMemoryInfo(info)
    return am.isLowRamDevice to info.totalMem
}

internal fun resolveCurrentTvGlassCap(context: Context): GlassTier? {
    val prefs = context.applicationContext.getSharedPreferences(TvPreferences.PREFS_NAME, Context.MODE_PRIVATE)
    val mode = TvPreferences.readInterfaceMode(prefs)
    val hardwareTv = isTelevisionDevice(context)
    val tvActive = resolveTvActive(mode, hardwareTv)
    val (lowRam, totalRam) = readDeviceMemoryProfile(context)
    return resolveTvGlassCap(tvActive, lowRam, totalRam, Build.VERSION.SDK_INT)
}

@Composable
internal fun ProvideTvEnvironment(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val configuration = LocalConfiguration.current
    val preferences = remember(context.applicationContext) { TvPreferences(context.applicationContext) }
    DisposableEffect(preferences) {
        onDispose { preferences.close() }
    }
    val hardwareTv = remember(context, configuration.uiMode) { isTelevisionDevice(context) }
    val (lowRam, totalRam) = remember(context) { readDeviceMemoryProfile(context) }
    val active = resolveTvActive(preferences.interfaceMode, hardwareTv)
    val lowEndTv = isLowEndTvProfile(active, lowRam, totalRam, Build.VERSION.SDK_INT)
    val glassCap = resolveTvGlassCap(active, lowRam, totalRam, Build.VERSION.SDK_INT)
    val overscanPreset = preferences.overscanPreset
    val (horizontalOverscan, verticalOverscan) = remember(active, hardwareTv, overscanPreset) {
        resolveTvOverscan(active, hardwareTv, overscanPreset)
    }
    val environment = remember(active, hardwareTv, lowRam, lowEndTv, glassCap, horizontalOverscan, verticalOverscan) {
        TvEnvironment(
            active = active,
            hardwareTv = hardwareTv,
            lowMemory = lowRam,
            lowEndTv = lowEndTv,
            glassCap = glassCap,
            horizontalOverscan = horizontalOverscan,
            verticalOverscan = verticalOverscan,
        )
    }
    androidx.compose.runtime.LaunchedEffect(active, hardwareTv, lowEndTv, glassCap) {
        if (active) {
            val flags = (if (hardwareTv) 1L else 0L) or
                (if (lowEndTv) 2L else 0L) or
                ((glassCap?.ordinal?.toLong() ?: 0L) shl 4)
            CodaLogger.event(LogModule.TV, "tv.session.start", value = flags)
        }
    }

    // Prefer landscape when a phone or tablet manually enters TV mode, and restore on exit.
    // Skip restoring during configuration-change recreation so orientation does not bounce back.
    DisposableEffect(activity, active, hardwareTv) {
        val manualTvHost = activity?.takeIf { active && !hardwareTv && !it.inMultiWindowCompat }
        if (manualTvHost != null) {
            runCatching { manualTvHost.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        }
        onDispose {
            if (manualTvHost != null && !manualTvHost.isChangingConfigurations) {
                runCatching { manualTvHost.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            }
        }
    }

    val glassController = LocalGlassController.current
    DisposableEffect(glassController, glassCap) {
        glassController?.setExternalCap(glassCap)
        onDispose { glassController?.setExternalCap(null) }
    }

    CompositionLocalProvider(
        LocalTvPreferences provides preferences,
        LocalTvEnvironment provides environment,
        content = content,
    )
}
