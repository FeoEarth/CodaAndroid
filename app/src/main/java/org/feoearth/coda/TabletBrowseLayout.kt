// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 WindowLayout, LandscapeChromeBar and AdaptiveCapsulePlayerBar.
package org.feoearth.coda

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.window.layout.WindowMetricsCalculator
import kotlin.math.roundToInt

internal val TabletTopClearance = 56.dp
internal val TabletSideInset = 20.dp
internal val LocalWideBrowse = compositionLocalOf { false }
internal val LocalCoverFlowPresented = compositionLocalOf { false }

internal enum class BrowseLayout {
    Phone, PhoneLandscape, CompactTablet, WideTablet;

    companion object {
        fun resolve(width: Dp, height: Dp, tablet: Boolean, previousWide: Boolean?): BrowseLayout {
            if (!tablet) return if (width > height) PhoneLandscape else Phone
            val threshold = when (previousWide) {
                null -> 760.dp
                true -> 744.dp
                false -> 776.dp
            }
            val wide = if (width > 0.dp) width >= threshold else previousWide == true
            return if (wide) WideTablet else CompactTablet
        }
    }
}

/** In multi-window mode smallestScreenWidthDp can describe just the split. Use the
 * current display (including fold/unfold changes) for device class, the pane for fit. */
@Composable
internal fun rememberBrowseLayout(width: Dp, height: Dp, safeWidth: Dp, separating: Boolean = false): BrowseLayout {
    val configuration = LocalConfiguration.current
    val activity = LocalActivity.current
    val density = LocalDensity.current
    val tablet = separating || configuration.smallestScreenWidthDp >= 600 || (safeWidth >= 720.dp && height >= 480.dp) ||
        (activity?.inMultiWindowCompat == true && remember(activity, width, height, density) {
            val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(activity).bounds
            with(density) { minOf(bounds.width(), bounds.height()).toDp() >= 600.dp }
        })
    var previousWide by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val layout = BrowseLayout.resolve(if (tablet) safeWidth else width, height, tablet, previousWide)
    SideEffect {
        when {
            !tablet -> previousWide = null
            safeWidth > 0.dp -> previousWide = layout == BrowseLayout.WideTablet
        }
    }
    return layout
}

internal val LocalLandscapeSideInset = compositionLocalOf { 16.dp }

internal fun landscapeSideInset(width: Dp, left: Dp, right: Dp, bottom: Dp): Dp {
    val edge = maxOf(left, right)
    val rounded = bottom > 0.dp || edge > 0.dp
    return maxOf(edge, if (rounded && width >= 650.dp) 52.dp else 16.dp)
}

internal class LandscapeBarMetrics(width: Dp, val inset: Dp = TabletSideInset, val phone: Boolean = false) {
    val barWidth = (width - inset * 2).coerceIn(0.dp, 1360.dp)
    private val share = if (phone) .58f else .46f
    // Leave room for all three transport buttons on compact Android windows.
    private val limit = if (phone) ((barWidth.value - 36 - 226) / 7).toInt().coerceIn(36, 68) else 56
    val cell = (((barWidth.value - 20) * share - 16) / 7).roundToInt().coerceIn(46, 68).coerceAtMost(limit).dp
    val icon = (cell.value * .37f).roundToInt().coerceIn(19, 23).dp
}

internal class TabletPlayerMetrics(width: Dp) {
    val split = width >= 420.dp
    val fullTransport = width >= 520.dp
    val panelButtons = width >= 480.dp
    val more = width >= 310.dp
}

internal fun tabletDetailWidth(width: Dp): Dp {
    val preferred = (width.value * .32f).roundToInt().coerceIn(312, 384)
    return minOf(preferred, (width.value * .45f).roundToInt().coerceAtLeast(280)).dp
}

/** The album/artist selection belongs to the page and survives a window resize.
 * Both the ordinary grid and the full-canvas overlay use its platform filter. */
@Stable
internal class CollectionsSelection(
    private val selectedKind: MutableState<CatalogKind>,
    private val filter: MutableState<MusicProvider?>,
) {
    var kind by selectedKind
    var provider by filter
}

@Composable
internal fun rememberCollectionsSelection(): CollectionsSelection {
    val kind = rememberSaveable { mutableStateOf(CatalogKind.Albums) }
    val provider = rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    return remember { CollectionsSelection(kind, provider) }
}

internal fun tabletCoverFlowPage(destination: PhoneDestination, kind: CatalogKind): CoverFlowPage? {
    if (destination.collection == null) when (destination.page) {
        PhonePage.Collections -> if (kind != CatalogKind.Albums) return null
        PhonePage.CreatedPlaylists, PhonePage.SavedPlaylists, PhonePage.SavedAlbums,
        PhonePage.Files, PhonePage.Favorites -> return null
        PhonePage.Downloads -> if (destination.downloadRoute != null) return null
        else -> Unit
    }
    return coverFlowPageFor(destination)
}

@Stable
internal class TabletCoverFlowPreference(context: Context) {
    private val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
    var enabled by mutableStateOf(prefs.getBoolean("wide-cover-flow", true))
        private set

    fun toggle() {
        enabled = !enabled
        prefs.edit { putBoolean("wide-cover-flow", enabled) }
    }
}

@Composable
internal fun rememberTabletCoverFlow(): TabletCoverFlowPreference {
    val app = LocalContext.current.applicationContext
    return remember(app) { TabletCoverFlowPreference(app) }
}
