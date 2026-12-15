package org.feoearth.coda

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.zIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerCoverOverlayTest {
    private val mini = CoverPose(Rect(20f, 700f, 60f, 740f), 6f)
    private val large = CoverPose(Rect(50f, 140f, 350f, 440f), 12f, 26f)
    private val panel = CoverPose(Rect(24f, 72f, 84f, 132f), 12f)

    @Test
    fun theThreeEndpointsKeepTheirExactSizeAndRadius() {
        assertEquals(mini, playerCoverPose(mini, large, panel, 0f, .8f))
        assertEquals(large, playerCoverPose(mini, large, panel, 1f, 0f))
        assertEquals(panel, playerCoverPose(mini, large, panel, 1f, 1f))
    }

    @Test
    fun aPanelReversalDuringDismissalUsesBothLiveProgressValues() {
        val first = playerCoverPose(mini, large, panel, .5f, .5f)!!
        assertEquals(Rect(28.5f, 403f, 138.5f, 513f), first.bounds)
        assertEquals(9f, first.radius, 0f)
        assertEquals(6.5f, first.shadow, 0f)
        val reversed = listOf(.44f, .4f, .44f, .5f).map {
            playerCoverPose(mini, large, panel, it, it)
        }
        assertEquals(first, reversed.last())
    }

    @Test
    fun theSingleArtworkStaysAboveThePresentationAfterComposeReleasesItsOverlay() {
        // The ordinary drawing order applies to the mini and both full-player endpoints.
        assertEquals(Modifier.zIndex(2f), with(PlayerDrawLayer.Artwork) { Modifier.playerLayer() })
        assertTrue(PlayerDrawLayer.Artwork.depth > PlayerDrawLayer.Presentation.depth)
        assertTrue(PlayerDrawLayer.Toast.depth > PlayerDrawLayer.Artwork.depth)
        assertEquals(large, playerCoverPose(mini, large, panel, 1f, 0f))
        assertEquals(panel, playerCoverPose(mini, large, panel, 1f, 1f))
        assertEquals(mini, playerCoverPose(mini, large, panel, 0f, 1f))
    }

    @Test
    fun aMissingDockOrFullAnchorNeverPaintsTheOppositeEndAfterSettling() {
        assertNull(playerCoverPose(null, large, panel, 0f, 0f))
        assertNull(playerCoverPose(mini, null, null, 1f, 0f))
        assertEquals(large, playerCoverPose(null, large, panel, .99f, 0f))
        assertEquals(mini, playerCoverPose(mini, large, panel, 0f, 0f))
    }

    @Test
    fun firstLayoutAndSplitWindowFallbackDoNotInventBounds() {
        assertNull(playerCoverPose(null, null, null, .5f, .4f))
        assertEquals(mini, playerCoverPose(mini, null, null, .3f, 1f))
        assertEquals(panel, playerCoverPose(null, null, panel, 1f, 0f))
        assertEquals(panel, playerCoverPose(null, large, panel, 1f, 1f))
    }
}
