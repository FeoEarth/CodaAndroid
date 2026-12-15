package org.feoearth.coda

import android.app.UiModeManager
import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

internal class LyricsPresentation(
    val visible: Boolean,
    val transitioning: Boolean,
    val controlsVisible: Boolean,
    val onScrollControls: ((Boolean) -> Unit)?,
)

internal val LocalLyricsPresentation = compositionLocalOf { LyricsPresentation(false, false, true, null) }

@Composable
internal fun LyricsPanel(model: CodaModel, track: Track?, state: LazyListState, controls: LyricControlsInsets) {
    val loading = model.lyricsStore.forTrack(track)
    val document = loading.document
    val lines = remember(document) { lyricDisplayRows(document?.lines.orEmpty()) }
    if (lines.isEmpty()) {
        val plain = document?.plain
        if (plain != null) {
            SelectionContainer(Modifier.fillMaxSize().padding(bottom = controls.visible).verticalScroll(rememberScrollState())) {
                Text(plain, Modifier.fillMaxWidth().padding(vertical = 24.dp), style = MaterialTheme.typography.headlineSmall)
            }
        } else Box(Modifier.fillMaxSize().padding(bottom = controls.visible)) {
            CenterMessage {
                when {
                    document?.instrumental == true -> Text("纯音乐，请欣赏")
                    track == null -> Text("未在播放", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    loading.status == LyricStatus.Idle || loading.status == LyricStatus.Loading ->
                        CircularProgressIndicator(Modifier.size(28.dp))
                    else -> {
                        Text(loading.message ?: "暂无同步歌词", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { model.lyricsStore.refresh(track) }) { Text("重试") }
                    }
                }
            }
        }
        return
    }

    val simple = RuntimeSafety.mode.simpleGraphics
    val presentation = LocalLyricsPresentation.current
    val currentPresentation by rememberUpdatedState(presentation)
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = presentation.visible && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val suppressBlur = !lifecycle.isAtLeast(Lifecycle.State.RESUMED) ||
        !LocalWindowInfo.current.isWindowFocused
    val reduced = LocalReducedMotion.current
    val context = LocalContext.current
    val uiModeManager = remember(context) {
        if (!simple && Build.VERSION.SDK_INT >= 34) context.getSystemService(UiModeManager::class.java) else null
    }
    val contrast = if (Build.VERSION.SDK_INT >= 34) (uiModeManager?.contrast ?: 0f) > 0 else false
    val density = LocalDensity.current
    val body = remember(lines) { lyricBody(lines) }
    val timeline = remember(body) { LyricPlaybackTimeline(body) }
    val showRomanization = model.showRomanization
    val glyphs = remember(body, simple) {
        if (simple) emptyList() else body.map { line -> lazy(LazyThreadSafetyMode.NONE) { KaraokeTiming.glyphs(line) } }
    }
    val timing = remember(glyphs, if (showRomanization) lines else null) {
        if (simple) emptyList() else lines.mapIndexed { index, line ->
            lazy(LazyThreadSafetyMode.NONE) { LyricInkTiming(line, showRomanization, glyphs[index].value) }
        }
    }
    // The same recording can be replayed or promoted from the other AutoMix deck.
    // Observe only the resource identity here; clock samples belong to the frame loop.
    val resource = remember(model) { derivedStateOf { model.lyricPlaybackClock.resource } }.value
    val session = remember(loading.recordingId, state, resource) { Any() }
    val frame = remember(session, timeline) {
        Snapshot.withoutReadObservation { LyricFrame(timeline, model.lyricPlaybackClock, model.lyricOffset) }
    }
    LaunchedEffect(model, session, visible) {
        if (visible) model.clock.refresh()
    }
    LaunchedEffect(model, frame, visible, timing) {
        if (!visible) return@LaunchedEffect
        snapshotFlow {
            val clock = model.lyricPlaybackClock
            if (currentPresentation.transitioning || clock.resource != resource) null else clock to model.lyricOffset
        }.collectLatest { playback ->
            if (playback != null) frame.run(playback.first, playback.second, timing)
        }
    }

    var browsing by remember(session) { mutableStateOf(false) }
    var lastUserScroll by remember(session) { mutableLongStateOf(0L) }
    var touching by remember(session) { mutableStateOf(false) }
    var feedback by remember(session) { mutableStateOf<LyricSeekFeedback?>(null) }
    val motion = remember(session) { LyricScrollMotion() }
    val rowKeys = remember(body) {
        val occurrences = mutableMapOf<String, Int>()
        lines.map { line ->
            val textKey = LyricTextIdentity.key(line.text).ifEmpty { line.text }
            val key = "${line.agent?.id.orEmpty()}/${line.background}/$textKey"
            val count = occurrences.getOrDefault(key, 0)
            occurrences[key] = count + 1
            "$key/$count"
        }
    }
    // A freshly matched document can insert a verse before a pending seek.
    LaunchedEffect(rowKeys) {
        val pending = feedback
        if (pending != null && rowKeys.getOrNull(pending.index) != pending.rowKey) feedback = null
    }
    val hideThreshold = with(density) { 200.dp.toPx() }
    val scrollInput = remember(session, motion, hideThreshold) {
        object : NestedScrollConnection {
            private val tracker = LyricScrollVisibility()
            private var flinging = false
            private var dragging = false
            private var interfaceVisible = currentPresentation.controlsVisible

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    if (!dragging || flinging || !browsing) {
                        interfaceVisible = currentPresentation.controlsVisible
                        tracker.begin(interfaceVisible)
                    }
                    flinging = false
                    dragging = true
                    browsing = true
                    feedback = null
                    motion.clear()
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput || flinging && browsing) {
                    if (consumed.y != 0f) lastUserScroll = System.nanoTime()
                    val interfaceState = currentPresentation
                    if (interfaceVisible != interfaceState.controlsVisible) {
                        interfaceVisible = interfaceState.controlsVisible
                        tracker.begin(interfaceVisible)
                    }
                    tracker.update(-consumed.y, hideThreshold)?.let { interfaceState.onScrollControls?.invoke(it) }
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                flinging = dragging && browsing
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                flinging = false
                dragging = false
                return Velocity.Zero
            }
        }
    }
    LaunchedEffect(session, browsing, visible) {
        if (!browsing || !visible) return@LaunchedEffect
        snapshotFlow {
            if (touching || state.isScrollInProgress) null else lastUserScroll
        }.collectLatest { stoppedAt ->
            if (stoppedAt != null) {
                delay(3_000)
                browsing = false
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val viewport = constraints.maxHeight
            val width = constraints.maxWidth
            val focus = lyricViewportPadding(maxHeight, controls).calculateTopPadding()
            val showTranslation = model.showTranslation
            var positioned by remember(session) { mutableStateOf(false) }
            val anchors = remember(session) { mutableStateMapOf<Int, LyricRowAnchor>() }
            val readingHeight = with(density) { (maxHeight - controls.expanded).roundToPx().coerceAtLeast(1) }
            // Translation sits below the anchor. Ruby, singer and wrap changes
            // already report their actual pixel delta through the mounted anchor.
            val viewportKey = remember(rowKeys, viewport, width, focus, density) { Any() }
            val currentLayout by rememberUpdatedState(viewportKey)
            val currentViewport by rememberUpdatedState(viewport)
            val currentFrame by rememberUpdatedState(frame)
            // Only a change of visual line invalidates the scroll request. The
            // rest of the 60/120 Hz ink clock stays in the draw phase.
            val readingOffset by remember(session) {
                derivedStateOf {
                    val live = currentFrame
                    val tap = feedback
                    anchors[tap?.index ?: live.cursor.focus.coerceAtLeast(0)]?.let { location ->
                        location.offset(if (location.followsTime && tap == null) live.inkTime else 0.0)
                    }
                }
            }
            LaunchedEffect(session, motion, visible, reduced) {
                motion.clear()
                if (!visible) {
                    feedback = null
                    browsing = false
                    return@LaunchedEffect
                }
                val history = LyricFollowHistory()
                snapshotFlow {
                    if (currentPresentation.transitioning && positioned) return@snapshotFlow null
                    val cursor = currentFrame.cursor
                    val tap = feedback
                    LyricFollowRequest(tap?.index ?: cursor.focus, tap?.revision ?: cursor.revision,
                        cursor.offset, tap, browsing, readingOffset, currentLayout)
                }.mapNotNull { history.update(it) }.collectLatest { step ->
                    val target = step.target
                    if (target == null) {
                        motion.clear()
                        return@collectLatest
                    }
                    val clock = model.lyricPlaybackClock
                    if (clock.resource != resource) return@collectLatest
                    browsing = false
                    val live = currentFrame
                    val remaining = if (step.manual) null else
                        live.timeline.timeUntilFollowingLine(target, live.inkTime, clock.rate)
                    val gap = step.origin?.let { live.timeline.timedWordGap(it, target) }
                    state.followLyric(target, step.origin, currentViewport, motion,
                        positioned && !reduced && step.animated, remaining, gap, readingOffset)
                    positioned = true
                }
            }
            LaunchedEffect(frame, feedback) {
                val tap = feedback ?: return@LaunchedEffect
                delay(if (reduced) 150 else 380)
                withTimeoutOrNull(2_000) {
                    snapshotFlow {
                        tap.index in frame.cursor.active && !state.isScrollInProgress &&
                            state.focusDistance(tap.index, readingOffset)?.let { abs(it) <= 2f } == true
                    }.first { it }
                }
                feedback = null
            }
            LaunchedEffect(frame, feedback) {
                val tap = feedback ?: return@LaunchedEffect
                snapshotFlow { frame.cursor }.first { cursor ->
                    cursor.revision >= tap.revision && tap.index !in cursor.active
                }
                feedback = null
            }

            val fontSize = (36f + (maxWidth.value - 600f) * .035f).roundToInt().coerceIn(36, 48)
            val maskBottom = if (maxHeight > 0.dp) ((maxHeight - controls.visible) / maxHeight).coerceIn(.12f, 1f) else 1f
            val maskProgress = animateFloatAsState(maskBottom,
                if (reduced) snap() else tween(340, easing = LyricEaseInOut), label = "Lyric viewport fade")
            val measurer = if (simple) null else rememberTextMeasurer(cacheSize = 64)
            val cursor = frame.cursor
            val tapped = feedback?.index
            val distanceOrigin = (tapped ?: cursor.focus).coerceAtLeast(0)
            LazyColumn(
                Modifier.fillMaxSize().testTag("syncedLyricsScroll")
                    .graphicsLayer { alpha = if (positioned || browsing || !visible) 1f else 0f }
                    .then(if (simple) Modifier else Modifier.lyricEdgeFade(maskProgress))
                    .pointerInput(session) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            touching = true
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                } while (event.changes.any { it.pressed })
                            } finally {
                                touching = false
                            }
                        }
                    }.nestedScroll(scrollInput),
                state = state,
                userScrollEnabled = visible,
                contentPadding = PaddingValues(top = focus, bottom = maxHeight - focus),
                verticalArrangement = Arrangement.spacedBy((25f * fontSize / 36f).dp),
            ) {
                itemsIndexed(lines, key = { index, _ -> rowKeys[index] }) { index, line ->
                    val seek = {
                        val clock = model.lyricPlaybackClock
                        // A pointer can go down on the outgoing deck and up after promotion.
                        if (visible && !currentPresentation.transitioning && clock.resource == resource) {
                            feedback = LyricSeekFeedback(index, clock.revision + 1, rowKeys[index])
                            browsing = false
                            model.seek((line.time - model.lyricOffset).coerceAtLeast(0L))
                        }
                    }
                    if (measurer == null) {
                        val text = listOfNotNull(line.text, line.romanization.takeIf { showRomanization },
                            line.translation.takeIf { showTranslation }).joinToString("\n")
                        Text(text, Modifier.fillMaxWidth().clickable(onClick = seek).padding(vertical = 8.dp),
                            style = MaterialTheme.typography.headlineSmall,
                            color = if (index in cursor.active || index == tapped) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                    } else PlayerLyricRow(
                        line = line,
                        timings = timing[index].value.glyphs,
                        readings = timing[index].value.readings,
                        singer = line.agent?.name?.takeIf { lines.getOrNull(index - 1)?.agent != line.agent },
                        index = index,
                        distance = (index - distanceOrigin).coerceIn(-6, 6),
                        active = index in cursor.active,
                        browsing = browsing,
                        seekTarget = tapped == index,
                        fontSize = if (line.background) (fontSize * .72f).roundToInt() else fontSize,
                        width = width,
                        measurer = measurer,
                        showTranslation = showTranslation,
                        showRomanization = showRomanization,
                        reduceMotion = reduced,
                        highContrast = contrast,
                        anchors = anchors,
                        readingHeight = readingHeight,
                        suppressBlur = suppressBlur,
                        readTime = { frame.inkTime },
                        scrollOffset = { motion.offset(index) },
                    ) { seek() }
                }
            }
        }
    }
}

private val LyricEaseInOut = CubicBezierEasing(.42f, 0f, .58f, 1f)

private class LyricScrollMotion {
    var plan by mutableStateOf<LyricCascade?>(null)
    var progress by mutableFloatStateOf(0f)

    fun offset(index: Int): Float = plan?.offset(index, progress) ?: 0f

    fun clear() {
        plan = null
        progress = 0f
    }
}

private fun LazyListState.focusDistance(index: Int, anchor: Int?): Float? =
    layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.let { it.offset + (anchor ?: it.focusOffset()).toFloat() }

private fun LazyListItemInfo.focusOffset(): Int = (size * LyricFocusAnchor).roundToInt()

@OptIn(ExperimentalFoundationApi::class)
private suspend fun LazyListState.followLyric(
    target: Int, origin: Int?, viewport: Int, motion: LyricScrollMotion, animated: Boolean, remaining: Double?, wordGap: Double?,
    anchor: Int?,
) = scroll {
    val lazyScope = LazyLayoutScrollScope(this@followLyric, this)
    if (target !in 0 until lazyScope.itemCount) {
        motion.clear()
        return@scroll
    }
    val layout = layoutInfo
    val distance = focusDistance(target, anchor)
    val priorPlan = motion.plan
    val priorProgress = motion.progress
    val allowsMotion = animated && (remaining == null || remaining >= .12)
    val plan = if (allowsMotion && distance != null &&
        abs(distance) in 1f..<viewport * .75f) {
        val mounted = layout.visibleItemsInfo
        val visible = mounted.filter { row ->
            val start = row.offset + layout.beforeContentPadding
            val currentTop = start + (priorPlan?.offset(row.index, priorProgress) ?: 0f)
            val targetTop = start - distance
            (currentTop < viewport && currentTop + row.size > 0) || (targetTop < viewport && targetTop + row.size > 0)
        }
        val rows = if (visible.isEmpty()) emptyList() else mounted.map { it.index }
            .filter { it in visible.first().index..visible.last().index }
        val ordered = if (distance < 0) rows.sortedDescending() else rows.sorted()
        LyricCascade(distance, ordered, wordGap?.let { LyricFollowSpring.timedWord(it) } ?: LyricFollowSpring.LineChange,
            remaining, origin) { priorPlan?.offset(it, priorProgress) ?: 0f }
    } else null

    if (plan != null) {
        motion.plan = plan
        motion.progress = 0f
        animateCascade(plan, motion)
    } else if (allowsMotion && (distance == null || abs(distance) >= 1)) {
        val far = target - lazyScope.firstVisibleItemIndex
        if (abs(far) > 16) lazyScope.snapToItem(if (far > 0) target - 6 else target + 6)
        val duration = (remaining ?: .35).coerceIn(.10, .35)
        var lastProgress = 0f
        animateLyricScroll(duration) { fraction ->
            val progress = LyricEaseInOut.transform(fraction.toFloat())
            val now = focusDistance(target, anchor) ?: lazyScope.calculateDistanceTo(target).toFloat()
            val step = if (lastProgress < 1f) (progress - lastProgress) / (1f - lastProgress) else 1f
            scrollBy(now * step)
            if (priorPlan != null) {
                motion.plan = priorPlan
                motion.progress = priorProgress + (1f - priorProgress) * progress
            } else {
                motion.clear()
            }
            lastProgress = progress
        }
    }
    // Resolve the alignment from the mounted height, including annotations and wrapped lyrics.
    if (layoutInfo.visibleItemsInfo.none { it.index == target }) lazyScope.snapToItem(target)
    val offset = anchor ?: layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }?.focusOffset() ?: 0
    if (focusDistance(target, offset)?.let { abs(it) < 1f } != true) lazyScope.snapToItem(target, offset)
    motion.clear()
}

private suspend fun ScrollScope.animateCascade(plan: LyricCascade, motion: LyricScrollMotion) {
    var moved = 0f
    val invDistance = 1f / plan.distance
    animateLyricScroll(plan.duration) { fraction ->
        val desired = plan.distance * plan.spring.progress(fraction)
        moved += scrollBy(desired - moved)
        motion.progress = moved * invDistance
    }
}

private suspend inline fun animateLyricScroll(duration: Double, crossinline draw: (Double) -> Unit) {
    val start = withFrameNanos { it }
    var fraction = 0.0
    while (fraction < 1) {
        fraction = withFrameNanos { ((it - start) / (duration * 1e9)).coerceIn(0.0, 1.0) }
        draw(fraction)
    }
}

private fun Modifier.lyricEdgeFade(bottom: State<Float>): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    val end = bottom.value
    val fade = Brush.verticalGradient(
        0f to Color.Transparent,
        minOf(.10f, end * .2f) to Color.Black,
        end - minOf(.10f, end * .2f) to Color.Black,
        end to Color.Transparent,
        1f to Color.Transparent,
    )
    onDrawWithContent {
        drawContent()
        drawRect(fade, blendMode = BlendMode.DstIn)
    }
}
