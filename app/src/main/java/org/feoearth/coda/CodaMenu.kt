// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Rect
import android.view.View
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.graphics.Insets

internal class CodaOverlayVisibility {
    private var openCount by mutableIntStateOf(0)

    val isOpen: Boolean get() = openCount > 0

    fun opened() { openCount++ }

    fun closed() { openCount-- }
}

private val LocalOverlayVisibility = staticCompositionLocalOf<CodaOverlayVisibility?> { null }
private val LocalPlayerMenu = compositionLocalOf { false }
internal val LocalMenuEnabled = compositionLocalOf { true }
private val MenuShadow = 8.dp
private const val PlayerMenuHeightFraction = .52f
private val AlwaysSampleGlass: () -> Boolean = { true }

internal class CodaMenuState internal constructor(initialExpanded: Boolean = false) {
    private var expandedState by mutableStateOf(initialExpanded)
    val expanded: Boolean get() = expandedState

    fun open() { expandedState = true }
    fun dismiss() { expandedState = false }
}

@Composable
internal fun rememberCodaMenuState(vararg keys: Any?): CodaMenuState =
    remember(*keys) { CodaMenuState() }

@Composable
internal fun CodaMenuHost(
    modifier: Modifier, captureContents: Boolean = true, isolateScene: Boolean = false,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    val overlays = remember { CodaOverlayVisibility() }
    val parentScene = LocalGlassScene.current
    CompositionLocalProvider(LocalOverlayVisibility provides overlays) {
        if (isolateScene) {
            // Sheets in their own Window need a live source of their own. The
            // Activity may suppress its chrome sampling while this Window is open.
            GlassScene {
                CompositionLocalProvider(LocalGlassSampling provides AlwaysSampleGlass) {
                    // A sheet with its own overlay hosts the source below that overlay.
                    val source = if (captureContents) Modifier.glassSource() else Modifier
                    BoxWithConstraints(modifier.then(source), content = content)
                }
            }
        } else if (!captureContents && parentScene != null) {
            // Dialog hosts that do not own a source only consume the parent's
            // frozen frame; never bind another source owner to that recording.
            BoxWithConstraints(modifier, content = content)
        } else GlassScene {
            val parentSampling = LocalGlassSampling.current
            val sampling = remember(overlays, parentSampling) { { overlays.isOpen && parentSampling() } }
            val source = if (captureContents) Modifier.glassSource(sampling = sampling) else Modifier
            BoxWithConstraints(modifier.then(source), content = content)
        }
    }
}

// Read from draw when visibility only changes capture demand. A popup opening
// shouldn't recompose the Scaffold or replace any of its existing sources.
@Composable
internal fun rememberOverlayVisibility(): () -> Boolean {
    val overlays = LocalOverlayVisibility.current
    return remember(overlays) { { overlays?.isOpen == true } }
}

@Composable
internal fun codaOverlayIsOpen(): Boolean = rememberOverlayVisibility()()

@Composable
internal fun TrackCodaOverlayVisibility() {
    val overlays = LocalOverlayVisibility.current
    val controller = LocalGlassController.current
    if (overlays == null && controller == null) return
    DisposableEffect(overlays, controller) {
        overlays?.opened()
        controller?.overlayOpened()
        onDispose {
            overlays?.closed()
            controller?.overlayClosed()
        }
    }
}

@Composable
internal fun CodaMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    label: String,
    anchorVisible: Boolean = true,
    alignment: Alignment.Horizontal = Alignment.End,
    preferAbove: Boolean = false,
    width: Dp = 236.dp,
    contentKey: Any? = Unit,
    playerMenu: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    CodaMenuContent(expanded, onDismissRequest, label, anchorVisible, alignment, preferAbove, width, contentKey, playerMenu, content)
}

@Composable
internal fun CodaMenu(
    state: CodaMenuState,
    label: String,
    onDismissRequest: () -> Unit = {},
    anchorVisible: Boolean = true,
    alignment: Alignment.Horizontal = Alignment.End,
    preferAbove: Boolean = false,
    width: Dp = 236.dp,
    contentKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    CodaMenuContent(state.expanded, { state.dismiss(); onDismissRequest() }, label, anchorVisible, alignment, preferAbove, width, contentKey, false, content)
}

@Composable
private fun CodaMenuContent(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    label: String,
    anchorVisible: Boolean,
    alignment: Alignment.Horizontal,
    preferAbove: Boolean,
    width: Dp,
    contentKey: Any?,
    playerMenu: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!anchorVisible) {
        LaunchedEffect(expanded) { if (expanded) onDismissRequest() }
        return
    }
    // A card can have several menus. Keep closed menus free of animation state until first use.
    val animation = remember { lazy(LazyThreadSafetyMode.NONE) { MutableTransitionState(false) } }
    if (!expanded && !animation.isInitialized()) return
    val visibility = animation.value
    visibility.targetState = expanded
    if (!visibility.currentState && !visibility.targetState && visibility.isIdle) return

    TrackCodaOverlayVisibility()
    val reduced = LocalReducedMotion.current
    val transition = rememberTransition(visibility, label = "Menu visibility")
    val opacity by transition.animateFloat(transitionSpec = { if (reduced) snap() else tween(if (targetState) 125 else 100) }, label = "Menu opacity") {
        if (it) 1f else 0f
    }
    val scale by transition.animateFloat(transitionSpec = {
        when {
            reduced -> snap()
            playerMenu -> tween(if (targetState) 165 else 110)
            targetState -> spring(.88f, 530f)
            else -> tween(120)
        }
    }, label = "Menu scale") { if (it || reduced) 1f else if (playerMenu) .95f else .82f }

    val view = LocalView.current
    val density = LocalDensity.current
    val preferredWidth = width * density.fontScale.coerceIn(1f, 1.4f)
    val direction = LocalLayoutDirection.current
    val safeDrawing = WindowInsets.safeDrawing
    val tv = LocalTvEnvironment.current
    val overscanX = if (tv.active) with(density) { tv.horizontalOverscan.roundToPx() } else 0
    val overscanY = if (tv.active) with(density) { tv.verticalOverscan.roundToPx() } else 0
    val insets = Insets.of(
        maxOf(safeDrawing.getLeft(density, direction), overscanX),
        maxOf(safeDrawing.getTop(density), overscanY),
        maxOf(safeDrawing.getRight(density, direction), overscanX),
        maxOf(safeDrawing.getBottom(density), overscanY),
    )
    val shadow = with(density) { MenuShadow.roundToPx() }
    val margin = with(density) { 4.dp.roundToPx() }
    val minHeight = with(density) { 112.dp.roundToPx() }
    // Start with the host window, not the as-yet-unplaced popup's dimensions.
    val initialHeight = if (playerMenu) {
        val available = LocalWindowInfo.current.containerSize.height - insets.top - insets.bottom - 2 * margin
        if (available > 0) with(density) { (available * PlayerMenuHeightFraction).toDp() } else Dp.Infinity
    } else 368.dp
    val placement = remember { mutableStateOf<MenuPlacement?>(null) }
    val positioner = remember(view, insets, shadow, margin, minHeight, alignment, preferAbove, playerMenu) {
        MenuPositionProvider(view, insets, shadow, margin, minHeight, alignment, preferAbove, playerMenu) { placement.value = it }
    }
    val popupProperties = remember { PopupProperties(focusable = true, excludeFromSystemGesture = false) }
    val shape = remember(playerMenu) { ContinuousGlassShape(if (playerMenu) 20.dp else 22.dp) }

    Popup(positioner, onDismissRequest = { if (expanded) onDismissRequest() }, properties = popupProperties) {
        RegisterTvOverlayWindow(enabled = tv.active && expanded)
        val menuFocus = remember { FocusRequester() }
        val selectedFocus = remember { FocusRequester() }
        val hasSelectedItem = remember(contentKey, expanded) { mutableStateOf(false) }
        LaunchedEffect(tv.active, expanded, contentKey, placement.value != null) {
            if (tv.active && expanded && placement.value != null) {
                withFrameNanos { }
                val focused = if (hasSelectedItem.value) runCatching { selectedFocus.requestFocus() }.getOrDefault(false) else false
                if (!focused) runCatching { menuFocus.requestFocus() }
            }
        }
        val colors = MaterialTheme.colorScheme
        val interaction = if (expanded) Modifier.semantics { paneTitle = label } else Modifier.clearAndSetSemantics {}
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
        val limits = placement.value
        val menuWidth = limits?.let { with(density) { (it.widthLimit - shadow * 2).coerceAtLeast(0).toDp() } }
        val menuHeight = limits?.let { with(density) { (it.heightLimit - shadow * 2).coerceAtLeast(0).toDp() } }
        TvOverlayBox(Modifier.padding(MenuShadow), active = expanded) {
            val surfaceModifier = interaction.width(minOf(preferredWidth, menuWidth ?: preferredWidth))
                .heightIn(max = minOf(initialHeight, menuHeight ?: initialHeight))
                .graphicsLayer {
                    alpha = if (placement.value == null) 0f else opacity
                    scaleX = 1f - (1f - scale) * .68f
                    scaleY = scale
                    transformOrigin = placement.value?.origin ?: TransformOrigin.Center
                }
            // Popup positioning needs a measured child first. Do not initialize the
            // material/effect graph while the popup is still transparent and has no
            // placement; the next composition installs the identical surface once
            // bounds are known. This keeps the first visible frame from paying both
            // placement and glass effect setup at once.
            Box(surfaceModifier) {
                if (limits != null) CompatibleGlassSurface(
                    Modifier.matchParentSize(), shape, GlassRole.Menu, blocksTouches = true,
                    tint = if (playerMenu) colors.surface.copy(alpha = if (colors.isDarkAppearance()) .66f else .72f)
                        else Color.Unspecified,
                ) {}
                // Keep one material outside the clipped scroll layer across all sections.
                val resize = if (playerMenu && !reduced) Modifier.animateContentSize(tween(155)) else Modifier
                val root = remember { contentKey }
                val rootScroll = if (playerMenu) rememberScrollState() else null
                Box(Modifier.clip(shape).then(resize)) {
                    key(contentKey) {
                        val returning = root == contentKey
                        val scroll = if (returning && rootScroll != null) rootScroll else rememberScrollState()
                        val enteringSection = remember { playerMenu && (visibility.currentState || !returning) }
                        val reveal = if (enteringSection && !reduced) {
                            val progress = remember { Animatable(0f) }
                            val distance = with(density) { 10.dp.toPx() } *
                                (if (returning == (direction == LayoutDirection.Ltr)) -1 else 1)
                            LaunchedEffect(Unit) { progress.animateTo(1f, tween(150)) }
                            Modifier.graphicsLayer {
                                alpha = progress.value
                                translationX = distance * (1f - progress.value)
                            }
                        } else Modifier
                        CompositionLocalProvider(
                            LocalContentColor provides colors.onSurface,
                            LocalMenuEnabled provides expanded,
                            LocalPlayerMenu provides playerMenu,
                            LocalMenuSelectedFocus provides (selectedFocus to hasSelectedItem),
                        ) {
                            TvWindowFocus {
                                Column(Modifier.fillMaxWidth().then(reveal).focusRequester(menuFocus).focusGroup().menuScrollIndicator(scroll, colors.onSurface)
                                    .verticalScroll(scroll).padding(if (playerMenu) 4.dp else 6.dp), content = content)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val LocalMenuSelectedFocus = compositionLocalOf<Pair<FocusRequester, MutableState<Boolean>>?> { null }
internal val LocalBoundedMenuText = androidx.compose.runtime.staticCompositionLocalOf { false }

@Composable
internal fun CodaMenuItem(
    title: String,
    icon: ImageVector? = null,
    selected: Boolean? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    subtitle: String? = null,
    mark: Painter? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val player = LocalPlayerMenu.current
    val bounded = player || LocalBoundedMenuText.current
    val interactive = enabled && LocalMenuEnabled.current
    val selectedHook = LocalMenuSelectedFocus.current
    if (selected == true && enabled && selectedHook != null) {
        SideEffect { selectedHook.second.value = true }
    }
    val focusReq = if (selected == true && enabled && selectedHook != null) {
        Modifier.focusRequester(selectedHook.first)
    } else Modifier
    val foreground = (if (destructive) colors.error else colors.onSurface).let {
        if (enabled) it else it.copy(alpha = .43f)
    }
    val feedback = pressIndication(PressFeedback.Row, colors.onSurface)
    val action = if (LocalTvEnvironment.current.active) Modifier.tvFocusableSurface(
        shape = RoundedCornerShape(11.dp), scaleFocused = 1f,
        enabled = interactive, selected = selected == true, onClick = onClick,
    ) else if (selected != null) Modifier.selectable(selected, null, feedback, enabled = interactive, role = Role.RadioButton, onClick = onClick)
        else Modifier.clickable(null, feedback, enabled = interactive, role = Role.Button, onClick = onClick)
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(if (player) 10.dp else 13.dp))
        .background(if (selected == true) colors.onSurface.copy(alpha = .11f) else Color.Transparent)
        .then(focusReq)
        .then(action).padding(horizontal = if (player) 10.dp else 12.dp, vertical = if (player) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (player) 8.dp else 12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = foreground, fontSize = if (player) 16.sp else 15.sp,
                lineHeight = 20.sp, maxLines = if (bounded) 2 else Int.MAX_VALUE,
                overflow = if (bounded) TextOverflow.Ellipsis else TextOverflow.Clip,
                fontWeight = when {
                    selected == true -> FontWeight.SemiBold
                    player -> FontWeight.Normal
                    else -> FontWeight.Medium
                })
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp,
                maxLines = if (bounded) 2 else Int.MAX_VALUE,
                overflow = if (bounded) TextOverflow.Ellipsis else TextOverflow.Clip)
        }
        val trailing = if (selected == true) Icons.Default.Check else icon
        if (trailing != null) Icon(trailing, null, Modifier.size(19.dp), tint = foreground)
        else if (mark != null) Icon(mark, null, Modifier.size(19.dp), tint = foreground)
        else if (selected != null) Spacer(Modifier.size(19.dp))
    }
}

@Composable
internal fun CodaMenuDivider() {
    val player = LocalPlayerMenu.current
    val thickness = if (player) with(LocalDensity.current) { 1.toDp() } else Dp.Hairline
    Spacer(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = if (player) 2.dp else 4.dp)
        .height(thickness).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .14f)))
}

@Composable
internal fun AudioQualityMenu(
    state: CodaMenuState, title: String, target: PlaybackQualityTarget, select: (PlaybackQualityTarget) -> Unit,
) {
    CodaMenu(state, title, width = 220.dp) {
        Column(Modifier.selectableGroup()) {
            CodaMenuItem("总是最高", selected = target.highest) {
                state.dismiss()
                select(target.copy(highest = !target.highest))
            }
            CodaMenuDivider()
            AudioQualityPolicy.highest.asReversed().forEach { option ->
                val choice = PlaybackQualityTarget(option)
                CodaMenuItem(choice.label, selected = choice == target) {
                    state.dismiss()
                    select(choice)
                }
            }
        }
    }
}

private fun Modifier.menuScrollIndicator(scroll: ScrollState, color: Color): Modifier = drawWithContent {
    drawContent()
    val extent = scroll.maxValue
    if (extent > 0 && extent < Int.MAX_VALUE && size.height > 0) {
        val inset = minOf(8.dp.toPx(), size.height / 4f)
        val trackHeight = size.height - inset * 2f
        val thumbHeight = (trackHeight * size.height / (size.height + extent))
            .coerceIn(minOf(16.dp.toPx(), trackHeight), trackHeight)
        val top = inset + (trackHeight - thumbHeight) * scroll.value / extent
        val width = 2.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) size.width - 4.dp.toPx() else 2.dp.toPx()
        drawRoundRect(color.copy(alpha = .32f), Offset(x, top), Size(width, thumbHeight), CornerRadius(width / 2f))
    }
}

private class MenuPositionProvider(
    private val view: View,
    private val insets: Insets,
    private val shadow: Int,
    private val margin: Int,
    private val minHeight: Int,
    private val alignment: Alignment.Horizontal,
    private val preferAbove: Boolean,
    private val playerMenu: Boolean,
    private val onPlacement: (MenuPlacement) -> Unit,
) : PopupPositionProvider {
    private val display = Rect()
    private val screen = IntArray(2)
    private val window = IntArray(2)
    private var opensAbove: Boolean? = null

    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ): IntOffset {
        view.getWindowVisibleDisplayFrame(display)
        view.getLocationOnScreen(screen)
        view.getLocationInWindow(window)
        val originX = screen[0] - window[0]
        val originY = screen[1] - window[1]
        val left = maxOf(display.left - originX, insets.left)
        val top = maxOf(display.top - originY, insets.top)
        val right = minOf(display.right - originX, view.rootView.width - insets.right)
        val bottom = minOf(display.bottom - originY, view.rootView.height - insets.bottom)
        val viewport = if (right > left + margin * 2 && bottom > top + margin * 2) {
            IntRect(left + margin, top + margin, right - margin, bottom - margin)
        } else {
            IntRect(IntOffset.Zero, windowSize)
        }
        val placement = placeCodaMenu(anchorBounds, viewport, popupContentSize, alignment, layoutDirection,
            shadow, minHeight, preferAbove, opensAbove, playerMenu)
        opensAbove = placement.opensAbove
        onPlacement(placement)
        return placement.offset
    }
}

internal data class MenuPlacement(
    val offset: IntOffset, val widthLimit: Int, val heightLimit: Int, val origin: TransformOrigin, val opensAbove: Boolean,
)

internal fun placeCodaMenu(
    anchor: IntRect, viewport: IntRect, measured: IntSize, alignment: Alignment.Horizontal,
    direction: LayoutDirection, shadow: Int, minHeight: Int, preferAbove: Boolean, previousSide: Boolean? = null,
    playerMenu: Boolean = false,
): MenuPlacement {
    val above = (anchor.top - viewport.top).coerceAtLeast(0)
    val below = (viewport.bottom - anchor.bottom).coerceAtLeast(0)
    // Keep a submenu on the same side while there is room for a usable scroll viewport.
    val side = previousSide?.takeIf { (if (it) above else below) >= minHeight }
    val sideLimit = when (side) {
        true -> above
        false -> below
        null -> maxOf(above, below, minHeight)
    }.coerceAtMost(viewport.height)
    // The shadow is outside the visible 52% surface. Respect the anchor's side even
    // when a short section expands into a long, scrollable list near the screen edge.
    val heightLimit = if (playerMenu) minOf(sideLimit,
        (viewport.height * PlayerMenuHeightFraction).toInt() + 2 * shadow) else sideLimit
    val width = minOf(measured.width, viewport.width)
    val height = minOf(measured.height, heightLimit)
    val x = (anchor.left + alignment.align(width, anchor.width, direction)).coerceIn(viewport.left, viewport.right - width)
    val fitsAbove = height <= above
    val fitsBelow = height <= below
    val openAbove = side ?: when {
        fitsAbove && fitsBelow -> preferAbove
        fitsAbove -> true
        fitsBelow -> false
        else -> above >= below
    }
    val y = (if (openAbove) anchor.top - height else anchor.bottom).coerceIn(viewport.top, viewport.bottom - height)
    val pivotX = (anchor.center.x - x - shadow).toFloat() / (width - shadow * 2).coerceAtLeast(1)
    val pivotY = (anchor.center.y - y - shadow).toFloat() / (height - shadow * 2).coerceAtLeast(1)
    return MenuPlacement(IntOffset(x, y), viewport.width, heightLimit,
        TransformOrigin(pivotX.coerceIn(0f, 1f), pivotY.coerceIn(0f, 1f)), openAbove)
}
