package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun PhoneDock(
    model: CodaModel, insets: WindowInsets, selected: PhoneTab,
    onTab: (PhoneTab) -> Unit, onDragTab: (PhoneTab) -> Unit,
    openPlayer: () -> Unit, shared: PlayerSharedLayout,
) {
    Box(Modifier.fillMaxWidth().windowInsetsPadding(insets).padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
        contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PhoneMiniPlayer(model, shared, openPlayer)
            FloatingGlassSurface(Modifier.fillMaxWidth(), sampleSurface = true) { DockTabs(selected, onTab, onDragTab) }
        }
    }
}

/** Keep the same measured slot and transition origin while Media3 restores the queue. */
@Composable
internal fun PhoneMiniPlayer(
    model: CodaModel, shared: PlayerSharedLayout, openPlayer: () -> Unit, landscape: Boolean = false, compact: Boolean = false,
) {
    val track = model.current
    val enabled = track != null
    val height = if (landscape) LandscapeChromeMetrics.barHeight else 52.dp
    val control = when {
        compact -> 36.dp
        landscape -> 38.dp
        else -> 42.dp
    }
    PlayerMiniSurface(shared, height, enabled, openPlayer) {
        Row(Modifier.fillMaxWidth().heightIn(min = height)
            .padding(start = if (compact) 4.dp else 8.dp, end = if (landscape) 4.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            DockTrackSummary(track, enabled && model.playingPreview, openPlayer, Modifier.weight(1f), shared.motion, capsule = true, compact = compact)
            DockTransport(model, enabled, buttonSize = control,
                iconSize = if (landscape && !compact) 23.dp else 20.dp)
        }
    }
}

@Composable
internal fun TabletPlayerDock(
    model: CodaModel, insets: WindowInsets, layout: TabletBrowseLayout,
    openPlayer: () -> Unit, shared: PlayerSharedLayout,
) {
    val track = model.current
    val tint = MaterialTheme.colorScheme.onSurface
    var showFavorite by rememberSaveable(track?.id) { mutableStateOf(false) }
    if (track != null && showFavorite) FavoriteSheet(model, track) { showFavorite = false }
    Box(Modifier.fillMaxWidth().windowInsetsPadding(insets)
        .padding(start = layout.detailStart + TabletDockInset, end = TabletDockInset, bottom = 10.dp)) {
        PlayerMiniSurface(shared, 64.dp, track != null, openPlayer) {
            Row(Modifier.fillMaxWidth().height(64.dp)
                .padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                val summaryWidth = if (layout.showsDockProgress) Modifier.width(180.dp) else Modifier.weight(1f)
                DockTrackSummary(track, model.playingPreview, openPlayer, summaryWidth, shared.motion)
                if (layout.showsDockProgress) {
                    Box(Modifier.weight(1f).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        PlaybackProgress(model, Modifier.widthIn(max = 460.dp), tint = tint, docked = true)
                    }
                }
                if (track != null) PlayerFavoriteButton(model, track, tint, showFavorite) { showFavorite = true }
                DockTransport(model, track != null, buttonSize = 44.dp)
                AudioOutputButton(iconOnly = true, enabled = track != null)
                if (track != null) PlayerTrackMenu(model, track, tint = tint, hasQualityBadge = false)
                else IconButton(onClick = {}, enabled = false, modifier = Modifier.size(44.dp)) {
                    Icon(PlayerIcons.More, "更多播放操作", Modifier.size(21.dp), tint = tint.copy(alpha = .4f))
                }
            }
        }
    }
}

@Composable
internal fun PlayerMiniSurface(shared: PlayerSharedLayout, minimumHeight: Dp, enabled: Boolean, openPlayer: () -> Unit, content: @Composable () -> Unit) {
    val motion = shared.motion
    val density = LocalDensity.current
    val window = LocalWindowInfo.current
    var measuredHeight by remember(density, minimumHeight) { mutableStateOf(minimumHeight) }
    val covered = !motion.showDock
    // Leave the actual bar's space in the scaffold even while its visual endpoint is away.
    Box(Modifier.zIndex(1f).fillMaxWidth().heightIn(min = if (covered) measuredHeight else minimumHeight)
        .openPlayerOnSwipe(enabled && !covered, motion, openPlayer)
        .onGloballyPositioned {
            if (!covered) measuredHeight = with(density) { it.size.height.toDp() }
            val anchor = PlayerDockAnchor(Rect(it.positionInRoot(), it.size.toSize()), window.containerSize)
            if (anchor.fits(window.containerSize)) motion.dock = anchor
        }) {
        if (!covered) {
            val shell = if (shared.usesSharedBounds) Modifier else Modifier.graphicsLayer {
                alpha = motion.frame.desktopDockAlpha
            }
            FloatingGlassSurface(shell.fillMaxWidth(), shape = shared.dockShape,
                materialModifier = shared.dockMaterial, sampleSurface = shared.tablet) {
                Box(Modifier.fillMaxWidth().graphicsLayer {
                    val t = motion.frame.open
                    alpha = motion.frame.miniContentAlpha
                    compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
                    if (shared.usesSharedBounds) {
                        val offset = (shared.anchor?.topLeft ?: Offset.Zero) * -t
                        translationX = offset.x
                        translationY = offset.y
                    }
                }.onGloballyPositioned { shared.cover.dockViewport = it }) {
                    CompositionLocalProvider(LocalPlayerEndpoint provides if (enabled) PlayerEndpoint(shared, mini = true) else null,
                        LocalCoverEndpoint provides if (enabled && shared.movesCoverFromDock)
                        CoverEndpoint(shared.cover, CoverSlot.Mini) else null, content = content)
                }
            }
        }
    }
}

@Composable
internal fun DockTrackSummary(
    track: Track?, preview: Boolean, openPlayer: () -> Unit, modifier: Modifier, motion: PlayerSharedMotion,
    capsule: Boolean = false, compact: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val radius = if (capsule) 6.dp else 7.dp
    val shape = if (capsule) ContinuousArtworkShape(radius) else RoundedCornerShape(radius)
    val artwork = Modifier.size(if (compact) 34.dp else 40.dp)
    val expand = if (track != null) Modifier.clickable(onClickLabel = stringResource(R.string.nav_open_player), onClick = openPlayer) else Modifier
    Row(modifier.onGloballyPositioned {
        if (track == null) motion.dockSummary = null
        else if (!motion.moving) motion.dockSummary = Rect(it.positionInRoot(), it.size.toSize())
    }.then(expand)
        .padding(start = if (capsule) 4.dp else 0.dp)
        .padding(vertical = if (capsule) 6.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (track != null) PlayerCoverImage(track, artwork, radius, 128, continuous = capsule, shadow = if (capsule) 4.dp else 0.dp)
        else Box(artwork.background(colors.surfaceVariant, shape),
            contentAlignment = Alignment.Center) {
            Icon(PlayerIcons.Note, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant.copy(alpha = .45f))
        }
        val ink = LocalContentColor.current
        Column(Modifier.padding(start = if (compact) 6.dp else 10.dp, end = if (capsule && !compact) 10.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (capsule) 1.dp else 0.dp)) {
            Text(track?.title ?: stringResource(R.string.nav_not_playing), Modifier.playerElement(PlayerElement.Title), color = ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 18.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (preview) stringResource(R.string.nav_preview) else track?.artist?.ifBlank { "Coda" } ?: "Coda",
                Modifier.playerElement(PlayerElement.Artist), fontSize = 12.sp, lineHeight = 15.sp, color = ink.copy(alpha = if (capsule) .62f else .68f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun DockTransport(model: CodaModel, enabled: Boolean, buttonSize: Dp = 42.dp, iconSize: Dp = 23.dp) {
    val tint = LocalContentColor.current.copy(alpha = if (enabled) 1f else .65f)
    DockControl(PlayerElement.Previous, PlayerIcons.Previous, stringResource(R.string.media_previous), enabled && !model.personalFmPlaying, buttonSize, iconSize, model::previous)
    val interaction = remember { MutableInteractionSource() }
    IconButton(onClick = model::togglePlay, enabled = enabled, modifier = Modifier.size(buttonSize).playerElement(PlayerElement.Playback), interactionSource = interaction) {
        if (enabled && model.buffering) {
            val pause = stringResource(R.string.media_pause)
            CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = pause }, color = tint, strokeWidth = 2.dp)
        } else Box(Modifier.dockPressFeedback(interaction)) { PlaybackGlyph(enabled && model.playbackRequested, iconSize, tint) }
    }
    DockControl(PlayerElement.Next, PlayerIcons.Next, stringResource(R.string.media_next), enabled, buttonSize, iconSize, model::next)
}

@Composable
private fun Modifier.openPlayerOnSwipe(enabled: Boolean, motion: PlayerSharedMotion, openPlayer: () -> Unit): Modifier {
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val window = LocalWindowInfo.current.containerSize
    val travel = with(density) { 28.dp.toPx() }
    val prediction = with(density) { 72.dp.toPx() }
    // This modifier stays on the fixed dock slot, outside the transforming shell.
    return playerVerticalDrag(enabled, direction = -1, coordinateSpace = window,
        onDrag = { distance ->
            val anchor = motion.dock?.takeIf { it.fits(window) }
            if (!reduced) motion.pull(distance, anchor?.bounds?.top ?: window.height * .55f)
        },
        onEnd = { distance, velocity ->
            val open = distance < 0 && (distance < -travel || distance + velocity * .25f < -prediction)
            motion.release(open, velocity, reduced)
            if (open) openPlayer()
        }, onCancel = motion::cancelPull)
}

@Composable
private fun DockTabs(selected: PhoneTab, onTab: (PhoneTab) -> Unit, onDragTab: (PhoneTab) -> Unit) {
    val changeTab by rememberUpdatedState(onTab)
    val dragToTab by rememberUpdatedState(onDragTab)
    val activeTab by rememberUpdatedState(selected)
    val direction = LocalLayoutDirection.current
    val count = PhoneTab.entries.size
    val position = rememberRailPosition(selected.ordinal.toFloat(), count)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(4.dp).pointerInput(direction) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val drag = awaitTouchSlopOrCancellation(down.id) { change, _ ->
                val delta = change.position - down.position
                if (abs(delta.x) > abs(delta.y)) change.consume()
            }
                ?: return@awaitEachGesture
            val movement = drag.position - down.position
            if (abs(movement.x) <= abs(movement.y)) return@awaitEachGesture
            var lastTab = activeTab
            fun trackDrag(x: Float) {
                val start = if (direction == LayoutDirection.Ltr) x else size.width - x
                val fraction = (start / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                position.finger = railPosition(x, size.width, count, direction == LayoutDirection.Rtl)
                val target = tabAt(fraction)
                if (target != lastTab) {
                    lastTab = target
                    dragToTab(target)
                }
            }
            try {
                trackDrag(drag.position.x)
                if (horizontalDrag(drag.id) { change ->
                        change.consume()
                        trackDrag(change.position.x)
                    }) {
                    val up = currentEvent.changes.firstOrNull { it.id == drag.id }
                    if (up != null) trackDrag(up.position.x)
                }
            } finally {
                position.release()
            }
        }
    }) {
        val cell = maxWidth / count
        CompatibleGlassSurface(Modifier.matchParentSize().wrapContentSize(Alignment.CenterStart).width(cell).fillMaxHeight()
            .offset { androidx.compose.ui.unit.IntOffset((cell.toPx() * position.value).roundToInt(), 0) }
            .padding(horizontal = 4.dp), role = GlassRole.Selection, scene = inlineGlassScene,
            dragging = { position.dragging || pressed })
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            PhoneTab.entries.forEach { tab ->
                DockTab(tab, selected == tab, position.dragging, interaction, Modifier.weight(1f)) { changeTab(tab) }
            }
        }
    }
}

@Composable
private fun DockTab(tab: PhoneTab, selected: Boolean, dragging: Boolean, interaction: MutableInteractionSource, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val colorAnimation = if (dragging || LocalReducedMotion.current) snap<Color>() else tween<Color>(150)
    val tint by animateColorAsState(if (selected) colors.primary else colors.onSurface.copy(alpha = .8f),
        colorAnimation, label = "Tab tint")
    Column(modifier.heightIn(min = 56.dp).clip(CircleShape)
        .selectable(selected, interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
        Icon(tab.icon, null, Modifier.size(if (tab == PhoneTab.Library) 26.dp else 23.dp), tint = tint)
        Text(tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 10.sp, lineHeight = 13.sp, color = tint, fontWeight = FontWeight.SemiBold)
    }
}

private fun tabAt(fraction: Float): PhoneTab =
    PhoneTab.entries[(fraction * PhoneTab.entries.size).toInt().coerceIn(PhoneTab.entries.indices)]

@Composable
private fun DockControl(element: PlayerElement, icon: ImageVector, label: String, enabled: Boolean, size: Dp, iconSize: Dp, action: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.size(size).playerElement(element), interactionSource = interaction) {
        Icon(icon, label, Modifier.size(iconSize).dockPressFeedback(interaction),
            tint = LocalContentColor.current.copy(alpha = if (enabled) 1f else .65f))
    }
}

@Composable
private fun Modifier.dockPressFeedback(interaction: MutableInteractionSource): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(if (pressed && !reduced) .95f else 1f,
        if (reduced) snap() else CodaMotion.press, label = "Dock button press")
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
