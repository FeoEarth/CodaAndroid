package org.feoearth.coda

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val TabletSidebarInset = 8.dp
internal val TabletSidebarGap = 12.dp
internal val TabletDockInset = 16.dp

internal data class TabletBrowseLayout(val sidebarWidth: Dp, val detailWidth: Dp) {
    val detailStart: Dp get() = TabletSidebarInset + sidebarWidth + TabletSidebarGap
    val showsDockProgress: Boolean get() = detailWidth - TabletDockInset * 2 >= 720.dp

    companion object {
        fun forWindow(width: Dp, height: Dp): TabletBrowseLayout? {
            if (width < 720.dp || height < 480.dp) return null
            val sidebarWidth = (width * .32f).coerceIn(180.dp, 332.dp)
            return TabletBrowseLayout(sidebarWidth, width - sidebarWidth - TabletSidebarInset - TabletSidebarGap)
        }
    }
}
