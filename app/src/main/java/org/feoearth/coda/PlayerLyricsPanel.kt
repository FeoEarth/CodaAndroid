// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.UiModeManager
import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

internal class LyricsPresentation(
    val visible: Boolean,
    val transitioning: Boolean,
    val controlsVisible: Boolean,
    val onScrollControls: ((Boolean) -> Unit)?,
)

@Immutable
internal data class TvPureLyricsStyle(
    val active: Boolean = false,
    val scale: Float = 1f,
)

internal fun resolveTvPureLyricsFontSize(maxWidthDp: Float, maxHeightDp: Float, scale: Float): Int {
    val responsive = minOf(maxWidthDp * 0.074f, maxHeightDp * 0.145f).coerceIn(48f, 82f)
    return (responsive * scale).roundToInt().coerceIn(40, 102)
}

internal val LocalLyricsPresentation = compositionLocalOf { LyricsPresentation(false, false, true, null) }
internal val LocalTvPureLyricsStyle = compositionLocalOf { TvPureLyricsStyle() }

@Composable
internal fun LyricsPanel(
    model: CodaModel, track: Track?, state: LazyListState, controls: LyricControlsInsets, sidebar: Boolean = false,
) {
    val pureStyle = LocalTvPureLyricsStyle.current
    val tvPureLyrics = pureStyle.active
    val tvSplit = LocalTvEnvironment.current.active && !sidebar && !tvPureLyrics
    val loading = model.lyricsStore.forTrack(track)
    val document = loading.document
    val navigation = if (tvPureLyrics || tvSplit) LocalTvLyricNavigation.current else null
    val lines = navigation?.rows ?: remember(document) { lyricDisplayRows(document?.lines.orEmpty()) }
    val preview by rememberUpdatedState(navigation?.selection)
    if (lines.isEmpty()) {
        val plain = document?.plain
        if (plain != null) {
            val tv = LocalTvEnvironment.current.active
            val scrollState = rememberScrollState()
            val scope = rememberCoroutineScope()
            val stepPx = with(LocalDensity.current) { 120.dp.toPx() }
            var plainFocused by remember { mutableStateOf(false) }
            val tvScrollMod = if (tv) {
                Modifier
                    .onFocusChanged { plainFocused = it.isFocused }
                    .then(if (plainFocused) Modifier.border(1.5.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(14.dp)) else Modifier)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionDown -> {
                                if (scrollState.value < scrollState.maxValue) {
                                    scope.launch {
                                        scrollState.animateScrollTo((scrollState.value + stepPx.roundToInt()).coerceAtMost(scrollState.maxValue))
                                    }
                                    true
                                } else false
                            }
                            Key.DirectionUp -> {
                                if (scrollState.value > 0) {
                                    scope.launch {
                                        scrollState.animateScrollTo((scrollState.value - stepPx.roundToInt()).coerceAtLeast(0))
                                    }
                                    true
                                } else false
                            }
                            else -> false
                        }
                    }
                    .focusable()
            } else Modifier
            SelectionContainer(
                Modifier.fillMaxSize().padding(bottom = controls.visible).then(tvScrollMod).verticalScroll(scrollState),
            ) {
                val plainStyle = if (tvPureLyrics) {
                    val sz = (44f * pureStyle.scale).roundToInt().coerceIn(34, 62)
                    MaterialTheme.typography.headlineMedium.copy(
                        fontSize = sz.sp,
                        lineHeight = (sz * 1.42f).sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                } else if (sidebar) {
                    MaterialTheme.typography.bodyLarge
                } else {
                    MaterialTheme.typography.headlineSmall
                }
                Text(
                    plain,
                    Modifier.fillMaxWidth().padding(horizontal = if (tv) 12.dp else 0.dp, vertical = if (tvPureLyrics) 72.dp else 24.dp),
                    style = plainStyle,
                )
            }
        } else Box(Modifier.fillMaxSize().padding(bottom = controls.visible)) {
            CenterMessage {
                when {
                    document?.instrumental == true -> Text(
                        "纯音乐，请欣赏",
                        fontSize = if (tvPureLyrics) 34.sp else 18.sp,
                        fontWeight = if (tvPureLyrics) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    track == null -> Text("未在播放", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    loading.status == LyricStatus.Idle || loading.status == LyricStatus.Loading ->
                        CircularProgressIndicator(Modifier.size(if (tvPureLyrics) 38.dp else 28.dp))
                    else -> {
                        Text(
                            loading.message ?: "暂无同步歌词",
                            fontSize = if (tvPureLyrics) 26.sp else 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { model.lyricsStore.refresh(track) }) { Text("重试") }
                    }
                }
            }
        }
        return
    }

    // The compact sidebar in Panels.swift advances by line. Empty ink timing lets
    // LyricFrame sleep until the next boundary instead of requesting display frames.
    val lowEndTv = LocalTvEnvironment.current.lowEndTv
    val simple = sidebar || RuntimeSafety.mode.simpleGraphics
    val presentation = LocalLyricsPresentation.current
    val currentPresentation by rememberUpdatedState(presentation)
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = presentation.visible && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val suppressBlur = !lifecycle.isAtLeast(Lifecycle.State.RESUMED) ||
        !LocalWindowInfo.current.isWindowFocused || lowEndTv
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
    // Observe only identity here; clock samples belong to the frame loop.
    val resource = remember(model) { derivedStateOf { model.lyricPlaybackClock.resource } }.value
    val epoch = model.clock.epoch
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
    // A new deck or queue occurrence must cancel a press even if the lyrics are identical.
    val rowKeys = remember(body, epoch) {
        val occurrences = mutableMapOf<String, Int>()
        lines.map { line ->
            val textKey = LyricTextIdentity.key(line.text).ifEmpty { line.text }
            val key = "${line.agent?.id.orEmpty()}/${line.background}/$textKey"
            val count = occurrences.getOrDefault(key, 0)
            occurrences[key] = count + 1
            "$epoch/$key/$count"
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
            val focus = when {
                sidebar -> maxHeight / 2
                tvPureLyrics -> maxHeight * 0.41f
                tvSplit -> (maxHeight - controls.visible) * .50f
                else -> lyricViewportPadding(maxHeight, controls).calculateTopPadding()
            }
            val showTranslation = model.showTranslation
            var positioned by remember(session) { mutableStateOf(false) }
            val anchors = remember(session) { mutableStateMapOf<Int, LyricRowAnchor>() }
            val footer = if (tvSplit) controls.visible else controls.expanded
            val readingHeight = with(density) { (maxHeight - footer).roundToPx().coerceAtLeast(1) }
            // Translation sits below the anchor. Ruby, singer and wrap changes
            // already report their actual pixel delta through the mounted anchor.
            val viewportKey = remember(rowKeys, viewport, width, focus, density, pureStyle) { Any() }
            val currentLayout by rememberUpdatedState(viewportKey)
            val currentViewport by rememberUpdatedState(viewport)
            val currentFrame by rememberUpdatedState(frame)
            // Only a change of visual line invalidates the scroll request. The
            // rest of the 60/120 Hz ink clock stays in the draw phase.
            val readingOffset by remember(session) {
                derivedStateOf {
                    val live = currentFrame
                    val tap = feedback
                    val index = preview ?: tap?.index ?: live.cursor.focus.coerceAtLeast(0)
                    if (sidebar) state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size?.div(2)
                    else anchors[index]?.let { location ->
                        location.offset(if (location.followsTime && tap == null && preview == null) live.inkTime else 0.0)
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
                    LyricFollowRequest(preview ?: tap?.index ?: cursor.focus, tap?.revision ?: cursor.revision,
                        cursor.offset, tap, browsing && preview == null, readingOffset, currentLayout)
                }.mapNotNull { history.update(it) }.collectLatest { step ->
                    val target = step.target
                    if (target == null) {
                        motion.clear()
                        return@collectLatest
                    }
                    // The TV stage changes constraints during subcomposition when switching
                    // lyric modes. A synchronous snapToItem here would re-enter measurement.
                    if (tvSplit || tvPureLyrics) withFrameNanos { }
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

            val fontSize = if (tvPureLyrics) {
                resolveTvPureLyricsFontSize(maxWidth.value, maxHeight.value, pureStyle.scale)
            } else if (tvSplit) {
                minOf(maxWidth.value * .078f, maxHeight.value * .083f).roundToInt().coerceIn(20, 68)
            } else {
                (36f + (maxWidth.value - 600f) * .035f).roundToInt().coerceIn(36, 48)
            }
            val maskBottom = if (maxHeight > 0.dp) ((maxHeight - controls.visible) / maxHeight).coerceIn(.12f, 1f) else 1f
            val maskProgress = animateFloatAsState(maskBottom,
                if (reduced) snap() else tween(340, easing = LyricEaseInOut), label = "Lyric viewport fade")
            val measurer = if (simple) null else rememberTextMeasurer(cacheSize = 64)
            val cursor = frame.cursor
            if (navigation != null) SideEffect { navigation.liveIndex = cursor.focus }
            val tapped = preview ?: feedback?.index
            val distanceOrigin = (tapped ?: cursor.focus).coerceAtLeast(0)
            val rowSpacing = when {
                sidebar -> 0.dp
                tvPureLyrics -> (fontSize * 0.66f).dp
                tvSplit -> (fontSize * 1.15f).dp
                else -> (25f * fontSize / 36f).dp
            }
            LazyColumn(
                Modifier.fillMaxSize().testTag("syncedLyricsScroll")
                    .graphicsLayer { alpha = if (positioned || browsing || !visible) 1f else 0f }
                    .then(if (simple || lowEndTv) Modifier else Modifier.lyricEdgeFade(maskProgress, tvPureLyrics, tvSplit))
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
                verticalArrangement = Arrangement.spacedBy(rowSpacing),
            ) {
                itemsIndexed(lines, key = { index, _ -> rowKeys[index] }) { index, line ->
                    val seek = {
                        navigation?.cancel()
                        val clock = model.lyricPlaybackClock
                        // A pointer can go down on the outgoing deck and up after promotion.
                        if (visible && !currentPresentation.transitioning && clock.resource == resource &&
                            model.current?.id == track?.id && model.lyricsStore.forTrack(track).document === document &&
                            model.seek((line.time - model.lyricOffset).coerceAtLeast(0L), epoch)) {
                            feedback = LyricSeekFeedback(index, clock.revision + 1, rowKeys[index])
                            browsing = false
                        }
                    }
                    if (sidebar) {
                        TabletLyricRow(line, index in cursor.active || index == tapped, showTranslation, showRomanization,
                            { motion.offset(index) }, seek)
                    } else if (measurer == null) {
                        val text = listOfNotNull(line.text, line.romanization.takeIf { showRomanization },
                            line.translation.takeIf { showTranslation }).joinToString("\n")
                        val simpleStyle = if (tvPureLyrics || tvSplit) {
                            MaterialTheme.typography.headlineMedium.copy(
                                fontSize = fontSize.sp,
                                lineHeight = (fontSize * 1.28f).sp,
                                lineBreak = LineBreak.Heading,
                                fontWeight = FontWeight.Bold,
                                textAlign = if (tvPureLyrics) TextAlign.Center else TextAlign.Start,
                            )
                        } else {
                            MaterialTheme.typography.headlineSmall
                        }
                        Text(text, Modifier.fillMaxWidth().clickable(onClick = seek).padding(vertical = 8.dp),
                            style = simpleStyle,
                            color = if (preview == null && index in cursor.active || index == tapped) MaterialTheme.colorScheme.onSurface
                                else if (tvSplit && !contrast) MaterialTheme.colorScheme.onSurface.copy(.38f)
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                    } else PlayerLyricRow(
                        line = line,
                        timings = timing[index].value.glyphs,
                        readings = timing[index].value.readings,
                        singer = line.agent?.name?.takeIf { lines.getOrNull(index - 1)?.agent != line.agent },
                        index = index,
                        distance = (index - distanceOrigin).coerceIn(-6, 6),
                        active = preview == null && index in cursor.active,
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

private fun Modifier.lyricEdgeFade(bottom: State<Float>, fullscreenTv: Boolean, splitTv: Boolean): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    val end = bottom.value
    val start = if (fullscreenTv) minOf((1f - end) * .75f, end * .4f) else 0f
    val band = minOf(when {
        splitTv -> .19f
        fullscreenTv -> .16f
        else -> .10f
    }, (end - start) * .24f)
    val fade = Brush.verticalGradient(
        start to Color.Transparent,
        (start + band) to Color.Black,
        (end - band) to Color.Black,
        end to Color.Transparent,
        1f to Color.Transparent,
    )
    onDrawWithContent {
        drawContent()
        drawRect(fade, blendMode = BlendMode.DstIn)
    }
}
