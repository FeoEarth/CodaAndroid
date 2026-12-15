package org.feoearth.coda

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingLayoutTest {
    @Test
    fun tabletPlayerAdaptsToRotationAndNarrowWindows() {
        assertEquals(NowPlayingLayout.TabletLandscape, NowPlayingLayout.forWindow(1024.dp, 768.dp))
        assertEquals(NowPlayingLayout.TabletPortrait, NowPlayingLayout.forWindow(768.dp, 1024.dp))
        assertEquals(NowPlayingLayout.Portrait, NowPlayingLayout.forWindow(520.dp, 1024.dp))
        assertEquals(NowPlayingLayout.Landscape, NowPlayingLayout.forWindow(840.dp, 390.dp))
    }

    @Test
    fun splitControlsFitAndLyricsStartAtTheLeadingEdgeOfTheHandle() {
        val normal = tabletPlayerColumns(1024.dp)
        val narrow = tabletPlayerColumns(600.dp)

        assertEquals(490.dp, normal.playbackWidth)
        assertEquals(387.6f, normal.controlsWidth.value, .01f)
        assertTrue(narrow.controlsWidth >= 248.dp)
        assertTrue(narrow.controlsWidth <= narrow.playbackWidth)
    }

    @Test
    fun portraitLyricsUseTheSameWideColumnAsPlaybackControls() {
        assertEquals(675.84f, tabletPortraitPlayerWidth(768.dp).value, .01f)
        assertEquals(960.dp, tabletPortraitPlayerWidth(1280.dp))
    }

    @Test
    fun hidingControlsRevealsMoreRowsWithoutMovingTheReadingPosition() {
        val visible = lyricViewportPadding(700.dp, LyricControlsInsets(210.dp, 210.dp))
        val hidden = lyricViewportPadding(700.dp, LyricControlsInsets(0.dp, 210.dp))

        assertEquals(252f, visible.calculateTopPadding().value, .01f)
        assertEquals(visible.calculateTopPadding(), hidden.calculateTopPadding())
        assertEquals(210f, (hidden.calculateBottomPadding() - visible.calculateBottomPadding()).value, .01f)
    }

    @Test
    fun shortWindowsLeaveRoomForWrappedLyricsAboveControls() {
        val visible = lyricViewportPadding(420.dp, LyricControlsInsets(224.dp, 224.dp))
        val hidden = lyricViewportPadding(420.dp, LyricControlsInsets(0.dp, 224.dp))

        assertEquals(visible.calculateTopPadding(), hidden.calculateTopPadding())
        assertTrue(visible.calculateTopPadding() < 110.dp)
        assertTrue(visible.calculateBottomPadding() >= 90.dp)
    }

    @Test
    fun phoneLandscapeUsesTheSafeAreaHeightToSizeBothColumns() {
        val short = PhoneLandscapePlayerPlan(780.dp, 360.dp)
        val tall = PhoneLandscapePlayerPlan(780.dp, 430.dp)
        assertEquals(29.dp, PhoneLandscapePlayerPlan.ContentTop)
        assertEquals(360.dp, short.leftWidth)
        assertEquals(323.dp, short.contentHeight)
        assertEquals(261.dp, short.coverSize)
        assertEquals(49.5.dp, short.trailingInset)
        assertEquals(370.5.dp, short.panelWidth)
        assertEquals(201.6f, short.overlayHeight.value, .01f)
        assertTrue(tall.coverSize > short.coverSize)
        assertTrue(tall.panelWidth > short.panelWidth)
        assertEquals(780.dp, tall.leftWidth + tall.panelWidth + tall.trailingInset)
    }

    @Test
    fun songMetadataAlignsToTheLandscapeUtilityBarAndWideControlsAreCapped() {
        val plan = PhoneLandscapePlayerPlan(980.dp, 430.dp)
        val trackCenter = plan.contentHeight - plan.metadataHeight / 2 - plan.metadataBottom
        val utilityCenter = plan.contentHeight - plan.utilityHeight / 2
        assertEquals(utilityCenter.value, trackCenter.value, .01f)
        assertEquals(420.dp, plan.controlsWidth)
        assertEquals(plan.overlayHeight.value, (plan.progressHeight + plan.progressGap + plan.transportHeight +
            plan.transportGap + plan.volumeHeight + plan.utilityGap + plan.utilityHeight).value, .01f)
    }

    @Test
    fun phoneLandscapeKeepsTheAnchorAboveTheControlsWhileTheyMove() {
        val plan = PhoneLandscapePlayerPlan(800.dp, 390.dp)
        val shown = lyricViewportPadding(plan.contentHeight, plan.lyricInsets(false))
        val hidden = lyricViewportPadding(plan.contentHeight, plan.lyricInsets(true))
        val readingHeight = plan.contentHeight - plan.overlayHeight
        assertEquals(readingHeight.value * .52f, shown.calculateTopPadding().value, .01f)
        assertEquals(shown.calculateTopPadding(), hidden.calculateTopPadding())
        assertEquals(plan.overlayHeight.value, (hidden.calculateBottomPadding() - shown.calculateBottomPadding()).value, .01f)
    }

    @Test
    fun portraitRetainsTheFullHeightAnchorUntilTheOverlayWouldHideTheLyric() {
        for (height in listOf(530, 780)) {
            val plan = PortraitPlayerPlan(320.dp, height.dp, false, 56.dp)
            val viewport = plan.contentHeight - 72.dp - 8.dp
            val shown = lyricViewportPadding(viewport, plan.lyricInsets(false))
            val hidden = lyricViewportPadding(viewport, plan.lyricInsets(true))
            val safeHeight = viewport - plan.metrics.overlayHeight
            val y = shown.calculateTopPadding()
            if (height == 780) assertEquals(viewport.value * .36f, y.value, .01f)
            else assertTrue(y < safeHeight * .8f && y > safeHeight * .5f)
            assertEquals(y, hidden.calculateTopPadding())
        }
    }

    @Test
    fun headerPreservesItsSingleRowHeightAtNarrowWidthsAndLargeFontSizes() {
        val wide = PlayerMetadataPlan(360.dp, 56.dp, 20.dp, 3)
        val narrow = PlayerMetadataPlan(240.dp, 56.dp, 20.dp, 3)
        val scaled = PlayerMetadataPlan(360.dp, 100.dp, 36.dp, 3)

        assertEquals(8.dp, wide.actionGap)
        assertEquals(4.dp, narrow.actionGap)
        assertEquals(56.dp, narrow.height)
        assertEquals(100.dp, scaled.height)
    }

    @Test
    fun compactLyricsHeaderReclaimsWidthFromTheThumbnailAndSpacing() {
        val wide = PlayerMetadataPlan(360.dp, 56.dp, 20.dp, 3, hasArtwork = true)
        val compact = PlayerMetadataPlan(320.dp, 56.dp, 20.dp, 3, hasArtwork = true)
        val twoActions = PlayerMetadataPlan(320.dp, 56.dp, 20.dp, 2, hasArtwork = true)

        assertEquals(72.dp, wide.artworkSize)
        assertEquals(48.dp, compact.artworkSize)
        assertEquals(120.dp, 320.dp - compact.artworkSize - compact.artworkGap -
            (PlayerMetadataPlan.ActionSize + compact.actionGap) * 3)
        assertEquals(72.dp, compact.height)
        assertEquals(72.dp, twoActions.artworkSize)
    }

    @Test
    fun favoriteAndMoreLeaveSpaceForTheTitleWithoutAThirdButton() {
        val actions = PlayerMetadataPlan.TrackActionCount
        val header = PlayerMetadataPlan(320.dp, 56.dp, 20.dp, actions, hasArtwork = true)
        assertEquals(2, actions)
        assertEquals(72.dp, header.artworkSize)
        assertEquals(8.dp, header.actionGap)
        assertEquals(132.dp, 320.dp - header.artworkSize - header.artworkGap -
            (PlayerMetadataPlan.ActionSize + header.actionGap) * actions)
    }

    @Test
    fun favoriteAccessibilityDistinguishesUnknownAndUnliked() {
        assertEquals("收藏状态未知", favoriteDescription(null, local = false))
        assertEquals("未收藏", favoriteDescription(false, local = false))
        assertEquals("已收藏到「我喜欢」", favoriteDescription(true, local = false))
        assertEquals("已收藏到本地", favoriteDescription(true, local = true))
    }

    @Test
    fun shortLandscapeKeepsTheHeaderWhenTheCoverShrinks() {
        val layout = PhoneLandscapePlayerPlan(680.dp, 260.dp)
        val preferred = PlayerMetadataPlan(layout.maxMetadataWidth, 56.dp, 17.dp, 3)
        val metadataWidth = layout.metadataWidth(preferred.preferredWidth)
        assertTrue(metadataWidth > layout.coverSize)
        assertTrue(metadataWidth <= layout.leftWidth)
        assertEquals(preferred.preferredWidth, metadataWidth)
    }
}
