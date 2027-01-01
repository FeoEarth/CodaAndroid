// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import org.feoearth.coda.transfer.LocalTransferBack
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import android.view.KeyEvent as AndroidKeyEvent

@Composable
internal fun AppSettings(
    model: CodaModel, wide: Boolean, navigation: MutableState<SettingsPage>, root: SettingsPage, pageStates: SaveableStateHolder,
    openDownloads: () -> Unit, dismiss: () -> Unit, bottom: Dp = 0.dp,
    backEnabled: Boolean = true, plugins: PluginWorkspace = rememberPluginWorkspace(model, navigation),
) {
    val overlay = plugins.overlay
    val tv = LocalTvEnvironment.current.active
    val tvFocus = if (tv && wide) remember { TvSettingsFocusCoordinator() } else null
    var pendingDetailFocus by remember { mutableIntStateOf(0) }
    LaunchedEffect(pendingDetailFocus, tvFocus) {
        if (tvFocus != null && pendingDetailFocus > 0) {
            withFrameNanos { }
            tvFocus.focusDetail()
        }
    }
    val action = remember(plugins) {
        { id: String?, target: SettingsPage -> if (id == null) navigation.value = target else plugins.open(id, target) }
    }
    CompositionLocalProvider(
        LocalPluginAction provides action,
        LocalTvSettingsFocus provides tvFocus,
    ) {
        SettingsNavigator(navigation, root, wide, pageStates, backEnabled, dismiss,
            overlay = overlay, dismissOverlay = plugins::dismissReview, stateKey = plugins::key, backPage = plugins::back,
            effects = { PluginOperationStatus(plugins.intake) }) { page, modifier, inset ->
            SettingsDestination(model, page, modifier, inset, bottom, openDownloads, plugins) { target ->
                if (page == navigation.value || (page == SettingsPage.Overview && overlay == null)) {
                    val fromSidebar = tvFocus != null && page == SettingsPage.Overview && target != SettingsPage.Overview
                    if (fromSidebar && navigation.value == target) pendingDetailFocus++
                    navigation.value = target
                }
            }
        }
    }
}

@Composable
internal fun SettingsNavigator(
    navigation: MutableState<SettingsPage>, root: SettingsPage, wide: Boolean, pageStates: SaveableStateHolder,
    backEnabled: Boolean, dismiss: () -> Unit,
    overlay: SettingsPage? = null, dismissOverlay: () -> Unit = {},
    backPage: (SettingsPage) -> SettingsPage = { it.backPage },
    stateKey: (SettingsPage) -> String = { it.name }, effects: @Composable () -> Unit = {},
    destinationContent: @Composable (SettingsPage, Modifier, Dp) -> Unit,
) {
    val tv = LocalTvEnvironment.current.active
    val tvFocus = LocalTvSettingsFocus.current
    val page = overlay ?: navigation.value
    val reducedMotion = LocalReducedMotion.current
    val navigateBack = {
        if (overlay != null) dismissOverlay()
        else if (page != root) navigation.value = backPage(page)
    }
    val transferBack = remember { mutableStateOf<(() -> Unit)?>(null) }
    val close = {
        val previousStep = transferBack.value.takeIf { page == SettingsPage.Transfer }
        when {
            previousStep != null -> previousStep()
            page == root -> dismiss()
            else -> navigateBack()
        }
    }
    val atRoot = page == root && overlay == null && !(page == SettingsPage.Transfer && transferBack.value != null)
    val background = settingsBackground(wide)
    val cardColor = settingsCardColor(wide)

    val content: @Composable (SettingsPage, Boolean, () -> Unit) -> Unit = { shown, split, done ->
        val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
        Column(Modifier.widthIn(max = if (tv) 960.dp else 840.dp).fillMaxSize()) {
            SettingsToolbar(shown, root, wide, if (atRoot) done else close, if (overlay == null) done else null)
            val body = Modifier.weight(1f).fillMaxWidth().clipToBounds()
            val renderPage: @Composable (SettingsPage) -> Unit = { destination ->
                pageStates.SaveableStateProvider(stateKey(destination)) {
                    val visible = destination == shown
                    val title = destination.displayTitle()
                    // AnimatedContent retains both pages. Only the incoming page may own
                    // the requester, even when the old page still has a focused child.
                    val semantics = if (visible) {
                        val focus = if (tvFocus == null) Modifier else Modifier.focusRequester(tvFocus.detailRoot).focusGroup()
                        Modifier.semantics { paneTitle = title }.then(focus)
                    } else Modifier.inactivePage().tvFocusBlocked(tv)
                    val bodyInsets = if (wide) Modifier else Modifier.imePadding()
                    CompositionLocalProvider(LocalTvSettingsLinks provides tvFocus?.linksFor(destination)) {
                        destinationContent(destination, semantics.background(background).then(bodyInsets), if (split) 28.dp else if (wide) 24.dp else 20.dp)
                    }
                }
            }
            if (reducedMotion) {
                Box(body) { renderPage(shown) }
            } else {
                AnimatedContent(shown, body, transitionSpec = {
                    pageTransition(direction,
                        forward = targetState != backPage(initialState) &&
                            initialState != SettingsPage.PluginCatalog && initialState != SettingsPage.PluginReview,
                        replace = split && targetState.parent == null && initialState.parent == null)
                }, label = "Settings navigation") { renderPage(it) }
            }
        }
    }

    CompositionLocalProvider(LocalSettingsCardColor provides cardColor, LocalTransferBack provides transferBack) {
        if (wide) {
            val recovery = if (tvFocus == null) Modifier else Modifier.tvRecoverFocus(backEnabled) {
                tvFocus.focusDetail(page)
            }
            GlassPage(Modifier.fillMaxSize().then(recovery), background) {
                BoxWithConstraints(Modifier.fillMaxSize().avoidSeparatingHinge().statusBarsPadding().imePadding(),
                    contentAlignment = Alignment.TopCenter) {
                    val sidebar = settingsSidebarWidth(maxWidth, LocalDensity.current.fontScale, tv = tv)
                        .takeIf { root == SettingsPage.Overview }
                    val split = sidebar != null
                    val defaultDetail = if (tv) SettingsPage.TvDisplay else SettingsPage.General
                    val shown = if (split && page == root) defaultDetail else page
                    val category = generateSequence(shown) { it.parent }.last()
                    val atTop = atRoot || (split && page.parent == null && overlay == null && transferBack.value == null)
                    val up: () -> Unit = {
                        when {
                            !atTop -> close()
                            tv && split && tvFocus != null && tvFocus.detailFocused -> {
                                if (!tvFocus.focusSidebar(category)) dismiss()
                            }
                            else -> dismiss()
                        }
                    }
                    BackHandler(enabled = backEnabled, onBack = up)
                    if (tv && tvFocus != null) {
                        // Wait for the new LazyColumn to be measured. The outgoing page is
                        // still composed during a transition and must never take this request.
                        LaunchedEffect(root, split, page, overlay) {
                            repeat(3) {
                                withFrameNanos { }
                                val entered = if (split && atRoot) tvFocus.focusSidebar(category)
                                    else tvFocus.focusDetail(shown)
                                if (entered) return@LaunchedEffect
                            }
                            if (split) tvFocus.focusSidebar(category)
                        }
                    }
                    if (sidebar == null) {
                        val singlePaneMod = if (tvFocus != null) {
                            Modifier.fillMaxSize()
                                .onFocusChanged { tvFocus.detailFocused = it.hasFocus }.focusGroup()
                        } else Modifier.fillMaxSize()
                        Box(singlePaneMod, contentAlignment = Alignment.TopCenter) {
                            content(shown, false, dismiss)
                        }
                    } else {
                        val sidebarMod = if (tvFocus != null) {
                            Modifier
                                .width(sidebar)
                                .fillMaxHeight()
                                .focusRequester(tvFocus.sidebarRoot)
                                .onFocusChanged { tvFocus.sidebarFocused = it.hasFocus }
                                .focusGroup()
                                .onKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key.nativeKeyCode == AndroidKeyEvent.KEYCODE_DPAD_RIGHT) {
                                        tvFocus.focusDetail()
                                    } else false
                                }
                        } else {
                            Modifier.width(sidebar).fillMaxHeight()
                        }
                        val detailMod = if (tvFocus != null) {
                            Modifier
                                .fillMaxHeight()
                                .onFocusChanged { tvFocus.detailFocused = it.hasFocus }
                                .focusProperties {
                                    onExit = {
                                        if (atTop && requestedFocusDirection == FocusDirection.Left) {
                                            tvFocus.focusSidebar(category)
                                        }
                                    }
                                }
                                .focusGroup()
                        } else {
                            Modifier.fillMaxHeight()
                        }
                        Row(Modifier.widthIn(max = sidebar + (if (tv) 961.dp else 841.dp)).fillMaxSize()) {
                            Column(sidebarMod) {
                                SettingsToolbar(root, root, true, up, null)
                                CompositionLocalProvider(LocalSettingsCategory provides category) {
                                    pageStates.SaveableStateProvider(stateKey(root)) {
                                        destinationContent(root, Modifier.weight(1f), 16.dp)
                                    }
                                }
                            }
                            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
                            Box(Modifier.weight(1f).then(detailMod)) { content(shown, true, dismiss) }
                        }
                    }
                    if (!tv) {
                        val label = if (atTop) stringResource(R.string.network_close_page, root.displayTitle())
                            else stringResource(R.string.network_back_page, backPage(page).displayTitle())
                        TabletBackButton(up, Modifier.align(Alignment.TopStart).padding(start = TabletSideInset, top = 8.dp), label)
                    }
                    effects()
                }
            }
        } else {
            SettingsSheet(background, atRoot, close, title = page.displayTitle(), done = dismiss) { done ->
                content(page, false, done)
                effects()
            }
        }
    }
}

@Composable
private fun SettingsToolbar(page: SettingsPage, root: SettingsPage, wide: Boolean, back: () -> Unit, dismiss: (() -> Unit)?) {
    val largeTitle = wide && page == SettingsPage.Overview
    CenteredActionToolbar(
        title = page.displayTitle(),
        modifier = Modifier.padding(horizontal = if (wide) 24.dp else 8.dp),
        minHeight = if (wide) 64.dp else 56.dp,
        fontSize = if (largeTitle) 26.sp else 17.sp,
        lineHeight = if (largeTitle) 32.sp else 23.sp,
        maxLines = 2,
        fontWeight = if (largeTitle) FontWeight.Bold else FontWeight.SemiBold,
        start = {
            if (!wide && page != SettingsPage.Overview) CompatibleGlassSurface(scene = inlineGlassScene, interactive = true) {
                IconButton(onClick = back) {
                    val label = if (page == root) stringResource(R.string.network_close_page, page.displayTitle())
                        else stringResource(R.string.network_back_page, page.backPage.displayTitle())
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, label, tint = MaterialTheme.colorScheme.primary)
                }
            }
        },
        end = {
            if (!wide && dismiss != null) CompatibleGlassSurface(scene = inlineGlassScene, interactive = true) {
                TextButton(onClick = dismiss, modifier = Modifier.widthIn(min = 66.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.network_done), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
    )
}

@Composable
internal fun SettingsList(modifier: Modifier, inset: Dp, bottom: Dp, content: LazyListScope.() -> Unit) {
    val scroll = rememberLazyListState()
    PriorityViewportHost(scroll) { viewport ->
        LazyColumn(modifier.fillMaxSize().then(viewport).tvListNavigation(scroll), state = scroll,
            contentPadding = PaddingValues(start = inset, end = inset, top = 12.dp, bottom = bottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp), content = content,
        )
    }
}
