package org.feoearth.coda

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassSampleStateTest {
    private val size = IntSize(400, 800)

    @Test
    fun sampleBoundsUnionConsumersAndClipToTheSource() {
        fun bounds(requests: List<Rect>) = glassSampleBounds(requests) { glassConsumerSampleBounds(size, it, 0f) }
        assertEquals(
            IntRect(0, 10, 230, 180),
            bounds(listOf(Rect(-20f, 10f, 80f, 100f), Rect(160f, 120f, 230f, 180f))),
        )
        assertNull(bounds(listOf(Rect(420f, 0f, 500f, 80f))))
    }

    @Test
    fun sourceRecordingUsesTheCropUnlessItsDisplayListIsReusedForTheWholePage() {
        val crop = IntRect(40, 60, 180, 260)

        assertEquals(crop, glassSourceCaptureBounds(size, crop, replayWholeSource = false))
        assertEquals(IntRect(0, 0, size.width, size.height),
            glassSourceCaptureBounds(size, crop, replayWholeSource = true))
        assertEquals(IntRect(0, 0, 140, 200), glassRecordingLocalBounds(crop, crop))
        assertNull(glassRecordingLocalBounds(IntRect(39, 60, 180, 260), crop))
        assertEquals(IntRect(390, 790, 400, 800),
            glassSourceCaptureBounds(size, IntRect(390, 790, 420, 840), replayWholeSource = false))
    }

    @Test
    fun distantConsumersKeepIndependentCompactSamplingWindows() {
        val first = glassConsumerSampleBounds(size, Rect(20f, 40f, 120f, 140f), outsetPx = 12f)
        val second = glassConsumerSampleBounds(size, Rect(280f, 620f, 380f, 720f), outsetPx = 12f)

        assertEquals(IntRect(8, 28, 132, 152), first)
        assertEquals(IntRect(268, 608, 392, 732), second)
        assertTrue(requireNotNull(first).width * first.height + requireNotNull(second).width * second.height <
            size.width * size.height)
    }

    @Test
    fun backdropReplayAcceptsOnlyPositiveAxisAlignedCoordinates() {
        assertEquals(Offset(1f, 1f), glassAxisAlignedScale(
            Offset(100f, 120f), Offset(132f, 120f), Offset(100f, 152f)))
        assertEquals(Offset(2f, 3f), glassAxisAlignedScale(
            Offset(100f, 120f), Offset(164f, 120f), Offset(100f, 216f)))
        assertNull(glassAxisAlignedScale(Offset(0f, 0f), Offset(0f, 32f), Offset(-32f, 0f)))
        assertNull(glassAxisAlignedScale(Offset(0f, 0f), Offset(-32f, 0f), Offset(0f, 32f)))
    }

    @Test
    fun popupRelayoutRetainsOnlyTheLastValidProjection() {
        val projection = GlassProjection()
        val origin = Offset(23f, 62f)
        projection.update(origin, origin + Offset(32f, 0f), origin + Offset(0f, 32f))
        projection.update(Offset.Unspecified, Offset.Unspecified, Offset.Unspecified)
        projection.update(Offset.Zero, Offset.Zero, Offset.Zero)
        assertEquals(origin, projection.origin)
        assertEquals(Offset(1f, 1f), projection.scale)
        projection.update(Offset.Zero, Offset(16f, 0f), Offset(0f, 16f))
        assertEquals(Offset.Zero, projection.origin)
        assertEquals(Offset(.5f, .5f), projection.scale)
        assertEquals(Offset.Unspecified, GlassProjection().origin)
    }

    @Test
    fun displayListReplayIsAllowedOnlyWhenEveryConsumerIsPositionedAndExternal() {
        assertTrue(canReplayGlassCapture(hasLocalConsumers = false, allConsumersPositioned = true))
        assertFalse(canReplayGlassCapture(hasLocalConsumers = true, allConsumersPositioned = true))
        assertFalse(canReplayGlassCapture(hasLocalConsumers = false, allConsumersPositioned = false))
    }

    @Test
    fun recordingGuardRejectsRecursiveCaptureAndCanBeReused() {
        val guard = GlassRecordingGuard()
        var nestedCapture = 0
        var reentrantDraw = 0

        val captured = guard.capture(
            record = {
                assertTrue(guard.isRecording)
                nestedCapture++
                guard.capture(
                    record = { nestedCapture++; true },
                    reentrant = { reentrantDraw++; false },
                )
                true
            },
            reentrant = { reentrantDraw++; false },
        )

        assertTrue(captured)
        assertEquals(1, nestedCapture)
        assertEquals(1, reentrantDraw)
        assertFalse(guard.isRecording)
        assertTrue(guard.capture(record = { true }, reentrant = { false }))
    }

    @Test
    fun recordingGuardOmitsGlassConsumersAndRestoresThemAfterCapture() {
        val guard = GlassRecordingGuard()
        var consumerDraws = 0
        val drawConsumer = { if (guard.allowsGlassConsumers) consumerDraws++ }

        drawConsumer()
        assertEquals(1, consumerDraws)
        guard.capture(
            record = {
                assertTrue(guard.isRecording)
                assertFalse(guard.allowsGlassConsumers)
                drawConsumer()
                true
            },
            reentrant = { false },
        )
        assertEquals(1, consumerDraws)
        assertFalse(guard.isRecording)
        assertTrue(guard.allowsGlassConsumers)

        drawConsumer()
        assertEquals(2, consumerDraws)
    }

    @Test
    fun recordingGuardIsAlwaysReleasedAfterCaptureFailure() {
        val guard = GlassRecordingGuard()

        try {
            guard.capture(
                record = { throw IllegalStateException("recording failure") },
                reentrant = { false },
            )
        } catch (_: IllegalStateException) {
            assertFalse(guard.isRecording)
        }

        assertFalse(guard.isRecording)
        assertTrue(guard.capture(record = { true }, reentrant = { false }))
    }

    @Test
    fun firstSampleInvalidatesAnEmptyDrawAndIdenticalMetadataKeepsItValid() {
        val state = GlassSampleState()
        val source = Any()
        state.bind(source, size)

        ObservedDraw(state).use { draw ->
            assertNull(draw.read())
            state.publish(source, size, 1f)
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)
            assertEquals(1f, requireNotNull(draw.read()).scale, 0f)

            state.publish(source, size, 1f)
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)

            state.publish(source, size, .7f)
            Snapshot.sendApplyNotifications()
            assertEquals(2, draw.invalidations)
            assertEquals(.7f, requireNotNull(draw.read()).scale, 0f)
        }
    }

    @Test
    fun resumedSampleInvalidatesTheDrawEvenWhenItsGeometryIsUnchanged() {
        val state = GlassSampleState()
        val source = Any()
        state.bind(source, size)
        state.publish(source, size, 1f)
        Snapshot.sendApplyNotifications()

        ObservedDraw(state).use { draw ->
            assertTrue(requireNotNull(draw.read()).fresh)
            state.pause(source)
            Snapshot.sendApplyNotifications()
            val retained = requireNotNull(draw.read())
            assertFalse(retained.fresh)
            assertEquals(size, retained.size)
            val whilePaused = draw.invalidations

            state.publish(source, size, 1f)
            Snapshot.sendApplyNotifications()
            assertEquals(whilePaused + 1, draw.invalidations)
            assertTrue(requireNotNull(draw.read()).fresh)
        }
    }

    @Test
    fun newRemoteFrameInvalidatesConsumersButRepeatedFrameMetadataDoesNot() {
        val state = GlassSampleState()
        val source = Any()
        val bounds = IntRect(40, 60, 180, 260)
        state.bind(source, size)

        ObservedDraw(state).use { draw ->
            assertNull(draw.read())
            state.publish(source, size, bounds, 1f, frame = 1L)
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)
            assertEquals(bounds, draw.read()?.bounds)

            state.publish(source, size, bounds, 1f, frame = 1L)
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)

            state.publish(source, size, bounds, 1f, frame = 2L)
            Snapshot.sendApplyNotifications()
            assertEquals(2, draw.invalidations)
        }
    }

    @Test
    fun newLocalFrameInvalidatesConsumersEvenWhenTheirGeometryIsUnchanged() {
        val state = GlassSampleState()
        val source = Any()
        val bounds = IntRect(40, 60, 180, 260)
        state.bind(source, size)
        state.publish(source, size, bounds, 1f, frame = 1L)
        Snapshot.sendApplyNotifications()

        ObservedDraw(state).use { draw ->
            assertEquals(bounds, draw.read()?.bounds)
            state.publish(source, size, bounds, 1f, frame = 2L)
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)
            assertEquals(bounds, draw.read()?.bounds)
        }
    }

    @Test
    fun clearingAnUnusedSamplePreventsDrawingAStaleFrameOnTheNextOpen() {
        val state = GlassSampleState()
        val source = Any()
        state.bind(source, size)
        state.publish(source, size, IntRect(20, 30, 180, 240), 1f, frame = 1L)

        state.clearSample()

        assertNull(state.sample)
        assertTrue(state.owns(source))
    }

    @Test
    fun rebindingAndResizingRejectRecordingsFromThePreviousSource() {
        val state = GlassSampleState()
        val previous = Any()
        val current = Any()
        val resized = IntSize(800, 400)
        state.bind(previous, size)
        state.publish(previous, size, 1f)
        Snapshot.sendApplyNotifications()

        ObservedDraw(state).use { draw ->
            assertEquals(size, draw.read()?.size)
            state.bind(current, size)
            state.publish(previous, size, 1f)
            assertFalse(state.unbind(previous))
            Snapshot.sendApplyNotifications()
            assertEquals(1, draw.invalidations)
            assertNull(draw.read())

            state.bind(current, resized)
            state.publish(current, size, 1f)
            assertNull(state.sample)
            state.publish(current, resized, 1f)
            Snapshot.sendApplyNotifications()
            assertEquals(2, draw.invalidations)
            assertEquals(resized, draw.read()?.size)
        }
    }

    private class ObservedDraw(private val state: GlassSampleState) : AutoCloseable {
        private val observer = SnapshotStateObserver { it() }
        private val invalidate: (ObservedDraw) -> Unit = { it.invalidations++ }
        var invalidations = 0
            private set

        init {
            observer.start()
        }

        fun read(): GlassSampleState.Sample? {
            var sample: GlassSampleState.Sample? = null
            observer.observeReads(this, invalidate) { sample = state.sample }
            return sample
        }

        override fun close() {
            observer.stop()
            observer.clear()
        }
    }

    @Test fun releasingTheLastConsumerDuringCaptureWaitsForTheOuterRecording() {
        val guard = GlassRecordingGuard()
        val sequence = mutableListOf<String>()
        val failed = runCatching {
            guard.capture<Unit>(record = {
                guard.retire { sequence += "obsolete" }
                guard.capture(record = { error("nested") }, reentrant = {
                    guard.retire {
                        assertFalse(guard.isRecording)
                        sequence += "released"
                    }
                })
                sequence += "finish"
                error("producer failed")
            }, reentrant = { error("unexpected") })
        }
        assertTrue(failed.isFailure)
        guard.retire { sequence += "next" }
        assertEquals(listOf("finish", "released", "next"), sequence)
    }
}
