package org.feoearth.coda

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class NowPlayingLayout {
    Portrait, Landscape, TabletPortrait, TabletLandscape;

    val showsSidePanel: Boolean get() = this == Landscape || this == TabletLandscape

    companion object {
        fun forWindow(width: Dp, height: Dp, tablet: Boolean = width >= 600.dp && height >= 480.dp): NowPlayingLayout =
            if (width < 600.dp || height > width) {
                if (tablet) TabletPortrait else Portrait
            } else if (tablet) TabletLandscape else Landscape
    }
}

internal data class TabletPlayerColumns(val playbackWidth: Dp, val controlsWidth: Dp, val trailingInset: Dp)

internal fun tabletPlayerColumns(width: Dp): TabletPlayerColumns {
    // The leading edge of the centered 44 dp handle is the panel divider.
    val playbackWidth = ((width - 44.dp) / 2).coerceAtLeast(0.dp)
    val preferredInset = (width * .05f).coerceIn(24.dp, 72.dp)
    val inset = minOf(preferredInset, ((playbackWidth - 248.dp) / 2).coerceAtLeast(0.dp))
    return TabletPlayerColumns(playbackWidth, minOf(520.dp, playbackWidth - inset * 2), preferredInset)
}

internal fun tabletPortraitPlayerWidth(width: Dp): Dp {
    val inset = minOf(72.dp, width * .06f)
    return (width - inset * 2).coerceIn(0.dp, 960.dp)
}

// NowPlayingView.ControlMetrics. The slider and control spacing share one scale.
internal class PlayerControlMetrics(val scale: Float) {
    val progressHeight = 52.dp * scale
    val progressGap = 24.dp * scale
    val transportHeight = 82.dp * scale
    val transportGap = 36.dp * scale
    val volumeHeight = 32.dp * scale
    val utilityGap = 4.dp * scale
    val utilityHeight = 50.dp * scale
    val sliderHeight = 7.dp * scale
    val overlayHeight = 280.dp * scale
    companion object {
        fun forWidth(width: Dp) = PlayerControlMetrics((width / 356.dp).coerceIn(.95f, 1.15f))
    }
}

internal class NowPlayingSplitGeometry(
    width: Dp, height: Dp, reservedLeftHeight: Dp,
    handleWidth: Dp = 44.dp, handleSpacing: Dp = 32.dp,
    preferredInset: Dp = (width * .05f).coerceIn(24.dp, 72.dp),
) {
    val top = 8.dp + 5.dp + handleSpacing
    val contentHeight = (height - top - 8.dp).coerceAtLeast(0.dp)
    val halfWidth = ((width - handleWidth) / 2).coerceAtLeast(0.dp)
    private val coverHeight = (contentHeight - reservedLeftHeight).coerceAtLeast(0.dp)
    val horizontalInset = minOf(halfWidth / 2, maxOf(preferredInset, (halfWidth - coverHeight) / 2))
    val playerWidth = (halfWidth - horizontalInset * 2).coerceAtLeast(0.dp)
    val panelWidth = (width - halfWidth - horizontalInset).coerceAtLeast(0.dp)
}

// Keep the full-size actions beside the text. In tighter headers, give
// space back to the title and artist through spacing and the thumbnail.
internal class PlayerMetadataPlan(
    width: Dp, textHeight: Dp, titleEm: Dp, actionCount: Int, hasArtwork: Boolean = false,
) {
    private val minimumTextWidth = titleEm * 6
    private val buttonWidth = ActionSize * actionCount
    val preferredWidth = buttonWidth + Gap * actionCount + minimumTextWidth +
        (if (hasArtwork) ArtworkSize + ArtworkGap else 0.dp)
    val actionGap = if (width < preferredWidth) 4.dp else Gap
    val artworkGap = if (!hasArtwork) 0.dp else if (width < preferredWidth) 8.dp else ArtworkGap
    val artworkSize = if (hasArtwork) {
        (width - buttonWidth - actionGap * actionCount - artworkGap - minimumTextWidth)
            .coerceIn(44.dp, ArtworkSize)
    } else 0.dp
    val height = maxOf(textHeight, if (hasArtwork) ArtworkSize else 0.dp, if (actionCount > 0) ActionSize else 0.dp)

    companion object {
        const val TrackActionCount = 2 // Favorite and more
        val ActionSize = 44.dp
        private val ArtworkSize = 72.dp
        private val ArtworkGap = 12.dp
        private val Gap = 8.dp
    }
}

// NowPlayingView.phoneRegularLayout, measured after applying the system insets.
internal class PhoneLandscapePlayerPlan(private val width: Dp, private val height: Dp, val metadataHeight: Dp = 56.dp) {
    private fun geometry(reserved: Dp) = NowPlayingSplitGeometry(width, height, reserved, HandleWidth, 16.dp, 20.dp)
    val contentHeight = geometry(0.dp).contentHeight
    val metrics = PlayerControlMetrics((contentHeight.value * .62f / 280f).coerceIn(.72f, 1f)
        .coerceAtMost(contentHeight.value / 280f))
    val metadataBottom = maxOf(-VerticalInset, (metrics.utilityHeight - metadataHeight) / 2)
    private val reserved = metadataHeight + 14.dp + metadataBottom
    private val split = geometry(reserved)
    val leftWidth = split.halfWidth
    val trailingInset = split.horizontalInset
    val coverSize = minOf(split.playerWidth, contentHeight - reserved).coerceAtLeast(0.dp)
    // Prefer the artwork's original width, with room to grow into the
    // left column when the available height made the square artwork small.
    val maxMetadataWidth = (leftWidth - 40.dp).coerceAtLeast(0.dp)
    fun metadataWidth(preferred: Dp) = maxOf(coverSize, minOf(maxMetadataWidth, preferred))
    val panelWidth = split.panelWidth
    val controlsWidth = portraitControlsWidth(panelWidth + 16.dp, tablet = false)

    val progressHeight get() = metrics.progressHeight
    val progressGap get() = metrics.progressGap
    val transportHeight get() = metrics.transportHeight
    val transportGap get() = metrics.transportGap
    val volumeHeight get() = metrics.volumeHeight
    val utilityGap get() = metrics.utilityGap
    val utilityHeight get() = metrics.utilityHeight
    val sliderHeight get() = metrics.sliderHeight
    val overlayHeight get() = metrics.overlayHeight

    // The landscape panel has much less height than the portrait lyrics page.
    // Keep the reading point inside the opaque part of the mask in both states.
    fun lyricInsets(collapsed: Boolean) = LyricControlsInsets(if (collapsed) 0.dp else overlayHeight, overlayHeight)

    companion object {
        val VerticalInset = 8.dp
        val HandleWidth = 60.dp
        val HandleHeight = 5.dp
        val HandleTouchWidth = 180.dp
        val ContentTop = VerticalInset + HandleHeight + 16.dp
    }
}

private fun portraitControlsWidth(width: Dp, tablet: Boolean) =
    if (tablet) width else (width - 16.dp).coerceIn(0.dp, 420.dp)

internal class PortraitPlayerPlan(width: Dp, height: Dp, tablet: Boolean, val metadataHeight: Dp) {
    val narrow = width < 600.dp
    val artworkWidth = if (narrow) (width - 48.dp).coerceAtLeast(0.dp) else tabletPortraitPlayerWidth(width)
    val controlsWidth = portraitControlsWidth(artworkWidth, tablet)
    val top = if (tablet) 64.dp else 34.dp
    val bottom = 8.dp
    val contentHeight = (height - top - bottom).coerceAtLeast(0.dp)
    val metrics = PlayerControlMetrics.forWidth(controlsWidth)
    val coverSize = minOf(artworkWidth, contentHeight - metrics.overlayHeight - metadataHeight - 32.dp).coerceAtLeast(0.dp)

    // Preserve the portrait reading point unless it would fall into the
    // control fade on short windows, large fonts or split screen.
    fun lyricInsets(collapsed: Boolean) = LyricControlsInsets(
        if (collapsed) 0.dp else metrics.overlayHeight, metrics.overlayHeight, maxReadingFraction = .68f,
    )
}

@Immutable
internal data class LyricControlsInsets(val visible: Dp = 0.dp, val expanded: Dp = 0.dp, val maxReadingFraction: Float = .52f)

internal fun lyricViewportPadding(height: Dp, controls: LyricControlsInsets): PaddingValues {
    val visibleHeight = (height - controls.visible).coerceAtLeast(0.dp)
    val expandedHeight = (height - controls.expanded).coerceAtLeast(0.dp)
    // Use the same reading position with the controls shown or hidden. A short
    // window brings it up enough to keep wrapped lines clear of the controls.
    val focus = minOf(height * LyricFocusAnchor, expandedHeight * controls.maxReadingFraction, visibleHeight)
    return PaddingValues(top = focus, bottom = (visibleHeight - focus).coerceAtLeast(0.dp))
}
