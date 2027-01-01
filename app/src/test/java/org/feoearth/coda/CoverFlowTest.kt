// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

private class QueuedCoroutineDispatcher : CoroutineDispatcher() {
    private val pending = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        pending.addLast(block)
    }

    fun runCurrent() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }
}

class CoverFlowTest {
    @Test fun tvStageKeepsTheFlipAndTwoCaptionLinesBelowNavigation() {
        for ((width, height) in listOf(576 to 324, 640 to 360, 900 to 506, 960 to 540, 1280 to 720)) {
            for (scale in listOf(1f, 1.3f, 1.8f)) {
                val caption = 21f + 40f * scale
                val header = 20 + (if (width < 740) 44 else 52) + 8
                val stage = CoverFlowGeometry.forViewport(width.toFloat(), (height - header).toFloat(),
                    bottomInsetPx = 32f, wide = true, captionSpacePx = caption)
                assertTrue(stage.side > 0f)
                assertTrue(stage.centerY - stage.side * .56f >= 0f)
                assertTrue(stage.centerY + stage.side * .56f + caption <= stage.heightPx)
            }
        }
    }

    @Test
    fun navigationCoordinator_reversesDuringEarlyDestinationWait() {
        val origin = CoverFlowPage.Playlists
        val target = CoverFlowPage.Albums
        val coordinator = CoverFlowNavigationCoordinator()
        val forward = CoverFlowNavigationIntent(target, CoverFlowTransitionMode.Flip, forward = true)
        val backward = CoverFlowNavigationIntent(origin, CoverFlowTransitionMode.Flip, forward = false)

        assertEquals(CoverFlowNavigationDecision.Start, coordinator.request(origin, forward))
        coordinator.markNavigated()
        // The destination query may still be below its 400ms waiting threshold; reversal is accepted.
        assertEquals(CoverFlowNavigationDecision.Reverse, coordinator.request(target, backward))
        assertEquals(origin, coordinator.active?.origin)
        assertTrue(coordinator.active?.reversing == true)
        assertTrue(coordinator.active?.navigated == true)
        assertNull(coordinator.finish())
        assertNull(coordinator.active)
    }

    @Test
    fun navigationCoordinator_coalescesToLatestTargetAndCancelsStaleQueue() {
        val origin = CoverFlowPage.Playlists
        val target = CoverFlowPage.Albums
        val firstQueued = CoverFlowPage.Songs(PhoneDestination(PhoneTab.Library, page = PhonePage.Downloads))
        val latestQueued = CoverFlowPage.Songs(PhoneDestination(PhoneTab.Library, page = PhonePage.Cloud))
        val active = CoverFlowNavigationIntent(target, CoverFlowTransitionMode.Flip, forward = true)
        val coordinator = CoverFlowNavigationCoordinator()

        assertEquals(CoverFlowNavigationDecision.Start, coordinator.request(origin, active))
        assertEquals(
            CoverFlowNavigationDecision.Queued,
            coordinator.request(origin, CoverFlowNavigationIntent(firstQueued, CoverFlowTransitionMode.Slide, true)),
        )
        assertEquals(
            CoverFlowNavigationDecision.Queued,
            coordinator.request(origin, CoverFlowNavigationIntent(latestQueued, CoverFlowTransitionMode.Slide, false)),
        )
        assertEquals(latestQueued, coordinator.finish()?.target)

        coordinator.request(origin, active)
        coordinator.request(origin, CoverFlowNavigationIntent(firstQueued, CoverFlowTransitionMode.Slide, true))
        assertEquals(CoverFlowNavigationDecision.AlreadyActive, coordinator.request(origin, active))
        assertNull("A duplicate active target cancels the stale queued page", coordinator.finish())
    }

    @Test
    fun transitionProgress_reverseTargetsOriginFromCurrentSnapshot() {
        val current = CoverFlowTransitionProgress(
            flip = 0.31f,
            leave = 0.68f,
            arrive = 0.24f,
            blend = 0.53f,
            captionAlpha = 0.42f,
            slide = 0.71f,
            overlayAlpha = 0.62f,
        )

        val flipOrigin = current.atOrigin(CoverFlowTransitionMode.Flip)
        assertEquals(0.31f, current.flip, 0f)
        assertEquals(0f, flipOrigin.flip, 0f)
        assertEquals(0f, flipOrigin.leave, 0f)
        assertEquals(0f, flipOrigin.arrive, 0f)
        assertEquals(0f, flipOrigin.blend, 0f)
        assertEquals(1f, flipOrigin.captionAlpha, 0f)
        assertEquals(1f, flipOrigin.overlayAlpha, 0f)

        val slideOrigin = current.atOrigin(CoverFlowTransitionMode.Slide)
        assertEquals(0.71f, current.slide, 0f)
        assertEquals(0f, slideOrigin.slide, 0f)
        assertEquals(1f, slideOrigin.overlayAlpha, 0f)
    }

    @Test
    fun flipState_reverseBeforeOverlayActivationCancelsPendingInitializer() = runBlocking {
        val dispatcher = QueuedCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val state = CoverFlowFlipState(scope)

        state.beginSlide(emptyList(), 0, forward = true)
        assertEquals(CoverFlowTransitionMode.None, state.mode)
        state.reverseToStart()
        dispatcher.runCurrent()

        assertEquals(CoverFlowTransitionMode.None, state.mode)
        assertTrue(state.outgoingRow.isEmpty())
        scope.cancel()
    }

    @Test
    fun viewportGeometry_sharesStageAndReflectionPivotAcrossOverlays() {
        val geometry = CoverFlowGeometry.forViewport(
            widthPx = 1200f,
            heightPx = 800f,
            bottomInsetPx = 72f,
            density = 3f,
        )
        val direct = CoverFlowGeometry(widthPx = 1200f, heightPx = 728f, density = 3f)

        assertEquals(direct, geometry)
        assertEquals(728f, geometry.heightPx, 0.001f)
        assertEquals(
            geometry.side + 3f + geometry.side * CoverFlowGeometry.REFLECTION_RATIO,
            geometry.cardHeight,
            0.001f,
        )
        assertEquals((geometry.side / 2f) / geometry.cardHeight, geometry.pivotY, 0.0001f)
        assertEquals(geometry.pivotY, direct.pivotY, 0.0001f)
    }

    @Test
    fun viewportGeometry_centersCoverAndCaptionOnSafeAreaWithAsymmetricHorizontalInsets() {
        val scenarios = listOf(
            Triple(1200f, 96f, 12f),
            Triple(1200f, 8f, 104f),
            Triple(852f, 72f, 0f),
        )

        for ((widthPx, leftInsetPx, rightInsetPx) in scenarios) {
            val contentWidthPx = widthPx - leftInsetPx - rightInsetPx
            val geometry = CoverFlowGeometry.forViewport(
                widthPx = widthPx,
                heightPx = 800f,
                bottomInsetPx = 72f,
                density = 3f,
                leftInsetPx = leftInsetPx,
                rightInsetPx = rightInsetPx,
            )

            assertEquals(contentWidthPx, geometry.contentWidthPx, 0.001f)
            assertEquals((leftInsetPx - rightInsetPx) / 2f, geometry.centerOffsetX, 0.001f)
            for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                val startInsetPx = if (layoutDirection == LayoutDirection.Ltr) leftInsetPx else rightInsetPx
                val endInsetPx = if (layoutDirection == LayoutDirection.Ltr) rightInsetPx else leftInsetPx
                val physicalLeftInsetPx = if (layoutDirection == LayoutDirection.Ltr) startInsetPx else endInsetPx
                val titleCenterX = physicalLeftInsetPx + (widthPx - startInsetPx - endInsetPx) / 2f

                assertEquals("Centered cover must use the inset-safe center ($layoutDirection)", titleCenterX, geometry.centerX, 0.001f)
                // Live, flip, slide, and exit captions use absoluteOffset, so physical inset offsets do not reverse.
                assertEquals("Caption must preserve the physical offset ($layoutDirection)", titleCenterX, widthPx / 2f + geometry.centerOffsetX, 0.001f)
                if (layoutDirection == LayoutDirection.Rtl) {
                    val relativeOffsetCenterX = widthPx / 2f - geometry.centerOffsetX
                    assertTrue("A logical offset would reverse this asymmetric physical inset", relativeOffsetCenterX != titleCenterX)
                }
            }
        }
    }

    @Test
    fun viewportGeometry_clampsCoverSideToVeryNarrowSafeWidth() {
        val narrow = CoverFlowGeometry.forViewport(
            widthPx = 120f,
            heightPx = 700f,
            bottomInsetPx = 20f,
            density = 3f,
            leftInsetPx = 55f,
            rightInsetPx = 50f,
        )
        assertEquals(15f, narrow.contentWidthPx, 0.001f)
        assertEquals(narrow.contentWidthPx, narrow.side, 0.001f)
        assertTrue(narrow.side <= narrow.contentWidthPx)
        assertTrue(narrow.dragStep > 0f)

        val noSafeWidth = CoverFlowGeometry.forViewport(
            widthPx = 100f,
            heightPx = 700f,
            bottomInsetPx = 20f,
            density = 3f,
            leftInsetPx = 50f,
            rightInsetPx = 50f,
        )
        assertEquals(0f, noSafeWidth.contentWidthPx, 0.001f)
        assertEquals(0f, noSafeWidth.side, 0.001f)
        assertTrue(noSafeWidth.reach >= 2)
        assertEquals(1f, noSafeWidth.dragStep, 0.001f)
    }

    @Test
    fun captionBlend_isContinuousAtBoundariesInBothDirections() {
        assertNull(coverFlowCaptionBlend(0f, 0))
        assertEquals(CoverFlowCaptionBlend(0, 0, 0f), coverFlowCaptionBlend(-4f, 1))
        assertEquals(CoverFlowCaptionBlend(0, 1, 0f), coverFlowCaptionBlend(0f, 3))
        assertEquals(CoverFlowCaptionBlend(0, 1, 0.25f), coverFlowCaptionBlend(0.25f, 3))
        assertEquals(CoverFlowCaptionBlend(2, 2, 0f), coverFlowCaptionBlend(9f, 3))

        // The same caption keeps the same opacity on either side of an integer index.
        val movingForward = coverFlowCaptionBlend(1.001f, 3)!!
        val movingBackward = coverFlowCaptionBlend(0.999f, 3)!!
        val trackOneBefore = 1f - movingForward.progress // fromIndex = 1
        val trackOneAfter = movingBackward.progress // toIndex = 1
        assertEquals(trackOneBefore, trackOneAfter, 0.003f)

        val reverseStart = coverFlowCaptionBlend(1.75f, 3)!!
        val reverseEnd = coverFlowCaptionBlend(1.25f, 3)!!
        assertEquals(reverseStart.fromIndex, reverseEnd.fromIndex)
        assertEquals(reverseStart.toIndex, reverseEnd.toIndex)
        assertTrue(reverseStart.progress > reverseEnd.progress)
    }

    @Test
    fun focusIndex_restoresPerPageFocusAndPreservesSelectionAcrossRefreshes() {
        val items = listOf("a", "b", "c").mapIndexed { index, id ->
            val entry = CatalogEntry(index.toLong(), id, "", null, CatalogKind.Playlists, MusicProvider.Netease)
            CoverFlowItem(id, null, id, "", emptyList(), CoverFlowTarget.Playlist(entry))
        }

        assertEquals(1, coverFlowFocusIndex(items, "b", "c", previousIndex = 2, restoreInitial = true))
        assertEquals(2, coverFlowFocusIndex(items, "b", "c", previousIndex = 1, restoreInitial = false))
        assertEquals(1, coverFlowFocusIndex(items, "b", "missing", previousIndex = 1, restoreInitial = false))
        assertEquals(0, coverFlowFocusIndex(items, "missing", "c", previousIndex = 2, restoreInitial = true))
        assertEquals(0, coverFlowFocusIndex(emptyList(), "b", "c", previousIndex = 2, restoreInitial = true))
    }

    @Test
    fun geometry_matchesCoda015Formulas() {
        val g = CoverFlowGeometry(widthPx = 844f, heightPx = 390f, density = 1f)
        // min(390 * 0.66 = 257.4, 844 * 0.46 = 388.24) = 257.4
        assertEquals(257.4f, g.side, 0.01f)
        assertEquals(422f, g.centerX, 0.01f)
        assertEquals(390f * 0.46f, g.centerY, 0.01f)
        assertEquals(g.side * 0.42f, g.dragStep, 0.01f)
        assertTrue(g.reach >= 2)

        assertEquals(0f, g.x(0f), 0.001f)
        assertEquals(0.62f * g.side, g.x(1f), 0.01f)
        assertEquals(-0.62f * g.side, g.x(-1f), 0.01f)
        assertEquals((0.62f + 0.25f) * g.side, g.x(2f), 0.01f)

        assertEquals(0f, g.dimming(0f), 0.001f)
        assertEquals(0.16f, g.dimming(1f), 0.001f)
        assertEquals(0.21f, g.dimming(2f), 0.001f)
        assertEquals(0.6f, g.dimming(20f), 0.001f)

        assertEquals(0f, g.spread(0f, 1f), 0.001f)
        assertEquals(0.7f * g.side, g.spread(1f, 1f), 0.01f)
        assertEquals(-0.7f * g.side, g.spread(-3f, 1f), 0.01f)
    }

    @Test
    fun geometryPose_turnsInwardAndMatchesRenderNodeFocalLength() {
        val g1 = CoverFlowGeometry(widthPx = 900f, heightPx = 420f, density = 1f)
        val center = g1.pose(0f)
        assertEquals(0f, center.rotationY, 0.01f)
        assertEquals(1f, center.scale, 0.001f)
        // RenderNode focal length D_px = 72 * cameraDistance must equal side / 0.24
        assertEquals(g1.side / 0.24f, center.cameraDistance * 72f, 0.5f)

        // Right-side cover rotates -66° (HWUI rotateY(-(-66°)) -> left edge recedes, right edge taller)
        val right = g1.pose(1f)
        assertEquals(-66f, right.rotationY, 0.01f)
        assertEquals(0.9f, right.scale, 0.001f)

        // Left-side cover rotates +66° (HWUI rotateY(-66°) -> right edge recedes, left edge taller)
        val left = g1.pose(-1f)
        assertEquals(66f, left.rotationY, 0.01f)
        assertEquals(0.9f, left.scale, 0.001f)

        val edgeOn = g1.pose(0f, flip = 1f)
        assertEquals(90f, edgeOn.rotationY, 0.01f)
        assertEquals(1.12f, edgeOn.scale, 0.001f)

        val back = g1.pose(0f, flip = 2f)
        assertEquals(180f, back.rotationY, 0.01f)
        assertEquals(1f, back.scale, 0.001f)

        // On a 3x phone (same dp, 3x px), D_px = 72 * cameraDistance must scale 3x with sidePx
        val g3 = CoverFlowGeometry(widthPx = 2700f, heightPx = 1260f, density = 3f)
        assertEquals(g3.side / 0.24f, g3.pose(0f).cameraDistance * 72f, 1.0f)
        assertEquals(g1.pose(0f).cameraDistance * 3f, g3.pose(0f).cameraDistance, 0.05f)
    }

    @Test
    fun visibleRange_clampsToBounds() {
        val g = CoverFlowGeometry(widthPx = 844f, heightPx = 390f, density = 1f)
        assertTrue(g.visibleRange(0f, 0).isEmpty())
        val start = g.visibleRange(0f, 50)
        assertEquals(0, start.first)
        assertEquals(g.reach, start.last)
        val end = g.visibleRange(49f, 50)
        assertEquals(49 - g.reach, end.first)
        assertEquals(49, end.last)
    }

    @Test
    fun ticker_enforcesHysteresisThreshold() {
        val ticker = CoverFlowTicker(0)
        assertFalse(ticker.passes(0.50f, 10))
        assertFalse(ticker.passes(0.55f, 10))
        assertTrue(ticker.passes(0.56f, 10))
        assertEquals(1, ticker.index)
        assertFalse(ticker.passes(0.60f, 10))
        assertFalse(ticker.passes(1.40f, 10))
        assertTrue(ticker.passes(1.60f, 10))
        assertEquals(2, ticker.index)
    }

    @Test
    fun physics_rubberBandCoastSpringAndFlipEasing() {
        assertEquals(2f, CoverFlowPhysics.rubberBand(2f, 5), 0.001f)
        assertEquals(-0.5f, CoverFlowPhysics.rubberBand(-2f, 5), 0.001f)
        assertEquals(4.5f, CoverFlowPhysics.rubberBand(6f, 5), 0.001f)

        assertEquals(3f, CoverFlowPhysics.settleTarget(1f, 10f, 10), 0.001f)
        assertEquals(2f, CoverFlowPhysics.settleTarget(4f, -10f, 10), 0.001f)
        assertEquals(0f, CoverFlowPhysics.settleTarget(1f, -50f, 10), 0.001f)
        assertEquals(9f, CoverFlowPhysics.settleTarget(8f, 50f, 10), 0.001f)
        assertEquals(0f, CoverFlowPhysics.settleTarget(-0.5f, 0f, 10), 0.001f)

        assertEquals(100f, CoverFlowPhysics.springStiffness(2f), 0.001f)
        assertEquals(49f, CoverFlowPhysics.springStiffness(6f), 0.001f)

        assertEquals(0f, CoverFlowPhysics.flipEased(0f), 0.001f)
        assertEquals(0.5f, CoverFlowPhysics.flipEased(0.4f), 0.001f)
        assertEquals(1f, CoverFlowPhysics.flipEased(1f), 0.001f)
        var prev = -1f
        for (i in 0..20) {
            val v = CoverFlowPhysics.flipEased(i / 20f)
            assertTrue(v > prev)
            prev = v
        }
    }

    @Test
    fun pageResolutionAndShortcuts_matchNavigationHierarchy() {
        assertNull(coverFlowPageFor(PhoneDestination(PhoneTab.Home)))
        assertNull(coverFlowPageFor(PhoneDestination(PhoneTab.Explore)))
        assertEquals(CoverFlowPage.Playlists, coverFlowPageFor(PhoneDestination(PhoneTab.Library)))
        assertEquals(CoverFlowPage.Albums, coverFlowPageFor(PhoneDestination(PhoneTab.Library, page = PhonePage.Collections)))
        assertEquals(CoverFlowPage.Albums, coverFlowPageFor(PhoneDestination(PhoneTab.Library, page = PhonePage.SavedAlbums)))

        val playlist = CatalogEntry(10L, "My Playlist", "", null, CatalogKind.Playlists, MusicProvider.Netease)
        val playlistDest = PhoneDestination(PhoneTab.Library, collection = playlist)
        assertEquals(CoverFlowPage.Songs(playlistDest), coverFlowPageFor(playlistDest))

        val artist = CatalogEntry(20L, "Artist", "", null, CatalogKind.Artists, MusicProvider.Netease)
        assertNull(coverFlowPageFor(PhoneDestination(PhoneTab.Library, collection = artist)))

        assertEquals(LandscapeShortcut.Library, landscapeShortcutFor(PhoneDestination(PhoneTab.Library)))
        assertEquals(LandscapeShortcut.Cloud, landscapeShortcutFor(PhoneDestination(PhoneTab.Library, page = PhonePage.Cloud)))
        assertEquals(LandscapeShortcut.Recents, landscapeShortcutFor(PhoneDestination(PhoneTab.Library, page = PhonePage.OnlineHistory)))
        assertEquals(LandscapeShortcut.Downloads, landscapeShortcutFor(PhoneDestination(PhoneTab.Library, page = PhonePage.Downloads)))
        assertEquals(LandscapeShortcut.Collections, landscapeShortcutFor(PhoneDestination(PhoneTab.Library, page = PhonePage.Collections)))
        assertNull(landscapeShortcutFor(playlistDest))
    }

    @Test
    fun itemBuilders_rankPlaylistsAndDisambiguateDuplicateSongs() {
        val saved = CatalogEntry(1L, "Saved", "", null, CatalogKind.Playlists, MusicProvider.Netease, owned = false, likedList = false)
        val owned = CatalogEntry(2L, "Owned", "", null, CatalogKind.Playlists, MusicProvider.Netease, owned = true, likedList = false)
        val liked = CatalogEntry(3L, "Liked", "", null, CatalogKind.Playlists, MusicProvider.Netease, owned = true, likedList = true)
        val built = CoverFlowItemBuilders.playlists(listOf(saved, owned, liked))
        assertEquals(listOf("Liked", "Owned", "Saved"), built.map { it.title })

        val t1 = Track("100", "Song A", "Artist A", artwork = null)
        val t2 = Track("100", "Song A", "Artist A", artwork = "https://example.com/a.jpg")
        val songs = CoverFlowItemBuilders.songs(listOf(t1, t2), fallbackCover = "https://example.com/fallback.jpg")
        assertEquals(listOf("100", "100#1"), songs.map { it.id })
        assertEquals("https://example.com/fallback.jpg", songs[0].artwork)
        assertEquals("https://example.com/a.jpg", songs[1].artwork)
    }

    @Test
    fun zIndex_matchesContinuousDistanceOrderAcrossDragSweep() {
        val count = 10
        var step = -4
        while (step <= 94) {
            val pos = step / 10f
            val center = pos.roundToInt().coerceIn(0, count - 1)
            for (i in 0 until count) {
                if (i != center) {
                    assertTrue(
                        "Center $center must sit above $i at pos=$pos",
                        coverFlowZIndex(center, center) > coverFlowZIndex(i, center),
                    )
                }
            }
            for (i in center until count - 1) {
                assertTrue(
                    "Right cover $i must sit above ${i + 1} at pos=$pos",
                    coverFlowZIndex(i, center) > coverFlowZIndex(i + 1, center),
                )
            }
            for (i in center downTo 1) {
                assertTrue(
                    "Left cover $i must sit above ${i - 1} at pos=$pos",
                    coverFlowZIndex(i, center) > coverFlowZIndex(i - 1, center),
                )
            }
            step++
        }
    }

    @Test
    fun artworkSpec_unifiedKeysAndCenterOutPriority() {
        val remoteA = CoverFlowArtworkSpec.resolve("http://p1.music.126.net/abc.jpg", null)
        val remoteB = CoverFlowArtworkSpec.resolve("http://p1.music.126.net/abc.jpg", null)
        assertEquals(remoteA.cacheKey, remoteB.cacheKey)
        assertTrue(remoteA.cacheKey.contains("768"))

        val offlineFile = java.io.File("/tmp/coda_art_123.jpg")
        val offline = CoverFlowArtworkSpec.resolve("http://p1.music.126.net/abc.jpg", offlineFile)
        assertTrue(offline.cacheKey.startsWith("coda:coverflow:file:"))
        assertEquals(offlineFile, offline.data)

        val tracks = (0 until 10).map { i ->
            Track("$i", "T$i", "A", artwork = if (i == 6) "https://art/5.jpg" else "https://art/$i.jpg")
        }
        val items = CoverFlowItemBuilders.songs(tracks)
        val window = CoverFlowArtworkSpec.prioritizedWindow(items, centerIndex = 5, behind = 2, ahead = 2)
        val hidden = CoverFlowArtworkSpec.prioritizedWindow(items, centerIndex = 5, behind = 2, ahead = 2, visible = 4..5)
        assertEquals(listOf("https://art/7.jpg", "https://art/3.jpg"), hidden)
        // center=5, right=6 (duplicate of 5 -> skipped), left=4, right=7, left=3
        assertEquals(
            listOf("https://art/5.jpg", "https://art/4.jpg", "https://art/7.jpg", "https://art/3.jpg"),
            window,
        )
    }

    @Test
    fun prefetchQueue_deduplicatesSkipsCachedCancelsStaleAndBoundsConcurrency() = kotlinx.coroutines.runBlocking {
        val cached = mutableSetOf("k0")
        val started = mutableListOf<String>()
        val startedTargets = mutableListOf<Pair<String, String>>()
        val cancelled = mutableListOf<String>()
        var currentConcurrent = 0
        var maxObservedConcurrent = 0
        val gates = mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<Unit>>()

        val queue = CoverFlowPrefetchQueue(
            scope = this,
            maxConcurrency = 3,
            isCached = { it in cached },
            load = { target ->
                val raw = target.data as String
                started += raw
                startedTargets += target.cacheKey to raw
                currentConcurrent++
                if (currentConcurrent > maxObservedConcurrent) maxObservedConcurrent = currentConcurrent
                try {
                    gates.getOrPut(raw) { kotlinx.coroutines.CompletableDeferred() }.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled += raw
                    throw e
                } finally {
                    currentConcurrent--
                }
            },
        )

        val batch1 = (0 until 8).map { i -> CoverFlowArtworkTarget("raw$i", "k$i") }
        queue.updateWindow(batch1)
        // Re-requesting the same window must not duplicate any active jobs.
        queue.updateWindow(batch1)
        kotlinx.coroutines.yield()

        // k0 was already cached; at most 3 permits active concurrently.
        assertFalse("raw0" in started)
        assertEquals(3, maxObservedConcurrent)
        assertEquals(3, started.size)
        assertTrue(startedTargets.all { (key, raw) -> key == "k${raw.removePrefix("raw")}" })

        // Move window so k1..k3 become stale and must be cancelled.
        val batch2 = (6 until 10).map { i -> CoverFlowArtworkTarget("raw$i", "k$i") }
        queue.updateWindow(batch2)
        kotlinx.coroutines.yield()

        assertTrue(cancelled.containsAll(listOf("raw1", "raw2", "raw3")))
        assertTrue(maxObservedConcurrent <= 3)

        // Release remaining gates so runBlocking completes cleanly.
        gates.values.forEach { it.complete(Unit) }
        queue.cancelAll()
    }

    @Test
    fun prefetchQueue_immediateCompletionCanCancelAnEntireWindow() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Dispatchers.Unconfined)
        val started = mutableListOf<String>()
        val queue = CoverFlowPrefetchQueue(scope, maxConcurrency = 1, isCached = { false }) {
            started += it.cacheKey
            kotlinx.coroutines.awaitCancellation()
        }
        val batch = List(8) { CoverFlowArtworkTarget("art$it", "k$it") }
        queue.updateWindow(batch)
        queue.updateWindow(batch.takeLast(2))
        assertEquals(2, queue.activeCount)
        queue.cancelAll()
        assertEquals(0, queue.activeCount)
        assertEquals(listOf("k0", "k6"), started)
    }

    @Test
    fun focusStore_roundTripsAcrossSaver() {
        val original = CoverFlowFocusStore()
        original.focusedAlbumId = "Netease:album:42:"
        original.set(CoverFlowPage.Playlists, "Netease:99:")
        original.setByKey("section:Netease:CreatedPlaylists", "Netease:77:")

        val saved = with(CoverFlowFocusStore.Saver) {
            val scope = androidx.compose.runtime.saveable.SaverScope { true }
            scope.save(original)
        }
        val restored = CoverFlowFocusStore.Saver.restore(saved!!)!!
        assertEquals("Netease:album:42:", restored.focusedAlbumId)
        assertEquals("Netease:99:", restored.get(CoverFlowPage.Playlists))
        assertEquals("Netease:77:", restored.getByKey("section:Netease:CreatedPlaylists"))
    }

    @Test
    fun displayedDark_ignoresHiddenCollectionSchemeWhileCoverFlowIsVisible() {
        // Light system theme + dark artwork CollectionScreen hidden underneath Cover Flow -> stays Light.
        assertFalse(resolvedDisplayedDark(systemDark = false, showSettings = false, coverFlowVisible = true, detailDark = true))
        // Dark system theme + light artwork CollectionScreen hidden underneath Cover Flow -> stays Dark.
        assertTrue(resolvedDisplayedDark(systemDark = true, showSettings = false, coverFlowVisible = true, detailDark = false))
        // Ordinary portrait/tablet collection page (Cover Flow not visible) -> honors CollectionScreen theme.
        assertTrue(resolvedDisplayedDark(systemDark = false, showSettings = false, coverFlowVisible = false, detailDark = true))
        assertFalse(resolvedDisplayedDark(systemDark = true, showSettings = false, coverFlowVisible = false, detailDark = false))
        // Settings always follows system theme.
        assertFalse(resolvedDisplayedDark(systemDark = false, showSettings = true, coverFlowVisible = false, detailDark = true))
    }

    @Test
    fun underlyingPageTransition_isSuppressedWheneverCoverFlowOwnsTransition() {
        assertFalse(shouldSuppressUnderlyingPageTransition(reducedMotion = false, coverFlowOwnsTransition = false))
        assertTrue(shouldSuppressUnderlyingPageTransition(reducedMotion = false, coverFlowOwnsTransition = true))
        assertTrue(shouldSuppressUnderlyingPageTransition(reducedMotion = true, coverFlowOwnsTransition = false))
    }
}
