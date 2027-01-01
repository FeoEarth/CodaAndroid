// SPDX-License-Identifier: AGPL-3.0-or-later
// Original Coda materials ported to Compose. Backdrop by Kyant0, Apache-2.0.
package org.feoearth.coda

import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Continuous visual corners with the radius metadata used by Backdrop's lens. */
internal class ContinuousGlassShape(private val corner: CornerSize, private val fullRadius: Boolean = false) : CornerBasedShape(corner, corner, corner, corner) {
    constructor(radius: Dp, fullRadius: Boolean = false) : this(CornerSize(radius), fullRadius)

    override fun createOutline(size: Size, topStart: Float, topEnd: Float, bottomEnd: Float, bottomStart: Float,
        layoutDirection: LayoutDirection): Outline = Outline.Generic(
        androidx.compose.ui.graphics.Path().apply {
            addContinuousRoundRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size), topStart, fullRadius)
        }
    )

    override fun copy(topStart: CornerSize, topEnd: CornerSize, bottomEnd: CornerSize, bottomStart: CornerSize): CornerBasedShape =
        if (topStart == topEnd && topStart == bottomEnd && topStart == bottomStart) ContinuousGlassShape(topStart, fullRadius)
        else RoundedCornerShape(topStart, topEnd, bottomEnd, bottomStart)

    override fun equals(other: Any?) = other is ContinuousGlassShape && other.corner == corner && other.fullRadius == fullRadius
    override fun hashCode() = 31 * corner.hashCode() + fullRadius.hashCode()
}

internal class GlassSampleState {
    data class Sample(
        val size: IntSize,
        val bounds: IntRect,
        val scale: Float,
        val frame: Long = 0L,
        val fresh: Boolean = true,
    )
    private data class Source(val owner: Any, val size: IntSize)

    private var source by mutableStateOf<Source?>(null)
    var sample by mutableStateOf<Sample?>(null)
        private set

    fun bind(owner: Any, size: IntSize) {
        val binding = Source(owner, size)
        if (source == binding) return
        sample = null
        source = binding
    }

    fun owns(owner: Any) = source?.owner === owner

    fun publish(owner: Any, size: IntSize, bounds: IntRect, scale: Float, frame: Long = 0L) {
        val binding = source ?: return
        if (binding.owner === owner && binding.size == size) sample = Sample(size, bounds, scale, frame)
    }

    fun publish(owner: Any, size: IntSize, scale: Float) =
        publish(owner, size, IntRect(0, 0, size.width, size.height), scale)

    fun pause(owner: Any) {
        if (!owns(owner)) return
        Snapshot.withoutReadObservation {
            val last = sample
            if (last?.fresh == true) sample = last.copy(fresh = false)
        }
    }

    fun clearSample() { sample = null }

    fun unbind(owner: Any): Boolean {
        if (!owns(owner)) return false
        sample = null
        source = null
        return true
    }
}

internal class GlassRecordingGuard {
    private var active = false
    private var cleanup: (() -> Unit)? = null

    // A nested draw can detach the last consumer or the whole scene. Never record
    // a 1x1 replacement or release a RenderNode inside its own record() call.
    fun retire(action: () -> Unit) {
        if (active) cleanup = action else action()
    }

    val isRecording: Boolean get() = active
    val allowsGlassConsumers: Boolean get() = !active

    fun <T> capture(record: () -> T, reentrant: () -> T): T {
        if (active) return reentrant()
        active = true
        return try {
            record()
        } finally {
            active = false
            val pending = cleanup
            cleanup = null
            pending?.invoke()
        }
    }
}

/** Merge the already clipped rectangles without allocating a list on each drag event. */
internal inline fun <T> glassSampleBounds(requested: Iterable<T>, resolve: (T) -> IntRect?): IntRect? {
    var left = Int.MAX_VALUE
    var top = Int.MAX_VALUE
    var right = 0
    var bottom = 0
    for (request in requested) {
        val bounds = resolve(request) ?: continue
        left = minOf(left, bounds.left)
        top = minOf(top, bounds.top)
        right = maxOf(right, bounds.right)
        bottom = maxOf(bottom, bounds.bottom)
    }
    return if (left < right && top < bottom) IntRect(left, top, right, bottom) else null
}

internal fun glassConsumerSampleBounds(sourceSize: IntSize, consumerBounds: Rect, outsetPx: Float): IntRect? {
    if (!consumerBounds.left.isFinite() || !consumerBounds.top.isFinite() || !consumerBounds.right.isFinite() ||
        !consumerBounds.bottom.isFinite() || !outsetPx.isFinite()) return null
    val outset = outsetPx.coerceAtLeast(0f)
    if (consumerBounds.width + 2f * outset <= 0f || consumerBounds.height + 2f * outset <= 0f) return null
    val left = floor(consumerBounds.left - outset).toInt().coerceAtLeast(0)
    val top = floor(consumerBounds.top - outset).toInt().coerceAtLeast(0)
    val right = ceil(consumerBounds.right + outset).toInt().coerceAtMost(sourceSize.width)
    val bottom = ceil(consumerBounds.bottom + outset).toInt().coerceAtMost(sourceSize.height)
    return if (left < right && top < bottom) IntRect(left, top, right, bottom) else null
}

internal fun glassSourceCaptureBounds(sourceSize: IntSize, sampleBounds: IntRect, replayWholeSource: Boolean): IntRect? {
    if (sourceSize.width < 1 || sourceSize.height < 1) return null
    val clipped = IntRect(sampleBounds.left.coerceIn(0, sourceSize.width),
        sampleBounds.top.coerceIn(0, sourceSize.height), sampleBounds.right.coerceIn(0, sourceSize.width),
        sampleBounds.bottom.coerceIn(0, sourceSize.height))
    if (clipped.width < 1 || clipped.height < 1) return null
    return if (replayWholeSource) IntRect(0, 0, sourceSize.width, sourceSize.height) else clipped
}

internal fun glassRecordingLocalBounds(bounds: IntRect, recordingBounds: IntRect): IntRect? {
    if (bounds.left < recordingBounds.left || bounds.top < recordingBounds.top ||
        bounds.right > recordingBounds.right || bounds.bottom > recordingBounds.bottom ||
        bounds.width < 1 || bounds.height < 1) return null
    return IntRect(bounds.left - recordingBounds.left, bounds.top - recordingBounds.top,
        bounds.right - recordingBounds.left, bounds.bottom - recordingBounds.top)
}

internal fun glassAxisAlignedScale(origin: Offset, axisX: Offset, axisY: Offset): Offset? {
    if (!origin.isSpecified || !axisX.isSpecified || !axisY.isSpecified) return null
    if (!origin.x.isFinite() || !origin.y.isFinite() || !axisX.x.isFinite() || !axisX.y.isFinite() ||
        !axisY.x.isFinite() || !axisY.y.isFinite()) return null
    val scaleX = axisX.x - origin.x
    val scaleY = axisY.y - origin.y
    if (scaleX <= .32f || scaleY <= .32f || abs(axisX.y - origin.y) > .5f || abs(axisY.x - origin.x) > .5f) return null
    return Offset(scaleX / 32f, scaleY / 32f)
}

internal fun isGlassConsumerWithinSource(source: LayoutCoordinates, consumer: LayoutCoordinates): Boolean {
    var current: LayoutCoordinates? = consumer
    while (current != null) {
        if (current === source) return true
        current = current.parentLayoutCoordinates
    }
    return false
}

internal fun canReplayGlassCapture(hasLocalConsumers: Boolean, allConsumersPositioned: Boolean): Boolean =
    !hasLocalConsumers && allConsumersPositioned

/** Only re-use a projection on the same binding. A popup Window can briefly
 * report unspecified screen coordinates during attachment and remeasurement. */
internal class GlassProjection {
    var origin = Offset.Unspecified
        private set
    var scale = Offset.Unspecified
        private set

    fun update(point: Offset, axisX: Offset, axisY: Offset) {
        val valid = glassAxisAlignedScale(point, axisX, axisY) ?: return
        origin = point
        scale = valid
    }
}

/** One shared recording per scene. Crop transitions only need a second
 * display list when the old one is still referenced at a different origin. */
internal class GlassRecording(
    private val primary: GraphicsLayer, private val graphics: GraphicsContext, initialTier: GlassTier,
) {
    private var layer = primary
    private var alternate: GraphicsLayer? = null
    var materialTier by mutableStateOf(initialTier)
        private set
    private val capture = GlassSampleState()
    private val recordingGuard = GlassRecordingGuard()
    private data class Consumer(
        val sampleLayer: GraphicsLayer?,
        val coordinates: LayoutCoordinates? = null,
        val outsetPx: Float = 0f,
        val request: IntRect? = null,
        var sampleBounds: IntRect? = null,
        var sampleFrame: Long = 0L,
        val projection: GlassProjection = GlassProjection(),
    )
    private data class SourceGeometry(val size: IntSize, val origin: Offset, val axisX: Offset, val axisY: Offset)

    private val consumers = linkedMapOf<Any, Consumer>()
    private val consumerOwners = ArrayList<Any>(4)
    private val consumerValues = ArrayList<Consumer>(4)
    private var coordinates: LayoutCoordinates? = null
    private var sourceGeometry by mutableStateOf<SourceGeometry?>(null)
    private var samplingBounds: IntRect? = null
    private var fullSceneRecorded = false
    // A new crop or a changed set of consumers invalidates the source display list.
    var samplingRevision by mutableLongStateOf(0L)
        private set
    var hasConsumers by mutableStateOf(false)
        private set
    private var hasRecordedLayer = false
    private var recordedBounds: IntRect? = null
    private var frameSequence = 0L
    private var disposed = false
    private var generation = 0L
    fun backdropFor(owner: Any): Backdrop = object : Backdrop {
        override val isCoordinatesDependent: Boolean = true
        override fun DrawScope.drawBackdrop(
            density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?,
        ) {
            this@GlassRecording.drawCapturedBackdrop(this, owner, coordinates)
        }
    }

    val allowsGlassConsumers: Boolean get() = recordingGuard.allowsGlassConsumers

    fun acquireConsumer(owner: Any, sampleLayer: GraphicsLayer?) {
        if (disposed) return
        if (consumers.putIfAbsent(owner, Consumer(sampleLayer)) == null) {
            // A registration isn't a sampling request until its first placement.
            if (consumers.size == 1) hasConsumers = true
        }
    }

    fun releaseConsumer(owner: Any) {
        val removed = consumers.remove(owner) ?: return
        if (removed.coordinates != null) samplingRevision++
        // Compact layers belong to rememberGraphicsLayer at the consumer, which
        // releases them. A scene must never re-record one from an onDispose callback.
        if (consumers.isEmpty()) {
            hasConsumers = false
            capture.clearSample()
            retireLayers()
        }
        updateSamplingBounds()
    }

    fun position(token: Any, source: LayoutCoordinates) {
        if (disposed || !source.isAttached || source.size.width == 0 || source.size.height == 0) return
        val geometry = sourceGeometry(source) ?: return
        val sameSource = capture.owns(token) && coordinates === source
        capture.bind(token, source.size)
        coordinates = source
        if (!sameSource || sourceGeometry != geometry) {
            val previous = sourceGeometry
            sourceGeometry = geometry
            // Full scene consumers transform the same display list at draw time.
            // Only a new size, source or crop can invalidate that recording.
            if (sameSource && fullSceneRecorded && previous != null && previous.size == geometry.size) return
            samplingRevision++
            consumers.entries.forEach { entry ->
                val consumer = entry.value
                val reset = !sameSource || previous?.size != geometry.size
                entry.setValue(consumer.copy(
                    request = requestBounds(consumer.coordinates, consumer.outsetPx),
                    projection = if (reset) GlassProjection() else consumer.projection,
                    sampleBounds = if (reset) null else consumer.sampleBounds,
                    sampleFrame = if (reset) 0L else consumer.sampleFrame,
                ))
            }
            updateSamplingBounds()
        }
    }

    fun positionConsumer(owner: Any, target: LayoutCoordinates, outsetPx: Float) {
        val consumer = consumers[owner] ?: return
        if (!target.isAttached) return
        val outset = outsetPx.coerceAtLeast(0f)
        val request = requestBounds(target, outset)
        if (consumer.coordinates === target && consumer.request == request && consumer.outsetPx == outset) return
        val rebound = consumer.coordinates !== target
        consumers[owner] = consumer.copy(coordinates = target, outsetPx = outset, request = request,
            projection = if (rebound) GlassProjection() else consumer.projection,
            sampleBounds = if (rebound) null else consumer.sampleBounds, sampleFrame = if (rebound) 0L else consumer.sampleFrame)
        // A moving sibling already samples the whole full-resolution display list.
        // Its own position invalidates Backdrop, not the underlying page. A cropped
        // layer, new binding, change of visibility or source still needs a capture.
        if (!fullSceneRecorded || consumer.coordinates !== target || request == null || consumer.request == null) {
            samplingRevision++
        }
        updateSamplingBounds()
    }

    fun updateConsumer(owner: Any, outsetPx: Float, sampleLayer: GraphicsLayer?) {
        val consumer = consumers[owner] ?: return
        val outset = outsetPx.coerceAtLeast(0f)
        if (consumer.outsetPx == outset && consumer.sampleLayer === sampleLayer) return
        val changed = consumer.sampleLayer !== sampleLayer
        consumers[owner] = consumer.copy(outsetPx = outset, request = requestBounds(consumer.coordinates, outset),
            sampleLayer = sampleLayer, sampleBounds = if (changed) null else consumer.sampleBounds,
            sampleFrame = if (changed) 0L else consumer.sampleFrame)
        if (consumer.coordinates == null || (sampleLayer == null && consumer.outsetPx == outset)) return
        samplingRevision++
        updateSamplingBounds()
    }

    fun pause(token: Any) = capture.pause(token)

    fun DrawScope.recordSource(token: Any, tier: GlassTier, content: () -> Unit) {
        // Share one scene capture; consumer geometry revisions rebuild only their own sample layers.
        val active = hasConsumers
        val requestRevision = samplingRevision
        val geometry = Snapshot.withoutReadObservation { sourceGeometry }
        val source = coordinates?.takeIf { it.isAttached }
        val crop = Snapshot.withoutReadObservation { if (fullSceneRecorded) samplingBounds else null } ?: samplingBounds
        val drawSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1))
        val sourceSize = geometry?.size ?: drawSize
        if (disposed || !active || !capture.owns(token) || geometry == null || source == null || sourceSize != drawSize ||
            crop == null || layer.isReleased) {
            // Detach/reposition and popup registration can arrive in different draws.
            // Only unbinding this source or releasing the last consumer retires a frame.
            capture.pause(token)
            content()
            return
        }
        val allConsumersPositioned = consumers.values.all { it.coordinates?.isAttached == true }
        val hasLocalConsumers = consumers.values.any {
            it.coordinates?.takeIf { item -> item.isAttached }?.let { item -> isGlassConsumerWithinSource(source, item) } == true
        }
        val replayCapturedContent = canReplayGlassCapture(hasLocalConsumers, allConsumersPositioned)
        // Pending owners mustn't turn a shared page into a translated strip for one frame.
        // They still preclude replay: their in-tree controls may be omitted by the guard.
        val preservePage = !allConsumersPositioned && fullSceneRecorded
        val captureBounds = glassSourceCaptureBounds(sourceSize, crop, replayCapturedContent || preservePage)
        if (captureBounds == null) {
            capture.pause(token)
            content()
            return
        }
        val captureSize = IntSize(captureBounds.width, captureBounds.height)
        val epoch = generation
        val captured = recordingGuard.capture(
            record = {
                // Keep the raw display list limited to the sample area unless it will be
                // reused as the source's complete on-screen draw for popup-only scenes.
                val next = recordingLayer(captureBounds)
                if (next.isReleased) return@capture false
                next.record(size = captureSize) {
                    withTransform({ translate(-captureBounds.left.toFloat(), -captureBounds.top.toFloat()) }) {
                        content()
                    }
                }
                if (epoch != generation || next.isReleased || !capture.owns(token) || !source.isAttached ||
                    coordinates !== source || source.size != sourceSize) return@capture false
                val recordedScale = when (tier) {
                    GlassTier.Reduced -> .70f
                    GlassTier.Blur -> .55f
                    else -> 1f
                }
                val frame = maxOf(frameSequence, requestRevision) + 1L
                frameSequence = frame
                // Full-resolution consumers can reference this display list directly.
                // The effect node clips its own input including blur padding.
                if (recordedScale < 1f) recordConsumerLayers(next, captureBounds, recordedScale, frame, this@recordSource, layoutDirection)
                if (epoch != generation || next.isReleased) return@capture false
                layer = next
                hasRecordedLayer = true
                fullSceneRecorded = (replayCapturedContent || preservePage) && recordedScale == 1f
                recordedBounds = captureBounds
                materialTier = tier
                // Every consumer observes fresh dynamic content, even when its geometry is stable.
                capture.publish(token, sourceSize, crop, recordedScale, frame)
                true
            },
            reentrant = { false },
        )
        // A re-entrant capture must not recursively redraw the same subtree.
        if (recordingGuard.isRecording) return
        if (captured && !layer.isReleased && replayCapturedContent) drawLayer(layer) else content()
    }

    fun clear(token: Any) {
        if (!capture.unbind(token)) return
        coordinates = null
        sourceGeometry = null
        samplingBounds = null
        retireLayers()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        capture.clearSample()
        consumers.clear()
        coordinates = null
        sourceGeometry = null
        hasConsumers = false
        retireLayers()
    }

    private fun retireLayers() {
        generation++
        recordingGuard.retire(::clearLayers)
    }

    private fun recordingLayer(bounds: IntRect): GraphicsLayer {
        // Old draw commands contain a translation relative to the crop origin.
        // Leave their input intact until the new crop and its transform are ready.
        val previous = recordedBounds ?: return layer
        if (previous.left == bounds.left && previous.top == bounds.top) return layer
        if (layer !== primary) return primary
        return alternate ?: graphics.createGraphicsLayer().also { alternate = it }
    }

    private fun clearLayers() {
        val old = alternate
        alternate = null
        layer = primary
        if (!disposed) {
            clearConsumerLayers()
            if (hasRecordedLayer && !primary.isReleased) primary.record(Density(1f), LayoutDirection.Ltr, IntSize(1, 1)) {}
        }
        if (old != null && !old.isReleased) graphics.releaseGraphicsLayer(old)
        hasRecordedLayer = false
        recordedBounds = null
        fullSceneRecorded = false
    }

    private fun clearConsumerLayers() {
        consumerOwners.clear()
        consumerValues.clear()
        for (entry in consumers.entries) {
            consumerOwners.add(entry.key)
            consumerValues.add(entry.value)
        }
        try {
            for (i in 0 until consumerOwners.size) {
                val owner = consumerOwners[i]
                val consumer = consumerValues[i]
                clearConsumerLayer(consumer)
                if (consumers[owner] === consumer && (consumer.sampleBounds != null || consumer.sampleFrame != 0L)) {
                    consumer.sampleBounds = null
                    consumer.sampleFrame = 0L
                }
            }
        } finally {
            consumerOwners.clear()
            consumerValues.clear()
        }
    }

    private fun clearConsumerLayer(consumer: Consumer) {
        if ((consumer.sampleBounds != null || consumer.sampleFrame != 0L) && consumer.sampleLayer?.isReleased == false) {
            consumer.sampleLayer.record(Density(1f), LayoutDirection.Ltr, IntSize(1, 1)) {}
        }
    }

    private fun recordConsumerLayers(
        input: GraphicsLayer, captureBounds: IntRect, recordedScale: Float, frame: Long,
        density: Density, layoutDirection: LayoutDirection,
    ) {
        consumerOwners.clear()
        consumerValues.clear()
        for (entry in consumers.entries) {
            consumerOwners.add(entry.key)
            consumerValues.add(entry.value)
        }
        try {
            for (i in 0 until consumerOwners.size) {
                val owner = consumerOwners[i]
                val consumer = consumerValues[i]
                if (input.isReleased || consumer.coordinates?.isAttached != true || consumers[owner] !== consumer) continue
                val bounds = consumer.request ?: consumer.sampleBounds?.takeIf {
                    val source = coordinates
                    source?.isAttached == true && !isGlassConsumerWithinSource(source, consumer.coordinates)
                } ?: continue
                val localBounds = glassRecordingLocalBounds(bounds, captureBounds) ?: continue
                if (consumer.sampleLayer?.isReleased != false) continue
                val sampleSize = IntSize((bounds.width * recordedScale).roundToInt().coerceAtLeast(1),
                    (bounds.height * recordedScale).roundToInt().coerceAtLeast(1))
                consumer.sampleLayer.compositingStrategy = CompositingStrategy.Offscreen
                consumer.sampleLayer.record(density, layoutDirection, size = sampleSize) {
                    withTransform({
                        scale(recordedScale, recordedScale, Offset.Zero)
                        translate(-localBounds.left.toFloat(), -localBounds.top.toFloat())
                    }) { drawLayer(input) }
                }
                if (consumers[owner] === consumer && !consumer.sampleLayer.isReleased) {
                    consumer.sampleBounds = bounds
                    consumer.sampleFrame = frame
                }
            }
        } finally {
            consumerOwners.clear()
            consumerValues.clear()
        }
    }

    private fun sourceGeometry(source: LayoutCoordinates): SourceGeometry? = runCatching {
        SourceGeometry(source.size, source.localToScreen(Offset.Zero), source.localToScreen(Offset(32f, 0f)),
            source.localToScreen(Offset(0f, 32f)))
    }.getOrNull()

    private fun requestBounds(target: LayoutCoordinates?, outset: Float): IntRect? {
        val source = coordinates?.takeIf { it.isAttached } ?: return null
        if (target?.isAttached != true) return null
        // A descendant with its own cached display list bypasses drawWithContent's
        // recording guard. Linking it back to its ancestor would form a native cycle.
        // In-flow controls sample their GlassPage / rail sibling instead.
        if (isGlassConsumerWithinSource(source, target)) return null
        return consumerSampleBounds(source, target, outset)
    }

    private fun updateSamplingBounds() {
        samplingBounds = glassSampleBounds(consumers.values) { it.request }
    }

    private fun drawCapturedBackdrop(drawScope: DrawScope, owner: Any, targetCoordinates: LayoutCoordinates?) = with(drawScope) {
        // Even an empty draw must observe the sample so the first recording replays it.
        if (disposed || recordingGuard.isRecording || layer.isReleased) return
        val sample = capture.sample ?: return
        val geometry = sourceGeometry ?: return
        if (sample.size != geometry.size || !drawContext.canvas.nativeCanvas.isHardwareAccelerated) return
        val consumer = consumers[owner] ?: return
        if (consumer.coordinates?.isAttached != true) return
        val scaled = sample.scale < 1f
        val input = if (scaled) consumer.sampleLayer ?: return else layer
        val sampleBounds = (if (scaled) consumer.sampleBounds else recordedBounds) ?: return
        if (scaled && (consumer.sampleFrame != sample.frame || input.isReleased)) return
        val projection = consumer.projection
        val source = this@GlassRecording.coordinates
        val target = targetCoordinates
        if (source?.isAttached != true || source.size != sample.size || target?.isAttached != true) return
        if (isGlassConsumerWithinSource(source, target)) return
        run {
            val origin = source.screenToLocal(target.localToScreen(Offset.Zero))
            val axisX = source.screenToLocal(target.localToScreen(Offset(32f, 0f)))
            val axisY = source.screenToLocal(target.localToScreen(Offset(0f, 32f)))
            projection.update(origin, axisX, axisY)
        }
        val origin = projection.origin
        if (!origin.isSpecified) return
        val scaleX = projection.scale.x
        val scaleY = projection.scale.y
        val ratio = sample.scale
        withTransform({
            scale(1f / (scaleX * ratio), 1f / (scaleY * ratio), Offset.Zero)
            translate(-(origin.x - sampleBounds.left) * ratio, -(origin.y - sampleBounds.top) * ratio)
        }) {
            drawLayer(input)
        }
    }

    private fun consumerSampleBounds(source: LayoutCoordinates, target: LayoutCoordinates, outsetPx: Float): IntRect? {
        // Convert the four corners directly. During a drag this runs for both the
        // rail and the background on every placement, including cross-window menus.
        fun point(x: Float, y: Float) = source.screenToLocal(target.localToScreen(Offset(x, y)))
        val width = target.size.width.toFloat()
        val height = target.size.height.toFloat()
        val bounds = runCatching {
            val a = point(0f, 0f)
            val b = point(width, 0f)
            val c = point(0f, height)
            val d = point(width, height)
            Rect(minOf(a.x, b.x, minOf(c.x, d.x)), minOf(a.y, b.y, minOf(c.y, d.y)),
                maxOf(a.x, b.x, maxOf(c.x, d.x)), maxOf(a.y, b.y, maxOf(c.y, d.y)))
        }.getOrNull() ?: return null
        return glassConsumerSampleBounds(source.size, bounds, outsetPx)
    }
}

internal class GlassSample(val backdrop: Backdrop, val modifier: Modifier)

@Composable
internal fun rememberGlassSample(
    recording: GlassRecording?,
    outsetPx: Float,
    positionEnabled: () -> Boolean = { true },
): GlassSample? {
    if (recording == null) return null
    val owner = remember(recording) { Any() }
    val tier = LocalGlassController.current?.runtime?.tier
    // Keep the last compact input until the replacement full frame is published.
    // The owner, coordinates and backdrop survive changes between backdrop tiers.
    val sampleLayer = if (tier == GlassTier.Full && recording.materialTier == GlassTier.Full) null else rememberGraphicsLayer()
    DisposableEffect(recording, owner) {
        recording.acquireConsumer(owner, sampleLayer)
        onDispose { recording.releaseConsumer(owner) }
    }
    val currentOutset = rememberUpdatedState(outsetPx)
    val currentPositionEnabled = rememberUpdatedState(positionEnabled)
    val position = remember(recording, owner) {
        { coordinates: LayoutCoordinates ->
            if (currentPositionEnabled.value()) {
                recording.positionConsumer(owner, coordinates, currentOutset.value)
            }
        }
    }
    SideEffect { recording.updateConsumer(owner, currentOutset.value, sampleLayer) }
    return remember(recording, owner) { GlassSample(recording.backdropFor(owner), Modifier.onGloballyPositioned(position)) }
}

internal class GlassScene(val recording: GlassRecording?, val haze: HazeState?)

internal val LocalGlassScene = staticCompositionLocalOf<GlassScene?> { null }
internal val LocalGlassMetricsVisible = staticCompositionLocalOf { true }
internal val LocalGlassSampling = staticCompositionLocalOf<() -> Boolean> { { true } }
internal val LocalInlineGlass = staticCompositionLocalOf<GlassScene?> { null }

// A page supplies its own background to in-flow controls. Overlay windows and the
// full player already have a separate root source behind their foreground.
internal val inlineGlassScene: GlassScene?
    @Composable get() = LocalInlineGlass.current ?: LocalGlassScene.current

@Composable
internal fun GlassPage(
    modifier: Modifier, color: Color, enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val background = rememberGlassScene(enabled)
    Box(modifier) {
        Spacer(Modifier.matchParentSize().glassSource(scene = background).background(color))
        CompositionLocalProvider(LocalInlineGlass provides background) { content() }
    }
}

@Composable
internal fun rememberGlassScene(enabled: Boolean = true): GlassScene {
    val runtime = LocalGlassController.current?.runtime
    val recording = if (enabled && runtime?.resumed == true && !runtime.reduceTransparency && runtime.tier.usesBackdrop) {
        val layer = rememberGraphicsLayer()
        val graphics = LocalGraphicsContext.current
        val scene = remember(layer, graphics) { GlassRecording(layer, graphics, runtime.tier) }
        DisposableEffect(scene) { onDispose { scene.dispose() } }
        scene
    } else null
    val haze = if (enabled && runtime?.resumed == true && !runtime.reduceTransparency && runtime.tier == GlassTier.Haze) rememberHazeState(blurEnabled = true) else null
    return remember(recording, haze) { GlassScene(recording, haze) }
}

@Composable
internal fun GlassScene(inline: Boolean = false, enabled: Boolean = true, content: @Composable () -> Unit) {
    CompositionLocalProvider((if (inline) LocalInlineGlass else LocalGlassScene) provides rememberGlassScene(enabled), content = content)
}

@Composable
internal fun Modifier.glassSource(
    enabled: Boolean = true, scene: GlassScene? = LocalGlassScene.current,
    sampling: () -> Boolean = LocalGlassSampling.current,
): Modifier {
    if (scene == null) return this
    val owner = remember { Any() }
    val wasEnabled = remember { mutableStateOf(false) }
    if (enabled) SideEffect { wasEnabled.value = true }
    // Keep the source modifier attached after it has first been shown. Backdrop
    // recording pauses at its last frame; Haze keeps its source available.
    if (!enabled && !wasEnabled.value) return this
    val recording = scene.recording
    if (recording == null) return scene.haze?.let { hazeSource(it) } ?: this
    val tier = LocalGlassController.current?.runtime?.tier ?: GlassTier.Full
    DisposableEffect(recording, owner) { onDispose { recording.clear(owner) } }
    return onGloballyPositioned { recording.position(owner, it) }.drawWithContent {
        if (!enabled || !sampling() || size.width < 1f || size.height < 1f || !drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
            // Pause without unbinding: an overlay can keep using this frozen
            // frame until the source becomes visible and refreshes it again.
            recording.pause(owner)
            drawContent()
        } else {
            with(recording) { recordSource(owner, tier) { this@drawWithContent.drawContent() } }
        }
    }
}

@Composable
internal fun FloatingGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    role: GlassRole = GlassRole.Floating,
    sampleSurface: Boolean = false,
    materialModifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) = CompatibleGlassSurface(modifier, shape, role, sampleSurface = sampleSurface, materialModifier = materialModifier, blocksTouches = true, content = content)

internal fun glassContentColor(scheme: ColorScheme): Color = scheme.onSurface

internal fun glassPanelBase(dark: Boolean): Color = if (dark) Color(0xFF202023) else Color(0xFFFBFAFC)

@Composable
internal fun CompatibleGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    role: GlassRole = GlassRole.Control,
    scene: GlassScene? = LocalGlassScene.current,
    underlay: GlassScene? = null,
    sampleSurface: Boolean = false,
    materialModifier: Modifier = Modifier,
    interactive: Boolean = false,
    blocksTouches: Boolean = false,
    tint: Color = Color.Unspecified,
    dragging: () -> Boolean = { false },
    content: @Composable BoxScope.() -> Unit = {},
) {
    val touch = remember { GlassTouch() }
    val motion = !LocalReducedMotion.current
    val engaged = touch.down || dragging()
    val press by animateFloatAsState(if (engaged) 1f else 0f,
        if (motion) CodaMotion.press else snap(), label = "Glass press")
    val hold by animateFloatAsState(if (engaged && motion) 1f else 0f,
        if (!motion) snap() else if (engaged) tween(180, delayMillis = 310) else CodaMotion.press, label = "Glass hold")
    val observation = if (motion && (interactive || role == GlassRole.Floating)) {
        Modifier.trackGlassTouch(touch)
    } else Modifier
    Box(modifier.then(observation).drawWithContent {
        // Exclude the whole consumer, including its children, while recording
        // this scene so its material and controls cannot leak into the sample.
        if (scene?.recording?.allowsGlassConsumers != false && underlay?.recording?.allowsGlassConsumers != false) drawContent()
    }) {
        val barrier = if (blocksTouches) Modifier.pointerInput(shape) {
            // This hit target is underneath the controls and observes gaps only.
            awaitPointerEventScope { while (true) awaitPointerEvent() }
        } else Modifier
        val movable = role.movable
        val deformation = if (motion && (interactive || movable || role == GlassRole.Floating)) Modifier.graphicsLayer {
            val amount = press + .24f * hold
            val stretch = if (movable) .092f else .028f
            // A wide dock must not expand by tens of dp under a single finger.
            val limit = 8.dp.toPx()
            scaleX = 1f + amount * minOf(stretch + abs(touch.displacement.x) * .026f, limit / size.width.coerceAtLeast(1f))
            scaleY = 1f + amount * minOf(stretch * .68f + abs(touch.displacement.y) * .022f, limit / size.height.coerceAtLeast(1f))
            if (!movable && interactive) {
                translationX = amount * touch.displacement.x * 2.dp.toPx()
                translationY = amount * touch.displacement.y * 1.5.dp.toPx()
            }
        } else Modifier
        // Nested controls refract the finished parent material. Its labels, icons and
        // the child itself are siblings of this source and can never enter its capture.
        val surface = if (sampleSurface) rememberGlassScene() else null
        Spacer(Modifier.matchParentSize().then(materialModifier).then(deformation).then(barrier)
            .glassSource(scene = surface)
            .glassMaterial(shape, role, scene, underlay, tint,
                light = { touch.displacement }, glow = { press + hold * .24f }))
        val foreground = glassContentColor(MaterialTheme.colorScheme)
        val scope = this
        CompositionLocalProvider(
            LocalContentColor provides foreground,
            LocalInlineGlass provides (surface ?: LocalInlineGlass.current),
        ) { scope.content() }
    }
}

private class GlassTouch {
    var down by mutableStateOf(false)
    var displacement by mutableStateOf(Offset.Zero)
}

private fun Modifier.trackGlassTouch(touch: GlassTouch) = pointerInput(touch) {
    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        touch.displacement = Offset.Zero
        touch.down = true
        try {
            do {
                val next = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == first.id } ?: break
                if (!next.pressed) break
                val delta = (next.position - first.position) / 52.dp.toPx()
                touch.displacement = Offset(delta.x.coerceIn(-1f, 1f), delta.y.coerceIn(-1f, 1f))
            } while (true)
        } finally {
            touch.down = false
        }
    }
}
