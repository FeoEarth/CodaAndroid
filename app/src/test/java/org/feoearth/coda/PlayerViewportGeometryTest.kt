package org.feoearth.coda

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerViewportGeometryTest {
    @Test
    fun viewportTransform_matchesShellEdgesAcrossLandscapeAndTabletTransitions() {
        val scenarios = listOf(
            // Phone landscape: 852x393 full screen from 360x52 LandscapeChromeBar mini player
            Size(852f, 393f) to Rect(246f, 329f, 606f, 381f),
            // Tablet landscape: 1280x800 full screen from 860x64 TabletPlayerDock
            Size(1280f, 800f) to Rect(360f, 726f, 1220f, 790f),
            // Tablet portrait: 800x1280 full screen from 520x64 TabletPlayerDock
            Size(800f, 1280f) to Rect(260f, 1206f, 780f, 1270f),
        )

        for ((viewport, dock) in scenarios) {
            for (step in 0..20) {
                val open = step / 20f
                val shellW = dock.width + (viewport.width - dock.width) * open
                val shellH = dock.height + (viewport.height - dock.height) * open
                val t = playerViewportTransform(Size(shellW, shellH), viewport)

                val scaledLeft = t.translationX
                val scaledRight = t.translationX + viewport.width * t.scale
                val scaledCenterY = t.translationY + (viewport.height * t.scale) / 2f

                assertEquals("Left edge must align with shell left", 0f, scaledLeft, 0.01f)
                assertEquals("Right edge must align with shell right (zero gap)", shellW, scaledRight, 0.01f)
                assertEquals("Vertical center must align with shell center", shellH / 2f, scaledCenterY, 0.01f)
            }
        }
    }

    @Test
    fun viewportTransform_eliminatesRightEdgeGapWhenSharedBoundsDivergesFromZoomPose() {
        val viewport = Size(1280f, 800f)
        val dock = Rect(360f, 726f, 1220f, 790f)
        val open = 0.5f

        // Simulate sharedBounds being 42px wider than playerZoomPose's independent estimate.
        val pose = playerZoomPose(open, viewport, dock)
        val divergedShellW = viewport.width * pose.scale + 42f
        val divergedShellH = dock.height + (viewport.height - dock.height) * open

        // Old independent pose left a 42px right-edge gap; shell-derived transform has 0px gap.
        val t = playerViewportTransform(Size(divergedShellW, divergedShellH), viewport)
        val scaledRight = t.translationX + viewport.width * t.scale
        assertEquals(divergedShellW, scaledRight, 0.01f)
        assertEquals(0f, t.translationX, 0.01f)
    }

    @Test
    fun cachedArtworkCoversTheChangingShellWithoutDistortingItsAspectRatio() {
        val viewport = Size(320f, 720f)
        val wide = playerViewportTransform(Size(304f, 360f), viewport)
        assertEquals(.95f, wide.scale, .00001f)
        assertEquals(0f, wide.translationX, .001f)
        assertEquals(-162f, wide.translationY, .001f)
        val tall = playerViewportTransform(Size(150f, 540f), viewport)
        assertEquals(.75f, tall.scale, .00001f)
        assertEquals(-45f, tall.translationX, .001f)
        assertEquals(0f, tall.translationY, .001f)
    }

    @Test
    fun viewportTransform_identityAtRestAndSafeOnZeroBounds() {
        val full = Size(1000f, 600f)
        val identity = playerViewportTransform(full, full)
        assertEquals(1f, identity.scale, 0.0001f)
        assertEquals(0f, identity.translationX, 0.0001f)
        assertEquals(0f, identity.translationY, 0.0001f)

        val zero = playerViewportTransform(Size.Zero, full)
        assertEquals(1f, zero.scale, 0.0001f)
        assertEquals(0f, zero.translationX, 0.0001f)
        assertEquals(0f, zero.translationY, 0.0001f)
    }
}
