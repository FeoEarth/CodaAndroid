// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

@Composable
internal fun PhoneDock(
    model: CodaModel, insets: WindowInsets, selected: PhoneTab,
    onTab: (PhoneTab) -> Unit, onDragTab: (PhoneTab) -> Unit,
    openPlayer: () -> Unit, shared: PlayerSharedLayout,
) {
    Box(Modifier.fillMaxWidth().windowInsetsPadding(insets).padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
        contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.widthIn(max = if (shared.tabletDevice) Dp.Infinity else 540.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    val route by CodaConnectRouter.state.collectAsState()
    val enabled = track != null
    val height = if (landscape) LandscapeChromeMetrics.barHeight else 52.dp
    val control = if (landscape || compact) 36.dp else 42.dp
    PlayerMiniSurface(shared, height, enabled || LocalRemoteTarget.current != null, openPlayer, seekModel = model.takeIf { landscape }) {
        Row(Modifier.fillMaxWidth().heightIn(min = height)
            .padding(start = if (compact) 4.dp else 8.dp, end = if (landscape && !compact) 12.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            DockTrackSummary(track, enabled && model.playingPreview, openPlayer, Modifier.weight(1f), shared.motion,
                capsule = true, compact = compact, connectRoute = route)
            Row(
                horizontalArrangement = Arrangement.spacedBy(if (landscape && !compact) 10.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!compact && (route.phase != CodaConnectPhase.Local || LocalRemoteTarget.current != null)) {
                    AudioOutputButton(iconOnly = true, model = model)
                }
                DockTransport(model, enabled, buttonSize = control, iconSize = 20.dp)
            }
        }
    }
}

@Composable
internal fun PlayerMiniSurface(
    shared: PlayerSharedLayout, minimumHeight: Dp, enabled: Boolean, openPlayer: () -> Unit,
    seekModel: CodaModel? = null, content: @Composable () -> Unit,
) {
    val motion = shared.motion
    val density = LocalDensity.current
    var measuredHeight by remember(density, minimumHeight) { mutableStateOf(minimumHeight) }
    val covered = !motion.showDock
    // Leave the actual bar's space in the scaffold even while its visual endpoint is away.
    Box(Modifier.zIndex(1f).fillMaxWidth().heightIn(min = if (covered) measuredHeight else minimumHeight)
        .openPlayerOnSwipe(enabled && !covered, shared, openPlayer)
        .onGloballyPositioned {
            if (!covered) measuredHeight = with(density) { it.size.height.toDp() }
            if (shared.hasDock) {
                val anchor = PlayerDockAnchor(Rect(it.positionInRoot(), it.size.toSize()), shared.window)
                if (anchor.fits(shared.window)) motion.dock = anchor
            }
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
                        CoverEndpoint(shared.cover, CoverSlot.Mini) else null) {
                        if (seekModel == null) content()
                        else PlaybackProgress(seekModel, tint = LocalContentColor.current, rowHeight = minimumHeight,
                            docked = true, enabled = enabled) { content() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DockTrackSummary(
    track: Track?, preview: Boolean, openPlayer: () -> Unit, modifier: Modifier, motion: PlayerSharedMotion,
    capsule: Boolean = false, compact: Boolean = false, connectRoute: CodaConnectRouteState = CodaConnectRouteState(),
) {
    val colors = MaterialTheme.colorScheme
    val radius = if (capsule) 6.dp else 7.dp
    val shape = if (capsule) ContinuousArtworkShape(radius) else RoundedCornerShape(radius)
    val artwork = Modifier.size(if (compact) 34.dp else 40.dp)
    val remote = LocalRemoteTarget.current
    val expand = if (track != null || remote != null) Modifier.clickable(onClickLabel = stringResource(R.string.nav_open_player), onClick = openPlayer) else Modifier
    val titleText = when {
        track != null -> track.title
        remote != null -> remote.tvName
        connectRoute.isRemote && connectRoute.activeTv != null -> connectRoute.activeTv.tvName
        else -> stringResource(R.string.nav_not_playing)
    }
    val artistBase = if (preview) stringResource(R.string.nav_preview) else track?.artist?.ifBlank { "Coda" } ?: "Coda"
    val subtitleText = when (connectRoute.phase) {
        CodaConnectPhase.Local -> if (track == null && remote != null) "电视遥控器" else artistBase
        CodaConnectPhase.Switching -> connectRoute.switchingLabel
        CodaConnectPhase.Reconnecting -> "${connectRoute.activeTv?.tvName ?: "电视"} · 重连中…"
        CodaConnectPhase.Remote -> {
            val tvName = connectRoute.activeTv?.tvName ?: "电视"
            if (track != null) "$tvName · $artistBase" else "已连接 · 暂无播放"
        }
    }
    Row(modifier.onGloballyPositioned {
        if (track == null) motion.dockSummary = null
        else if (!motion.moving) motion.dockSummary = Rect(it.positionInRoot(), it.size.toSize())
    }.then(expand)
        .padding(start = if (capsule) 4.dp else 0.dp)
        .padding(vertical = if (capsule) 6.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (track != null) PlayerCoverImage(track, artwork, radius, 128, continuous = capsule, shadow = if (capsule) 4.dp else 0.dp)
        else Box(artwork.background(colors.surfaceVariant, shape),
            contentAlignment = Alignment.Center) {
            Icon(if (remote != null) TvIcons.Remote else PlayerIcons.Note, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant.copy(alpha = .45f))
        }
        val ink = LocalContentColor.current
        Column(Modifier.padding(start = if (compact) 6.dp else 10.dp, end = if (capsule && !compact) 10.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (capsule) 1.dp else 0.dp)) {
            Text(titleText, Modifier.playerElement(PlayerElement.Title), color = ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 18.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitleText,
                Modifier.playerElement(PlayerElement.Artist), fontSize = 12.sp, lineHeight = 15.sp, color = ink.copy(alpha = if (capsule) .62f else .68f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun DockTransport(model: CodaModel, enabled: Boolean, buttonSize: Dp = 42.dp, iconSize: Dp = 23.dp, playSize: Dp = iconSize) {
    TransportButtons(model, Modifier.size(buttonSize), enabled, iconSize, playSize, compact = true)
}

@Composable
private fun Modifier.openPlayerOnSwipe(enabled: Boolean, shared: PlayerSharedLayout, openPlayer: () -> Unit): Modifier {
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val window = shared.window
    val motion = shared.motion
    val travel = with(density) { 28.dp.toPx() }
    val prediction = with(density) { 72.dp.toPx() }
    // This modifier stays on the fixed dock slot, outside the transforming shell.
    return playerVerticalDrag(enabled, direction = -1, coordinateSpace = window,
        onDrag = { distance ->
            if (!reduced) motion.pull(distance, shared.anchor?.top ?: window.height * .55f)
        },
        onEnd = { distance, velocity ->
            val open = distance < 0 && (distance < -travel || distance + velocity * .25f < -prediction)
            motion.release(open, velocity, reduced)
            if (open) openPlayer()
        }, onCancel = motion::cancelPull)
}

@Composable
internal fun DockTabs(selected: PhoneTab, onTab: (PhoneTab) -> Unit, onDragTab: (PhoneTab) -> Unit) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val count = PhoneTab.entries.size
    val position = rememberRailPosition(selected.ordinal.toFloat(), count)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val drag = Modifier.railDrag(position, rtl, count, liveFrom = selected.ordinal) { next ->
        onDragTab(PhoneTab.entries[next])
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(4.dp).then(drag)) {
        val cell = maxWidth / count
        CompatibleGlassSurface(Modifier.matchParentSize().wrapContentSize(Alignment.CenterStart).width(cell).fillMaxHeight()
            .offset { androidx.compose.ui.unit.IntOffset((cell.toPx() * position.value).roundToInt(), 0) }
            .padding(horizontal = 4.dp), role = GlassRole.Selection, scene = inlineGlassScene,
            dragging = { position.dragging || pressed })
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            PhoneTab.entries.forEach { tab ->
                DockTab(tab, selected == tab, position.dragging, interaction, Modifier.weight(1f)) { onTab(tab) }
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
