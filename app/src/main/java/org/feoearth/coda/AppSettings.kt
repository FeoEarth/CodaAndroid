package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import org.feoearth.coda.transfer.LocalTransferBack
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun AppSettings(
    model: CodaModel, wide: Boolean, navigation: MutableState<SettingsPage>, root: SettingsPage, pageStates: SaveableStateHolder,
    openDownloads: () -> Unit, dismiss: () -> Unit, bottom: Dp = 0.dp,
    backEnabled: Boolean = true, plugins: PluginWorkspace = rememberPluginWorkspace(model, navigation),
) {
    val overlay = plugins.overlay
    val action = remember(plugins) {
        { id: String?, target: SettingsPage -> if (id == null) navigation.value = target else plugins.open(id, target) }
    }
    CompositionLocalProvider(LocalPluginAction provides action) {
        SettingsNavigator(navigation, root, wide, pageStates, backEnabled, dismiss,
            overlay = overlay, dismissOverlay = plugins::dismissReview, stateKey = plugins::key, backPage = plugins::back,
            effects = { PluginOperationStatus(plugins.intake) }) { page, modifier, inset ->
            SettingsDestination(model, page, modifier, inset, bottom, openDownloads, plugins) { target ->
                if (page == navigation.value) navigation.value = target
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
    val background = settingsBackground(wide)
    val cardColor = settingsCardColor(wide)

    val content: @Composable () -> Unit = {
        val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
        Column(Modifier.widthIn(max = 840.dp).fillMaxSize()) {
            SettingsToolbar(page, root, wide, close, if (overlay == null) dismiss else null)
            val body = Modifier.weight(1f).fillMaxWidth()
            val renderPage: @Composable (SettingsPage) -> Unit = { destination ->
                pageStates.SaveableStateProvider(stateKey(destination)) {
                    val visible = destination == page
                    val title = destination.displayTitle()
                    val semantics = if (visible) Modifier.semantics { paneTitle = title }
                        else Modifier.clearAndSetSemantics {}
                    val bodyInsets = if (wide) Modifier else Modifier.imePadding()
                    destinationContent(destination, semantics.background(background).then(bodyInsets), if (wide) 24.dp else 20.dp)
                }
            }
            if (reducedMotion) {
                Box(body) { renderPage(page) }
            } else {
                AnimatedContent(page, body, transitionSpec = {
                    if (targetState != backPage(initialState) && initialState != SettingsPage.PluginCatalog && initialState != SettingsPage.PluginReview) {
                        slideInHorizontally(tween(265)) { it * direction } togetherWith
                            slideOutHorizontally(tween(265)) { -it * direction / 4 }
                    } else {
                        (slideInHorizontally(tween(245)) { -it * direction / 4 } togetherWith
                            slideOutHorizontally(tween(245)) { it * direction }).apply { targetContentZIndex = -1f }
                    }
                }, label = "Settings navigation") { renderPage(it) }
            }
        }
        effects()
    }

    CompositionLocalProvider(LocalSettingsCardColor provides cardColor, LocalTransferBack provides transferBack) {
        if (wide) {
            BackHandler(enabled = page != root && backEnabled, onBack = close)
            GlassPage(Modifier.fillMaxSize(), background) {
                Box(Modifier.fillMaxSize().avoidSeparatingHinge().statusBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) { content() }
            }
        } else {
            SettingsSheet(background, page == root, close, title = page.displayTitle(), content = content)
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
            if (page != SettingsPage.Overview) CompatibleGlassSurface(scene = inlineGlassScene, interactive = true) {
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
        LazyColumn(modifier.fillMaxSize().then(viewport), state = scroll,
            contentPadding = PaddingValues(start = inset, end = inset, top = 12.dp, bottom = bottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp), content = content,
        )
    }
}
